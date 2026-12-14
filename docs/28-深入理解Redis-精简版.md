# 深入理解 Redis（精简版）：从数据结构到高可用生产实践

> 本文是系列第 27 篇的镜像压缩版：18 章骨架逐章保留，每章按「直观引入 → 核心用法 → 机制要点 → 生产坑点」四层递进；代码只留方法级节选，输出只留真实证据。
> 全文围绕虚构的落槌拍卖行（gavel-auction，包名 `com.example.gavel`）展开：云江市春拍，十七个业务共用一套 Redis 底座。
> 代码节选与源文件逐字一致，输出块取自真实运行证据；生产模板标注未在本机真跑，云侧实测项标注实测。

---

## 阅读约定

- **四问压缩**：每个场景先一句话点透为什么用 Redis + 利用什么性质，再给方法级节选与语法机制/业务作用双讲解，接着一句话讲清不用会怎样；替代方案只保留同等或更优的结论与适用边界，没有就明说。
- **业务独立讲解**：每个业务先一段话讲清目标与流程主线（状态流转、关键规则、模块边界），再点 Redis 性质。
- **环境事实**：JDK 21 + Spring Boot 3.5.16 + Spring Data Redis 3.5 + Lettuce 6.6 + Redisson 3.52.0 + Spring Session 3.5.7 + JaCoCo 0.8.13；测试内嵌 embedded-redis 1.4.4（Windows 二进制 5.0.14.1）；云侧 Redis 8.2.13（standalone，经本地回环端口转发访问）。
- **占位纪律**：真实口令一律 `CHANGE_ME`，服务器地址一律 `<你的服务器IP>`；文中 123456 仅演示用，不得用于真实环境。

## 本篇知识地图

| 章 | 解决什么问题 | 核心结构 / 机制 |
| --- | --- | --- |
| 一 | Redis 是什么，拍卖行为什么需要它 | 内存数据结构服务器、RESP、单线程命令执行 |
| 二 | 签到、UV、发号、随机码 | String / Bitmap / HyperLogLog / INCRBY |
| 三 | 场次索引、出价历史、可靠队列 | List / quicklist / LMOVE / LTRIM |
| 四 | 关注清单与字段级过期 | Hash / listpack / HEXPIRE 族 |
| 五 | 标签、共同关注、抽样 | Set / 服务端集合代数 |
| 六 | 实时排行与延时队列 | ZSet / skiplist / score=到期时刻 |
| 七 | 从「附近」到「相似」 | GEO / geohash / VectorSet HNSW |
| 八 | 广播与可靠投递两种语义 | Pub/Sub / Stream / PEL / XACK |
| 九 | 版本决定命令可用性 | 6.0 → 8.2 里程碑与云侧冒烟 |
| 十 | 热键失效与大键治理 | KEYS 阻塞 / SCAN / UNLINK / 防击穿三级 |
| 十一 | 内存是最贵的资源 | 编码 / 过期删除 / maxmemory 八策略 |
| 十二 | 复合操作的原子性 | Lua / EVALSHA / 四条生产脚本 |
| 十三 | 单点故障怎么办 | PSYNC / Sentinel / Cluster 槽 |
| 十四 | 重启后数据还在不在 | RDB fork+COW / AOF fsync / 混合持久化 |
| 十五 | 谁能连、能做什么 | bind / requirepass / ACL / rename |
| 十六 | 一次出价穿过多少机制 | 平台主线：装配 → 出价 → 落槌 → 支付 |
| 十七 | 结论凭什么可信 | 双客户端 / 内嵌实例 / 版本守卫 / 双端门禁 |
| 十八 | 上线要改哪些开关 | yml / conf / 升级实录 / 配置三态 |

## 一、直观引入：Redis 是什么，拍卖行为什么需要它

### 1.1 开拍瞬间：一个没有 Redis 的拍卖行

**设问**：云江春拍开拍那一刻，几百人同时刷详情、同时出价，只靠关系库会怎样？

直接回答：详情每次回表（读放大）、同一拍品的出价挤在同一行（行锁竞争）、排行榜每次 `ORDER BY … LIMIT 10` 重排（写放大）。Redis 的价值不是快，而是把这三类压力分别换成 **O(1) 读写、单线程原子复合、服务端有序结构**。

### 1.2 Redis 是什么：内存中的数据结构服务器

- **命令执行单线程**：一条命令执行期间不被打断，`INCR`/`SETBIT`/`ZADD` 天然原子；两条命令之间仍有竞态窗口，靠 Lua 或锁补（十二）。
- **IO 多路复用**：一个线程照看上万连接，连接多不等于线程多。
- **数据结构服务端化**：交并、排名、位统计、基数估算都在服务端算完，网络只传结论。

### 1.3 落槌拍卖行的十七个业务与 Redis 性质对照

| 业务 | 结构 → 利用的性质 |
| --- | --- |
| ① 登录会话双轨 | String 令牌 + Session 三键 → TTL 回收 + 键空间通知 |
| ② 详情缓存 | String + 布隆 + 空值哨兵 → 内存读 + 随机 TTL |
| ③ 分类场次浏览 | List 索引 → 两端进出 + LRANGE 分页 |
| ④ 出价全链路 | 锁 + Lua + 事务 → 单线程原子复合 |
| ⑤ 出价排行榜 | ZSet → 跳表有序 + ZREVRANK |
| ⑥ 关注清单 | Hash 主存 + Set 镜像 → 字段读写 + 集合代数 |
| ⑦ 每日签到 | Bitmap → O(1) 位操作 + 返回旧值 |
| ⑧ 独立访客 UV | HyperLogLog → 概率基数，固定 12KB |
| ⑨ 附近场馆 | GEO → geohash，底层 ZSet |
| ⑩ 随机码门禁 | String 凭证 → 存在性即门禁 + TTL |
| ⑪ 号牌与开拍闸门 | Semaphore / Latch → 分布式计数与门闩 |
| ⑫ 延时双场景 | ZSet score=到期时刻 → 有序范围即到期队列 |
| ⑬ 落槌建单 | 锁 + 事务 + XADD → 互斥编排 + 可靠投递 |
| ⑭ 支付令牌 | String 一次性令牌 → 校验即消费 |
| ⑮ 成交消息 | Stream 消费组 → PEL 投递-确认-认领 |
| ⑯ 全局订单号 | INCRBY 号段 → 单线程自增，段不相交 |
| ⑰ Lua 原子模式 | EVAL / EVALSHA → 服务端原子复合 |

### 1.4 第一次对话：RESP 协议与内嵌实例探针

RESP 是文本协议：`+` 简单串、`-` 错误、`$` 批量串、`*` 数组。下面是内嵌实例（Windows 二进制 5.0.14.1）的原始探针输出：

```text
CMD [PING]
RESP >>>+PONG<<<
CMD [HELLO 3]
RESP >>>-ERR unknown command `HELLO`, with args beginning with: `3`,<<<
CMD [HELLO 2]
RESP >>>-ERR unknown command `HELLO`, with args beginning with: `2`,<<<
CMD [SET gavel:probe:k v1]
RESP >>>+OK<<<
CMD [GET gavel:probe:k]
RESP >>>$2
v1<<<
CMD [INFO server]
RESP >>>redis_version:5.0.14.1
```

**语法 + 业务双讲解**：`HELLO` 在 5.0.14.1 上回 `-ERR unknown command`——握手命令 6.0.0 才有，低版本协商失败是版本事实而非配置错。`GET` 走 `$2` 批量串，字符串契约建立在此。探针结束后进程与临时文件均回收：

```text
CLEANUP proc-exited=True temp-removed=True
RESIDUAL redis-server count=0
```

### 1.5 验证口径与诚实声明

两套实测支撑全文：本地内嵌 5.0.14.1 为 **512 / 0 失败 / 0 错误 / 37 跳过**、行覆盖 **0.8172**；云侧 8.2.13 **无条件默认配置**下为 **512 / 0 / 0 / 0**、行覆盖 **0.940184**。37 个跳过全是版本守卫主动让路，两项非阻塞保留见第十七章。

### 1.6 怎么读这篇长文

每章四层：直观引入给设问直答，核心用法给业务讲解与方法级节选，机制要点讲底层与版本边界，生产坑点给反例与纪律。

## 二、String 族：签到、UV、号段与随机码

### 2.1 直观引入：String 的三种视图

**设问**：一个字符串键怎么同时当文本、计数器、位图？直接回答：SDS 同一块字节可解释成文本、整数或位数组——`INCRBY` 当整数、`SETBIT` 当位、`PFADD` 当寄存器桶。**视图不同，原子性同源：命令执行单线程。**

### 2.2 业务⑦：每日签到（Bitmap）

**业务讲解**：给每个竞买人记本月哪几天签过到，首次签到发奖、重复点击不重复计奖，页面显示当月天数与连续天数。主线：日期映射成位偏移 → `SETBIT` 写位并拿回旧值 → 旧值 false 才发奖；查询侧 `GETBIT` 判某天、`BITCOUNT` 数当月、逐位回溯算连续。规则：1 号对应第 0 位，键按月分片。**性质：O(1) 位操作 + 返回旧值，把判重与写入压成一条原子命令。**

```java
    /**
     * 【文章 27-2】签到（SETBIT key day-1 1）。
     * 语法：opsForValue().setBit(key, offset, true) 即 SETBIT——
     * 返回该位的<b>旧值</b>：true=今天已签过（幂等命中），false=首次签到。
     * 业务：首次签到才发奖励，重复点击不重复计奖——旧值判断一条命令
     * 原子完成，无需"先 GETBIT 再 SETBIT"两步（两步之间并发会双发奖）。
     * offset = dayOfMonth - 1：1 号对应第 0 位，31 号对应第 30 位。
     */
    public boolean checkin(long userId, LocalDate date) {
        Boolean previous = redis.opsForValue().setBit(
                monthKey(userId, date), date.getDayOfMonth() - 1L, true);
        return !Boolean.TRUE.equals(previous);
    }
```

**双讲解**：`setBit` 即 `SETBIT`，返回旧值；`!Boolean.TRUE.equals(previous)` 把 null 归入首次。旧值就是幂等闸门，省掉先读后写的并发窗口。不用会怎样：两步判重并发双发奖；Set 存日期则每人每月 31 个成员。**替代**：DB 唯一约束 `(userId,date)` 幂等持久正确性更优且可审计，代价是每次写库、连续天数要扫描；纯内存侧无同等或更优替代。

### 2.3 业务⑧：独立访客 UV（HyperLogLog）

**业务讲解**：统计春拍每日与周累计独立访客，未登录用设备指纹，口径统一。主线：埋点 `PFADD` 写日键 → `PFCOUNT` 出约数 → 多日 `PFMERGE` 到窗口键再计数，跨天自动去重。规则：返 1 只表示至少一个寄存器被更新，回 0 不等价已见过，展示层必须标约。**性质：概率基数，固定 12KB 换 ±0.81% 标准误差。**

```java
    /**
     * 【文章 27-2】记录一次访问（PFADD key userId）。
     * 语法：opsForHyperLogLog().add(key, values...) 返回 Long——
     * 1=至少一个桶的寄存器被更新（基数估算值可能变了），0=全部桶不变
     * （同一 userId 重复访问大概率回 0，但注意：回 0 不严格等价"已见过"，
     * 哈希碰撞下新元素也可能不更新任何桶，这正是概率结构的语义）。
     * 业务：页面访问埋点调用，userId 未登录时前端传设备指纹，口径统一。
     */
    public boolean recordVisit(LocalDate day, String visitorId) {
        Long changed = redis.opsForHyperLogLog().add(dayKey(day), visitorId);
        return changed != null && changed > 0;
    }
```

**双讲解**：`opsForHyperLogLog().add` 即 `PFADD` 返 Long；`changed > 0` 只是可能新增信号，不是去重判据——碰撞下新元素也可能不更新任何桶。不用会怎样：Set 存 visitorId，百万访客即百万成员。**替代**：ClickHouse `uniq` 大规模离线多维分析更优（可落盘可下钻），但同属近似且非实时；DB `DISTINCT` 精确去重规模上去后更差。实时近似 UV 无同等或更优替代。

### 2.4 业务⑯：全局订单号（INCRBY 号段）与雪花对照

**业务讲解**：落槌建单要全局唯一订单号，又不能每发一号打一次 Redis。主线：本地维护号段 → 段内 cursor 分发 → 耗尽才 `INCRBY` 取新段 → 订单号 `"GV"+id`。规则：`synchronized` 只保单实例内原子，跨实例唯一性靠 `INCRBY` 单线程原子；崩溃时当前段剩余号作废（跳号），唯一性无损。**性质：单线程自增 + 段不相交，用连续性换低延迟。**

```java
    /**
     * 【文章 27-2】号段发号（主路径）：本地段内分发，耗尽才取新段。
     * 语法：synchronized 保证"判耗尽→取段→分发"在单实例内原子；
     * 跨实例的唯一性不靠这把锁——靠 Redis INCRBY 的单线程原子性，
     * 两实例取到的段天然不相交。increment(key, STEP) 即 INCRBY key 1000，
     * 返回自增后的值（段尾 end），段区间 = [end-STEP+1, end]。
     * 崩溃语义：实例挂掉时当前段剩余号作废（跳号），唯一性无损——
     * 订单号业务允许跳号，这是号段模式用"连续性"换"低延迟"的取舍。
     */
    public synchronized long nextId(String biz) {
        Segment segment = segments.get(biz);
        if (segment == null || segment.cursor >= segment.max) {
            Long end = redis.opsForValue().increment(segmentPrefix + biz, STEP);
            long tail = end == null ? STEP : end;
            segment = new Segment(tail - STEP, tail);
            segments.put(biz, segment);
        }
        return ++segment.cursor;
    }
```

**双讲解**：`increment(key, STEP)` 即 `INCRBY key 1000`，返回段尾 end，段区间 `[end-STEP+1, end]`，是 `DealOrder.orderNo` 唯一来源。不用会怎样：每号一次往返；UUID 无序致索引页分裂。**替代**：雪花无网络往返延迟更优，但时钟回拨与 workerId 分配须治理；DB 自增持久正确性更优但每号一次写库。

### 2.5 业务⑩：随机码发放与校验（String 凭证门禁）

**业务讲解**：开拍前给每件拍品发随机码，出价必须带对码，挡住脚本遍历凭证抬价。主线：预热写 `lotId→码`（带 TTL）→ 出价第④步读键 → 存在则 `equals` 精确比对，不匹配抛 4031；键不存在视为预热未跑，降级跳过并告警。**性质：存在性即门禁 + TTL 自动回收。**

```java
            // ④ 随机码：键=RANDOM_CODE+lotId→值=码（lotId→码方向，契约裁定）。
            // 键不存在=预热未跑→降级跳过（生产应强制预热+强制校验并告警）；
            // 键存在→请求码必须精确匹配（equals 字节级比较），防遍历凭证
            String expectedCode = stringRedisTemplate.opsForValue()
                    .get(RedisKeyConstants.RANDOM_CODE + lotId);
            if (expectedCode != null && !expectedCode.equals(randomCode)) {
                throw new BusinessException(4031, "随机码校验失败");
            }
```

**双讲解**：`opsForValue().get` 读凭证；`expectedCode != null` 把预热缺失与码错分成两条路径，避免预热事故阻断整场出价，生产仍应强制预热与校验。不用会怎样：脚本可枚举 lotId 批量出价。**替代**：DB 存码持久审计更优但每次回表；HMAC 令牌无状态校验同等却无法即时吊销。需即时吊销时无同等或更优替代。

### 2.6 String 族底层机制小结

SDS 记录长度故 `STRLEN` O(1)；≤44 字节走 embstr 一次分配，整数走 int 编码可共享对象池。Bitmap 与 HLL 都是位视图，同键混用 `SETBIT` 与 `PFADD` 互相破坏语义。`INCRBY` 溢出报错不绕回。

### 2.7 生产坑点清单（本章汇总）

- `SETBIT` 大偏移一次分配大内存（offset 一亿约 12MB），别拿用户 id 当偏移。
- HLL 不能删元素、不能精确去重，别当「已购名单」。
- 号段跳号是取舍，不能对外承诺连续序号。
- 随机码键缺失是降级不是放行。
- 值比对走 `stringRedisTemplate`：JSON 模板的值带 `@class` 与引号，`equals` 必失配。

## 三、List：场次索引、出价历史与可靠队列

### 3.1 直观引入：一条「有序、可重复、两端进出」的清单

**设问**：什么数据适合 List？直接回答：**有序、可重复、只从两端进出**的清单——场次索引、出价历史、任务队列。底层 quicklist（双向链表串 listpack 节点），头尾操作与 `LLEN` 都是 O(1)，中间按下标访问才是 O(N)。

### 3.2 业务③：场次拍品索引（LRANGE 分页 + LTRIM 收敛）

**业务讲解**：M1 把整场拍品 id 按展示顺序写进 List 索引，场次页首屏取前 20 件、滚动取下一页；索引因重复预热膨胀时裁尾收敛。规则：写入顺序即展示顺序；空场次与未预热都返回空列表而非 null；**`LTRIM 0 -1` 是全量保留，清空必须 `LTRIM 1 0`**。**性质：两端进出 + LRANGE 闭区间分页 + LLEN O(1)。**

```java
    /**
     * 【文章 27-3】分页切片（LRANGE start stop）。
     * 语法：page 从 0 起，start = page*size，stop = start+size-1（闭区间）。
     * stop 越界不报错——Redis 自动夹到最后一个元素，尾页天然短于 size。
     * 业务：场次页懒加载，首屏只取前 20 件，滚动再取下一页。
     */
    public List<String> lotIdPage(long sessionId, int page, int size) {
        long start = (long) page * size;
        List<String> ids = redis.opsForList()
                .range(sessionIndexPrefix + sessionId, start, start + size - 1);
        return ids == null ? List.of() : ids;
    }

    /**
     * 【文章 27-3】长度维护（LTRIM 0 keep-1）。
     * 业务：索引异常膨胀（重复预热等事故）时裁掉尾部多余元素，
     * 保留头部 keep 个。
     * ★keep ≤ 0 必须特判清空：直接算 keep-1 会得到 -1，而
     * LTRIM 0 -1 是"全量保留"（-1 表示最后一个元素）——语义恰好相反，
     * 这是区间命令最经典的边界翻车点。清空用 LTRIM 1 0：
     * start &gt; stop 的区间结果为空列表，键随之被服务端删除
     * （空集合不占键空间），比 DEL 更贴合"裁剪到 0 个"的语义连续性。
     * 返回裁剪后的实际长度，调用方据此审计裁掉了多少。
     */
    public long trimTo(long sessionId, long keep) {
        String key = sessionIndexPrefix + sessionId;
        if (keep <= 0) {
            redis.opsForList().trim(key, 1, 0);
        } else {
            redis.opsForList().trim(key, 0, keep - 1);
        }
        return lotCount(sessionId);
    }
```

**双讲解**：page 从 0 起，`start=page*size`、`stop=start+size-1` 闭区间，越界夹到末元素故尾页天然短。★`keep<=0` 必须特判 `trim(key,1,0)`：直接算 `keep-1` 得 -1，而 -1 指最后一个元素，清空会写成全保留，语义恰好相反。不用会怎样：事故索引永远裁不掉。替代：DB `ORDER BY … LIMIT` 小规模同等，大规模写放大与锁竞争更差；ES 复杂检索更优但 refresh 默认 1s 属近实时。定长有序索引无同等或更优替代。

### 3.3 出价历史：LPUSH + LTRIM 定长滑动窗口

出价成功后 `LPUSH` 头插一条 JSON，再 `LTRIM 0 99` 只留最新 100 条——**定长滑动窗口两条命令表达，无需定时清理**。历史是派生数据：写失败只记 error 降级，不回滚主事务（十六）。

### 3.4 消费者的等待姿势：BRPOP、阻塞连接与超时

`BRPOP` 源空时服务端挂起连接，有新数据立即唤醒，超时回 null，客户端不空转。两条纪律：**阻塞命令独占一条连接直到返回**，连接池必须够用（`lettuce.pool` 为此预留）；`BRPOP` 弹出即消失，是**至多一次**语义，可靠投递必须换留痕路线。

### 3.5 可靠队列：LMOVE 三段状态机

**业务讲解**：任务投递后要崩溃不丢。主线：`LPUSH` 进 pending → `LMOVE pending processing RIGHT LEFT` 取任务并留痕 → 成功再 `LMOVE` 进 done 归档 → 巡检发现消费者崩溃则 `recoverAll` 把在途任务搬回 pending 重投。规则：恢复前先确认原消费者真死（否则双重处理），任务体自带幂等键；多消费者各自持有任务体时本模型不适用，应换 Stream 消费组。**性质：LMOVE 弹出与压入原子，拿到任务的同时已在 processing 留痕。**

```java
    /**
     * 【文章 27-3】非阻塞取任务（LMOVE pending processing RIGHT LEFT，≥6.2）。
     * 语法：opsForList().move(src, Direction.RIGHT, dst, Direction.LEFT)
     * 即 LMOVE——从 pending 右端弹出（最老任务）原子压入 processing 左端。
     * 原子性关键：弹出与压入之间服务端不会插入其他命令也不会"半完成"，
     * 消费者拿到任务的同时任务已在 processing 留痕——此刻崩溃，
     * 任务仍在 processing 可被 recoverAll 救回，绝不丢失。
     * 队列空返回 null（正常分支，调用方决定轮询间隔或改阻塞版）。
     */
    public String takeToProcessing() {
        return redis.opsForList().move(queuePrefix + "pending",
                org.springframework.data.redis.connection.RedisListCommands.Direction.RIGHT,
                queuePrefix + "processing",
                org.springframework.data.redis.connection.RedisListCommands.Direction.LEFT);
    }
```

```java
    /**
     * 【文章 27-3】崩溃恢复（LMOVE processing pending RIGHT LEFT 循环，≥6.2）。
     * 巡检发现消费者崩溃（心跳丢失/ processing 滞留超阈值）后调用：
     * 把全部在途任务搬回 pending 重新投递。逐条 LMOVE 而非 RPOPLPUSH
     * 循环——每条都是原子移动，恢复过程自身崩溃也不丢任务。
     * 返回救回的任务数。幂等：processing 空时循环立即结束返回 0。
     * 生产注意：恢复前先确认原消费者真死（否则双重处理），
     * 任务体应自带幂等键，消费侧按键去重。
     */
    public long recoverAll() {
        long recovered = 0;
        String moved;
        do {
            moved = redis.opsForList().move(queuePrefix + "processing",
                    org.springframework.data.redis.connection.RedisListCommands.Direction.RIGHT,
                    queuePrefix + "pending",
                    org.springframework.data.redis.connection.RedisListCommands.Direction.LEFT);
            if (moved != null) {
                recovered++;
            }
        } while (moved != null);
        return recovered;
    }
```

**双讲解**：`move(src, RIGHT, dst, LEFT)` 即 `LMOVE`（≥6.2），从 pending 右端弹最老任务原子压入 processing 左端，空队列回 null 是正常分支；`recoverAll` 用 do-while 逐条 LMOVE 而非批量，恢复自身崩溃也不丢任务，processing 空时返回 0（幂等）。不用会怎样：`BRPOP` 路线下消费者崩溃任务永久丢失。替代：Stream 消费组多消费者精确追踪更优（PEL 按消费者记录每条消息）；Kafka 须 RF=3 + `min.insync.replicas=2` + `acks=all` 才同等可靠，RocketMQ 须 DLedger。单消费者轻量队列三段 List 同等且更省。

### 3.6 List 选型速查

索引与定长历史 → List；可靠投递与多消费者 → Stream；延时到期 → ZSet；发后即忘广播 → Pub/Sub。

## 四、Hash：关注清单与字段级 TTL

### 4.1 直观引入：一个键里的「小对象」

**设问**：一个用户的几十件关注拍品，拆成几十个键还是一个键？直接回答：一个 Hash 键。field 是 lotId、value 是关注时刻，**字段级 O(1) 读写**，小 Hash 走 listpack 紧凑编码，比几十个独立 String 省掉大量对象头与键空间开销。

### 4.2 业务⑥：关注清单（Hash 主存储 + Set 镜像）

**业务讲解**：用户点关注记下 lotId 与时刻，重复关注以最后一次为准（运营语义：最近一次表达兴趣），取关幂等；列表页一次渲染 20 件要批量取时间。主线：`HSET` 写 Hash 主存 + `SADD` 写 Set 镜像 → 查询走 `HGET`/`HEXISTS`/`HMGET` → 取关 `HDEL` + `SREM`。规则：时间只存 Hash，Set 镜像只为集合代数（五）；双写必须成对出现。**性质：字段级 O(1) 读写 + HMGET 一次 RTT 取回 N 个字段。**

```java
    /**
     * 【文章 27-4】关注拍品（HSET + SADD 双写）。
     * 业务：用户点"关注"，记录 lotId 与关注时刻；重复关注覆盖时间
     * （以最后一次为准，运营语义"最近一次表达兴趣"）。
     * 语法：boundHashOps(key) 返回绑定该键的 Hash 操作对象，
     * put(field, value) 即 HSET——field 是 lotId 字符串，value 是 ISO 时间文本。
     * LocalDateTime.now().toString() 输出 "2027-06-01T10:15:30" 形态，
     * 人可读、可字典序排序、跨语言可解析。
     * Set 镜像同步 SADD：SADD 对已存在成员返回 0 不报错，天然幂等。
     */
    public void watch(long userId, long lotId) {
        BoundHashOperations<String, String, String> hash =
                redis.boundHashOps(watchlistPrefix + userId);
        hash.put(String.valueOf(lotId), LocalDateTime.now().toString());
        redis.opsForSet().add(watchSetPrefix + userId, String.valueOf(lotId));
    }

    /**
     * 【文章 27-4】取消关注（HDEL + SREM 双写）。
     * HDEL 删除不存在的 field 返回 0 不报错——取关幂等，重复点击无副作用。
     * 返回是否真的删掉了（false = 本来就没关注），供前端提示差异化。
     */
    public boolean unwatch(long userId, long lotId) {
        Long removed = redis.<String, String>boundHashOps(watchlistPrefix + userId)
                .delete(String.valueOf(lotId));
        redis.opsForSet().remove(watchSetPrefix + userId, String.valueOf(lotId));
        return removed != null && removed > 0;
    }
```

**双讲解**：`boundHashOps(key)` 绑定该键，`put` 即 `HSET`，value 用 ISO 时间文本（人可读、可字典序排序、跨语言可解析）；`HDEL` 删不存在 field 返 0 不报错，取关天然幂等。`redis.<String,String>boundHashOps(...)` 是显式类型见证——链式调用编译器无法反推 HK/HV，不写会退化成 Object。

```java
    /**
     * 【文章 27-4】批量查关注时间（HMGET）。
     * 业务：列表页一次渲染 20 件拍品，逐件 HGET 要 20 次网络往返，
     * HMGET 一条命令取回全部 field 的值——O(N) 服务端一次完成，
     * 未关注的 field 对应位置返回 null（不是缺位！），
     * 返回列表与入参 lotIds 顺序严格对齐，调用方按下标判断。
     */
    public List<String> watchedAtBatch(long userId, List<Long> lotIds) {
        List<String> fields = lotIds.stream().map(String::valueOf).toList();
        List<String> values = redis.<String, String>boundHashOps(watchlistPrefix + userId).multiGet(fields);
        return values == null ? List.of() : values;
    }
```

**双讲解**：`multiGet` 即 `HMGET`，未关注的 field 对应位置返回 **null 而非缺位**，列表与入参顺序严格对齐，调用方按下标判断。不用会怎样：逐件 `HGET` 要 20 次往返。替代：DB 一行一关注持久审计更优，但列表页要 `IN` 查询且行锁竞争更重；Caffeine 仅单机/L1 同等，跨实例一致性无解。

### 4.3 游客离线关注与登录合并（HSETNX 幂等 + TTL 兜底）

游客用临时 id 存关注，键带 7 天 TTL 兜底；登录后 `HSETNX` 逐字段合并进正式键——**已存在的字段不覆盖**，保留登录后的最新表达，合并完删临时键。性质：字段级幂等写入 + TTL 自动回收，无需人工清理孤儿游客键。

### 4.4 字段级 TTL：从客户端补位到服务端原生（7.4 → 8.0）

7.4.0 起 `HEXPIRE`/`HTTL`/`HPERSIST` 等 9 命令让单个 field 独立过期，小 Hash 编码从 listpack 变 **listpackex**（云 8.2.13 实测 `OBJECT ENCODING`）。**8.0.0** 起 `HSETEX`/`HGETEX`/`HGETDEL` 把写值+设字段 TTL、读值+续期/转永久、读值+删字段融成一条命令——是 8.0 不是 7.4。此前只能客户端补位：Redisson `RMapCache` 用额外 ZSet 记到期时刻再定时清理，多键多命令且清理有延迟。

### 4.5 Hash 选型速查

小对象字段读写 → Hash；只判在不在 → Set；要排序 → ZSet；字段要独立过期 → 7.4+ `HEXPIRE` 族或 8.0 `HSETEX` 族。大 Hash 慎用 `HKEYS`/`HVALS` 全量遍历。

## 五、Set：标签、共同关注与集合代数

### 5.1 直观引入：只关心「在不在」的袋子

**设问**：标签、关注人名单这类数据该用什么？直接回答：Set——**无序、去重、只关心在不在**。小集合走 intset（全整数）或 listpack，大集合转 hashtable；判存 O(1)，交并差在服务端算完只回传结论。

### 5.2 业务⑥延伸：拍品标签与共同关注

**业务讲解**：拍品带标签（青釉、缠枝莲），列表页要角标判存，相似推荐要共同标签数，运营要两件拍品的共同关注人。主线：`SADD` 建标签集与关注人集 → `SISMEMBER`/`SMISMEMBER` 判存 → `SINTER`/`SINTERCARD` 求交 → `SRANDMEMBER` 抽样。规则：两个集合都是 Set 镜像，权威时间仍在 Hash（四）。**性质：服务端集合代数，网络只传结论不传全量成员。**

```java
    /**
     * 【文章 27-5】批量判存（SMISMEMBER，≥6.2）。
     * 语法：isMember(key, Collection) 底层发 SMISMEMBER key m1 m2 ...，
     * 返回 Map&lt;成员, 是否存在&gt;——一次 RTT 替代 N 次 SISMEMBER。
     * 版本边界：5.0 服务端不认识 SMISMEMBER 会回 unknown command，
     * 调用方（测试）以 @RequiresRedisVersion("6.2") 守卫。
     * 语法细节：Spring 的批量重载是 isMember(K, Object...)（可变参），
     * 传 List 会匹配到单成员重载 isMember(K, Object) 而只返回 Boolean，
     * 故必须 tags.toArray() 展开；返回 Map&lt;Object,Boolean&gt; 的键是
     * 反序列化后的成员对象，这里按入参顺序重建 LinkedHashMap——
     * 保证返回 Map 的迭代顺序与请求标签顺序一致（前端按下标渲染角标），
     * 且值类型收敛为 String 键，缺失成员按 false 兜底。
     */
    public Map<String, Boolean> hasTagsBatch(long lotId, List<String> tags) {
        Map<Object, Boolean> raw = redis.opsForSet().isMember(tagPrefix + lotId, tags.toArray());
        Map<String, Boolean> result = new LinkedHashMap<>();
        for (String tag : tags) {
            result.put(tag, raw != null && Boolean.TRUE.equals(raw.get(tag)));
        }
        return result;
    }
```

```java
    /**
     * 【文章 27-5】共同标签数量（SINTERCARD，≥7.0）。
     * 只要"交集有多大"不要"交集是什么"时，SINTERCARD 只回整数，
     * 大集合场景省掉结果集传输。原生 execute 直发命令：
     * SINTERCARD numkeys key [key...] [LIMIT limit]——numkeys 必须显式给，
     * 这是 Redis 多键命令的通用语法（服务端据此区分键与选项）。
     * 返回 Long（交集基数）；LIMIT 0 表示不截断（精确计数）。
     */
    public long commonTagCount(long lotIdA, long lotIdB) {
        // SINTERCARD 回复整数 → IntegerOutput（get() 即 Long）；两参 execute
        // 落默认 ByteArrayOutput，整数回复抛 UnsupportedOperationException
        // （陷阱与手法见 Redis60Demo 类头第四问 / nativeExecute）
        Object count = nativeExecute("SINTERCARD", new IntegerOutput<>(ByteArrayCodec.INSTANCE),
                bytes("2"), bytes(tagPrefix + lotIdA), bytes(tagPrefix + lotIdB),
                bytes("LIMIT"), bytes("0"));
        return count instanceof Long n ? n : 0;
    }
```

**双讲解**：`isMember(key, Collection)` 底层发 `SMISMEMBER`（≥6.2），一次 RTT 替代 N 次 `SISMEMBER`；★必须 `tags.toArray()` 展开，否则匹配单成员重载只回 Boolean；返回按入参顺序重建 `LinkedHashMap`，前端才能按下标渲染角标。`SINTERCARD`（≥7.0）只回整数，`numkeys` 必须显式给（`bytes("2")`），`LIMIT 0` 不截断；原生 `execute` 必须显式 `IntegerOutput`——两参 execute 落默认 `ByteArrayOutput`，整数回复抛 `UnsupportedOperationException`。

不用会怎样：`SMEMBERS` 全量拉回再 `contains`，大集合带宽与 CPU 双爆。替代：ES terms 聚合在多维标签检索上更优但 refresh 默认 1s 属近实时；DB JOIN 求交小规模同等、大规模更差。服务端集合代数无同等或更优替代。

### 5.3 集合代数深入：批量判存与交集计数的两个陷阱

一是**重载陷阱**：可变参 `isMember(K, Object...)` 吞掉 List，编译通过但语义退化成单成员判存。二是**输出类型陷阱**：原生通道一律三参 execute 显式 `CommandOutput`，整数配 `IntegerOutput`、数组配 `ArrayOutput`，配错不是回 null 而是抛异常。`SINTERCARD` 的 numkeys 必须与实际键数一致，否则服务端把选项当键。

### 5.4 随机抽样：「猜你想搜」与标签抽奖池

`SRANDMEMBER` 正 count 不放回、负 count 放回（可能重复）；★Spring 的 `randomMembers` 发**负 count**，要不重复抽样必须用 `distinctRandomMembers`。抽奖池用 `SPOP`：弹出即删除，天然不重复中奖。

### 5.5 选型速查与生产坑点

判存与交并 → Set；要排序 → ZSet；要字段值 → Hash。坑点：大集合 `SMEMBERS` 全量遍历阻塞单线程；`SINTERSTORE` 会写目标键（与 `SINTER` 不同）；Set 无序，别指望迭代顺序稳定。

## 六、ZSet：实时排行榜与延时队列

### 6.1 直观引入：自带排序的集合

**设问**：要按金额排序的竞买人名单，自己排还是交给 Redis？直接回答：ZSet。每个成员带一个 double score，底层 **跳表（按 score 排序）+ 哈希表（member→score）**：排名与范围查询 O(log N)，判存与取分 O(1)。

### 6.2 业务⑤：出价排行榜（只读五方法）

**业务讲解**：排行榜是**只读模块**——写排行在出价链路（M2），榜单只读不写不建单。主线：`ZREVRANGE … WITHSCORES` 取 TopN → `ZREVRANK` 查名次（0 起）→ `ZSCORE` 查金额 → `ZCARD` 查人数 → 出价历史走 List。规则：金额用 `BigDecimal.valueOf(double)` 转精确十进制；`limit<=0` 返回空列表防御非法分页。**性质：跳表有序 + ZREVRANK O(log N)，榜单随写随新。**

```java
    /**
     * 【文章 27-6】领先者 TopN（ZREVRANGE key 0 N-1 WITHSCORES）。
     * 语法：reverseRangeWithScores 返回 Set&lt;TypedTuple&lt;String&gt;&gt;，
     * LinkedHashSet 保持降序；TypedTuple.getValue()=member（userId 文本）、
     * getScore()=金额 double。limit ≤ 0 返回空列表（防御非法分页参数）。
     * 业务：竞价页"当前领先"榜单，limit 通常 3~10。
     * 转换：member 解析 Long、score 经 BigDecimal.valueOf 转精确十进制
     * （最短十进制表示，不暴露二进制浮点尾数）。
     */
    public List<RankEntry> top(long lotId, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        Set<ZSetOperations.TypedTuple<String>> tuples =
                redis.opsForZSet().reverseRangeWithScores(rankPrefix + lotId, 0, limit - 1L);
        List<RankEntry> entries = new ArrayList<>();
        if (tuples == null) {
            return entries;
        }
        for (ZSetOperations.TypedTuple<String> tuple : tuples) {
            if (tuple.getValue() == null || tuple.getScore() == null) {
                continue;
            }
            entries.add(new RankEntry(Long.parseLong(tuple.getValue()),
                    BigDecimal.valueOf(tuple.getScore())));
        }
        return entries;
    }
```

**双讲解**：`reverseRangeWithScores` 返回 `LinkedHashSet` 保持降序，`getValue()` 是 userId 文本、`getScore()` 是金额 double；`BigDecimal.valueOf` 走最短十进制表示，不暴露二进制浮点尾数（`new BigDecimal(double)` 会）。不用会怎样：DB 每次 `ORDER BY` 重排，写放大与行锁竞争随出价频率恶化。替代：DB `ORDER BY … LIMIT` 小规模同等，**大规模更差**；ES 排序多维筛选更优但 refresh 默认 1s 属近实时。实时单维排行无同等或更优替代。

### 6.3 业务⑫：ZSet 延时队列（score=到期时间戳）

**业务讲解**：延时双场景——`SESSION_END`（场次结束触发整场落槌）与 `ORDER_CLOSE`（订单 30 分钟未付关单）。主线：`ZADD` 投任务，score=到期 epochMillis → 每秒轮询 `ZRANGEBYSCORE 0 now LIMIT 0 50` → 逐条 `ZREM`，**返 1 才是本实例抢到** → dispatch 执行业务动作。规则：重复投递覆盖 score（改期天然支持）；抢占后处理失败任务即丢，幂等 + 兜底扫描是配套纪律；消费时状态门禁跳过已支付订单。**性质：有序范围即到期队列 + ZREM 单线程原子去重，无需额外锁。**

```java
    /**
     * 【文章 27-6】到点消费一轮（核心抢占逻辑）。
     * 三步逐行讲：
     * ① ZRANGEBYSCORE queue 0 now LIMIT 0 50——score ≤ now 即已到期，
     *    按 score 升序取最先到期的 50 条（rangeByScore 带 offset/count
     *    重载即 LIMIT 子句）；
     * ② 逐条 ZREM queue member——返回 1 才是本实例抢到（单线程原子，
     *    多实例并发只有一个回 1），回 0 说明被别的实例抢走，跳过；
     * ③ 抢到后 dispatcher.dispatch(member) 执行业务动作。
     * 抢占后处理失败任务即丢——幂等 + 兜底扫描是配套纪律（见类注释）。
     * 参数 now 显式传入：测试用固定时钟确定性断言，生产传系统时间。
     * 返回本轮实际处理（抢到）的任务数。
     */
    public int pollDue(long nowEpochMillis) {
        Set<String> due = redis.opsForZSet().rangeByScore(queueKey(), 0, nowEpochMillis, 0, BATCH_LIMIT);
        if (due == null || due.isEmpty()) {
            return 0;
        }
        int processed = 0;
        for (String member : due) {
            Long removed = redis.opsForZSet().remove(queueKey(), member);
            if (removed == null || removed != 1) {
                continue; // 被其他实例抢走——ZREM 原子去重，无需额外锁
            }
            dispatcher.dispatch(member);
            processed++;
        }
        return processed;
    }
```

**双讲解**：`rangeByScore` 带 offset/count 的重载即 `LIMIT`，按 score 升序取最先到期的 50 条；`ZREM` 返 1 才抢到，多实例并发只有一个回 1，回 0 跳过；`now` 显式传入，测试用固定时钟做确定性断言。不用会怎样：多实例重复消费同一到期任务，关单与落槌触发两次。替代：Redisson `RDelayedQueue` 阻塞唤醒更优（无需轮询）但依赖客户端实现；RocketMQ 延时消息须 DLedger 才同等可靠。轻量延时 ZSet 同等且更省。

### 6.4 选型速查与章间分工

单维实时排行 → ZSet；到期队列 → ZSet；多消费者可靠投递 → Stream。分工：M2 出价写排行与历史，M5 榜单只读，M3 落槌只读最高出价流水。

## 七、GEO 与 VectorSet：从「附近」到「相似」

### 7.1 直观引入：两种「近」

**设问**：「离我最近的预展场馆」与「和这件拍品最像的拍品」是同一种查询吗？直接回答：不是——前者地理近用 GEO，后者语义近用 VectorSet。

### 7.2 业务⑨：附近预展场馆

**业务讲解**：竞买人给定坐标与半径，平台按距离升序返回场馆名、地址、公里数，供线下看样。主线：`GEOADD` 写经纬度 → `GEOSEARCH … BYRADIUS … ASC WITHDIST COUNT` 取命中 → `findById` 回查名称地址，查空跳过（GEO 与库短暂不一致属正常分支）。**性质：GEO 底层即 ZSet，score 存 geohash 编码，范围查询复用跳表有序性。**

```java
    public List<NearbyVenue> nearbyViaSearch(double lon, double lat, double km, int limit) {
        // GEOSEARCH WITHDIST 回复嵌套数组 [[member, dist], ...] → ArrayOutput
        Object reply = nativeExecute("GEOSEARCH", new ArrayOutput<>(ByteArrayCodec.INSTANCE),
                geoKey.getBytes(StandardCharsets.UTF_8),
                "FROMLONLAT".getBytes(StandardCharsets.UTF_8),
                String.valueOf(lon).getBytes(StandardCharsets.UTF_8),
                String.valueOf(lat).getBytes(StandardCharsets.UTF_8),
                "BYRADIUS".getBytes(StandardCharsets.UTF_8),
                String.valueOf(km).getBytes(StandardCharsets.UTF_8),
                "km".getBytes(StandardCharsets.UTF_8),
                "ASC".getBytes(StandardCharsets.UTF_8),
                "WITHDIST".getBytes(StandardCharsets.UTF_8),
                "COUNT".getBytes(StandardCharsets.UTF_8),
                String.valueOf(limit).getBytes(StandardCharsets.UTF_8));
        List<NearbyVenue> result = new ArrayList<>();
        if (!(reply instanceof List<?> rows)) {
            return result;
        }
        for (Object row : rows) {
            // 每行 [member, dist]：WITHDIST 把距离附在成员后
            if (!(row instanceof List<?> pair) || pair.size() < 2) {
                continue;
            }
            long venueId = Long.parseLong(str(pair.get(0)));
            BigDecimal dist = new BigDecimal(str(pair.get(1)));
            venueRepository.findById(venueId).ifPresent(venue ->
                    result.add(new NearbyVenue(venueId, venue.getName(), venue.getAddress(), dist)));
        }
        return result;
    }
```

**双讲解**：`FROMLONLAT` 中心点取显式经纬度，`BYRADIUS` 圆形范围，`WITHDIST` 附距离，RESP2 回复嵌套数组 `[[member, dist], …]`。★陷阱：两参 `execute` 按命令名查解码器表，`GEOSEARCH` 未收录 → 落默认 `ByteArrayOutput`，嵌套 `multi()` 空操作把回复丢成空 List；本地内嵌同样丢空故从未暴露，云侧首跑命中 4→0 才显形，正解是三参 `execute` 显式 `ArrayOutput`。不用会怎样：附近列表恒空。替代：PostGIS `ST_DWithin` + GiST 在复杂空间谓词上更优；`GEORADIUS`（3.2 起）同等，6.2 起由 `GEOSEARCH` 取代。

### 7.3 VectorSet：语义相似（8.0 核心内建）

**业务讲解**：相似拍品推荐把拍品特征向量入库，再以某件为查询向量取 Top-N 按相似度降序展示。主线：`VADD … VALUES n comp… member`（返 1 新增 / 0 更新）→ `VSIM … ELE member WITHSCORES COUNT n`。**性质：服务端内建 HNSW 图索引 + Q8 量化，近似最近邻在内存完成。**

```java
    /**
     * 【文章 27-7】VSIM：按成员向量找相似 Top-N。
     * 语法：VSIM key ELE member WITHSCORES COUNT n——
     * ELE 声明"以库内已有成员的向量作查询向量"（对照 VALUES
     * 明文查询向量）；WITHSCORES 附带相似度分数（0~1，越接近 1
     * 越相似，Redis 用余弦相似度归一化）；COUNT 截断 Top-N。
     * RESP2 回复形态：扁平数组 [member1, score1, member2, score2, ...]
     * （WITHSCORES 时成员与分数交替；不带 WITHSCORES 则纯成员数组）。
     * 返回 LinkedHashMap 保序——相似度降序即插入序。
     */
    public Map<String, Double> similar(String key, String member, int count) {
        // VSIM WITHSCORES 回复扁平数组 [member, score, ...] → ArrayOutput
        // （bulk 元素→byte[]；两参 execute 落默认 ByteArrayOutput 会丢元素）
        Object reply = execute(new ArrayOutput<>(ByteArrayCodec.INSTANCE),
                List.of(bytes("VSIM"), bytes(key), bytes("ELE"),
                        bytes(member), bytes("WITHSCORES"), bytes("COUNT"), bytes(String.valueOf(count))));
        Map<String, Double> result = new LinkedHashMap<>();
        if (reply instanceof List<?> items) {
            for (int i = 0; i + 1 < items.size(); i += 2) {
                result.put(str(items.get(i)), Double.parseDouble(str(items.get(i + 1))));
            }
        }
        return result;
    }
```

**双讲解**：`ELE` 以库内成员向量作查询；`WITHSCORES` 附余弦归一化分数（0~1，越近 1 越像）；RESP2 回复是扁平数组 `[member, score, …]`，`LinkedHashMap` 保序即降序。VectorSet 自 **8.0** 起核心内建（非外载模块），内嵌 5.0.14.1 跑不了须守卫跳过。不用会怎样：全量向量拉回客户端算余弦，网络与 CPU 双爆。替代：Milvus / Qdrant / pgvector 在向量规模上更优；中小规模且与业务键同库时 VectorSet 同等并省一次往返。

### 7.4 速查与纪律

地理近 → GEO；语义近 → VectorSet（≥8.0）。原生命令的嵌套或扁平回复必须显式 `ArrayOutput`；版本不足用守卫跳过，不降级伪造结果。

## 八、Pub/Sub 与 Stream：两种消息语义各得其所

### 8.1 直观引入：广播与投递

**设问**：价格跳动要谁在线谁收到，成交建单要一条都不能丢，能用同一种消息吗？直接回答：不能——前者 Pub/Sub，后者 Stream。

### 8.2 出价实时价签：Pub/Sub

**业务讲解**：出价成功后 M2 派生实时价签，`convertAndSend(PUBSUB_BID, json)` 广播，订阅端把最新帧投影到内存供展示兜底。规则：广播失败只降级告警，绝不回滚已提交的出价；展示层读不到帧就回退排行榜事实源。**性质：fire-and-forget——服务端不持久化、不确认、离线即丢，正适合可丢的实时价签。**

```java
    /**
     * 【文章 27-8】订阅回调（MessageListener 契约方法）。
     * 语法：message.getBody() 是 PUBLISH 载荷字节，/channel 是通道名
     * （pattern 订阅时非空，本监听器是精确通道订阅恒 null）。
     * 解析 → 投影覆盖 → 日志。任何异常捕获告警：监听容器线程
     * 抛出异常会中断后续消息分发，毒消息必须隔离在回调内。
     */
    @Override
    public void onMessage(Message message, byte[] pattern) {
        String payload = new String(message.getBody(), StandardCharsets.UTF_8);
        try {
            JsonNode node = objectMapper.readTree(payload);
            long lotId = node.path("lotId").asLong(-1);
            if (lotId < 0) {
                log.warn("出价广播缺少有效 lotId，跳过：{}", payload);
                return;
            }
            latestFrames.put(lotId, payload);
            log.info("出价广播投影 lot={} user={} amount={} at={}",
                    lotId, node.path("userId").asLong(),
                    node.path("amount").asText(), node.path("at").asText());
        } catch (Exception e) {
            log.warn("出价广播载荷解析失败，跳过（毒消息隔离）：{}", payload, e);
        }
    }
```

**双讲解**：只有 `RedisMessageListenerContainer` 注册后才真正发 `SUBSCRIBE`，光写监听器是静默失效；订阅连接进入 subscribe 模式后只能发订阅类命令，容器自动隔离。不用会怎样：价签不跳动，或一条坏载荷中断整条订阅链。替代：WebSocket 直推连接治理更优但须自建扇出，SSE 单向同等；可丢广播无同等或更优的服务端替代。

### 8.3 业务⑮：Stream 成交消息

**业务讲解**：落槌成交后必须把成交事件可靠投给结算与审计下游。主线：建组（`$` 只收新消息，`MKSTREAM` 顺带建流键，`BUSYGROUP` 幂等忽略）→ `XADD` 写 orderNo/lotId/userId/amount → `XREADGROUP … BLOCK … COUNT … >` 拉新消息 → 处理成功立即 `XACK` 移出 PEL，失败不 ack 滞留等认领 → `XAUTOCLAIM`（6.2 起）认领超时消息。**性质：PEL（待确认列表）+ 消费组游标给出 at-least-once，消息可重放。**

```java
    /**
     * 【文章 27-8】建消费组（XGROUP CREATE key group $ MKSTREAM）。
     * 原生 execute 逐词：$ = 只消费建组之后的新消息（对照 0-0 从头）；
     * MKSTREAM = 流键不存在时顺带创建（否则 XGROUP CREATE 报
     * "requires the key to exist"）。BUSYGROUP（组已存在）是正常
     * 分支——多实例启动都调本方法，捕获后忽略即幂等，不抛异常。
     */
    public void ensureGroup() {
        try {
            // XGROUP CREATE 回复 +OK 状态串 → StatusOutput（get() 即 String "OK"）
            nativeExecute("XGROUP", new StatusOutput<>(ByteArrayCodec.INSTANCE),
                    bytes("CREATE"), bytes(streamKey), bytes(groupName), bytes("$"), bytes("MKSTREAM"));
        } catch (RuntimeException e) {
            if (isBusyGroup(e)) {
                log.debug("消费组 {} 已存在，幂等跳过", groupName);
                return;
            }
            throw e;
        }
    }
```

```java
    /**
     * 【文章 27-8】消费一轮（XREADGROUP GROUP group consumer BLOCK ms COUNT n STREAMS key >）。
     * 语法逐段：Consumer.from(group, consumer) 声明组内身份；
     * StreamReadOptions.empty().block(时长).count(条数) 即 BLOCK/COUNT；
     * ReadOffset.lastConsumed() 即 ">"（只取从未投递给本组的新消息）。
     * 处理→确认纪律：每条处理成功后立即 XACK（acknowledge），
     * PEL 移除该条；处理失败不 ack——消息滞留 PEL 等待认领重试，
     * 这正是 at-least-once 的实现机理。返回本轮已确认的消息列表。
     * BLOCK 期间无消息返回空列表（正常分支）；连接池必须够用
     * （阻塞命令独占连接，RedisConfig 已配池）。
     */
    public List<MapRecord<String, String, String>> consumeOnce(String consumerName,
                                                               Duration block, int count) {
        List<MapRecord<String, String, String>> records = streams().read(
                Consumer.from(groupName, consumerName),
                StreamReadOptions.empty().block(block).count(count),
                StreamOffset.create(streamKey, ReadOffset.lastConsumed()));
        List<MapRecord<String, String, String>> acked = new ArrayList<>();
        if (records == null) {
            return acked;
        }
        for (MapRecord<String, String, String> record : records) {
            // 处理动作：成交事件投影/结算由下游消费方编排，这里留痕即处理
            log.info("消费成交事件 {}：{}", record.getId(), record.getValue());
            streams().acknowledge(streamKey, groupName, record.getId());
            acked.add(record);
        }
        return acked;
    }
```

**双讲解**：`ReadOffset.lastConsumed()` 即 `>`，只取从未投递给本组的新消息；`BLOCK` 期间无消息返回空列表是正常分支，阻塞命令独占连接故池必须够用；`XPENDING` 滞留总数是巡检第一指标。不用会怎样：成交事件丢失，建单缺口与对账不平。替代：Kafka 须 RF=3 + min.insync.replicas=2 + acks=all 才同等可靠，RocketMQ 须 DLedger；已有 Redis 时 Stream 同等且少一套中间件。

### 8.4 XACKDEL / XDELEX（8.2 起）与引用安全

一次完成 PEL 确认 + 消息体删除，替代 `XACK` + `XDEL` 两条命令。★策略必须显式 `ACKED`：默认 `KEEPREF` 是确认即删，他组 PEL 会悬空；成交流被结算与审计多组消费，必须所有组都确认才真删。

```java
    /**
     * 【文章 27-8】确认并删除（XACKDEL，≥8.2 守卫演示，云端补测）。
     * 官方语法：XACKDEL key group [KEEPREF|DELREF|ACKED] IDS numids
     * id...——一次完成"PEL 确认 + 消息体删除"，替代 XACK + XDEL
     * 两条命令（8.2 前确认后消息体仍在流里占内存，要另发 XDEL）。
     * numids 显式声明后续 id 个数（多 id 批量语法）。
     * ★策略必须显式传 ACKED（云 8.2.13 实测校正）：默认 KEEPREF
     * 是"确认即删"，他组 PEL 会悬空——成交流被结算/审计多组
     * 消费，引用安全必须 ACKED（所有组都确认才真删）。
     * ★回复形态（RESP2）：逐 id 状态码数组——1=已确认且删除，
     * 2=已确认但因其他消费组仍引用而未删，-1=PEL 无此 id。
     * 本方法单 id 调用，取数组首元素返回；防御兼容标量回复。
     */
    public Long ackDel(RecordId id) {
        // 回复逐 id 状态码整数数组 → ArrayOutput（整数元素→Long）；
        // ACKED 在 IDS 之前（官方语法：策略选项在 IDS 段前）
        Object reply = nativeExecute("XACKDEL", new ArrayOutput<>(ByteArrayCodec.INSTANCE),
                bytes(streamKey), bytes(groupName), bytes("ACKED"), bytes("IDS"), bytes("1"), bytes(id.getValue()));
        return firstStatusCode(reply);
    }
```

### 8.5 速查与坑点

可丢实时广播 → Pub/Sub（Cluster 下用 `SPUBLISH` 分片广播，7.0 起，避免全节点扇出）；不可丢业务事件 → Stream。坑点：通道名拼写漂移即静默丢消息；毒消息必须在回调内隔离；8.2 以下无 `XACKDEL`，须守卫跳过。

## 九、版本族演进：从 6.0 到 8.2 的命令里程碑与云实测

### 9.1 直观引入：为什么要认版本

**设问**：同一条命令本地报错、云上正常，是代码写错了吗？直接回答：多半是版本不够——Redis 的能力按版本长出来，认版本比背命令更重要。

### 9.2 命令里程碑速查

| 版本 | 与本篇相关的里程碑 |
| --- | --- |
| 6.0 | `SET KEEPTTL`、`SCAN TYPE`、`HELLO`、`ACL` |
| 6.2 | `GETDEL`/`GETEX`/`COPY`、`SMISMEMBER`、`ZADD GT/LT`、`LMOVE`/`BLMOVE`、`XAUTOCLAIM`、`GEOSEARCH` |
| 7.0 | `SINTERCARD`、`LMPOP`/`ZMPOP`、`EXPIRETIME`、`FUNCTION` 族、`SPUBLISH`；Lua `print` 移除 |
| 7.0.1 | 只读脚本禁 `PFCOUNT`/`PUBLISH` |
| 7.4 | `HEXPIRE` 族 9 命令 + `listpackex` 编码；脚本缓存 LRU 驱逐 |
| 8.0 | `HSETEX`/`HGETEX`/`HGETDEL`；VectorSet 核心内建 |
| 8.2 | `XACKDEL`/`XDELEX`（`KEEPREF`/`DELREF`/`ACKED`） |
| 8.4 | `DELEX`、`SET IFEQ`/`IFNE`/`IFDEQ`/`IFDNE` |

### 9.3 云侧 8.2.13 实测摘录

云侧 Redis 8.2.13（standalone，经本地回环端口转发访问）逐条采证，以下为原文摘录：

```text
**VectorSet（核心内建，非外载模块）**：VADD … VALUES 3 0.1 0.2 0.3 item1→`1`（**无 beta 警告输出**）；VSIM 同向量→`item1`；VISMEMBER item1→`1`（COMMAND INFO 证实存在：arity -1/readonly/firstkey 1）；VEMB→`0.09921260…/0.20078741…/0.30000001…`（量化精度差异，文章素材）
**8.2 Stream**：XADD→`1797174682107-0`；XGROUP CREATE g1 0→`OK`；XREADGROUP … >→`完整条目(st,id,f,v)`；**XACKDEL smoke:st g1 IDS 1 <id>→`1`**（确认+删除，语法核实）；XDELEX IDS 1 <id2>→`1`；XLEN→`0`
**7.0**：FUNCTION LIST→`空`；SADD s/s2→`2/2`；SINTERCARD 2 s s2→`1`；RPUSH→`2`；LMPOP 1 smoke:l LEFT→`[smoke:l,[a]]`；EXPIRETIME→`1797175063`；**OBJECT ENCODING smoke:h→`listpackex`**（7.4+ 字段 TTL 新编码，非预期 listpack，按实测标注）
**6.2**：GETDEL→`v`；GETEX PERSIST→`v` 且 TTL→`-1`；COPY→`1`；SMISMEMBER a b→`[1,1]`；ZADD 1 a→`1`、ZADD GT 2 a→`0` 但 ZSCORE→`2`（GT 只更新不计新增）；GEOADD→`1`；GEOSEARCH FROMLONLAT … BYRADIUS 10 km ASC→`v1`；SET KEEPTTL 后 TTL→`100`（保留证明）
**6.0**：HELLO 3→**proto 3**/version 8.2.13/standalone/master；SCAN 0 TYPE string COUNT 10→游标7+[g2,g3,ke]；ACL SETUSER smokeuser→`OK`、GETUSER→flags on/密码`<HASH>`/-@all +get +set/~smoke:*、DELUSER→`1`（**default 未触碰**）；同连接 HELLO 3+CLIENT TRACKING ON→`OK`、OFF→`OK`
```

`VADD` 无 beta 警告输出、`MODULE LIST` 仅 `vectorset ver 1` 且 path 空，证实 VectorSet 是 **8.0 核心内建**而非外载模块；`VEMB` 回读分量与写入值有差异，是 Q8 量化的精度损失，属预期。

### 9.4 版本守卫：同一套测试在两环境都说真话

本地内嵌是 5.0.14.1，用到新命令的测试必然报错。与其让测试红掉误导排查，不如声明最低版本：低于要求自动 skip 并给出原因，高于要求正常执行。`value` 用字符串而非 double——版本号是段序列（7.4.1），浮点会丢段。

```java
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@ExtendWith(RedisVersionCondition.class)
public @interface RequiresRedisVersion {

    /** 最低 Redis 版本，如 "7.4"、"6.2"；按点分段逐段数值比较 */
    String value();
}
```

### 9.5 坑点：最容易记错的版本

Lua `print` 移除是 **7.0**（不是 7.2）；只读脚本禁 `PFCOUNT`/`PUBLISH` 是 **7.0.1**；`HSETEX` 族是 **8.0**（7.4 只有 `HEXPIRE` 族）。`busy-reply-threshold`（旧 `lua-time-limit` 更名，7.0）默认 5000ms，超阈只回 BUSY 不杀脚本。`allkeys/volatile-lrm` 属 8.6+、`BLESS` 属 8.12+，云 8.2.13 不可用，不得宣称。

## 十、大键与缓存重建：KEYS 阻塞、SCAN 迭代与防击穿演进链

### 10.1 直观引入：一个键拖垮整个实例

**设问**：`KEYS *` 为什么在生产被禁？直接回答：命令执行是单线程，一次遍历百万键就把所有请求堵在后面。

### 10.2 大键治理

`SCAN` 游标增量迭代（`COUNT` 是提示非精确条数，`TYPE` 过滤 6.0 起），全程存在的元素至少返回一次；删大键用 `UNLINK`，后台线程回收内存、主线程只摘引用；`lazyfree-lazy-expire`/`-server-del`/`-user-del` 把过期与隐式删除也异步化。集合大键先 `HSCAN`/`SSCAN`/`ZSCAN` 分批删元素再删壳。

### 10.3 业务②：详情缓存与一致性

**业务讲解**：详情接口读多写少，返回 `Optional` 表达拍品可能不存在，控制器据此抛 404。主线：布隆拦截 → 哨兵命中空返回 → Lot 命中直接返回 → 未命中查库，存在写回 Lot + 随机 TTL（30min±5min），不存在写空值哨兵 + 5min 短 TTL。规则：M1 缓存不出价不建单，写路径改库后删缓存。**性质：内存编码 + TTL 自动回收 + 概率基数前置拦截，把无效 id 挡在 Redis 与 DB 之外。**

```java
    public Optional<Lot> getLotDetail(long lotId) {
        // 懒初始化：首次读路径触发 tryInit+全量灌入（双检锁保证只一次），
        // 之后 volatile 快速路径零开销。不初始化就拦截等于布隆形同虚设
        ensureBloomReady();
        // 第一层：布隆前置拦截。误判放行不要紧——后面查库为空会写哨兵兜底
        if (bloomRejects(lotId)) {
            return Optional.empty();
        }
        String key = RedisKeyConstants.LOT_DETAIL + lotId;
        Object cached = cacheUtil.get(key);
        // 第二层：哨兵命中——"不存在"也是缓存结果，直接空返回不回源
        if (cached instanceof CacheNullValue) {
            return Optional.empty();
        }
        // 第三层：真实数据命中——内存速度返回，DB 零压力
        if (cached instanceof Lot lot) {
            return Optional.of(lot);
        }
        // 未命中回源：Optional 空是正常分支（布隆误判/新删除的拍品），不是错误
        Optional<Lot> fromDb = lotRepository.findById(lotId);
        if (fromDb.isPresent()) {
            // 随机 TTL：同批预热的键不会同一秒集体到期（防雪崩，见 TtlConstants）
            cacheUtil.set(key, fromDb.get(),
                    TtlConstants.randomTtl(TtlConstants.LOT_DETAIL, DETAIL_JITTER));
        } else {
            // 空值哨兵：短 TTL 保证新拍品上架后最多 5 分钟可见
            cacheUtil.set(key, new CacheNullValue(), TtlConstants.NULL_CACHE);
        }
        return fromDb;
    }
```

**双讲解**：布隆的性质是说没有一定没有、说有未必有，故拒绝分支可无条件信任、放行分支仍须查库；懒初始化用双检锁 + `volatile` 只灌一次。不用会怎样：无效 id 打穿 DB（穿透），同批预热键同秒集体到期（雪崩）。替代：Caffeine 仅单机/L1 同等，跨实例一致性无解。

### 10.4 防击穿演进链：三级递进

单实例 `synchronized` 只挡本 JVM → `SET NX PX` 挡跨实例但须治理持有者身份与超时 → Redisson `RLock` 补看门狗续期与可重入。

```java
    public String tryLock(String key, Duration ttl) {
        // 每次加锁生成全新 UUID：持有者身份唯一，释放时比较并删除才有意义
        String owner = UUID.randomUUID().toString();
        Boolean acquired = stringRedisTemplate.opsForValue().setIfAbsent(key, owner, ttl);
        // Boolean.TRUE.equals：null 安全判定，管道/事务下返回 null 一律视为失败
        return Boolean.TRUE.equals(acquired) ? owner : null;
    }
```

**双讲解**：`setIfAbsent(key, value, timeout)` 即 `SET NX PX` 一条命令原子完成；value 必须是每次新生成的 UUID（持有者身份证），释放走 Lua 比较并删除，否则过期后误删他人锁。TTL 随加锁一次给齐——`SET` 与 `EXPIRE` 分两条非原子，中间崩溃留下永不过期的锁。返回可能为 null（管道/事务），用 `Boolean.TRUE.equals` 判定。不用会怎样：热点键失效瞬间并发回源压垮 DB。替代：ZK 临时顺序节点同等但须 `sync()` 才保证跨客户端一致读；etcd lease 本身不互斥，须 revision/fencing 才等价；DB 唯一约束幂等持久正确性更优。

### 10.5 坑点

`KEYS`、大集合 `SMEMBERS` 全量取回同属阻塞命令；`SCAN` 不保证快照一致；锁 TTL 必须大于临界区最坏耗时，否则业务没做完锁先过期。

## 十一、内存模型与淘汰：编码、过期删除、maxmemory 与八种策略

### 11.1 直观引入：内存满了怎么办

**设问**：Redis 快是因为在内存，那内存满了怎么办？直接回答：先靠编码省内存，再靠过期删无用键，最后按策略淘汰——三道闸门顺序生效。

### 11.2 编码：同一类型多种内存布局

String 有 int / embstr（≤44 字节一次分配）/ raw（SDS 动态串）；Hash 与 ZSet 小数据用 listpack，超阈值转 hashtable / skiplist+hashtable，7.4 起带字段 TTL 的 Hash 转 listpackex；Set 有 intset（全整数）/ listpack / hashtable。`OBJECT ENCODING` 查实际编码，阈值由 `hash-max-listpack-entries` 等控制。**编码只升不降**：元素删回阈值以下不会自动退回紧凑布局。

### 11.3 过期删除：惰性 + 定期

惰性删除在访问时才判过期，省 CPU 但留内存；定期删除每 100ms 抽样带 TTL 键，过期比例超 25% 就再来一轮。两者互补，仍漏的由内存淘汰兜底。从库不主动删过期键，等主库 DEL 传播，读时按逻辑过期处理。

### 11.4 maxmemory 与八种策略

八策略：`noeviction`（写报 OOM）、`allkeys-lru`/`volatile-lru`、`allkeys-lfu`/`volatile-lfu`（4.0 起）、`allkeys-random`/`volatile-random`、`volatile-ttl`。★混合负载必须 `volatile-lru`：缓存键可再生且全带 TTL，锁键与队列键不可再生——锁被淘汰即互斥失效窗口，队列被淘汰即关单与落槌永不触发。

```text
# maxmemory-policy volatile-lru：到达上限时在带 TTL 的键中淘汰最久未使用的。
# 为什么不是 allkeys-lru（任务23 生产正确性修正）：本服务是混合负载——
#   缓存键（拍品详情/分类缓存等）可再生且全带 TTL，但 M2 分布式锁键、
#   M3 延时队列/Stream/可靠队列键不可再生：锁键被淘汰=互斥失效窗口
#   （两实例同时进临界区），队列键被淘汰=任务丢失（订单关单/落槌永不触发）。
#   "全键可再生，allkeys-lru 最优"只对纯缓存实例成立，对混合负载不成立。
# volatile-lru 的保护边界：只淘汰带 TTL 键——缓存键全带 TTL 可淘汰
#   （未命中回源重建即可）；队列/Stream/布隆位图无 TTL 天然免淘汰；
#   锁键带短 TTL（PX 租约）理论上仍可被淘汰，但寿命秒级且刚被访问，
#   LRU 采样几乎不会命中；要彻底杜绝按官方建议缓存与持久键分实例。
#   代价：内存被无 TTL 键占满时无可淘汰键，退化 noeviction 写报 OOM——
#   必须配容量监控告警，不能只靠淘汰策略兜底。
```

### 11.5 惰性释放：把大键删除挪到后台

```text
lazyfree-lazy-eviction yes
# lazyfree-lazy-expire yes：过期大键同样异步释放，理由同上。
lazyfree-lazy-expire yes
# lazyfree-lazy-server-del yes：隐式删除（如 SET 覆盖旧值、RENAME 覆盖
#   目标键）也走异步释放。覆盖一个旧的大集合同样会阻塞主线程。
lazyfree-lazy-server-del yes
```

`DEL` 百万元素的集合要同步遍历释放，主线程阻塞秒级；淘汰、过期、隐式删除（`SET` 覆盖旧值）大键时都走后台线程释放，主线程只摘指针，微秒级返回。

### 11.6 坑点

`maxmemory-samples 5` 是近似 LRU 不是真 LRU；无 TTL 键占满内存时无可淘汰键，退化 `noeviction` 写报 OOM，读却还正常，故障表象极具迷惑性，必须配容量监控告警。版本边界：`allkeys/volatile-lrm` 需 8.6+、BLESS 按键保护需 8.12+，云 8.2.13 均不可用。以上为★生产模板，未在本机真跑；云侧已同步 `volatile-lru`，惰性释放与监控项亦已在位，均经带口令 `CONFIG GET` 实证（第十八章）。

## 十二、Lua 原子模式：四条生产脚本与原子性边界

### 12.1 直观引入：把「读-判-写」压成一步

**设问**：`GET` 判断再 `DECRBY`，两条命令之间会出事吗？直接回答：会——单线程只保证单条命令原子，复合逻辑须交给 Lua 在服务端一次执行，窗口为零。

### 12.2 共享脚本常量：比较并删除

脚本声明为 `static final` 常量全局复用，首次 `EVAL` 后自动 `EVALSHA`，严禁各模块自写副本。锁释放传持有者 UUID、令牌消费传订单令牌 UUID，同脚本双业务。

```java
    public static final DefaultRedisScript<Long> COMPARE_AND_DEL_SCRIPT;

    static {
        // 静态初始化块装配脚本：文本与结果类型一次设定，此后只读。
        // 不用构造器传参的写法是为了让"文本+类型"的装配在常量声明处一目了然
        COMPARE_AND_DEL_SCRIPT = new DefaultRedisScript<>();
        COMPARE_AND_DEL_SCRIPT.setScriptText(
                "if redis.call('get', KEYS[1]) == ARGV[1] then "
                        + "return redis.call('del', KEYS[1]) "
                        + "else return 0 end");
        COMPARE_AND_DEL_SCRIPT.setResultType(Long.class);
    }
```

### 12.3 固定窗口限流：出价第一道闸

**业务讲解**：出价入口先限流，同一用户同一窗口超限额即拒（code 4290）。主线：`INCR` 计数 → 仅首个请求设窗口 TTL → 超限返 0，否则返 1。

```java
    private static final DefaultRedisScript<Long> SCRIPT;

    static {
        SCRIPT = new DefaultRedisScript<>();
        SCRIPT.setScriptText(
                // INCR 原子+1 并返回新值；键不存在时先建 0 再+1（返回 1）。
                // 不这么写：GET 读值+1 再 SET 回三步走，并发下计数互相覆盖，限额失守
                "local count = redis.call('INCR', KEYS[1])\n"
                // 仅首个请求设窗口 TTL：窗口从第一次请求起算。
                // 不这么写（每次都 EXPIRE）：窗口被不断续期成"滑动过期"，永不关窗，用户被永久限流
                + "if count == 1 then\n"
                + "    redis.call('EXPIRE', KEYS[1], ARGV[2])\n"
                + "end\n"
                // 超限拒绝。注意：被拒请求也已计入 count（更严格语义）——
                // 重试风暴会持续占满计数，防止"拒绝不计数→无限重试挤占窗口"。
                // 不这么写（先 GET 判断再 INCR）：判断与计数之间并发插入，放行数超限
                + "if count > tonumber(ARGV[1]) then\n"
                + "    return 0\n"
                + "end\n"
                // 限额内放行。返回整数 1，客户端以 Long 接收
                + "return 1");
        SCRIPT.setResultType(Long.class);
    }
```

**双讲解**：`ARGV` 永远是 string，须 `tonumber` 再比，否则走字典序。不用会怎样：并发计数互相覆盖，限额失守。替代：滑动窗口/令牌桶（含 Redisson `RRateLimiter`）消除临界突刺更优——固定窗口两窗交界可达 2 倍限额。

### 12.4 排行推进：只升不降

出价派生排行时推进分数，低分不得把高分拉低。

```java
    private static final DefaultRedisScript<Long> RANK_ADVANCE_SCRIPT;

    static {
        RANK_ADVANCE_SCRIPT = new DefaultRedisScript<>();
        RANK_ADVANCE_SCRIPT.setScriptText(
                // ZSCORE 读该 member 当前分数：不存在返回 false（Lua 布尔），
                // 存在返回 bulk string（Lua string）。
                // 不这么写（ZADD 无条件覆盖）：低分出价会把排行榜高分拉低，
                // "当前最高价"展示倒退，竞买人看到价格回落直接投诉
                "local current = redis.call('ZSCORE', KEYS[1], ARGV[2])\n"
                // not current：member 不存在（false）→ 必须新增；
                // tonumber 双方转数值再比——ARGV/score 都是字符串，
                // 直接比大小走字典序（"9000">"10000"），金额判断彻底错乱。
                // Lua number 是 double：DECIMAL(12,2) 至多 12 位有效数字，
                // 远小于 2^53 的整数精确界，解析保序，比较正确
                + "if (not current) or (tonumber(ARGV[1]) > tonumber(current)) then\n"
                // 条件成立才 ZADD：新增或更新为更高分数。
                // 与比较同脚本原子执行：并发两笔出价不会同时读到旧分数
                // 而双双写入——排行推进串行化，最终分数=最高出价
                + "    redis.call('ZADD', KEYS[1], ARGV[1], ARGV[2])\n"
                + "    return 1\n"
                + "end\n"
                // 不高于已有分数：不动排行榜，返回 0（拒绝不留痕）
                + "return 0");
        RANK_ADVANCE_SCRIPT.setResultType(Long.class);
    }
```

**双讲解**：`ZSCORE` 不存在返回 false，`not current` 即新增分支。**替代（更优）**：≥6.2 原生 `ZADD GT` 一条命令自带「只在更高时更新」，是优先路线；本 Lua 是 <6.2 兼容路线（内嵌 5.0.14.1 无 GT），语义严格等价，升级基线后应迁移。

### 12.5 库存 check-and-decr：号牌预扣

```java
    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】check-and-decr 脚本
     * （返回 Long：1=扣减成功 / 0=余量不足 / -1=键不存在未初始化）。
     * KEYS[1]=库存键；ARGV[1]=本次扣减数量。
     */
    private static final DefaultRedisScript<Long> SCRIPT;

    static {
        SCRIPT = new DefaultRedisScript<>();
        SCRIPT.setScriptText(
                // GET 读余量并转数值；键不存在时 GET 返回 false，tonumber(false)=nil。
                // 不这么写（nil 直接比大小）：Lua 对 nil 做算术/比较直接抛错断脚本
                "local stock = tonumber(redis.call('GET', KEYS[1]))\n"
                // 未初始化单独返回 -1：与"余量不足 0"区分，调用方可据此降级或告警。
                // 不这么写（nil 当 0）：未初始化被误判为售罄，业务拒绝原因失真
                + "if stock == nil then\n"
                + "    return -1\n"
                + "end\n"
                // 比较：余量不足拒绝，且不扣减（拒绝不留痕）。
                // 不这么写（先 DECRBY 再判断负数回补）：扣成负数的瞬间别的脚本
                // 可能读到负值，回补前的窗口内状态已被污染
                + "if stock < tonumber(ARGV[1]) then\n"
                + "    return 0\n"
                + "end\n"
                // 扣减：DECRBY 原子减 n。与上面的比较同脚本原子执行，
                // 两个并发扣减不可能同时通过"足够"判断——超卖窗口为零。
                // 不这么写（GET-减法-SET）：SET 覆盖会丢掉并发扣减的更新
                + "redis.call('DECRBY', KEYS[1], ARGV[1])\n"
                + "return 1");
        SCRIPT.setResultType(Long.class);
    }
```

**双讲解**：三态 1 成功 / 0 余量不足 / -1 未初始化；`tonumber(false)=nil`，nil 比大小断脚本。不用会怎样：判断与扣减之间的窗口导致超卖。替代：DB 乐观锁 `UPDATE … WHERE stock>=n` 持久正确性更优，Redis 预扣 + DB 落账是同等常见组合。

### 12.6 业务⑭：订单令牌校验即消费

**业务讲解**：结算页签发 ORDER_TOKEN（UUID + 30min TTL），支付提交先校验、通过即消费，再过归属与状态门禁，UNPAID→PAID；30 分钟未付由 ORDER_CLOSE 关单。规则：同一令牌第二次必拒，M4 结算支付不创建订单。**性质：比较并删除原子合一，重放必拒。**

```java
    public boolean consume(String requestId, String token) {
        Long result = stringRedisTemplate.execute(
                RedisScripts.COMPARE_AND_DEL_SCRIPT,
                List.of(RedisKeyConstants.IDEMPOTENT + requestId), token);
        return result != null && result == 1L;
    }
```

**双讲解**：不匹配、已消费、已过期统一返 0，语义都正确。不用会怎样：重复支付。替代：DB 唯一约束幂等持久正确性更优，与令牌前置拦截互补而非互斥。

### 12.7 原子性边界

Lua 原子 ≠ 回滚：中途报错，已执行的写命令不回滚。`redis.call` 出错即断，`redis.pcall` 捕获继续。只读脚本 7.0.1 起禁 `PFCOUNT`/`PUBLISH`，`print` 7.0 起移除；超 `busy-reply-threshold` 只回 BUSY 不杀脚本，`SCRIPT KILL` 只能杀未写过的脚本。7.4 起脚本缓存 LRU 驱逐，`EVALSHA` 可能 NOSCRIPT 须回退 `EVAL`。键必须走 `KEYS[]`（Cluster 路由依据），严禁拼进脚本文本。

## 十三、高可用：主从复制、Sentinel 与 Cluster 三支柱

### 13.1 直观引入：单点必然挂

**设问**：一台 Redis 挂了全站怎么办？直接回答：三支柱——主从复制给副本，Sentinel 给自动故障转移，Cluster 给水平分片。

### 13.2 主从复制：全量与部分重同步

首次同步主库 fork 生成 RDB 传给从库，期间写命令进复制缓冲区；断线重连走 `PSYNC` 带 offset 与 runid，落在积压缓冲区 `repl-backlog` 内即部分重同步，否则退化全量。复制默认异步——主库确认写成功时从库可能还没收到，切换会丢最后一段写。

### 13.3 Sentinel：主观下线 → 客观下线 → 选主 → 切换

单哨兵判主观下线（SDOWN），凑齐 quorum 票转客观下线（ODOWN），哨兵间选领导后挑从库（优先级 / offset / runid）提升，其余从库改认新主；客户端连哨兵拿主库地址，切换后自动重连。

```text
sentinel monitor mymaster 127.0.0.1 6379 2
# sentinel auth-pass：主库设了 requirepass 时，哨兵探活也要带密码。
# 必须与主库 requirepass 一致；不一致的后果：哨兵 ping 全被 NOAUTH
# 拒绝，误判主库主观下线，触发无谓的故障转移风暴。
sentinel auth-pass mymaster CHANGE_ME
# down-after-milliseconds 5000：连续 5 秒无有效回复判主观下线。
# 为什么 5 秒：太短（如 1 秒）会把 GC 停顿/网络抖动误判成宕机；
# 太长（默认 30 秒）故障发现慢，写不可用窗口拉长。5 秒是发现速度
# 与误判率的平衡值，内网稳定环境可再压到 3 秒。
sentinel down-after-milliseconds mymaster 5000
```

**双讲解**：monitor 四参 = 主库名 + 坐标 + quorum，坐标占位部署时替换；3 哨兵配 quorum=2（经验公式 N/2+1）——设 1 则单哨兵抖动即误切换，设 3 则挂一个永远凑不齐票；`auth-pass` 必须与主库 `requirepass` 一致，否则探活全被 NOAUTH 拒，误判下线触发切换风暴。`down-after-milliseconds 5000` 平衡发现速度与误判率：太短把 GC 停顿当宕机，太长（默认 30 秒）拉长写不可用窗口。哨兵 conf 必须可写：拓扑与纪元会回写进文件。

### 13.4 Cluster：16384 槽

键按 `CRC16(key) mod 16384` 分槽，槽分配到节点；客户端收 `MOVED` 重定向、迁移中收 `ASK` 临时重定向。多键命令须同槽，用 hash tag `{…}` 强制；Cluster 只有 db0，Lua 的 `KEYS[]` 也必须同槽。

### 13.5 坑点

脑裂：旧主网络分区后仍接受写，回归被降为从库并全量重同步，那段写丢失——`min-replicas-to-write`/`min-replicas-max-lag` 缩小窗口但不能根除。以上为★生产模板，未在本机真跑。

## 十四、持久化：RDB 快照、AOF 日志与混合持久化

### 14.1 直观引入：重启后数据从哪来

**设问**：进程重启内存清空，数据怎么回来？直接回答：RDB 加载内存镜像（秒级），AOF 回放写命令（分钟级），混合持久化两者兼得。

### 14.2 RDB：fork + 写时复制

`BGSAVE` fork 子进程，子进程看到 fork 瞬间的内存快照；父进程继续写，被改的页触发写时复制（COW）另存一份——大内存实例 fork 有毫秒级页表复制停顿，写压力大时内存可能接近翻倍。RDB 紧凑二进制，适合定时拷走做异地冷备。

### 14.3 AOF：三态 fsync、重写与混合持久化

```text
# appendonly yes：开启 AOF，每条写命令追加进日志文件。
# 为什么：重启后回放 AOF 即可恢复数据。纯缓存理论上可以不开，
#   但本服务还承载会话（重启丢会话=全员掉线）与分布式锁状态，
#   开 AOF 让重启对用户基本无感。
# 不设的后果：重启即全量数据消失，缓存击穿风暴直打数据库。
appendonly yes
# appendfsync everysec：每秒把 AOF 缓冲刷到磁盘一次。
# 为什么：always 每条命令 fsync 吞吐骤降；no 完全交给 OS，宕机丢数据
#   窗口不可控。everysec 最多丢 1 秒，是性能与安全的行业标准平衡。
appendfsync everysec
```

```text
# aof-use-rdb-preamble yes：混合持久化——重写后的 AOF 前半段是 RDB
#   二进制快照（当前全量状态），后半段是增量命令。
# 为什么：纯命令 AOF 回放要逐条执行几十万条命令，分钟级；
#   RDB 前导直接加载内存镜像，秒级恢复，增量部分再回放。
# 不设的后果（no）：大实例重启恢复时间不可接受，故障窗口被拉长。
aof-use-rdb-preamble yes
```

`everysec` 最多丢 1 秒。`no-appendfsync-on-rewrite no`：重写期间照常 fsync，设 yes 换低延迟但宕机最多丢 30 秒。重写门槛是体积翻倍且至少 64mb（`auto-aof-rewrite-percentage 100` / `-min-size 64mb`），把同一键的多次写压缩成当前状态的最小命令集。`aof-use-rdb-preamble yes`：重写后前半段 RDB 镜像、后半段增量命令，恢复从分钟级降到秒级。

### 14.4 RDB 三档梯度与取舍

```text
# save <秒> <写次数>：满足"秒数内至少 N 次写"即触发 BGSAVE。
# 三档梯度：900 秒 1 次写（低频兜底）/300 秒 10 次/60 秒 10000 次（高频热备）。
# 为什么 AOF 之外还要 RDB：RDB 是紧凑二进制，适合定时拷走做异地冷备；
#   AOF 重写出的 RDB 前导也依赖同一套 fork/COW 机制。
# 权衡（纯缓存场景可把三行全部注释掉）：BGSAVE 要 fork 子进程，
#   大内存实例 fork 瞬间页表复制有毫秒级停顿，写时复制还可能翻倍内存；
#   若数据全部可再生且已有 AOF，关掉 save 省 fork 开销完全合理。
#   本模板保留三档：会话/锁状态值得双保险。
save 900 1
save 300 10
save 60 10000
```

纯缓存且数据全可再生时可注释掉 `save` 省 fork 开销；本模板保留三档，因为会话与锁状态值得双保险。

### 14.5 生产事故：AOF 回放陷阱（云侧实测）

```text
- MODULE UNLOAD 四模块均：`ERR Error unloading module: the module exports one or more module-side data types, can't unload`（数据类型模块一律禁卸，与 key 是否存在无关）
- conf 字节级复原后 restart 失败：redis 日志 `# Unknown command 'JSON.SET' reading the append only file appendonly.aof.1.incr.aof` ×5；journal `Main process exited, code=exited, status=1/FAILURE` ×5 + `Start request repeated too quickly.`（23:20:36）
- 根因：运行时 LOAD 后的模块写命令已进 incr AOF，重启后模块消失→回放致命
```

```text
**生产结论**：启用模块必须 conf loadmodule 持久化在先再写模块数据；运行时 LOAD 的写命令会进 AOF，卸载/重启前必须模块在载时 BGREWRITEAOF 或清理 AOF；RediSearch 仅 db0，多 db 隔离与 FT 不兼容。
```

数据类型模块一律禁卸（与键是否存在无关）；恢复手段是整体挪走 appendonlydir 后重启，让服务端重建 base/incr。以上持久化配置为★生产模板，未在本机真跑；回放陷阱为云侧实测原文。

## 十五、安全与 ACL：从单密码到最小权限

### 15.1 直观引入：内网也不可信

**设问**：Redis 放内网就安全吗？直接回答：不——横向移动的攻击者第一站就是无密码中间件。防线是 bind + 口令 + 保护模式 + ACL 四层。

### 15.2 网络与口令

```text
bind 127.0.0.1 -::1
# protected-mode yes：保护模式。无密码且未显式 bind 时只接受回环连接。
# 为什么：它是"配置失误时的最后兜底"——即使有人误删 requirepass/bind，
#   保护模式仍把外部连接拒之门外。显式写 yes 表明这是有意识的防线。
# 不设的后果：配置被误改后实例直接裸奔公网。
protected-mode yes
# port 6379：标准端口。改非标端口只是隐匿不是安全（扫描器全端口扫），
# 真正的防线是 bind+密码+安全组；保持标准端口降低运维记忆成本。
port 6379
# requirepass：连接密码（AUTH 命令校验）。CHANGE_ME 占位，部署时必须替换。
# 演示密码 123456 仅演示用，生产必须强随机密码（openssl rand -base64 24）。
# 为什么：Redis 协议无用户名概念（6.0 前），密码是唯一身份闸门；
#   内网也不可信——横向移动的攻击者第一站就是无密码中间件。
# 不设的后果：任何能连上端口的人可读全部数据、FLUSHALL、写恶意键。
# 注意：启用 acl-users.acl 精细授权时，本行与 aclfile 二选一管理 default
#   用户（见文件尾部 aclfile 注释），避免两处密码互相覆盖。
requirepass CHANGE_ME
```

`bind` 只监听回环，异机部署加内网 IP 并配安全组只放行应用服务器；`protected-mode yes` 是配置被误改后的兜底。改非标端口只是隐匿不是安全；`requirepass` 与 `aclfile` 二选一管理 default 用户，避免两处口令互相覆盖。真实值一律 `CHANGE_ME` 占位，部署时替换为强随机值。

### 15.3 ACL：四维求值与最小权限

规则从左到右求值，四个维度：键模式 `~`、频道 `&`、命令类别 `+@`/`-@`、单命令 `+cmd`——类别粗筛 + 单命令精调。

```text
# ---- default 用户加固：直接关闭 ----
# 出厂默认是 "user default on nopass ~* &* +@all"：无密码超级用户，
# 一切裸奔事故的根源。这里显式 off——连接必须显式指定用户名，
# 忘带 --user 的客户端直接认证失败，倒逼所有接入方走授权用户。
# 不设 off 的后果：requirepass 一旦被误删，实例回到无密码裸奔。
user default off
```

```text
user gavel on >CHANGE_ME ~gavel:* &* +@read +@write +@connection +@scripting +@pubsub +@stream +@blocking +@keyspace -@dangerous +info
```

```text
# ---- inspector：只读巡检用户（redis-inspect.sh 专用）----
# ~* 全键空间只读：巡检要看全局指标，但一个写命令都不给。
# +@read +@connection +@slow：SCAN/INFO/SLOWLOG/LATENCY 的基础类别。
# -@dangerous 后显式回加 +info +slowlog +latency：这三个命令都带
#   @dangerous 标签（可泄漏拓扑/可改监控状态），不回加巡检脚本全瞎。
#   这正是"从左到右求值"的实战示例：类别粗筛+单命令精调。
# 巡检脚本用它连接：redis-cli --user inspector（密码走 REDISCLI_AUTH
#   环境变量，避免 -a 明文出现在 ps 输出与 shell 历史）。
user inspector on >CHANGE_ME ~* &* +@read +@connection +@slow -@dangerous +info +slowlog +latency
```

**双讲解**：default 显式 off 倒逼接入方走授权用户；`~gavel:*` 按前缀授权（键空间单一来源使之可能），`&*` 必须放宽——键空间通知频道形如 `__keyspace@0__:gavel:session:…`，前缀不是 `gavel:`；`+@connection`/`+@scripting`/`+@pubsub`/`+@stream`/`+@blocking` 缺一即连不上、锁全废、广播失效；`-@dangerous` 后须显式 `+info` 回加（探版本要用），巡检用户同理回加 `+slowlog +latency`。不用会怎样：无密码超级用户裸奔，或应用缺类别启动即失败。替代：安全组 + 口令是同等基线但粒度更粗，最小权限上 ACL 更优，无同等或更优替代。

### 15.4 危险命令移除

```text
rename-command FLUSHALL ""
# rename-command FLUSHDB ""：清空当前库，同理禁用。
# 云端实测纪律呼应：external 实测严禁 FLUSHDB——共享实例上清库
#   会连带清掉别人的数据。
rename-command FLUSHDB ""
# rename-command KEYS ""：全量键枚举，O(N) 阻塞主线程。
# 为什么：百万键的库上 KEYS * 一次执行阻塞数百毫秒到秒级，
#   期间所有请求排队——生产大库上是事故级操作。遍历一律 SCAN 渐进式。
# 不设的后果：任何客户端一条 KEYS * 就能让全站卡顿。
rename-command KEYS ""
```

`FLUSHALL` 一条命令全站归零且不可撤销，生产没有正当场景需要它，清数据走 `SCAN`+`UNLINK` 定向删除；共享实例上 `FLUSHDB` 会连带清掉别人的数据。

### 15.5 与 Spring Session 的冲突：fail-fast

应用用户无 CONFIG 权限，而 Spring Session 启动无条件 `CONFIG GET notify-keyspace-events` → NOPERM → IllegalStateException 启动失败（不是记警告跳过）。正解两件套：主 conf 预置 `notify-keyspace-events Egx`（del 属 g 类，只配 Ex 会漏哨兵 DEL 事件致 logout 即时清理失效）+ prod profile 注册 NO_OP Bean，启动零 CONFIG 调用。

```java
    @Bean
    @Profile("prod")
    public ConfigureRedisAction configureRedisAction() {
        return ConfigureRedisAction.NO_OP;
    }
```

以上为★生产模板，未在本机真跑；fail-fast 与 NO_OP 闭环经云侧复跑确证。

## 十六、平台主线：从底座装配到落槌结算的 Redis 全景

### 16.1 直观引入：把零件装成一条主线

**设问**：前面十七章的零件怎么拼成一场拍卖？直接回答：登录① → 场次索引③ → 详情② → 关注⑥/签到⑦/UV⑧/附近⑨ → 闸门号牌⑪ + 随机码⑩ → 出价④（派生排行⑤/历史/广播⑮）→ SESSION_END 延时⑫ → 落槌⑬ → 结算支付⑭ → 30 分钟未付 ORDER_CLOSE⑫。

### 16.2 业务①：登录会话双轨

**业务讲解**：浏览器页面轨走 Spring Session（Cookie 自动携带），API/移动端轨走显式 token 头（opaque token，服务端 DEL 即时撤销）；双轨身份互不通用——token 登录不产生会话，会话登录不发 token。会话落 Redis 后所有实例读同一份，实例无状态可扩缩。**性质：TTL 自动回收 + 键空间通知即时清理。**

indexed 口径（Spring Session 3.5.7）：必须 `@EnableRedisIndexedHttpSession`；3.5 起 `@EnableRedisHttpSession` 是非 indexed 单 Hash 键，无哨兵与分钟桶。三键 = 本体 Hash + expires 哨兵（值空串，过期语义全在 TTL）+ expirations 分钟桶 Set。saveDelta 时序：putAll → principal SREM/SADD → isNew 时 convertAndSend → createShadowKey → 本体 expire(timeout+300s) → expirationStore.save。logout/invalidate 是逻辑销毁（maxInactiveInterval 置 0，findById 立即 null）+ 300s 物理兜底 + DEL 哨兵 + 桶迁移（旧桶 SREM、新桶 SADD），故旧本体键立即消失的断言在 3.5.7 落空。桶成员是带双引号的哨兵短键名，读取需剥引号；桶首建 ttl=-1（EXPIRE 先于 SADD，对不存在键落空）；cleanup cron `0 * * * * *`；最小事件集 Egx。

```java
@Configuration
@EnableRedisIndexedHttpSession(
        maxInactiveIntervalInSeconds = 1800,
        redisNamespace = RedisKeyConstants.SESSION_NAMESPACE)
public class SessionConfig {
```

**双讲解**：不用会怎样：水平扩展即掉登录态。替代：sticky session 故障转移差，不列为同等替代；Spring Security SessionManagement 是更优演进方向；JWT 免查库但撤销须黑名单，退出即失效场景 opaque token 更优。

### 16.3 业务⑪：开拍闸门与号牌

**业务讲解**：每件拍品就绪后 countDown，全部就绪才统一开拍；每场次发放固定数量号牌，出价必须先抢到号牌以限制同时出价人数。主线：`trySetCount`/`trySetPermits` 幂等初始化（只在键不存在时写）→ `await(timeout)` 等闸门 → `tryAcquire(100ms)` 抢号牌，三态 ACQUIRED（finally 必须 release）/ DEGRADED（键不存在降级放行，未扣减绝不 release）/ REJECTED（耗尽或超时，抛 4091）。**性质：String 计数 + 内置 Lua 原子减 1、判归零、通知，Pub/Sub 唤醒等待者替代轮询。**

不用会怎样：GET-1-SET 三步并发丢计数，开拍信号永不触发或号牌超发。替代：DB 行锁计数持久正确性更优但每次写库；ZK 临时节点同等。内存计数 + 原子通知无同等或更优替代。

### 16.4 业务④：出价全链路

**业务讲解**：最热的写路径，八步顺序不可换：①限流 → ②锁外首读只取存在性与场次归属（当前价绝不以这次读为准）→ ③号牌 → ④随机码 → ⑤防重占位（`SET NX PX` 24h，value=首笔金额作审计线索，失败抛 4092）→ ⑥抢锁（退避自旋，粒度=单拍品，耗尽抛 4093）→ ⑦锁内重读当前价、`compareTo` 严格大于才放行（`equals` 连标度都比，金额禁用）→ 锁内事务更价 + 落流水，行数必查（rows!=1 抛 4094 回滚）→ 提交后才在 finally 放锁与归还号牌 → ⑧派生排行/历史/广播，失败只降级告警不回滚主链路。**性质：单线程原子 + 分布式互斥 + 锁包事务，把读-比-写窗口压成零。**

```java
            // ⑦ 锁内读-比-写：重读当前价（此刻起价格不会被并发推进）→
            // compareTo 严格大于才放行（equals 连标度都比，金额比较禁用）
            Lot current = lotRepository.findById(lotId)
                    .orElseThrow(() -> new BusinessException(4001, "拍品不存在"));
            if (amount.compareTo(current.getCurrentPrice()) <= 0) {
                throw new BusinessException(4002, "出价必须高于当前价");
            }

            long at = System.currentTimeMillis();
            BidRecord record = new BidRecord();
            record.setLotId(lotId);
            record.setUserId(userId);
            record.setAmount(amount);

            // 锁内事务：推进价格+落流水要么都成要么都不成。
            // TransactionTemplate 而非 @Transactional：事务边界精确圈住两条
            // DB 写，提交完成后才走出锁的 finally——放锁晚于提交，无脏读窗口。
            // 影响行数必查：rows!=1 说明拍品被并发删除/锁失效，立即回滚拒绝
            Long bidId = transactionTemplate.execute(status -> {
                int rows = lotRepository.updateCurrentPrice(lotId, amount);
                if (rows != 1) {
                    throw new BusinessException(4094, "价格推进冲突，请重试");
                }
                return bidRecordRepository.insert(record);
            });
```

**双讲解**：用 `TransactionTemplate` 而非 `@Transactional`，是把事务边界精确圈住两条 DB 写，放锁晚于提交，无脏读窗口。不用会怎样：并发两笔都读到旧价，低价覆盖高价。替代：DB 乐观锁 `UPDATE … WHERE current_price < ?` 持久正确性更优（本平台以行数必查兜底），Redis 锁把冲突挡在库外。

### 16.5 业务⑬：落槌结算建单

**业务讲解**：SESSION_END 到点触发整场落槌，逐件判定：已 DEAL/PASSED 返回 SKIPPED（幂等第二道闸）→ 取最高出价（同额先出价者优先）→ 有出价则置 DEAL（int 必查）+ 建单（orderNo 来自号段、amount BigDecimal 直达、payDeadline=now+30min、status 刻意不写让 DB 默认 UNPAID 生效）+ XADD 成交事件 + ZADD 支付倒计时；无出价置 PASSED，不建单不发事件。**性质：Redisson 锁互斥编排 + Stream 可靠投递 + ZSet 到期队列。**

```java
    public HammerResult hammerLot(long lotId) {
        RLock lock = redisson.getLock(lockPrefix + "lot:" + lotId);
        boolean acquired = false;
        try {
            acquired = lock.tryLock(LOCK_WAIT_SECONDS, LOCK_LEASE_SECONDS, TimeUnit.SECONDS);
            if (!acquired) {
                throw new BusinessException(409, "拍品正在落槌，请稍后重试：" + lotId);
            }
            return selfProvider.getObject().hammerLotInTransaction(lotId);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // 恢复中断标志，不吞中断信号
            throw new BusinessException(500, "落槌锁等待被中断：" + lotId);
        } finally {
            if (acquired && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }
```

```java
    @Transactional
    public HammerResult hammerLotInTransaction(long lotId) {
        Lot lot = lotRepository.findById(lotId)
                .orElseThrow(() -> new BusinessException(404, "拍品不存在：" + lotId));
        if ("DEAL".equals(lot.getStatus()) || "PASSED".equals(lot.getStatus())) {
            log.info("拍品 {} 已终态 {}，落槌幂等跳过", lotId, lot.getStatus());
            return new HammerResult(lotId, "SKIPPED", null, null, null, null);
        }
        Optional<BidRecord> top = bidRecordRepository.findTopByLotId(lotId);
        if (top.isEmpty()) {
            // 流拍分支：无人出价，只置 PASSED，不建单不发事件不投延时
            int rows = lotRepository.updateStatus(lotId, "PASSED");
            if (rows != 1) {
                throw new BusinessException(500, "拍品流拍状态更新未生效：" + lotId);
            }
            log.info("拍品 {}（{}）无人出价，流拍", lotId, lot.getTitle());
            return new HammerResult(lotId, "PASSED", null, null, null, null);
        }
        BidRecord highest = top.get();
        int rows = lotRepository.updateStatus(lotId, "DEAL");
        if (rows != 1) {
            // int 必查：置 DEAL 未生效必须抛异常回滚，绝不带着旧状态建单
            throw new BusinessException(500, "拍品成交状态更新未生效：" + lotId);
        }
        BigDecimal amount = highest.getAmount();
        LocalDateTime payDeadline = LocalDateTime.now().plusMinutes(PAY_WINDOW_MINUTES);
        DealOrder order = new DealOrder();
        order.setOrderNo(idService.nextOrderNo());
        order.setLotId(lotId);
        order.setUserId(highest.getUserId());
        order.setAmount(amount);
        order.setPayDeadline(payDeadline);
        // status 刻意不 set：INSERT 列清单不含 status，DB 默认 UNPAID 生效
        long orderId = dealOrderRepository.insert(order);

        // XADD 成交事件：fields 全字符串（冻结契约），BigDecimal 用
        // toPlainString 防科学计数法（金额 1E+4 这类形态下游解析会炸）
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("orderNo", order.getOrderNo());
        fields.put("lotId", String.valueOf(lotId));
        fields.put("userId", String.valueOf(highest.getUserId()));
        fields.put("amount", amount.toPlainString());
        RecordId recordId = redis.opsForStream().add(MapRecord.create(streamKey, fields));

        // ZADD 支付倒计时：score=payDeadline epochMillis，到点由
        // DelayQueueService.pollDue 抢占消费 → ORDER_CLOSE 关单
        String payload = String.format(
                "{\"type\":\"ORDER_CLOSE\",\"orderId\":%d,\"orderNo\":\"%s\"}",
                orderId, order.getOrderNo());
        long dueMillis = payDeadline.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        redis.opsForZSet().add(delayPrefix + "order", payload, dueMillis);

        log.info("拍品 {} 落槌成交：订单 {}（{}），竞得人 {}，成交价 {}，事件 {}，支付截止 {}",
                lotId, orderId, order.getOrderNo(), highest.getUserId(), amount, recordId, payDeadline);
        return new HammerResult(lotId, "DEAL", orderId, order.getOrderNo(), amount, highest.getUserId());
    }
```

**双讲解**：锁在事务外层；`selfProvider.getObject()` 取容器代理再调事务方法——this 自调用会让 `@Transactional` 静默失效；显式 30s leaseTime 关看门狗，finally 里 `isHeldByCurrentThread` 校验后才 unlock。★边界：XADD/ZADD 在事务内联，但 Redis 写入不参与 DB 回滚，提交失败会留孤儿事件——升级路径是 afterCommit 回调或 Outbox 本地消息表，下游按 orderNo 幂等消化。不用会怎样：重复建单，或成交无订单的半成交态。替代：Outbox 持久一致性更优，DB 唯一约束兜底幂等同等必要。

### 16.6 模块边界与共通约定

M1 缓存不出价不建单；M2 出价写排行/历史但不建订单；M3 落槌与消息不改出价流水；M4 结算支付不创建订单；M5 场景运营不越界写他模块键。共通约定：双模板契约（JSON 模板带 `@class` / 字符串模板纯文本，Lua 比对值必须走 `stringRedisTemplate`）、Result 恒 HTTP 200 成败看 code、键名与 TTL 单一来源、int 必查、Optional 空是正常分支、金额 BigDecimal 不经 double。

## 十七、客户端生态与质量门禁

### 17.1 直观引入：同一套测试怎么在两个版本上都绿

**设问**：本地内嵌 5.0.14.1、云侧 8.2.13，同一套测试怎么可能都绿？直接回答：客户端固定基线协议 + 版本守卫主动让路 + 测量容差随链路自适应。

### 17.2 客户端生态与协议定制

Lettuce 6.6 默认协议是 RESP3，默认模式建连发 `HELLO 3` 握手，遇 `-ERR unknown command` 才回退 RESP2。本平台显式 `protocolVersion(RESP2)`——**根本不发送 HELLO**（不是握手失败回退），5.0.14.1 与 8.2.13 两端通吃，因为 RESP2 是所有版本都支持的基线协议。

```java
    @Bean
    public LettuceClientConfigurationBuilderCustomizer resp2ProtocolCustomizer() {
        return builder -> builder.clientOptions(ClientOptions.builder()
                .protocolVersion(ProtocolVersion.RESP2)
                .build());
    }
```

分工：Spring Data Redis 模板做数据读写，Redisson 3.52.0 做分布式协调（RLock / RSemaphore / RCountDownLatch / RDelayedQueue）。双模板契约——`redisTemplate` 走 JSON 带 `@class`，`stringRedisTemplate` 纯字符串，key 都用 `StringRedisSerializer`。

### 17.3 门禁三件套：版本守卫、覆盖率、RTT 自适应

测试内嵌 embedded-redis 1.4.4（Windows 二进制 redis-server 5.0.14.1）；`@RequiresRedisVersion` 让低版本主动 skip 而非红掉；JaCoCo BUNDLE LINE ≥ 0.80 是硬门禁。RTT 探针取 5 次 PING 的中位数与跨度动态放宽容差；本地亚毫秒截断为 0，公式退化为固定 floor，断言强度不变。

```java
    public static long[] probeMillis(RedisTemplate<?, ?> redis) {
        long[] samples = new long[5];
        for (int i = 0; i < 5; i++) {
            long start = System.nanoTime();
            redis.execute((RedisCallback<String>) RedisConnection::ping);
            samples[i] = (System.nanoTime() - start) / 1_000_000L;
        }
        Arrays.sort(samples);
        return new long[]{samples[2], samples[4] - samples[0]};
    }
```

### 17.4 本地 run5 实测

```text
L1227: [INFO] Tests run: 512, Failures: 0, Errors: 0, Skipped: 37
L1245: [INFO] --- jacoco:0.8.13:check (coverage-gate) @ gavel-auction ---
L1248: [INFO] All coverage checks have been met.
L1250: [INFO] BUILD SUCCESS
L1252: [INFO] Total time:  01:54 min
L1253: [INFO] Finished at: 2026-12-14T03:56:54+08:00
```

```text
--- JACOCO (gate: BUNDLE LINE COVEREDRATIO >= 0.80, excludes GavelAuctionApplication) ---
LINE covered=2754 missed=616 ratio=0.8172
INSTRUCTION covered=11697 missed=3956 ratio=0.7473
BRANCH covered=538 missed=379 ratio=0.5867
JACOCO-LINE-GATE=PASS (>=0.80)
```

```text
[GET /actuator/health] HTTP=503 BODY={"status":"DOWN"}
[POST /api/auth/login] HTTP=200 BODY={"code":200,"message":"ok","data":{"token":"35435dc8-4493-486d-892d-2ad911e0c9a2","userId":1,"nickname":"竞买人甲"}}
[GET /api/lots/1] HTTP=200 BODY={"code":200,"message":"ok","data":{"id":1,"sessionId":1,"categoryId":1,"title":"青釉缠枝莲纹瓶","description":"仿宋青釉，釉色温润，缠枝莲纹刻花，高 28 厘米","startPrice":8000.00,"currentPrice":8000.00,"status":"ON_VIEW","randomCode":null,"createdAt":"2026-12-14T03:57:06.147734","updatedAt":"2026-12-14T03:57:06.147734"}}
[POST /api/lots/1/bids] HTTP=200 BODY={"code":200,"message":"ok","data":{"bidId":1,"lotId":1,"userId":1,"amount":9000.00,"at":1797191833597}}
[GET /api/lots/1/rank] HTTP=200 BODY={"code":200,"message":"ok","data":[{"userId":1,"username":"bidder_a","amount":9000.0,"rank":1}]}
```

**512 / 0 失败 / 0 错误 / 37 跳过**（475 绿，115 类），LINE **0.8172**，01:54 min。37 跳过 = 6.0×2 / 6.2×14 / 7.0×10 / 7.4×3 / 8.0×5 / 8.2×3，全是版本守卫让路。冒烟五探针覆盖健康、登录、详情、出价、排行。

### 17.5 云侧无条件第 7 轮实测

四前提全去除：默认 5s、无 env timeout override、无 failure.ignore、无错峰 gate。

```text
--- 版本横幅（L32，逐字原文）---
[external] 云 Redis 实测版本 redis_version=8.2.13 @ 127.0.0.1:16379（平台 Linux 6.8.0-147-generic x86_64）

--- 聚合（L1322–1324）---
[INFO] Results:
[INFO] Tests run: 512, Failures: 0, Errors: 0, Skipped: 0
```

```text
--- BUILD（L1347–1350）---
[INFO] BUILD SUCCESS
[INFO] Total time:  09:17 min
[INFO] Finished at: 2026-12-14T09:13:00+08:00
```

```text
--- 源1：target/site/jacoco/jacoco.csv（13052 bytes，per-class 聚合，155 类）---
CLASSES=155
LINE        missed=202  covered=3175  total=3377  COVEREDRATIO=**0.940184**
INSTRUCTION coveredratio=0.952145
BRANCH      coveredratio=0.751904
METHOD      missed=36   covered=1014  ratio=0.965714
```

```text
PING_RTT_MS min=100 med=108 max=1041 all=100,104,105,105,108,113,116,311,889,1041
```

**512 / 0 / 0 / 0**，BUILD SUCCESS，09:17 min，LINE **0.940184**（missed 202 / covered 3175 / total 3377，155 类）；37 个版本守卫 37/37 全跑（17 类 69 tests）；WAN max 1041ms / 跨度 941ms 仍全绿。该轮跑在云侧淘汰策略同步之前（当时 `allkeys-lru`，DIAG `evicted_keys=0` 未触发淘汰）；同步后已重启并实证 `volatile-lru`（第十八章）。

### 17.6 两项非阻塞保留（如实披露）

其一，「退出瞬时 db15=0」字面未达：跑后即时快照余 **1 个** TTL≈120–127s 的 `redisson_unlock_latch` 瞬态键（shutdown hook 与 `@Scheduled` poller 竞态）；活体 PTTL 单调衰减直证、自然归零、**UNLINKED_TOTAL=0**，非持久残留。

```text
**直证结论**：`redisson_unlock_latch:*` 键**自带 TTL ≈ 120–127 秒**（Redisson 解锁通知
latch 的存活期），PTTL 单调递减至 0 后由 Redis **主动过期**回收。
→ 第7轮跑后那 1 个 latch 键**必为瞬态**，**非持久残留**；
→ 第6轮 §12.4 的「推断 TTL 到期」**现升级为直证**（同族键、同机制）。
→ 与 rr:* 形成**鲜明对照**：rr permits/value **PTTL=-1（无 TTL）**故第6轮 6 分钟后仍在，
  属真持久缺口；latch **PTTL>0** 故自消。这正是 #33 只须补 rr 模式的原因。
```

其二，「风险窗内无条件稳定」本时段**未直接验证**：09:03 起跑落在历史风险窗 06:15–07:05 之外，未设 gate。

```text
**结论措辞建议**：可写「**无条件默认配置下云侧 512 全绿，且在 WAN 显著劣化
 （max 1041ms/跨度 941ms）下仍全绿**」；**不可写「任意时段（含风险窗内）已验证稳定」**。
```

## 十八、生产配置全过程

### 18.1 直观引入：配置为什么也要讲「全过程」

**设问**：把 conf 抄上去就能跑吗？直接回答：不能——进程监管、内存、持久化、安全四组配置互相咬合，升级还会踩到 systemd 协议坑。

### 18.2 应用侧：prod profile 声明式模板

```yaml
  data:
    redis:
      # CHANGE_ME：部署时注入真实 Redis 坐标（环境变量 REDIS_HOST 等）
      host: ${REDIS_HOST}
      port: ${REDIS_PORT}
      password: ${REDIS_PASSWORD}
      database: 0
      timeout: 5s
      lettuce:
        pool:
          max-active: 16
          max-idle: 16
          min-idle: 4
          max-wait: 2s

  session:
    redis:
      namespace: gavel:session
    timeout: 30m
```

敏感项全走环境变量占位，真实值放服务器侧环境文件不进仓库；`sql.init.mode: never` 防重启误刷数据；连接池 `max-active: 16` 必须够阻塞命令独占（`BRPOP`/`BLMOVE`/`XREADGROUP BLOCK`）。

### 18.3 服务侧：进程监管必须与 systemd 配对

```text
supervised systemd
# daemonize no：前台运行，进程不 fork 到后台。
# 为什么：systemd 靠跟踪主进程 PID 监管服务；daemonize yes 会让主进程
#   fork 后立刻退出，Type=notify 单元见主进程退出且无通知即判协议失败
#   （与 supervised 缺失是同一事故的两个叠加根因，必须同时配对）。
daemonize no
```

**双讲解**：`supervised systemd` 与 `daemonize no` 必须同时配对——官方 8.2 deb 二进制虽链接 libsystemd，但只有 supervised 为 systemd/auto 才真发 READY=1；发行版遗留单元是 `Type=notify`，等不到通知即判 protocol 失败并 SIGTERM，`Restart=always` 下循环 5 次触发限流，须 `reset-failed` 解除。云侧实测实录：

```text
- journal 原文：`redis-server.service: Failed with result 'protocol'.` ×12（22:57:35–37、22:57:58–59 两轮）；`Start request repeated too quickly.`
- redis 日志悖论证据：`22:57:59.288 * Ready to accept connections tcp` 紧随 `Received SIGTERM scheduling shutdown...`——服务自身正常，systemd 因未收 READY=1 判 protocol 杀进程
- 根因：Type=notify + daemonize yes(309行) + supervised 未声明；官方 8.2 二进制需显式 supervised 才发 READY=1 → 按预案回滚 7.0.15（22:59:27/39 日志 `Ready to accept connections` 无 tcp 后缀=7.0 格式）
- **修复①一行生效**：追加 supervised systemd → `23:04:27.431 * Ready to accept connections tcp` + journal `Started redis-server.service`（23:04:27），daemonize 未动
```

### 18.4 升级全过程：选版 → 安装 → 修复 → 验证

```text
10. `apt-cache madison redis-server` — 全版本清单；钉 **6:8.2.13-1rl1~noble1**（8.2 线最新补丁，严禁 8.8/8.10/8.12）
11. `apt-cache show redis-server=6:8.2.13-1rl1~noble1 | grep Depends` — 发现硬依赖 `redis-tools (= 同版本)`，必须成对钉版

**阶段3 安装**
12. `sudo apt-get install -y --dry-run redis-server=6:8.2.13-1rl1~noble1 redis-tools=6:8.2.13-1rl1~noble1` — 预演确认 **2 upgraded, 0 removed**
13. `sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -o Dpkg::Options::="--force-confold" -o Dpkg::Options::="--force-confdef" redis-server=6:8.2.13-1rl1~noble1 redis-tools=6:8.2.13-1rl1~noble1` — 非交互+保留本地 conf（dpkg 输出 `Keeping old config file as default`）
```

```text
17. `sudo systemctl reset-failed redis-server` — 清 Restart=always 限流计数
18. `sudo systemctl restart redis-server` — Type=notify 下 supervised systemd 发 READY=1，一次成功
19. `systemctl is-active redis-server; redis-server --version` — active + 8.2.13
20. `redis-cli -a '<REDIS_PASS>' --no-auth-warning PING` — 原密码 PONG（密码未变直接证明）
21. `redis-cli -a '<REDIS_PASS>' --no-auth-warning INFO server` — redis_version/redis_mode/process_supervised:systemd
22. `redis-cli -a '<REDIS_PASS>' --no-auth-warning CONFIG GET maxmemory`（及 maxmemory-policy/appendonly/appendfsync）— 134217728/allkeys-lru/yes/everysec
23. `redis-cli -a '<REDIS_PASS>' --no-auth-warning KEYS "x*"` — 预期 ERR unknown command（rename 生效）
24. `redis-cli -a '<REDIS_PASS>' --no-auth-warning DBSIZE` — 0
```

钉版必须成对（redis-server 与 redis-tools 硬依赖同版本）；`--force-confold` 保留本地 conf；追加指令用 `printf` 而非 `sed '$a'`（外层 shell 会展开致静默失败），并以前 2336 行 MD5 不变证明「仅追加」。

### 18.5 坑点与诚实标注

以上 conf / acl / yml 均为★生产模板，未在本机真跑；升级与排错时间线为云侧实测原文，其中 step22 的 `allkeys-lru` 是**升级时点快照**。云侧 `maxmemory-policy` 此后已同步为 `volatile-lru`，与模板一致：重启一次成功、带口令 `PING=PONG`，`CONFIG GET` 实证 `volatile-lru`；G9（惰性释放与延迟/慢日志监控项）全部显式在位，无需补项，改前备份可一键回滚。

## 结语：主线图、核心认知与常见问答

### 主线图

```mermaid
graph TB
    A[登录①: 会话双轨] --> B[分类与场次索引③]
    B --> C[拍品详情②: 布隆+空值+三级锁]
    C --> D[关注⑥ 签到⑦ UV⑧ 附近⑨]
    D --> E[开拍闸门与号牌⑪ 随机码⑩]
    E --> F[出价④: 限流-锁-事务]
    F --> G[派生: 排行⑤ 历史 广播⑮]
    F --> H[SESSION_END 延时⑫]
    H --> I[整场落槌⑬: DEAL 或 PASSED]
    I --> J[XADD 成交事件 + ZADD 支付倒计时]
    J --> K[结算与支付⑭: 令牌幂等]
    K --> L[PAID 或 30 分钟未付 ORDER_CLOSE⑫]
```

### 反模式速查表

| 反模式 | 正解（章） |
| --- | --- |
| `KEYS *` 枚举全库 | `SCAN` 迭代 + `UNLINK` 异步删（十） |
| `SET` 之后再 `EXPIRE` | 一条 `SET NX PX` 原子占位（十二） |
| 锁 value 写死常量 | UUID + Lua 比较并删除（十） |
| 先放锁再提交事务 | 锁包事务，提交后才放锁（十六） |
| `this` 自调用事务方法 | `selfProvider` 取容器代理（十六） |
| 金额经 `double`、用 `equals` 比价 | `BigDecimal` 直达 + `compareTo`（十六） |
| Lua 里直接比 `ARGV` 字符串 | 两侧都 `tonumber`（十二） |
| 限流键每次都 `EXPIRE` | 仅 `count==1` 时设 TTL（十二） |
| 混合负载用 `allkeys-lru` | `volatile-lru` + 容量告警（十一） |
| Pub/Sub 当可靠消息用 | Stream + PEL + 显式 `XACK`（八） |
| `XACKDEL` 依赖默认 `KEEPREF` | 显式 `ACKED`（八） |
| 两参 `execute` 收多元素回复 | 三参重载给 `ArrayOutput`（五、七） |
| `LTRIM 1 0` 想保留全部 | `LTRIM 0 -1`（三） |
| JSON 模板做 Lua 值比对 | 走 `stringRedisTemplate`（十六） |
| 键空间通知只配 `Ex` | `Egx`，否则索引会话清不掉（十五） |
| 保留 `default` 超级用户 | `default off` + 前缀最小授权（十五） |
| 运行时 `MODULE LOAD` 后直接重启 | conf `loadmodule` 持久化在先（十四） |
| 断言 logout 后本体键立即消失 | 逻辑销毁 + 300s 物理兜底（十六） |

### 核心认知

- **选结构先看性质**：原子计数选 String、有序去重选 ZSet、字段级过期选 Hash、可靠投递选 Stream，而不是比谁更快。
- **单线程既是性能来源也是事故来源**：一条 O(N) 命令阻塞的是全站，不只是自己那次调用。
- **原子性有边界**：单命令与单脚本内成立，跨命令的「读-判-写」必须自己上锁或写 Lua；原子不等于可回滚。
- **可再生与不可再生是分界线**：缓存可回源重建，锁与队列丢了就是事故，淘汰策略与持久化按这条线设计。
- **跨存储没有共同事务**：Redis 写入不参与 DB 回滚，一致性靠幂等键与补偿，不靠「一起成功」。
- **版本决定可用性**：先 `INFO server` 认版本再谈特性，守卫让低版本跳过而非报错。

### 常见问答

**问：精简版和完整版什么关系？** 答：本篇是系列第 27 篇的压缩镜像，十八章骨架、业务口径、版本结论与证据数字一致，删去的是重复推演与冗长旁证；要逐行源码与完整推导读系列第 27 篇。

**问：为什么锁键也要带 TTL，不怕被淘汰？** 答：租约 TTL 防持有者崩溃后死锁；`volatile-lru` 下短寿命且刚被访问的锁键几乎不会被采样命中，要彻底杜绝按官方建议缓存与持久键分实例。

**问：延时任务为什么用 ZSet 而不是定时扫库？** 答：score 存到期时刻，`ZRANGEBYSCORE … LIMIT` 只取到点的一小批，复杂度与到点数量相关而非总数据量；扫库是全表 O(N)。

**问：云侧全绿能说明任意时段都稳定吗？** 答：不能。可写的结论是「无条件默认配置下云侧 512 项全绿，且在 WAN 显著劣化下仍全绿」；风险窗内的稳定性未经验证，不得外推。

### 说明块

> 代码节选均为冻结源码的连续子串，方法级节选相邻不改写；输出块取自真实运行证据（本地 512/0/0/37、行覆盖 0.8172；云侧无条件 512/0/0/0、行覆盖 0.940184），两项非阻塞保留已在第十七章如实披露。conf / acl / prod yml 为★生产模板，未在本机真跑。真实值一律 `CHANGE_ME` 与 `<你的服务器IP>` 占位，演示口令 123456 仅演示用。环境事实与版本基线见开头阅读约定。
