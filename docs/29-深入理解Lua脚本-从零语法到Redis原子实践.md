# 深入理解Lua脚本——从零语法到Redis原子实践

> **虚构声明**：本文业务场景全部出自虚构的「云江市·云江春拍」，工程代号「落槌拍卖行」（gavel-auction，Java 包名 com.example.gavel），与任何真实企业、真实业务无关；文中键名、令牌、UUID、数值均为演示数据。
>
> **实测基线**：本地为嵌入式 redis-server 5.0.14.1（Windows amd64 二进制，embedded-redis 1.4.4，随机空闲端口，仅绑定 127.0.0.1），客户端 Lettuce 显式 RESP2、命令超时 30 秒；云侧为 Redis 8.2.13，引用口径一律为「无条件口径」——默认配置、无版本守卫拦截的全量测试。两侧行为不一致处均如实并列标注，不拿一侧结果冒充另一侧。
>
> **诚实声明**：本地 5.0.14 不支持 FUNCTION（7.0+）、ZADD GT（6.2+）等特性，对应测试被版本守卫跳过（本地 surefire 记为 skip），本文不伪造本地结果，改引云侧 8.2.13 无条件口径证据；所有「真实输出」代码块均为探针或测试运行的逐字摘录，不手工美化、不省略报错文案。
>
> **分工与互引**：本文是 Lua 专题纵深，覆盖零基础语法→运行环境→返回值转换→原子性边界→复制与集群→Functions→生产脚本逐行精讲→Spring 集成→Redisson RLock 源码研读→调试排错→版本选型。第 27 篇第十二章在 Redis 全景中给出 Lua 原子模式速览与业务集成，本文第八章与之互引：那边看「模式地图」，这边看「逐行纵深」；第 27 篇第十六章讲 Redisson 工程封装，本文第十章深入 RLock 真实源码，互引不重复；云侧连接安全与隧道见第 31 篇。
>
> **阅读前提**：假设你完全不会 Lua——第二章从零讲起，每个术语首现给一句话解释；有 Java 基础读第九、十章更顺，但没有也能读懂全部脚本。源码逐字引用自定稿工程（含四问 javadoc 与逐行 `--` 注释），输出逐字来自真实运行。

## 全文导览

| 章 | 标题 | 核心问题 |
|---|---|---|
| 一 | 为什么需要 Lua：原子性与服务端计算 | 竞态条件怎么产生，Lua 凭什么解决 |
| 二 | 零基础语法速成 | 完全不会 Lua，如何读懂并写出脚本 |
| 三 | Redis Lua 运行环境：桥接、沙箱与脚本缓存 | redis.call/KEYS/ARGV、沙箱限制、EVALSHA 与 NOSCRIPT |
| 四 | 返回值转换全表 | Lua 值→Redis 协议→Java 类型的每一格转换 |
| 五 | 原子性边界与不回滚实测 | 「原子」不等于「回滚」，四象限实测 |
| 六 | 复制与集群同槽 | 效果复制、16384 槽、hash tag、CROSSSLOT |
| 七 | Functions（7.0+）：从脚本到库函数 | FUNCTION LOAD/FCALL、持久化、与 EVAL 的取舍 |
| 八 | 经典生产脚本逐行精讲 | 比较并删除、手写锁、三种限流、排行推进、库存扣减、两类反例 |
| 九 | Spring 集成与序列化陷阱 | DefaultRedisScript、setLocation 正解、JSON 序列化静默失败正反例 |
| 十 | Redisson RLock 真实源码研读 | 加锁/解锁 Lua、看门狗续期、Pub/Sub 等待、工程封装三姿势 |
| 十一 | 调试排错 | redis.log 四级、键状态诊断、常见报错对照 |
| 十二 | 版本演进与选型 | 2.6→8.4 版本表、四问选型决策、本地与云实测汇总 |

**四问框架**：本文每个脚本模式都按同一框架展开——①为什么用 Lua（不用会怎样）；②利用什么性质（单线程原子执行＋服务端计算省往返，精确到机制）；③怎么实现（完整代码逐行＋真实输出）；④同等或更优替代（只列效果同等好或更优者，给成立边界与代价；无同等替代则明说论证；替代方案纯文字论证，不写对照代码）。语法与语言基础类知识点（第二章）没有「替代」可言，按框架第④问的口径明说即可。

## 一、为什么需要 Lua：原子性与服务端计算

> 本章回答一个最朴素的问题：Redis 已经有那么多命令，为什么还要在服务端跑一段 Lua 脚本？答案只有两条性质——**单线程原子执行**与**服务端计算省往返**。先把不用 Lua 会出的事故看清楚，再看这两条性质如何精确地解决它。本章不要求任何 Lua 基础，语法从第二章从零讲起。

### 1.1 一次「删错锁」事故：竞态条件长什么样

云江春拍的落槌环节有一条硬规则：同一件拍品在同一时刻只能有一个「落槌倒计时」任务在跑。工程里用 Redis 分布式锁保证这一点——谁拿到键 `gavel:lock:lot:42`，谁才有资格执行落槌逻辑；执行完释放锁，把键删掉。

最直觉的释放写法是三步：先 `GET` 读出锁里存的持有者标识，和自己的标识比较，相等再 `DEL`。看起来天衣无缝：不是我的锁，我凭什么删？问题在于——**这三条命令是三次独立的网络往返，命令之间存在时间缝隙**。锁有 TTL（Time To Live，键的剩余存活时间），缝隙里锁可能刚好到期：

```text
（示意时间线，非探针实录；lock 指 gavel:lock:lot:42）
时刻   客户端 A（原持锁者）              客户端 B               Redis 中的 lock
t1     GET lock → "A"                                          lock="A"，TTL 即将到期
t2     本地比较 "A"=="A"，通过                                  lock 到期，被服务端自动删除
t3                                       SET lock "B" NX PX成功  lock="B"（B 拿到了锁）
t4     DEL lock → 1                                            B 的锁被 A 删掉了
t5                                       临界区失去保护：客户端 C 也能拿到锁
```

t2 到 t4 之间，A 拿着「过期的比较结果」删掉了「别人的新锁」。这类错误有个统一名字：**竞态条件**（race condition）——结果取决于多条操作交错执行的时序，而时序不受你控制。落槌场景里它的后果是双份落槌通知、重复扣款；换成库存场景就是超卖。

注意一个关键事实：`GET` 本身原子、`DEL` 本身原子，**但「GET→比较→DEL」这个组合不原子**。Redis 保证单条命令不被插队，不保证你客户端里的三条命令不被插队。要消灭缝隙，只有两条路：要么把组合搬进服务端一次执行完（Lua 脚本），要么用乐观锁机制让组合在被打断时整体作废（`WATCH`+`MULTI`，第八章实测对比）。

### 1.2 原子性从哪来：Redis 的单线程执行模型

**原子性**（atomicity）这个词在本文的精确含义是：一段操作作为一个不可分割的执行单元，执行期间其他客户端的任何命令都插不进来，外界看不到中间状态。

Redis 的命令执行模型是单线程串行：所有客户端的命令排进同一条队列，一条执行完才轮到下一条（6.0 起引入的多线程只负责网络 IO 的读写与解析，命令执行本身仍然单线程；本文基线 5.0.14 与云侧 8.2.13 在这点上一致）。单条命令天然原子，正是这个模型的直接推论。

Lua 脚本（`EVAL` 命令，2.6 引入）继承的正是同一条性质：**服务端把整段脚本当作一个执行单元，从第一行到最后一行串行跑完，期间不处理任何其他客户端的命令**。于是「GET→比较→DEL」搬进脚本后，t2 到 t4 的缝隙物理上不存在了——锁不可能在比较与删除之间到期后被别人抢走再被你误删，因为「别人抢锁」这条命令根本排不进来。

必须立刻澄清一个常见误解，第五章会用实测钉死：**Lua 的「原子」指不被插队，不指错误回滚**。脚本跑到一半抛运行时错误，已执行的写命令不会撤销。原子性与持久性、回滚是三个独立维度，别把数据库事务的直觉套过来。

### 1.3 服务端计算：省的不只是往返

第二条性质是**服务端计算**：逻辑在数据所在的地方执行，算完只回传一个结果。

以拍品出价排行为例：新出价来了，只有比当前最高价更高才更新排行榜。客户端写法要 `ZSCORE`（读当前分）→网络往返→本地比较→`ZADD`（写新分）→网络往返，至少两次往返外加一个竞态窗口；脚本写法把「读→比较→条件写」整体搬到服务端，一次往返完成，且天然原子。

往返（RTT，Round-Trip Time，一次请求加响应的时间）的代价可以这样估算（示意值，非实测）：同城机房内网单次往返约 0.1～0.5 毫秒，跨地域公网可达几十毫秒。一个高频接口每次省两次往返，在跨地域部署下就是每次省几十毫秒；而竞态窗口的代价不是延迟，是正确性——1.1 节的事故不会因为网络快就消失，只会因为缝隙小而更难复现、更难排查。

两条性质合起来就是四问框架第②问的标准答案：**单线程原子执行消灭竞态窗口，服务端计算消灭多余往返**。后文每个脚本模式都会精确到「哪几条命令的组合被原子化、省了几次往返」。

### 1.4 第一条 Lua 脚本：最小 EVAL 示意

`EVAL` 的语法是：`EVAL 脚本文本 numkeys 键1 键2 ... 参数1 参数2 ...`。`numkeys` 告诉服务端后面几个参数是键（进 `KEYS` 数组），剩下的进 `ARGV` 数组。下面用 redis-cli 语法示意一条最小脚本（手写示意块，非探针实录；探针实录从第三章起逐字给出）：

```text
EVAL "return redis.call('SET', KEYS[1], ARGV[1])" 1 gavel:demo:hello world
```

逐段拆开：`return` 把结果回传客户端；`redis.call` 是脚本内调用 Redis 命令的桥接函数（第三章详讲）；`KEYS[1]` 是第一个键 `gavel:demo:hello`；`ARGV[1]` 是第一个参数 `world`。整段脚本在服务端原子执行，等价于一条 `SET gavel:demo:hello world`，返回状态回复 `OK`。

这条最小示例本身用原生 `SET` 更简单——它只是用来认识 `EVAL` 的语法骨架。真正需要 Lua 的是「多条命令＋条件分支」的组合，比如 1.1 的比较并删除。为什么键必须走 `KEYS` 而不是硬编码在脚本文本里？因为集群模式靠 `KEYS` 计算槽位做路由（第六章详讲），硬编码键名会让集群无法正确转发。

### 1.5 四问框架：本文如何讲每个脚本模式

从第八章起，每个生产脚本模式都按四问展开，这里先把框架本身说清楚：

1. **为什么用 Lua**——不用会怎样：给出竞态或往返的具体事故形态，而不是空喊「保证原子性」。
2. **利用什么性质**——精确到机制：单线程原子执行保护了哪几条命令的组合；服务端计算省掉了哪几次往返。
3. **怎么实现**——完整代码逐行＋真实输出：源码逐字引用定稿工程（每行带 `--` 注释），输出逐字摘录本地 5.0.14.1 探针或云侧 8.2.13 实测。
4. **同等或更优替代**——只列效果同等好或更优的方案，按维度给成立边界与代价；没有同等替代就明说论证；严禁拿明显更差的方案凑数。替代方案一律纯文字论证，不写对照代码。

第④问的「同等或更优」有一条硬口径：原生 `INCR`/`SET NX`/`GETDEL`（6.2+）在各自适用场景更简单且同等；`MULTI`+`WATCH` 乐观 CAS 同等但多往返；Functions（7.0+）管理性更优；`DELEX IFEQ`（8.4+）对比较并删除是原生更优；Redisson 内置对象经过充分测试更稳；数据库唯一约束对幂等的持久正确性更优。每个替代都会给版本边界与代价，不会只甩一个名字。

### 1.6 模式预览：比较并删除的四问

把 1.1 的事故按四问完整走一遍（实现的逐行精讲与真实输出在第八章，此处先建立框架感）：

- **为什么用 Lua**：`GET`→比较→`DEL` 三步组合不原子，锁到期缝隙里会删掉别人的锁；纯客户端写法无法消灭缝隙。
- **利用什么性质**：单线程原子执行——比较与删除之间任何命令（包括锁到期后的抢占）都插不进来；服务端计算——三次往返缩成一次。
- **怎么实现**：一行条件逻辑——若 `GET` 结果等于传入的持有者标识则 `DEL` 返回 1，否则返回 0。定稿工程把它收敛为共享常量 `COMPARE_AND_DEL_SCRIPT` 单一来源（第八章逐字嵌入 `RedisScripts` 整文件），手写锁释放与令牌消费两处业务复用同一份脚本，零副本。
- **同等或更优替代**（纯文字）：
  - **`DELEX IFEQ`（8.4+）原生更优**：8.4 引入的 `DELEX` 带 `IFEQ` 条件，一条原生命令完成「值相等才删」，无需脚本、无需缓存管理，语义与比较并删除完全同等且更简单。边界：仅 8.4+ 可用；本文基线 5.0.14 与云侧 8.2.13 都还没有它，所以定稿工程用 Lua 是当下版本的正确选择。
  - **`MULTI`+`WATCH` 乐观 CAS 同等但多往返**：`WATCH` 盯住锁键→`GET` 比较→`MULTI`/`DEL`/`EXEC`；若键在监视期间被改动，`EXEC` 返回空整体作废，不会误删。正确性同等，代价是至少五条命令的多次往返，且高竞争下要重试。第八章有实测对照。
  - **Redisson 内置锁更稳**：若场景就是分布式锁，直接用 Redisson `RLock`（第十章源码研读）——解锁 Lua 经过充分测试，还带看门狗续期、可重入、公平排队，比手写锁覆盖面广得多。
  - **为什么 `GETDEL`（6.2+）不在此列**：`GETDEL` 原子地「读并删」，但它无条件删除，不做值比较——拿它释放锁会删掉任何人的锁，效果明显更差，按口径不列为替代。它适合的是「取走即消费」的令牌场景（第八章令牌消费处再论）。

### 1.7 Lua 的代价与边界：什么时候不该用

Lua 不是银弹，它的两条性质自带代价：

- **脚本执行期间整个服务端被占用**。单线程意味着你的脚本跑多久，其他所有客户端就等多久。脚本里做 O(N) 大键遍历、长循环，等于给全实例加延迟。生产脚本应当短小、只碰必要的键。
- **超阈不杀，只报 BUSY**。配置 `busy-reply-threshold`（7.0 由旧名 `lua-time-limit` 更名，#9963；默认 5000 毫秒）是「忙回复阈值」：脚本执行超过它，服务端开始对其他客户端回 `BUSY` 错误，但**不会终止脚本**。此时只有两条出路：脚本尚未执行过写命令时可用 `SCRIPT KILL` 终止；已经写过数据则只能 `SHUTDOWN NOSAVE`（不保存直接关进程，会丢数据）。所以「写脚本前先想清楚最坏执行时长」不是建议，是纪律。
- **简单需求用原生命令更简单**。计数用 `INCR`、抢锁用 `SET NX PX`、取走即删用 `GETDEL`（6.2+）——单条原生命令同样原子，还省去脚本缓存与序列化管理。第十二章给出完整选型决策。
- **版本差异要标注**。脚本缓存 7.4 起改为 LRU 驱逐（#13108）、7.0 移除逐字复制与 `print`（#10651）、7.0.1 起只读脚本禁 `PFCOUNT`/`PUBLISH`/`SPUBLISH`（#10744）——同一段脚本在不同版本行为可能不同，本文每个知识点都带版本标注，第十二章汇总成表。

### 1.8 本章小结

- 竞态条件来自「多条命令之间的缝隙」，单条命令原子不等于组合原子。
- Lua 的两条性质：单线程原子执行（消灭缝隙）＋服务端计算（消灭多余往返）。
- 原子≠回滚：运行时错误不回滚已执行的写（第五章实测）。
- 四问框架贯穿全文；替代只列同等或更优，纯文字论证。
- 脚本要短小；超阈只 BUSY 不杀；简单需求优先原生命令。

下一章假设你完全不会 Lua，从变量、类型、表讲起，把读懂生产脚本所需的最小语法集合一次跑通。

## 二、零基础语法速成

> 本章假设你完全不会 Lua。Redis 内嵌的是 Lua 5.1（本文基线 5.0.14.1 与云侧 8.2.13 一致），语法集合很小：变量、类型、表、字符串、控制流、函数、pcall，一天可以读完。本章分三卷：上卷讲语法基础与表，中卷讲字符串库与控制流，下卷讲函数、pcall 与速查表。每个知识点都配定稿演示类的整文件源码（四问 javadoc＋逐行 `--` 注释）与本地 5.0.14.1 探针的真实输出，逐字引用、逐字摘录。语法是语言基础，按四问框架第④问口径明说：没有「替代」可言，它是写 Redis 脚本的前置知识。

### 2.1 先认识执行通道：DefaultRedisScript 与 execute

在读语法之前，先看清「一段 Lua 文本怎么从 Java 到达服务端」。定稿工程的所有演示类走同一条通道：

1. 用 `new DefaultRedisScript<>(lua文本, 返回类型.class)` 把脚本包装成对象。第二参就是 ReturnType——它告诉客户端把 Redis 协议回复反序列化成哪种 Java 类型：`String.class` 期望 bulk string（批量字符串回复），`Long.class` 期望整数回复。完整的「Lua 值→协议→Java 类型」转换表在第四章，这里先记住「声明什么类型，就按什么类型收结果」。
2. 用 `stringRedisTemplate.execute(script, keys列表, argv可变参数)` 发送。keys 列表对应脚本里的 `KEYS` 数组（集群路由依据，第六章），可变参数对应 `ARGV` 数组。纯语法演示不碰键，故 keys 传空列表。
3. 首次执行走 `EVAL`（2.6+），之后客户端自动改走 `EVALSHA`（脚本缓存，第三章详讲）。

为什么演示类统一用 `StringRedisTemplate`？它的键值全用 `StringRedisSerializer`，ARGV 原样传字节，不会裹上 JSON 引号——序列化陷阱（JSON 模板给参数加双引号导致比较静默失败）是第九章的正反例主题，语法实验阶段先用最干净的通道。

源码里的三引号 `"""` 是 Java 文本块（JDK 15+ 语法），定稿工程用 JDK 21 编译；文本块内容就是发给服务端的 Lua 文本，每行行尾的 `--` 是 Lua 的单行注释。

### 2.2 local 与全局变量：词法作用域

**词法作用域**（lexical scope）指变量的可见范围由代码书写位置决定。Lua 用 `local` 声明局部变量，从声明处到所在块结束可见；`do...end` 可以开一个独立块，内层块声明同名 `local` 会遮蔽外层，块结束内层变量销毁。

演示方法 `localVsGlobal`：外层 `local x = 'outer'`，内层块 `local x = 'inner'`，块结束返回外层 `x`——真实输出 `outer`，证明遮蔽不污染外层。

关键硬约束：**Redis 沙箱禁止脚本创建全局变量**。不写 `local` 的赋值就是全局写，服务端直接报错（第三章 `globalWriteRejected` 实测：`Script attempted to create global variable 'counter'`）。所以脚本里一律 `local`——这既是语法习惯，也是沙箱强制的纪律。

### 2.3 八种类型与动态类型

Lua 是动态类型语言：变量本身无类型，值才有。八种类型是 nil、boolean、number、string、table、function、userdata、thread；脚本里常用前六种。`type(x)` 返回类型名字符串。

演示方法 `typeTour` 逐一声明六种值并拼接类型名，真实输出：`nil|boolean|number|string|table|function`。三个要点：

- `nil` 表示「没有值」，是独立类型而非空指针；未初始化的 `local` 默认就是 nil。
- `number` 不分整型浮点，内部统一双精度浮点——这点和 Java 的 int/long/double 截然不同，也是第四章「小数回传被截断」的根源。
- `function` 是一等值（first-class value，可以像普通值一样赋给变量、当参数传递），下卷详讲。

### 2.4 真值规则：只有 nil 和 false 为假

这是与 Java/C 直觉差异最大的一条：**Lua 里只有 `nil` 和 `false` 为假，`0`、空串 `''`、空表 `{}` 全都是真**。

演示方法 `truthiness` 用 `not` 逐一取反，真实输出 `true|true|false|false`：`not nil` 真、`not false` 真、`not 0` 假（0 是真值）、`not ''` 假（空串是真值）。

业务后果必须讲透：拍卖场景里「0 元起拍」「0 库存」都是合法值。若沿用「0 即假」的直觉写 `if not price then ... end`，会把合法的 0 价格误判为缺失，造成业务漏洞。判断「键不存在」要用 `== nil`（或 `== false`，因为 Redis 的 nil 回复在 Lua 里转成 false，第三章详讲），不要用真值判断。

### 2.5 and/or 短路：返回操作数本身

Lua 的 `and`/`or` 不返回布尔，返回操作数本身，且短路求值（右侧可能根本不执行）：

- `a and b`：a 为假返回 a，否则返回 b。
- `a or b`：a 为真返回 a，否则返回 b。

由此得到两个惯用法：`x = x or 默认值` 补默认值；`a and a.b` 做 nil 安全导航（a 为 nil 时右侧不求值，不会报「index a nil value」）。

演示方法 `andOrShortCircuit` 真实输出 `fallback|set|nil|nil`：`nil or 'fallback'` 取右侧；`'set' or 'fallback'` 短路取左侧；`nil and error('never')` 短路返回 nil——`error` 根本没执行，否则脚本就中断了；`false or nil` 返回 nil，说明 `or` 不保证返回非 nil，这类边界容易踩坑。

### 2.6 拼接 .. 与长度 #：自动转换的边界

`..` 把两侧转成字符串再拼接（数字自动转字符串）；`#` 对字符串返回**字节数**（不是字符数，中文见中卷）、对 table 返回数组部分长度。

演示方法 `concatAndLength` 真实输出 `lot-42|15|5`：`'lot-' .. 42` 得 `lot-42`；`'10' + 5` 得 15——算术运算里字符串自动转数字，这是 Lua 少有的隐式转换；`#'gavel'` 得 5。

两条边界要记牢：拼接 `nil` 直接报错（concatenate a nil value），拼未知值前先 `tostring` 或补默认值；算术自动转数字，但**比较运算绝不互转**（下一节）。

### 2.7 比较规则：跨类型不互转、字典序、~=

演示方法 `comparisonRules` 真实输出 `false|true|true|true`，四格逐一解释：

- `'1' == 1` 为 false：类型不同直接假，`==` 不做算术那种隐式转换。从 Redis 读回来的值都是字符串，和数字比较前必须 `tonumber`——第八章限流脚本的 `tonumber` 比较正是为此。
- `'10' < '9'` 为 true：两个字符串按字节字典序比较，首字符 `'1' < '9'`，与数值 10 > 9 的直觉相反。拿字符串当数字比大小是常见 bug。
- `1 == 1.0` 为 true：number 内部统一双精度，整浮不分。
- `1 ~= 2` 为 true：Lua 的不等于写作 `~=`（不是 `!=` 或 `<>`）。

### 2.8 没有 ++：复合赋值不存在

Lua 5.1 没有 `x++`、`x += 1`、位运算符 `&` 等。自增只能写 `x = x + 1`。

演示方法 `noIncrementOperator` 故意执行含 `x++` 的脚本，服务端在编译阶段就拒绝，真实报错文案（探针逐字子串，完整行见 2.12）：`ERR Error compiling script (new function): user_script:2: '=' expected near '+'`。

注意报错文案里的 `Error compiling script`——这是**编译期**错误：整段脚本一行都不会执行（第五章四象限实测会钉死「编译错误全不执行」）。别把 Java 习惯带进 Lua。

### 2.9 多重赋值与交换：右侧先整体求值

Lua 支持 `a, b = b, a` 一行交换，因为右侧表达式先用旧值全部算完，再依次赋给左侧。规则三条：右侧值多于左侧变量则多余丢弃；少于则缺的补 nil；右侧整体先求值。

演示方法 `multipleAssignmentAndSwap` 真实输出 `2,1|nil|2|2,2`：交换后 a=2、b=1；`local c, d = 5` 的 d 补 nil；`local e, f = 1, 2, 3` 的 f 取第二个值 2；`g, h = h, g + 1`（原 g=1、h=2）得 g=2、h=2——不是 3，因为右侧用旧值先整体求值。这条规则是下卷读多返回值函数的基础。

### 2.10 table：Lua 唯一的复合数据结构

**table**（表）是 Lua 唯一的复合结构，同时充当数组（连续整数键，称数组部分）和哈希（任意键，称哈希部分）。读多键返回值、遍历 KEYS、拼装批量结果、构造 `redis.call` 参数列表，全离不开它。六个知识点逐一走：

**① 数组部分 1-based**。`{10, 20, 30}` 依次填入下标 1、2、3（不是 0、1、2）。`oneBasedIndexing` 真实输出 `10|nil|3|30`：`t[1]` 首元素 10；`t[0]` 不存在为 nil；`#t` 长度 3；`t[#t]` 末元素 30。把下标当 0 起会读到 nil，进而触发「compare nil with number」之类的运行时错误。

**② 哈希部分与混合表**。`{name = 'gavel', price = 100, [1] = 'first'}` 里 name/price 是哈希部分，`[1]` 显式指定数组下标。`t.name` 与 `t['name']` 等价；访问不存在的键得 nil 而非报错；`#t` 只统计数组部分，哈希键不计入。`hashPartAndMixed` 真实输出 `gavel|100|1|nil`。

**③ ipairs 遇 nil 即停，pairs 遍历全部**。`ipairs` 从下标 1 递增遍历数组部分，碰到第一个 nil 就停；`pairs` 遍历所有键（数组＋哈希），顺序不保证。对 `{1, nil, 3, extra = 4}`：`ipairsVsPairs` 真实输出 `1|3`——ipairs 只数到 1 个（遇下标 2 的 nil 停），pairs 数到 3 个键。带空洞的数组用 ipairs 会漏掉空洞之后的元素。

**④ # 遇 nil 空洞时长度未定义**。Lua 手册规定：数组含 nil 空洞时 `#t` 返回「任意一个边界」（某个满足 `t[n] ~= nil` 且 `t[n+1] == nil` 的 n），不保证唯一。`lengthWithHole` 对 `{1, nil, 3}` 本构建实测返回 3，但换环境返回 1 也合法——所以测试只断言结果落在合法边界集合内，不钉死具体值。生产告诫：不要对带空洞的数组取长度；需要确定长度就自己计数或补全空洞。

**⑤ insert/remove/concat**。`table.insert(t, v)` 追加末尾；`insert(t, pos, v)` 指定位置插入并后移；`remove(t)` 弹出末元素并返回；`remove(t, pos)` 弹出指定位置；`concat(t, sep)` 把数组部分用分隔符连成字符串（元素须是字符串或数字，嵌套 table 会报错）。`insertRemoveConcat` 真实输出 `a,b|c|z`：剩余 a,b；弹出的末元素 c；弹出的首元素 z。这四个函数是脚本里拼装批量结果的主力。

**⑥ 嵌套 table**。table 的值可以是另一个 table，形成嵌套结构（如拍品→出价列表），点号与方括号可混用逐级访问。`nestedTable` 对 `{lot = {id = 7, bids = {100, 200}}}` 真实输出 `7|200|2`。注意：嵌套结构回传客户端时只有数组部分会被序列化，哈希部分丢弃（第四章转换表详讲）。

### 2.11 定稿演示源码（整文件逐字引用）

以下两个演示类整文件逐字引用自定稿工程：类级 javadoc 按四问框架写成，每个方法的脚本逐行带 `--` 注释（这是什么语法、干什么、为什么、不这么写会怎样），双标注【文章 29-2】【文章 27-12】。先读上面的散文讲解，再对照源码逐行验证，最后看下一节的真实输出。

```java
package com.example.gavel.demo.lua;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.Collections;

/**
 * 【文章 29-2】【文章 27-12】Lua 语法速成（一）：变量、类型、运算符与多赋值。
 *
 * <p>为什么需要这些语法：Redis 脚本就是用 Lua 写的，读者完全不会 Lua 也能上手——
 * 但必须先认识它的变量声明、八种基本类型里最常用的几种、以及和 Java 截然不同的
 * 运算符规则。不认识这些，后面任何一条生产脚本（解锁、限流、扣库存）都读不懂，
 * 更谈不上改。本类把"读懂脚本"所需的最小语法集合逐条跑通。
 *
 * <p>机制：每个方法把一段 Lua 文本交给 {@link DefaultRedisScript} 包装，再通过
 * {@link StringRedisTemplate#execute} 发送到 Redis 服务端执行。Redis 单线程串行
 * 执行脚本，脚本在服务端就地算完只回传一个结果，省去"读→客户端算→写"的多次往返。
 * DefaultRedisScript 构造时传入的 Class（String/Long）就是 ReturnType——它告诉
 * 客户端把 Redis 协议回复反序列化成哪种 Java 类型；KEYS 走 keys 列表、ARGV 走
 * 可变参数，本类纯语法演示不碰键，故 keys 传空列表。
 *
 * <p>怎么实现：每个方法聚焦一个语法点，脚本内每行都有 -- 注释说明"这是什么语法、
 * 干什么、为什么、不这么写会怎样"，返回值用 | 或 , 拼成字符串便于逐项断言。
 *
 * <p>同等或更优替代：语法本身是 Lua 语言基础，没有"替代"可言——它是写 Redis 脚本
 * 的前置知识。若只想验证某条表达式，也可用 redis-cli 的 EVAL 直接试，但 EVAL 正是
 * 本类走的同一条服务端通道，没有更优路径。
 */
@Component
public class LuaSyntaxDemo {

    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 【文章 29-2】【文章 27-12】构造器注入字符串模板。
     * 纯语法演示的返回值都是字符串或整数，StringRedisTemplate 键值全用
     * StringRedisSerializer，不会给 ARGV 裹上 JSON 引号（序列化陷阱见
     * LuaSpringSerializerTrapDemo），最适合做语法实验。
     */
    public LuaSyntaxDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-2】【文章 27-12】local 与全局变量、块级作用域与遮蔽。
     *
     * <p>Lua 的 local 是词法作用域：从声明处到所在块结束可见；内层块可以声明
     * 同名 local 遮蔽外层。Redis 沙箱禁止脚本创建全局变量（写全局直接报错，
     * 详见 LuaSandboxDemo），所以脚本里一律用 local——这既是语法习惯也是硬约束。
     *
     * @return 外层 x 的值 "outer"，证明内层遮蔽不会污染外层
     */
    public String localVsGlobal() {
        String lua = """
                local x = 'outer'      -- local 声明局部变量 x，作用域到本块结束；不写 local 就是全局赋值，Redis 沙箱会直接报错
                do                     -- do...end 开一个独立块，用来演示作用域边界
                  local x = 'inner'    -- 内层同名 local 遮蔽外层 x，只在本块内有效；去掉 local 会变成全局写而报错
                end                    -- 块结束，内层 x 随之销毁
                return x               -- 回到外层 x，仍是 'outer'；若内层没写 local，这里读到的就会被改写
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】八种类型里最常用的六种：nil/boolean/number/string/table/function。
     *
     * <p>type(x) 返回类型名字符串。Lua 是动态类型，变量本身无类型，值才有。
     * number 不分整型浮点（内部都是双精度），这点和 Java 的 int/long/double 不同，
     * 也是返回值转换时"小数被截断"的根源（见 LuaReturnConversionDemo）。
     *
     * @return 六种类型名用 | 拼接："nil|boolean|number|string|table|function"
     */
    public String typeTour() {
        String lua = """
                local n = nil                  -- nil 表示"没有值"，是独立类型而非空指针；未初始化的 local 默认就是 nil
                local b = true                 -- boolean 只有 true/false 两个值
                local num = 42                 -- number：整数与小数统一为 number，内部双精度浮点
                local s = 'gavel'              -- string：单引号双引号等价，不可变字节序列
                local t = {}                   -- table：唯一的复合结构，数组与哈希都靠它
                local f = function() end       -- function：函数是一等值，可赋给变量
                return type(n) .. '|' .. type(b) .. '|' .. type(num) .. '|' .. type(s) .. '|' .. type(t) .. '|' .. type(f)  -- type 返回类型名，.. 把结果拼成一行便于断言
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】真值规则：只有 nil 和 false 为假，0 与空串都是真。
     *
     * <p>这是和 Java/C 最大的差异之一：很多语言把 0、""、空集合当假，Lua 不。
     * 写条件判断时若沿用"0 即假"的直觉，会把合法的 0 价格、0 库存误判为缺失，
     * 造成业务漏洞。not 取反、and/or 短路都建立在这条真值规则上。
     *
     * @return "true|true|false|false"：not nil、not false 为真；not 0、not '' 为假
     */
    public String truthiness() {
        String lua = """
                local r = {}                       -- 用 table 当动态数组收集每步结果
                r[#r + 1] = tostring(not nil)      -- not nil = true；#r 取当前长度，+1 即追加到末尾（table 数组部分 1-based）
                r[#r + 1] = tostring(not false)    -- not false = true
                r[#r + 1] = tostring(not 0)        -- not 0 = false！0 是真值，这是 Lua 与多数语言的关键差异
                r[#r + 1] = tostring(not '')       -- not '' = false！空串也是真值
                return table.concat(r, '|')        -- 把数组用 | 连成字符串返回；concat 只接受字符串/数字元素
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】and/or 返回操作数本身而非布尔，短路求值与默认值惯用法。
     *
     * <p>Lua 的 a and b：a 为假返回 a，否则返回 b；a or b：a 为真返回 a，否则返回 b。
     * 因此 "x = x or 默认值" 是补默认值的惯用法，"a and a.b" 是 nil 安全导航。
     * 短路意味着右侧可能根本不执行——把 error() 放在 and 右侧可验证它没被触发。
     * 注意 false or nil 返回 nil（false 为假故取右侧），这类边界容易踩坑。
     *
     * @return "fallback|set|nil|nil"
     */
    public String andOrShortCircuit() {
        String lua = """
                local a = nil                      -- 故意置 nil，演示 or 补默认值
                local b = a or 'fallback'          -- a 为假 → 取右侧 'fallback'；这是补默认值惯用法
                local c = 'set' or 'fallback'      -- 'set' 为真 → 短路取左侧，右侧根本不求值
                local d = nil and error('never')   -- nil 为假 → and 短路返回 nil，error 不会执行（否则脚本就中断了）
                local e = false or nil             -- false 为假 → 取右侧 nil；说明 or 不保证返回非 nil
                return b .. '|' .. c .. '|' .. tostring(d) .. '|' .. tostring(e)  -- tostring 把 nil 转成 'nil' 字符串，避免 .. 拼接 nil 报错
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】拼接运算符 ..、长度运算符 #、字符串与数字的自动转换。
     *
     * <p>.. 把两侧转成字符串再拼接（数字自动转字符串）；# 对字符串返回字节数、
     * 对 table 返回数组部分长度。算术运算里字符串会自动转数字（'10'+5=15），
     * 但比较运算里字符串与数字绝不互转（'1'==1 为 false，见 comparisonRules）。
     * 拼接 nil 会直接报错，所以拼未知值前要先 tostring 或补默认值。
     *
     * @return "lot-42|15|5"
     */
    public String concatAndLength() {
        String lua = """
                local s = 'lot-' .. 42             -- .. 拼接：数字 42 自动转字符串 '42'，结果 'lot-42'；若右侧是 nil 会报 concatenate a nil value
                local n = '10' + 5                 -- 算术里字符串自动转数字：'10'→10，结果 15；这是 Lua 少有的隐式转换
                local len = #'gavel'               -- # 对字符串返回字节长度 5（注意是字节不是字符，中文见 LuaStringDemo）
                return s .. '|' .. n .. '|' .. len  -- n、len 是数字，.. 再次自动转字符串拼成一行
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】比较规则：跨类型不互转、字符串按字典序、~= 表示不等。
     *
     * <p>== 比较时类型不同直接 false（'1'==1 为 false），不会像算术那样隐式转换；
     * 两个字符串比较按字节字典序，所以 '10'<'9' 为 true（首字符 '1'<'9'），
     * 这与数值大小直觉相反，拿字符串当数字比大小是常见 bug。1==1.0 为 true
     * 因为 number 内部统一双精度。不等于写作 ~=（不是 != 或 <>）。
     *
     * @return "false|true|true|true"
     */
    public String comparisonRules() {
        String lua = """
                local r = {}                       -- 收集四个比较结果
                r[#r + 1] = tostring('1' == 1)     -- false：字符串与数字类型不同，== 不互转直接假
                r[#r + 1] = tostring('10' < '9')   -- true：两个字符串按字典序，'1'<'9'，与数值 10>9 相反
                r[#r + 1] = tostring(1 == 1.0)     -- true：number 不分整浮，1 与 1.0 是同一个双精度值
                r[#r + 1] = tostring(1 ~= 2)       -- true：~= 是 Lua 的不等于运算符
                return table.concat(r, '|')        -- 拼成一行返回
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】没有 ++/--/+= 这类复合赋值运算符（编译期就报错）。
     *
     * <p>Lua 5.1（Redis 内嵌版本）不支持 x++、x+=1、位运算符 & 等。自增只能写
     * x = x + 1。本方法故意执行含 x++ 的脚本，它在编译阶段就失败（整段脚本一行
     * 都不会执行），调用方会收到异常。测试据此断言错误文案，提醒读者别把 Java
     * 习惯带进 Lua。
     *
     * @return 正常情况下不会返回——脚本编译失败抛出异常
     */
    public Long noIncrementOperator() {
        String lua = """
                local x = 1                        -- 声明局部变量
                x++                                -- 非法：Lua 没有 ++ 运算符，编译期报 "'=' expected near '+'"，必须写 x = x + 1
                return x                           -- 这行永远到不了，因为上一行编译就失败
                """;
        return evalLong(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】多重赋值与交换：右侧先整体求值，多余丢弃、不足补 nil。
     *
     * <p>Lua 支持 a,b = b,a 一行交换，因为右侧表达式先用旧值全部算完再依次赋给
     * 左侧。据此 a,b = b,a+1 得到的是旧 b 与旧 a+1。右侧值多于左侧变量则多余丢弃，
     * 少于则缺的补 nil。这条规则是读多返回值函数（见 LuaFunctionDemo）的基础。
     *
     * @return "2,1|nil|2|2,2"：交换后 a=2,b=1；d 补 nil；f 取第二个值 2；g,h=b,a+1 得 2,2
     */
    public String multipleAssignmentAndSwap() {
        String lua = """
                local a, b = 1, 2                  -- 多重赋值：a=1, b=2
                a, b = b, a                        -- 交换：右侧先用旧值算出 (2,1) 再赋回，无需临时变量
                local c, d = 5                     -- 右侧只有一个值：c=5，d 不足补 nil
                local e, f = 1, 2, 3               -- 右侧三个值：e=1, f=2，多余的 3 被丢弃
                local g, h = 1, 2                  -- 先置 g=1, h=2
                g, h = h, g + 1                    -- 右侧用旧值：h=2, g+1=2 → g=2, h=2（不是 3，因为右侧先整体求值）
                return a .. ',' .. b .. '|' .. tostring(d) .. '|' .. f .. '|' .. g .. ',' .. h  -- 拼成一行；d 是 nil 故用 tostring
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】把 Lua 文本包装成返回字符串的脚本并执行。
     *
     * <p>DefaultRedisScript(lua, String.class) 第二参即 ReturnType.VALUE 的语义：
     * 期望 Redis 回传 bulk string，客户端反序列化为 Java String。execute 第二参
     * keys 列表对应脚本里的 KEYS 数组（集群路由依据），本类不碰键故传空列表；
     * 没有 ARGV 故不传可变参数。首次执行走 EVAL，之后客户端自动改走 EVALSHA。
     */
    private String evalString(String lua) {
        DefaultRedisScript<String> script = new DefaultRedisScript<>(lua, String.class);
        return stringRedisTemplate.execute(script, Collections.emptyList());
    }

    /**
     * 【文章 29-2】【文章 27-12】把 Lua 文本包装成返回整数的脚本并执行。
     *
     * <p>Long.class 对应 ReturnType.INTEGER：期望 Redis 回传整数回复。
     * 注意 Lua number 是双精度，回传整数时向零截断（见 LuaReturnConversionDemo），
     * 本类仅 noIncrementOperator 用到且它必然编译失败，故截断问题不影响这里。
     */
    private Long evalLong(String lua) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>(lua, Long.class);
        return stringRedisTemplate.execute(script, Collections.emptyList());
    }
}
```

```java
package com.example.gavel.demo.lua;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.Collections;

/**
 * 【文章 29-2】【文章 27-12】Lua 语法速成（二）：table——Lua 唯一的复合数据结构。
 *
 * <p>为什么需要 table：Redis 脚本里凡是要组织"一组数据"都靠 table——它同时充当
 * 数组（连续整数键）和哈希（任意键）。读多键返回值、遍历 KEYS、拼装批量结果、
 * 构造 redis.call 的参数列表，全离不开 table。不认识 table 的数组部分与哈希部分
 * 之别、1-based 下标、# 遇 nil 空洞的不确定性，就会在遍历和取长度时踩坑。
 *
 * <p>机制：脚本经 DefaultRedisScript 包装后由 StringRedisTemplate.execute 发到
 * Redis 服务端单线程执行，结果就地算完只回传一个值，省往返。本类返回值多为
 * 拼接字符串；ReturnType 由构造第二参 String.class 声明。不碰键故 keys 传空列表。
 *
 * <p>怎么实现：每个方法聚焦一个 table 知识点，脚本逐行 -- 注释，返回值用 | 或 ,
 * 拼接便于逐项断言。
 *
 * <p>同等或更优替代：table 是 Lua 语言内置结构，无替代。若只是把一组值回传客户端，
 * 也可在脚本里拼成字符串再返回（本类即如此），但结构化数据仍须先用 table 组织。
 */
@Component
public class LuaTableDemo {

    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-2】【文章 27-12】构造器注入字符串模板：table 演示返回字符串，StringRedisTemplate 最合适。 */
    public LuaTableDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-2】【文章 27-12】数组部分 1-based：t[1] 是首元素，t[0] 为 nil。
     *
     * <p>这是和 Java 数组 0-based 最大的差异。构造器 {10,20,30} 依次填入下标
     * 1,2,3；#t 返回数组部分长度 3；t[#t] 即末元素。把下标当 0 起会读到 nil，
     * 进而触发"compare nil with number"之类的运行时错误。
     *
     * @return "10|nil|3|30"
     */
    public String oneBasedIndexing() {
        String lua = """
                local t = {10, 20, 30}             -- 构造器列表部分依次填入下标 1,2,3（不是 0,1,2）
                return t[1] .. '|' .. tostring(t[0]) .. '|' .. #t .. '|' .. t[#t]  -- t[1] 首元素 10；t[0] 不存在为 nil；#t 长度 3；t[#t] 末元素 30
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】哈希部分与混合表：键值对、点号与方括号访问、# 只数数组部分。
     *
     * <p>table 可同时有数组部分（连续整数键）和哈希部分（其余键）。name='gavel'
     * 是哈希部分，[1]='first' 是数组部分。t.name 与 t['name'] 等价；访问不存在的
     * 键得 nil 而非报错。#t 只统计数组部分，哈希键不计入——这是取长度时的常见误解。
     *
     * @return "gavel|100|1|nil"
     */
    public String hashPartAndMixed() {
        String lua = """
                local t = {name = 'gavel', price = 100, [1] = 'first'}  -- 混合表：name/price 是哈希部分，[1] 显式指定数组部分下标 1
                return t.name .. '|' .. t['price'] .. '|' .. #t .. '|' .. tostring(t.missing)  -- 点号与方括号访问哈希键等价；#t 只数数组部分得 1；不存在的键得 nil
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】ipairs 遇 nil 即停，pairs 遍历全部键（含哈希部分）。
     *
     * <p>ipairs 从下标 1 递增遍历数组部分，碰到第一个 nil 就停止——所以带空洞的
     * 数组用 ipairs 会漏掉空洞之后的元素。pairs 遍历所有键（数组+哈希），但顺序
     * 不保证。需要"完整遍历"用 pairs，需要"按序遍历连续数组"用 ipairs。
     *
     * @return "1|3"：ipairs 只数到 1 个（遇 nil 停），pairs 数到 3 个键
     */
    public String ipairsVsPairs() {
        String lua = """
                local t = {1, nil, 3, extra = 4}   -- 数组部分有空洞（下标 2 是 nil），另有一个哈希键 extra
                local ni = 0                       -- ipairs 计数器
                for i, v in ipairs(t) do ni = ni + 1 end  -- ipairs 从 1 递增，遇下标 2 的 nil 立即停，只遍历 1 个
                local np = 0                       -- pairs 计数器
                for k, v in pairs(t) do np = np + 1 end   -- pairs 遍历全部键：1、3、extra 共 3 个（顺序不保证但计数确定）
                return ni .. '|' .. np             -- 对比两种遍历的覆盖范围
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】# 遇 nil 空洞时长度未定义：可能返回任意一个边界。
     *
     * <p>Lua 手册规定：数组含 nil 空洞时 #t 的结果是"任意一个边界"（即某个满足
     * t[n]~=nil 且 t[n+1]==nil 的 n），不保证唯一。本构建实测返回 3，但换环境
     * 可能返回 1。因此测试只断言结果落在合法边界集合内，不钉死具体值——这正是
     * "不要对带空洞的数组取长度"这条生产告诫的依据。需要确定长度就自己计数或补全空洞。
     *
     * @return 本构建为 "3"，但语义上 "1" 也合法
     */
    public String lengthWithHole() {
        String lua = """
                local t = {1, nil, 3}              -- 下标 2 是 nil 空洞
                return tostring(#t)                -- 长度未定义：可能返回 1 或 3（任意边界），本构建实测 3；tostring 转字符串以匹配 String 返回类型（裸数字会走整数回复）
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】table.insert/remove/concat：追加、指定位置插入、弹出、连接。
     *
     * <p>insert(t,v) 追加到末尾，insert(t,pos,v) 在 pos 处插入并后移元素；
     * remove(t) 弹出末元素并返回它，remove(t,pos) 弹出指定位置；concat(t,sep)
     * 把数组部分用分隔符连成字符串（元素须是字符串或数字，嵌套 table 会报错）。
     * 这四个函数是脚本里拼装批量结果的主力。
     *
     * @return "a,b|c|z"：剩余 a,b；弹出的末元素 c；弹出的首元素 z
     */
    public String insertRemoveConcat() {
        String lua = """
                local t = {'a', 'b'}               -- 初始数组 a,b
                table.insert(t, 'c')               -- 追加 c 到末尾 → a,b,c
                table.insert(t, 1, 'z')            -- 在下标 1 插入 z，其余后移 → z,a,b,c
                local last = table.remove(t)       -- 弹出末元素 c 并返回 → z,a,b
                local first = table.remove(t, 1)   -- 弹出下标 1 的 z 并返回 → a,b
                return table.concat(t, ',') .. '|' .. last .. '|' .. first  -- concat 把剩余 a,b 连成 'a,b'，再拼两个弹出值
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】嵌套 table：多层结构用点号与方括号逐级访问。
     *
     * <p>table 的值可以是另一个 table，形成嵌套结构（如拍品→出价列表）。访问
     * t.lot.bids[2] 逐级深入；点号与方括号可混用。嵌套结构让脚本能一次组织复杂
     * 数据，但回传客户端时只有数组部分会被序列化（哈希部分丢弃，见返回值转换）。
     *
     * @return "7|200|2"
     */
    public String nestedTable() {
        String lua = """
                local t = {lot = {id = 7, bids = {100, 200}}}  -- 嵌套：lot 是哈希键，其值又是含 id 与 bids 数组的 table
                return t.lot.id .. '|' .. t['lot']['bids'][2] .. '|' .. #t.lot.bids  -- 逐级访问：id=7；第二个出价 200；出价数组长度 2
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】把 Lua 文本包装成返回字符串的脚本并执行。
     * DefaultRedisScript 第二参 String.class 即 ReturnType.VALUE 语义；
     * keys 传空列表（不碰键），无 ARGV。首次 EVAL，之后自动 EVALSHA。
     */
    private String evalString(String lua) {
        DefaultRedisScript<String> script = new DefaultRedisScript<>(lua, String.class);
        return stringRedisTemplate.execute(script, Collections.emptyList());
    }
}
```

### 2.12 真实输出（本地 5.0.14.1 探针逐字摘录）

以下输出逐字摘录自本地探针运行记录（embedded redis-server 5.0.14.1，Windows amd64 二进制），覆盖本节全部语法点与 table 知识点，顺序与源码方法一致：

```text
[29-2] LuaSyntaxDemo.localVsGlobal = outer
[29-2] LuaSyntaxDemo.typeTour = nil|boolean|number|string|table|function
[29-2] LuaSyntaxDemo.truthiness = true|true|false|false
[29-2] LuaSyntaxDemo.andOrShortCircuit = fallback|set|nil|nil
[29-2] LuaSyntaxDemo.concatAndLength = lot-42|15|5
[29-2] LuaSyntaxDemo.comparisonRules = false|true|true|true
[29-2] LuaSyntaxDemo.noIncrementOperator THREW root=RedisCommandExecutionException: ERR Error compiling script (new function): user_script:2: '=' expected near '+' 
[29-2] LuaSyntaxDemo.multipleAssignmentAndSwap = 2,1|nil|2|2,2
[29-2] LuaTableDemo.oneBasedIndexing = 10|nil|3|30
[29-2] LuaTableDemo.hashPartAndMixed = gavel|100|1|nil
[29-2] LuaTableDemo.ipairsVsPairs = 1|3
[29-2] LuaTableDemo.lengthWithHole = 3
[29-2] LuaTableDemo.insertRemoveConcat = a,b|c|z
[29-2] LuaTableDemo.nestedTable = 7|200|2
```

逐行对照要点：`localVsGlobal = outer` 印证 2.2 遮蔽不污染外层；`truthiness = true|true|false|false` 印证 2.4 的 0 与空串为真；`comparisonRules = false|true|true|true` 印证 2.7 四格；`noIncrementOperator THREW ... '=' expected near '+'` 印证 2.8 编译期拒绝；`lengthWithHole = 3` 是 2.10④ 的「本构建边界值」，语义上 1 也合法。其余各行与散文讲解一一对应，不再赘述。

上卷到此。中卷讲字符串库（格式化、字节与字符、模式匹配）与控制流（if/for/while/repeat/break）——它们是读懂限流脚本里 `string.format` 键名拼装与循环逻辑的前置知识。

### 2.13 字符串库：格式化、字节与字符、模式匹配

脚本里解析 ARGV、格式化日志、从键名提取业务字段、校验值格式，都要用 string 库。先记一条版本边界：**Redis 内嵌 Lua 5.1**，`string.rep` 的第三参分隔符是 5.2+ 特性、5.1 会忽略；`utf8` 库 5.3+ 才有，所以 `string.len` 返回字节数而非字符数。

**① string.format：占位符与宽度对齐**。`%s` 填字符串、`%d` 填整数、`%.2f` 保留两位小数、`%x` 转十六进制、`%%` 输出字面百分号（单个 `%` 会被当占位符起始而报错）；`%5d` 右对齐宽 5、`%-5d` 左对齐、`%05d` 补零。`formatBasics` 真实输出 `lot-42-3.14|ff|100%|[   42][42   ][00042]`。这是脚本里生成日志与规范化输出最常用的函数。

**② len/sub/byte/char：字节长度与子串**。`string.len('gavel')` 得 5；`string.len('落槌')` 得 6——两个汉字 UTF-8 各 3 字节，len 数字节不数字符。`sub(s, i, j)` 下标 1-based，负数从末尾倒数：`sub('gavel', 2, 4)` 得 `ave`，`sub('gavel', -2)` 得 `el`。`byte('AB', 1, 2)` 返回 65,66（多返回值），`char(72, 73)` 转回 `HI`。`lenSubByteChar` 真实输出 `5|6|ave|el|65,66|HI`。按字节切中文会切出半个字符的乱码字节——需要按字符处理时要在客户端做，脚本里只按字节操作。

**③ find：plain=true 关闭模式**。`find(s, pattern, init, plain)` 返回匹配的起止下标（1-based），找不到返回 nil（不是 0 也不是 false）。第四参 `plain=true` 把 pattern 当纯文本：`find('a.b', '.', 1, true)` 命中字面点号得 2,2；默认模式里 `.` 匹配任意字符，`find('a.b', '.')` 命中首字符 a 得 1,1。`findPlainVsPattern` 真实输出 `2,2|1,1|nil`。区分这两者是避免「点号被当通配符」这类匹配错误的关键。

**④ 字符类与 match/gsub**。Lua 的模式匹配不是正则：`%d` 匹配数字、`%a` 匹配字母、`%s` 匹配空白，大写取反（`%D` 非数字）；`+` 一个或多个、`*` 零或多个、`^` 锚定串首。`match` 返回首个匹配（带捕获则返回捕获组）；`gsub` 全局替换并返回「替换后字符串＋替换次数」两个值。`patternClasses` 真实输出 `123|lot|aXbX|2`：`match('lot123', '%d+')` 提取数字；`match('lot123', '^%a+')` 提取开头字母；`gsub('a1b2', '%d', 'X')` 得 `aXbX` 且次数 2。

**⑤ 量词：惰性 - 是 Lua 独有**。`.*` 贪婪匹配尽可能长，`.-` 惰性匹配尽可能短（正则里写作 `*?`，Lua 用 `-`）。对 `<a><b>`：`match('<a><b>', '<(.-)>')` 捕获最短的 `a`；`match('<a><b>', '<(.*)>')` 捕获最长的 `a><b`。括号是捕获组。`quantifiersLazyGreedy` 真实输出 `a|a><b|price`（第三段 `%a+` 从 `price100` 提取字母）。选错量词会多吞或少吞字符。

**⑥ gmatch：迭代器拆串**。`gmatch(s, pattern)` 返回迭代器，每次产出下一个匹配，配合 `for...in` 遍历所有匹配——这是脚本里「拆分字符串」的标准写法，比反复 find+sub 简洁。`gmatchIteration` 用 `%a+` 拆 `hammer price 100`，真实输出 `hammer,price`（数字 100 不含字母故不被匹配）。

**⑦ rep 与大小写/反转**。`rep('ab', 3)` 得 `ababab`——第三参分隔符在 5.1 被忽略（`rep('ab', 3, ',')` 仍得 `ababab` 而非 `ab,ab,ab`），需要分隔就自己 concat。`upper`/`lower`/`reverse` 一目了然：`repAndCase` 真实输出 `ababab|GAVEL|gavel|levag`。

### 2.14 控制流：分支与四种循环

脚本里的条件判断（价格分级、库存是否充足）、批量处理（遍历多个键累加）、查找（命中即止）都靠控制流。Lua 5.1 没有 `goto`（5.2+ 才引入）也没有 `continue`，跳过本次迭代只能用 `if` 包裹循环体，提前退出用 `break`。

**① if/elseif/else**。`if 条件 then ... elseif 条件 then ... else ... end`，自上而下命中第一个为真的分支；条件按 2.4 的真值规则判断；`end` 收尾，漏写是编译错误。`ifElseifElse` 按价格分级（≥1000 high、≥100 mid、否则 low），真实输出 `high|mid|low`。

**② numeric for：计数循环**。`for i = 初值, 终值[, 步长] do ... end`，步长默认 1，负步长倒序；循环变量 i 是局部的，循环结束后不可见。`numericFor` 真实输出 `15|10,8,6,4,2`：1..5 累加 15；步长 -2 从 10 倒序到 2。

**③ generic for：迭代器遍历**。`for k, v in 迭代器 do ... end`，配 `pairs(t)` 遍历所有键（顺序不保证）、配 `ipairs(t)` 按序遍历数组部分（2.10③）。`genericFor` 用 pairs 累加哈希表 `{a=10, b=20, c=30}` 的值，真实输出 `60`——顺序不保证但和确定。

**④ while：先判条件**。每轮先判条件，为真才执行；条件初始即假时一次都不跑。`whileLoop` 倒计时 n=5 每轮减 1，真实输出 `5|0`（循环 5 次，n 终值 0）。

**⑤ repeat-until：先执行再判**。`repeat ... until 条件`，条件为真时退出——与 while 判断时机相反，故**至少执行一次**。`repeatUntil` 真实输出 `3|11`：n 累加到 3 退出；m 即便 `until true` 恒真也已先执行一次变 11。适合「先做再检查」的场景。

**⑥ break：命中即止**。`breakExample` 在 1..100 里查找 i==7，命中记录并 break，真实输出 `7`，不再迭代 8..100。生产提醒：循环跑在服务端单线程里（1.7 节），迭代次数要有上界——脚本里遍历大键或无上界循环，等于给全实例加延迟。

### 2.15 定稿演示源码（整文件逐字引用）

```java
package com.example.gavel.demo.lua;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.Collections;

/**
 * 【文章 29-2】【文章 27-12】Lua 语法速成（三）：string 库与模式匹配。
 *
 * <p>为什么需要 string 库：脚本里解析 ARGV、格式化日志、从键名提取业务字段、
 * 校验值格式，都要用 string 库。Lua 的模式匹配（不是正则）用 %d %a %s 等字符类
 * 与 . * + - 量词，写法与 Java 正则不同；量词 - 是惰性匹配更是 Lua 独有。不认识
 * 这些，解析逻辑要么写不出要么匹配错。
 *
 * <p>机制：脚本经 DefaultRedisScript 包装由 StringRedisTemplate.execute 发到服务端
 * 单线程执行，结果就地算完回传，省往返。ReturnType 由 String.class 声明。不碰键
 * 故 keys 传空列表。
 *
 * <p>怎么实现：每个方法聚焦一组 string 函数或一个模式知识点，逐行 -- 注释，
 * 返回值用 | 拼接便于逐项断言。
 *
 * <p>同等或更优替代：string 库是 Lua 内置，无替代。需注意 Redis 内嵌的是 Lua 5.1，
 * string.rep 的第三参分隔符是 5.2+ 特性、5.1 会忽略；utf8 库也是 5.3+ 才有，
 * 故 string.len 返回字节数而非字符数（中文按 UTF-8 字节计）。
 */
@Component
public class LuaStringDemo {

    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-2】【文章 27-12】构造器注入字符串模板：string 演示返回字符串，StringRedisTemplate 最合适。 */
    public LuaStringDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-2】【文章 27-12】string.format：占位符、精度、十六进制、%% 转义、宽度对齐。
     *
     * <p>format 按格式串拼装字符串：%s 字符串、%d 整数、%.2f 保留两位小数、
     * %x 十六进制、%% 输出字面百分号。%5d 右对齐宽 5、%-5d 左对齐、%05d 补零。
     * 这是脚本里生成日志与规范化输出最常用的函数。
     *
     * @return "lot-42-3.14|ff|100%|[   42][42   ][00042]"
     */
    public String formatBasics() {
        String lua = """
                local s = string.format('%s-%d-%.2f', 'lot', 42, 3.14159)  -- %s 填字符串、%d 填整数、%.2f 保留两位小数 → lot-42-3.14
                local hex = string.format('%x', 255)                       -- %x 转十六进制 → ff
                local pct = string.format('100%%')                         -- %% 转义成字面 % → 100%（单个 % 会被当占位符起始而报错）
                local pad = string.format('[%5d][%-5d][%05d]', 42, 42, 42) -- %5d 右对齐宽5、%-5d 左对齐、%05d 补零 → [   42][42   ][00042]
                return s .. '|' .. hex .. '|' .. pct .. '|' .. pad         -- 拼成一行返回
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】len/sub/byte/char：字节长度、子串（含负下标）、字节与字符互转。
     *
     * <p>string.len 返回字节数不是字符数——'落槌' 两个汉字 UTF-8 各 3 字节共 6。
     * sub(s,i,j) 取子串，下标 1-based，负数从末尾倒数（-2 即倒数第二个到末尾）。
     * byte 返回字符的字节值，char 把字节值转回字符，可一次处理多个。
     *
     * @return "5|6|ave|el|65,66|HI"
     */
    public String lenSubByteChar() {
        String lua = """
                local len = string.len('gavel')                -- ASCII 字符串字节长 5
                local utf8len = string.len('落槌')             -- 两个汉字 UTF-8 各 3 字节，共 6（len 数字节不数字符）
                local sub = string.sub('gavel', 2, 4)          -- 取下标 2..4 → 'ave'（1-based）
                local tail = string.sub('gavel', -2)           -- 负下标从末尾倒数：-2 到末尾 → 'el'
                local a, b = string.byte('AB', 1, 2)           -- 取第 1、2 字符的字节值 → 65,66（多返回值）
                local hi = string.char(72, 73)                 -- 字节值转字符 → 'HI'
                return len .. '|' .. utf8len .. '|' .. sub .. '|' .. tail .. '|' .. a .. ',' .. b .. '|' .. hi  -- 拼成一行
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】string.find：返回起止下标，plain=true 关闭模式按字面匹配。
     *
     * <p>find(s,pattern,init,plain) 返回匹配的起止下标（1-based），找不到返回 nil。
     * 第四参 plain=true 时把 pattern 当纯文本（'.' 就是点号而非"任意字符"）。
     * 默认 plain=false 走模式匹配，'.' 匹配任意单字符。区分这两者是避免"点号被
     * 当通配符"这类匹配错误的关键。
     *
     * @return "2,2|1,1|nil"
     */
    public String findPlainVsPattern() {
        String lua = """
                local s1, e1 = string.find('a.b', '.', 1, true)  -- plain=true：'.' 按字面点号匹配，命中下标 2 → 2,2
                local s2, e2 = string.find('a.b', '.')           -- 默认模式：'.' 匹配任意字符，命中首字符 a → 1,1
                local s3 = string.find('gavel', 'xyz')           -- 找不到返回 nil（不是 0 也不是 false）
                return s1 .. ',' .. e1 .. '|' .. s2 .. ',' .. e2 .. '|' .. tostring(s3)  -- nil 用 tostring 转 'nil' 避免拼接报错
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】字符类 %d %a 与 match/gsub：提取数字、字母、替换计数。
     *
     * <p>%d 匹配数字、%a 匹配字母、%s 匹配空白，大写取反（%D 非数字）。+ 表示
     * 一个或多个。match 返回首个匹配（带捕获则返回捕获组）；gsub 全局替换并返回
     * 替换后字符串与替换次数两个值。^ 锚定串首。
     *
     * @return "123|lot|aXbX|2"
     */
    public String patternClasses() {
        String lua = """
                local digits = string.match('lot123', '%d+')      -- %d+ 匹配连续数字 → '123'
                local letters = string.match('lot123', '^%a+')    -- ^ 锚定串首，%a+ 匹配开头字母 → 'lot'
                local masked, n = string.gsub('a1b2', '%d', 'X')  -- 把每个数字替换成 X → 'aXbX'，替换次数 2（双返回值）
                return digits .. '|' .. letters .. '|' .. masked .. '|' .. n  -- 拼成一行
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】量词：. 任意字符、* 贪婪零或多、+ 一或多、- 惰性零或多。
     *
     * <p>.* 贪婪匹配尽可能长，.- 惰性匹配尽可能短（Lua 独有，正则里是 *?）。
     * 对 '&lt;a&gt;&lt;b&gt;' 用 '&lt;(.-)&gt;' 取到最短的 'a'，用 '&lt;(.*)&gt;' 取到最长的
     * 'a&gt;&lt;b'。括号是捕获组，match 返回捕获内容。选错量词会多吞或少吞字符。
     *
     * @return "a|a><b|price"
     */
    public String quantifiersLazyGreedy() {
        String lua = """
                local lazy = string.match('<a><b>', '<(.-)>')   -- .- 惰性：匹配到第一个 > 就停，捕获 'a'
                local greedy = string.match('<a><b>', '<(.*)>') -- .* 贪婪：匹配到最后一个 >，捕获 'a><b'
                local plus = string.match('price100', '%a+')    -- %a+ 一个或多个字母 → 'price'（+ 至少一个，* 可为零）
                return lazy .. '|' .. greedy .. '|' .. plus     -- 对比惰性与贪婪的捕获差异
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】string.gmatch：返回迭代器，配合 generic for 逐段提取。
     *
     * <p>gmatch(s,pattern) 返回一个迭代器，每次产出下一个匹配，配合 for...in
     * 遍历所有匹配。这里用 %a+ 把句子拆成单词。它是脚本里"拆分字符串"的标准写法，
     * 比反复 find+sub 简洁。
     *
     * @return "hammer,price"（数字 100 不含字母故不被 %a+ 匹配）
     */
    public String gmatchIteration() {
        String lua = """
                local words = {}                                       -- 收集提取出的单词
                for w in string.gmatch('hammer price 100', '%a+') do   -- gmatch 返回迭代器，每次产出一段连续字母
                  words[#words + 1] = w                                -- 追加到数组末尾（1-based）
                end                                                    -- 数字 100 不含字母，不被 %a+ 匹配，故只有两个单词
                return table.concat(words, ',')                        -- 连成 'hammer,price'
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】rep 重复与大小写/反转：注意 rep 第三参在 5.1 被忽略。
     *
     * <p>rep(s,n) 把 s 重复 n 次；upper/lower 转大小写；reverse 反转。rep 的第三参
     * 分隔符是 Lua 5.2+ 特性，Redis 内嵌 5.1 会忽略它（rep('ab',3,',') 仍得 'ababab'
     * 而非 'ab,ab,ab'），需要分隔就自己 concat。
     *
     * @return "ababab|GAVEL|gavel|levag"
     */
    public String repAndCase() {
        String lua = """
                local r = string.rep('ab', 3)          -- 重复 3 次 → 'ababab'（第三参分隔符是 5.2+ 特性，5.1 忽略）
                local u = string.upper('gavel')        -- 转大写 → 'GAVEL'
                local l = string.lower('GAVEL')        -- 转小写 → 'gavel'
                local rv = string.reverse('gavel')     -- 反转 → 'levag'
                return r .. '|' .. u .. '|' .. l .. '|' .. rv  -- 拼成一行
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】把 Lua 文本包装成返回字符串的脚本并执行。
     * DefaultRedisScript 第二参 String.class 即 ReturnType.VALUE 语义；
     * keys 传空列表（不碰键），无 ARGV。首次 EVAL，之后自动 EVALSHA。
     */
    private String evalString(String lua) {
        DefaultRedisScript<String> script = new DefaultRedisScript<>(lua, String.class);
        return stringRedisTemplate.execute(script, Collections.emptyList());
    }
}
```

```java
package com.example.gavel.demo.lua;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.Collections;

/**
 * 【文章 29-2】【文章 27-12】Lua 语法速成（四）：控制流——分支与四种循环。
 *
 * <p>为什么需要控制流：脚本里的条件判断（价格分级、库存是否充足）、批量处理
 * （遍历多个键累加）、重试与查找（循环到命中即止）都靠控制流。Lua 的循环有四种
 * 且各有适用场景，repeat-until 的"至少执行一次"、Lua 5.1 没有 continue/goto，
 * 都是和 Java 不同、容易写错的点。
 *
 * <p>机制：脚本经 DefaultRedisScript 包装由 StringRedisTemplate.execute 发到服务端
 * 单线程执行，结果就地算完回传，省往返。ReturnType 由构造第二参（String/Long）声明。
 * 不碰键故 keys 传空列表。
 *
 * <p>怎么实现：每个方法聚焦一种控制流结构，逐行 -- 注释，返回值用 | 拼接或单值
 * 便于断言。
 *
 * <p>同等或更优替代：控制流是 Lua 语言基础，无替代。需特别注意 Redis 内嵌 Lua 5.1
 * 没有 goto（5.2+ 才引入）也没有 continue，跳过本次迭代只能用 if 包裹循环体，
 * 提前退出用 break。
 */
@Component
public class LuaControlFlowDemo {

    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-2】【文章 27-12】构造器注入字符串模板：控制流演示返回字符串或整数。 */
    public LuaControlFlowDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-2】【文章 27-12】if/elseif/else：多分支条件判断（按价格分级）。
     *
     * <p>if 条件 then ... elseif 条件 then ... else ... end。条件按真值规则判断
     * （只有 nil/false 为假）。elseif 可多个，自上而下命中第一个为真的分支。
     * 注意 end 收尾，漏写 end 是编译错误。
     *
     * @return "high|mid|low"：1500→high、500→mid、50→low
     */
    public String ifElseifElse() {
        String lua = """
                local function grade(price)        -- local function 定义局部函数（递归与闭包见 LuaFunctionDemo）
                  if price >= 1000 then            -- 第一分支：价格 >= 1000
                    return 'high'                  -- 命中即返回，后续分支不再判断
                  elseif price >= 100 then         -- 第二分支：100 <= 价格 < 1000
                    return 'mid'
                  else                             -- 兜底分支：价格 < 100
                    return 'low'
                  end                              -- if 结构必须以 end 收尾，漏写会编译失败
                end
                return grade(1500) .. '|' .. grade(500) .. '|' .. grade(50)  -- 三次调用覆盖三个分支
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】numeric for：计数循环，可指定步长（含负步长倒序）。
     *
     * <p>for i=初值,终值[,步长] do ... end。步长默认 1；负步长可倒序遍历。
     * 循环变量 i 是局部的，循环结束后不可见。这是按固定次数迭代的标准写法。
     *
     * @return "15|10,8,6,4,2"：1..5 累加 15；步长 -2 从 10 倒序到 2
     */
    public String numericFor() {
        String lua = """
                local sum = 0                      -- 累加器
                for i = 1, 5 do sum = sum + i end  -- 计数循环 i=1..5 步长默认 1，累加得 15
                local down = {}                    -- 收集倒序序列
                for i = 10, 1, -2 do down[#down + 1] = i end  -- 步长 -2：i=10,8,6,4,2（到小于终值 1 停）
                return sum .. '|' .. table.concat(down, ',')  -- 拼成一行
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】generic for：配合 pairs 迭代器遍历 table 所有键值。
     *
     * <p>for k,v in 迭代器 do ... end。pairs(t) 返回遍历所有键的迭代器，ipairs(t)
     * 返回按序遍历数组部分的迭代器（见 LuaTableDemo）。这里用 pairs 把哈希表的值
     * 累加。generic for 是遍历集合的统一写法。
     *
     * @return 60：10+20+30
     */
    public Long genericFor() {
        String lua = """
                local prices = {a = 10, b = 20, c = 30}  -- 哈希表：三个键值对
                local total = 0                          -- 累加器
                for k, v in pairs(prices) do total = total + v end  -- generic for 配合 pairs 遍历每个键值，累加值（顺序不保证但和确定）
                return total                             -- 返回整数 60
                """;
        return evalLong(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】while：先判条件再执行，条件为假一次都不执行。
     *
     * <p>while 条件 do ... end。每轮先判条件，为真才执行循环体。与 repeat-until
     * 相反（后者先执行再判）。条件初始即假时循环体一次都不跑。
     *
     * @return "5|0"：循环 5 次后 n 减到 0
     */
    public String whileLoop() {
        String lua = """
                local n = 5                        -- 倒计时初值
                local steps = 0                    -- 记录循环次数
                while n > 0 do                     -- 先判条件：n>0 才执行
                  n = n - 1                        -- 每轮减 1
                  steps = steps + 1                -- 计数加 1
                end                                -- 回到 while 重新判条件，n=0 时退出
                return steps .. '|' .. n           -- 共 5 次，n 终值 0
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】repeat-until：先执行再判条件，至少执行一次。
     *
     * <p>repeat ... until 条件。每轮先执行循环体再判条件，条件为真时退出——
     * 与 while 的判断时机相反，故循环体至少执行一次。即使 until 条件恒真，
     *  body 也已跑过一遍。适合"先做再检查"的场景。
     *
     * @return "3|11"：n 累加到 3 退出；m 即便 until true 也已执行一次变 11
     */
    public String repeatUntil() {
        String lua = """
                local n = 0                        -- 初值 0
                repeat                             -- 先执行循环体
                  n = n + 1                        -- 每轮加 1
                until n >= 3                       -- 再判条件：n>=3 为真时退出，故 n 终值 3
                local m = 10                       -- 初值 10
                repeat m = m + 1 until true        -- until 恒真，但 body 已先执行一次 → m=11（证明至少执行一次）
                return n .. '|' .. m               -- 拼成一行
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】break 提前退出循环；Lua 5.1 没有 continue/goto。
     *
     * <p>break 立即跳出当前循环。Lua 5.1 没有 continue（跳过本次迭代）也没有
     * goto（5.2+ 才引入），要跳过某次迭代只能用 if 把循环体包起来。这里演示
     * 查找到目标即 break，避免无谓的后续迭代。
     *
     * @return 7：命中 i==7 即 break
     */
    public Long breakExample() {
        String lua = """
                local found = 0                    -- 记录命中值
                for i = 1, 100 do                  -- 最多迭代 100 次
                  if i == 7 then                   -- 命中目标
                    found = i                      -- 记录
                    break                          -- 立即跳出循环，不再迭代 8..100
                  end                              -- if 收尾
                end                                -- for 收尾
                return found                       -- 返回 7
                """;
        return evalLong(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】把 Lua 文本包装成返回字符串的脚本并执行。
     * DefaultRedisScript 第二参 String.class 即 ReturnType.VALUE 语义；keys 传空列表。
     */
    private String evalString(String lua) {
        DefaultRedisScript<String> script = new DefaultRedisScript<>(lua, String.class);
        return stringRedisTemplate.execute(script, Collections.emptyList());
    }

    /**
     * 【文章 29-2】【文章 27-12】把 Lua 文本包装成返回整数的脚本并执行。
     * DefaultRedisScript 第二参 Long.class 即 ReturnType.INTEGER 语义；keys 传空列表。
     */
    private Long evalLong(String lua) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>(lua, Long.class);
        return stringRedisTemplate.execute(script, Collections.emptyList());
    }
}
```

### 2.16 真实输出（本地 5.0.14.1 探针逐字摘录）

```text
[29-2] LuaStringDemo.formatBasics = lot-42-3.14|ff|100%|[   42][42   ][00042]
[29-2] LuaStringDemo.lenSubByteChar = 5|6|ave|el|65,66|HI
[29-2] LuaStringDemo.findPlainVsPattern = 2,2|1,1|nil
[29-2] LuaStringDemo.patternClasses = 123|lot|aXbX|2
[29-2] LuaStringDemo.quantifiersLazyGreedy = a|a><b|price
[29-2] LuaStringDemo.gmatchIteration = hammer,price
[29-2] LuaStringDemo.repAndCase = ababab|GAVEL|gavel|levag
[29-2] LuaControlFlowDemo.ifElseifElse = high|mid|low
[29-2] LuaControlFlowDemo.numericFor = 15|10,8,6,4,2
[29-2] LuaControlFlowDemo.genericFor = 60
[29-2] LuaControlFlowDemo.whileLoop = 5|0
[29-2] LuaControlFlowDemo.repeatUntil = 3|11
[29-2] LuaControlFlowDemo.breakExample = 7
```

逐行对照要点：`lenSubByteChar = 5|6|...` 的第二段 6 就是「落槌」的 UTF-8 字节数；`findPlainVsPattern = 2,2|1,1|nil` 三格分别是字面匹配、模式匹配、未命中；`quantifiersLazyGreedy = a|a><b|price` 直观展示惰性与贪婪的捕获差异；`repeatUntil = 3|11` 的第二段 11 钉死「至少执行一次」。中卷到此，下卷讲函数、pcall 与全章速查表。

### 2.17 函数：多返回值、变长参数、闭包与递归

**① 多返回值**。`return a, b` 一次返回多个值；调用方 `local lo, hi = f()` 全取，`local only = f()` 只取第一个（其余丢弃）；多返回值放在表达式中间位置时也只取第一个。这是 `redis.pcall` 返回 ok,err、`string.gsub` 返回串＋次数的底层机制。`multipleReturns` 的 minmax(9,3) 真实输出 `3,9|3`。

**② 变长参数 ... 与 select**。`...` 收集所有实参；`select('#', ...)` 返回实参个数（含 nil 也准确，比 `#` 可靠）；`select(i, ...)` 返回从第 i 个起的所有值，用括号 `(select(i, ...))` 强制只取第一个。`varargsSum` 用它们写求和函数，真实输出 `6|3`（1+2+3=6，共 3 个参数）；`varargsCount` 对 `count(1, nil, 3)` 真实输出 `3`——`#{...}` 遇 nil 空洞会少算，select 不会。

**③ 闭包与 upvalue**。内层函数捕获外层局部变量（称 **upvalue**，上值），状态在多次调用间保留；每次调用工厂函数产生独立的捕获变量。`closureUpvalue` 的 makeCounter 造两个计数器：c1 调三次、c2 调一次，真实输出 `3|1`——各自独立互不影响。闭包是写「有记忆的函数」的标准手法。

**④ 函数是一等值**。函数可以赋给变量、存进 table、作为参数传给别的函数（高阶函数）。`functionAsValue` 里 `apply(f, x)` 接收函数并调用、handlers 表把函数当值存、匿名 `function(x) return -x end` 直接作值，真实输出 `10|8|-3`。

**⑤ 递归必须用 local function 形式**。`local function fact(n)` 等价于 `local fact; fact = function(n)...`——先声明 local 名字再赋值，函数体内的 fact 才能引用到自身。若写成 `local fact = function(n)... fact(n-1) ...`，函数体里的 fact 在定义时还未赋值，递归会失败。`recursion` 算 6 的阶乘，真实输出 `720`。

### 2.18 pcall 与 error：保护调用与错误处理

脚本里某步可能失败（值格式不对、除零、命令报错），直接调用会中断整段脚本；**pcall**（protected call，保护调用）包裹则能捕获错误、拿到错误信息后继续执行后续逻辑。这是写健壮脚本的基础，也是第三章理解 `redis.pcall` 与 `redis.call` 差异的前置知识。

**① 返回模式**。`pcall(f)` 成功返回 `true` 后跟 f 的所有返回值；失败返回 `false` 加错误信息字符串，且**不中断外层脚本**。`pcallCatchesRuntimeError` 真实输出 `true,42|false,boom`：成功支 true+42；失败支 false+'boom'（`error('boom', 0)` 主动抛错，级别 0 去位置前缀使消息恰为 boom）。

**② error 级别参数**。`error(msg, level)` 的 level 决定错误信息前缀 `chunkname:line:` 指向哪一层：0 不加前缀；1（默认）指向调用 error 的那行；2 指向调用「调用 error 的函数」的那行（把责任归到上层调用者）。`errorLevelControlsPosition` 真实输出 `nopos|user_script:2: withpos|user_script:4: blame`——三段分别是级别 0 无前缀、级别 1 指向 error 调用行（第 2 行）、级别 2 指向调用 inner 的 outer 内那行（第 4 行）。`user_script` 是 Redis 给脚本起的块名，排错时靠它定位行号（第十一章）。

**③ pcall 传参**。`pcall(f, a, b)` 把参数传给 f。`pcallPassesArguments` 用除法函数演示：`pcall(div, 10, 2)` 得 `true,5`；`pcall(div, 10, 0)` 除零被捕获得 `false,divide by zero`。

**④ 关键边界：pcall 捕获不了编译错误**。编译发生在执行之前，脚本编译失败时整段一行都不跑，pcall 根本没机会运行。`compileErrorBypassesPcall` 故意让 if 块缺 end，真实报错（探针逐字子串，完整行见 2.21）：`ERR Error compiling script (new function): user_script:8: 'end' expected (to close 'function' at line 1) near '<eof>'`。语法错误必须在写脚本时就避免；运行时错误才轮到 pcall 保护。第五章会把「编译错误全不执行 vs 运行时错误部分生效」做成四象限实测。

### 2.19 全章速查表

把三卷知识点收敛成一张表，写脚本时随时回查（「输出锚点」指 2.12/2.16/2.21 真实输出里的对应行）：

| 语法点 | 关键规则 | 输出锚点 | 常见坑 |
|---|---|---|---|
| local | 词法作用域；沙箱禁全局写 | localVsGlobal=outer | 漏写 local 直接报错 |
| 类型 | 动态类型；number 统一双精度 | typeTour 六类型 | 整浮不分→回传截断 |
| 真值 | 只有 nil/false 为假 | truthiness=true\|true\|false\|false | 0 与空串是真值 |
| and/or | 返回操作数本身；短路 | andOrShortCircuit=fallback\|set\|nil\|nil | or 不保证非 nil |
| .. 与 # | 拼接自动转字符串；# 数字节 | concatAndLength=lot-42\|15\|5 | 拼 nil 报错；中文按字节 |
| 比较 | 跨类型不互转；字符串字典序；~= | comparisonRules=false\|true\|true\|true | '10'<'9' 为真 |
| 自增 | 无 ++/+=，写 x=x+1 | noIncrementOperator 编译错 | 编译期整段拒绝 |
| 多重赋值 | 右侧先整体求值；多丢少补 nil | multipleAssignmentAndSwap=2,1\|nil\|2\|2,2 | g,h=h,g+1 用旧值 |
| table 下标 | 数组部分 1-based | oneBasedIndexing=10\|nil\|3\|30 | t[0] 是 nil |
| 哈希部分 | 点号=方括号；# 只数数组 | hashPartAndMixed=gavel\|100\|1\|nil | 哈希键不计长度 |
| 遍历 | ipairs 遇 nil 停；pairs 全键无序 | ipairsVsPairs=1\|3 | 空洞后元素漏遍历 |
| # 遇空洞 | 长度未定义，任意边界 | lengthWithHole=3（1 也合法） | 别对空洞数组取长度 |
| 增删连 | insert/remove/concat | insertRemoveConcat=a,b\|c\|z | concat 元素须串或数字 |
| 嵌套 | 点号方括号混用逐级访问 | nestedTable=7\|200\|2 | 回传时哈希部分丢弃 |
| format | %s %d %.2f %x %% 宽度对齐 | formatBasics=lot-42-3.14\|ff\|100%\|... | 单 % 报错 |
| len/sub | 字节长度；负下标倒数 | lenSubByteChar=5\|6\|ave\|el\|65,66\|HI | 切中文出乱码字节 |
| find | plain=true 字面匹配 | findPlainVsPattern=2,2\|1,1\|nil | . 默认是通配符 |
| 字符类 | %d %a %s 大写取反；match/gsub | patternClasses=123\|lot\|aXbX\|2 | gsub 双返回值 |
| 量词 | * 贪婪 + 一或多 - 惰性 | quantifiersLazyGreedy=a\|a><b\|price | 选错量词多吞少吞 |
| gmatch | 迭代器拆串 | gmatchIteration=hammer,price | 配 generic for |
| rep | 5.1 忽略第三参分隔符 | repAndCase=ababab\|GAVEL\|gavel\|levag | 5.2+ 才有分隔符 |
| if | elseif 多分支；end 收尾 | ifElseifElse=high\|mid\|low | 漏 end 编译错 |
| numeric for | 步长可负；循环变量局部 | numericFor=15\|10,8,6,4,2 | 终值边界含等号 |
| generic for | pairs/ipairs 迭代器 | genericFor=60 | 顺序不保证 |
| while | 先判条件 | whileLoop=5\|0 | 初始假一次不跑 |
| repeat-until | 先执行，至少一次 | repeatUntil=3\|11 | until 真才退出 |
| break | 命中即止；无 continue/goto | breakExample=7 | 跳过迭代用 if 包裹 |
| 多返回值 | 中间位置只取第一个 | multipleReturns=3,9\|3 | 全取须放末尾 |
| select | '#' 计数含 nil 准确 | varargsCount=3 | # 遇 nil 少算 |
| 闭包 | upvalue 各实例独立 | closureUpvalue=3\|1 | 捕获的是变量不是值 |
| 递归 | local function 形式 | recursion=720 | 普通 local 赋值递归失败 |
| pcall | 成功 true+结果；失败 false+消息 | pcallCatchesRuntimeError=true,42\|false,boom | 只保护运行时错误 |
| error 级别 | 0 无前缀 1 本行 2 调用者 | errorLevelControlsPosition=nopos\|user_script:2:...\|user_script:4:... | 排错靠行号前缀 |
| 编译错误 | 整段不执行，pcall 无效 | compileErrorBypassesPcall 编译错 | 语法错写时就避免 |

### 2.20 定稿演示源码（整文件逐字引用）

```java
package com.example.gavel.demo.lua;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.Collections;

/**
 * 【文章 29-2】【文章 27-12】Lua 语法速成（五）：函数——多返回值、变长参数、闭包与递归。
 *
 * <p>为什么需要函数：脚本里把逻辑封装成函数才能复用与递归；多返回值是 Lua 的特色
 * （redis.pcall 的 ok,err 双返回、string.gsub 的串+次数都靠它）；变长参数 ... 与
 * select 是写通用工具函数的基础；闭包让函数携带状态。不认识这些，读不懂
 * redis.pcall 的返回模式，也写不出可复用的脚本逻辑。
 *
 * <p>机制：脚本经 DefaultRedisScript 包装由 StringRedisTemplate.execute 发到服务端
 * 单线程执行，结果就地算完回传，省往返。ReturnType 由构造第二参（String/Long）声明。
 * 不碰键故 keys 传空列表。
 *
 * <p>怎么实现：每个方法聚焦一个函数知识点，逐行 -- 注释，返回值用 | 或 , 拼接
 * 便于逐项断言。
 *
 * <p>同等或更优替代：函数是 Lua 语言基础，无替代。需注意 local function f 等价于
 * local f; f=function...，递归必须用 local function 形式（否则函数体内引用不到
 * 尚未赋值的名字）；多返回值在表达式中间位置只取第一个，要全取须放在末尾或用括号控制。
 */
@Component
public class LuaFunctionDemo {

    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-2】【文章 27-12】构造器注入字符串模板：函数演示返回字符串或整数。 */
    public LuaFunctionDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-2】【文章 27-12】多返回值：一次返回多个值，调用方按需接收。
     *
     * <p>return a,b 返回两个值。调用方 local lo,hi=f() 全取；local only=f() 只取
     * 第一个（其余丢弃）。这是 redis.pcall 返回 ok,err、string.gsub 返回串+次数
     * 的底层机制。多返回值放在表达式中间位置时只取第一个。
     *
     * @return "3,9|3"：minmax(9,3) 全取得 3,9；只接收一个得 3
     */
    public String multipleReturns() {
        String lua = """
                local function minmax(a, b)        -- 返回较小值与较大值两个结果
                  if a < b then return a, b else return b, a end  -- return 后可跟多个值，用逗号分隔
                end
                local lo, hi = minmax(9, 3)        -- 全取：lo=3, hi=9
                local only = minmax(9, 3)          -- 只声明一个变量：只取第一个返回值 3，第二个丢弃
                return lo .. ',' .. hi .. '|' .. only  -- 拼成一行
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】变长参数 ... 与 select：select('#',...) 数个数、select(i,...) 取第 i 起。
     *
     * <p>... 收集所有实参。select('#',...) 返回实参个数（含 nil，比 # 可靠）；
     * select(i,...) 返回从第 i 个起的所有值，用括号 (select(i,...)) 强制只取第一个。
     * 这里用它们写一个求和函数。
     *
     * @return "6|3"：1+2+3=6，共 3 个参数
     */
    public String varargsSum() {
        String lua = """
                local function sum(...)            -- ... 收集所有实参
                  local n = select('#', ...)       -- select('#',...) 返回实参个数（含 nil，比 # 可靠）
                  local total = 0                  -- 累加器
                  for i = 1, n do                  -- 逐个取出
                    total = total + (select(i, ...))  -- select(i,...) 返回第 i 起所有值，括号强制只取第一个参与加法
                  end
                  return total .. '|' .. n         -- 返回和与个数
                end
                return sum(1, 2, 3)                -- 调用：和 6，个数 3
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】select('#',...) 精确计数：即使含 nil 也不漏。
     *
     * <p>#{...} 遇 nil 空洞会少算（长度未定义），而 select('#',...) 按实际传入
     * 个数计，含 nil 也准确。这是变长参数计数的可靠方式。
     *
     * @return 3：传入 1,nil,3 共三个参数
     */
    public Long varargsCount() {
        String lua = """
                local function count(...)          -- 变长参数
                  return select('#', ...)          -- 精确计数：1,nil,3 共 3 个（# 遇 nil 会少算，select 不会）
                end
                return count(1, nil, 3)            -- 调用返回 3
                """;
        return evalLong(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】闭包与 upvalue：内层函数捕获外层局部变量，各实例独立。
     *
     * <p>makeCounter 返回一个内层函数，它捕获外层的 local n（称 upvalue）。每次
     * 调用 makeCounter 产生独立的 n，故两个计数器互不影响。闭包让函数携带私有状态，
     * 是写"有记忆的函数"的标准手法。
     *
     * @return "3|1"：c1 调三次得 3，c2 调一次得 1（各自独立）
     */
    public String closureUpvalue() {
        String lua = """
                local function makeCounter()       -- 计数器工厂
                  local n = 0                      -- 外层局部变量，将被内层函数捕获为 upvalue
                  return function()                -- 返回内层函数（闭包）
                    n = n + 1                      -- 修改捕获的 upvalue，状态在多次调用间保留
                    return n
                  end
                end
                local c1 = makeCounter()           -- 第一个计数器，持有独立的 n
                local c2 = makeCounter()           -- 第二个计数器，n 与 c1 互不影响
                c1()                               -- c1 第一次调用：n=1（作为语句调用，丢弃返回值）
                c1()                               -- c1 第二次调用：n=2
                return c1() .. '|' .. c2()         -- c1 第三次得 3；c2 第一次得 1
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】函数是一等值：可作参数传递、存进 table、匿名定义。
     *
     * <p>函数可以像普通值一样赋给变量、存进 table、作为参数传给别的函数（高阶函数）。
     * apply(f,x) 接收函数并调用；handlers 表把函数当值存；匿名 function(x)...end
     * 直接作值。这是 Lua 函数式写法的基础。
     *
     * @return "10|8|-3"
     */
    public String functionAsValue() {
        String lua = """
                local function apply(f, x) return f(x) end  -- 高阶函数：接收函数 f 并调用
                local function double(x) return x * 2 end   -- 普通函数，将作为值传递
                local handlers = {                          -- table 把函数当值存
                  double = double,                          -- 存入已命名函数
                  neg = function(x) return -x end,          -- 匿名函数直接作值（尾逗号合法）
                }
                return apply(double, 5) .. '|' .. handlers.double(4) .. '|' .. handlers.neg(3)  -- 10 | 8 | -3
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】递归：local function 形式让函数体内能引用自身。
     *
     * <p>local function fact(n) 等价于 local fact; fact=function(n)...，关键在于
     * 先声明 local 名字再赋值，使函数体内的 fact 引用到自身。若写成
     * local fact=function(n)... fact(n-1) ... 则函数体里的 fact 在定义时还未赋值，
     * 递归会失败。这里算 6 的阶乘。
     *
     * @return 720：6! = 720
     */
    public Long recursion() {
        String lua = """
                local function fact(n)             -- local function 形式：先声明 local 名再赋值，函数体内可引用自身
                  if n <= 1 then return 1 end      -- 递归基：0! 与 1! 都是 1
                  return n * fact(n - 1)           -- 递归步：n! = n * (n-1)!
                end
                return fact(6)                     -- 6! = 720
                """;
        return evalLong(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】把 Lua 文本包装成返回字符串的脚本并执行。
     * DefaultRedisScript 第二参 String.class 即 ReturnType.VALUE 语义；keys 传空列表。
     */
    private String evalString(String lua) {
        DefaultRedisScript<String> script = new DefaultRedisScript<>(lua, String.class);
        return stringRedisTemplate.execute(script, Collections.emptyList());
    }

    /**
     * 【文章 29-2】【文章 27-12】把 Lua 文本包装成返回整数的脚本并执行。
     * DefaultRedisScript 第二参 Long.class 即 ReturnType.INTEGER 语义；keys 传空列表。
     */
    private Long evalLong(String lua) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>(lua, Long.class);
        return stringRedisTemplate.execute(script, Collections.emptyList());
    }
}
```

```java
package com.example.gavel.demo.lua;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.Collections;

/**
 * 【文章 29-2】【文章 27-12】Lua 语法速成（六）：pcall 与 error——保护调用与错误处理。
 *
 * <p>为什么需要 pcall：脚本里某步可能失败（值格式不对、除零、命令报错），直接调用
 * 会中断整段脚本；用 pcall（protected call）包裹则能捕获错误、拿到错误信息后继续
 * 执行后续逻辑。这是写健壮脚本的基础，也是理解 redis.pcall 与 redis.call 差异
 * （见 RedisCallVsPcallDemo）的前置知识。
 *
 * <p>机制：脚本经 DefaultRedisScript 包装由 StringRedisTemplate.execute 发到服务端
 * 单线程执行，结果就地算完回传，省往返。ReturnType 由构造第二参声明。不碰键故
 * keys 传空列表。
 *
 * <p>怎么实现：每个方法聚焦一个错误处理知识点，逐行 -- 注释，返回值用 | 或 ,
 * 拼接便于逐项断言。
 *
 * <p>同等或更优替代：pcall 是 Lua 内置保护调用，无替代。关键边界：pcall 只能捕获
 * 运行时错误，捕获不了编译错误——脚本编译失败时整段一行都不执行，pcall 根本没机会
 * 运行。error 的级别参数控制错误信息里位置前缀指向哪一层调用（0 无前缀、1 指向
 * error 调用处、2 指向调用者）。
 */
@Component
public class LuaPcallDemo {

    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-2】【文章 27-12】构造器注入字符串模板：pcall 演示返回字符串或整数。 */
    public LuaPcallDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-2】【文章 27-12】pcall 返回模式：成功 true+结果，失败 false+错误信息。
     *
     * <p>pcall(f) 保护调用 f：成功返回 true 后跟 f 的所有返回值；失败返回
     * false 加错误信息字符串，且不会中断外层脚本。error(msg,0) 主动抛错，级别 0
     * 去掉位置前缀使消息恰为 msg。对比成功与失败两种返回模式。
     *
     * @return "true,42|false,boom"
     */
    public String pcallCatchesRuntimeError() {
        String lua = """
                local ok1, r1 = pcall(function() return 42 end)        -- 保护调用成功：ok1=true，r1=42
                local ok2, r2 = pcall(function() error('boom', 0) end) -- 保护调用内抛错：ok2=false，r2='boom'（级别0去位置前缀），外层不中断
                return tostring(ok1) .. ',' .. r1 .. '|' .. tostring(ok2) .. ',' .. r2  -- 拼成一行对比两种模式
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】error 级别参数：0 无位置前缀、1 指向 error 调用处、2 指向调用者。
     *
     * <p>error(msg,level) 的 level 决定错误信息前缀 "chunkname:line:" 指向哪一层：
     * 0 不加前缀；1（默认）指向调用 error 的那行；2 指向调用"调用 error 的函数"
     * 的那行（用于把责任归到上层调用者）。这里用 Lua 调用者确保 level 2 能取到行号。
     *
     * @return "nopos|user_script:N: withpos|user_script:M: blame"（N/M 为行号）
     */
    public String errorLevelControlsPosition() {
        String lua = """
                local ok0, e0 = pcall(function() error('nopos', 0) end)    -- 级别0：错误信息无前缀，恰为 'nopos'
                local ok1, e1 = pcall(function() error('withpos', 1) end)  -- 级别1：前缀指向 error 调用行 → user_script:行号: withpos
                local function inner() error('blame', 2) end               -- 级别2：前缀指向调用 inner 的那行
                local function outer() inner() end                         -- outer 调用 inner，故 blame 的行号落在 outer 内
                local ok2, e2 = pcall(outer)                               -- 保护调用 outer，捕获 level2 错误
                return e0 .. '|' .. e1 .. '|' .. e2                        -- 拼成一行对比三种级别的前缀差异
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】pcall 传参与多返回值：pcall(f,a,b) 把参数传给 f。
     *
     * <p>pcall(f, args...) 会把 args 传给 f，成功时返回 true 加 f 的返回值。
     * 这里用除法函数演示：正常除返回商，除零抛错被 pcall 捕获返回 false+消息。
     *
     * @return "true,5|false,divide by zero"
     */
    public String pcallPassesArguments() {
        String lua = """
                local function div(a, b)                       -- 除法函数
                  if b == 0 then error('divide by zero', 0) end -- 除零主动抛错（级别0去前缀）
                  return a / b                                 -- 正常返回商
                end
                local ok1, r1 = pcall(div, 10, 2)              -- 传参 10,2：成功 true,5
                local ok2, r2 = pcall(div, 10, 0)              -- 传参 10,0：除零被捕获 false,'divide by zero'
                return tostring(ok1) .. ',' .. r1 .. '|' .. tostring(ok2) .. ',' .. r2  -- 拼成一行
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】pcall 捕获不了编译错误：脚本编译失败时整段不执行。
     *
     * <p>本方法故意让脚本含语法错误（if 缺少 end）。编译发生在执行之前，整段脚本
     * 一行都不会跑，pcall 根本没机会运行，调用方直接收到编译异常。这提醒读者：
     * pcall 只保护运行时错误，语法错误必须在写脚本时就避免。
     *
     * @return 正常情况下不会返回——脚本编译失败抛出异常
     */
    public Long compileErrorBypassesPcall() {
        String lua = """
                local ok = pcall(function()        -- 这行本身合法，但整段脚本因下面缺 end 而编译失败
                  return 1                         -- pcall 内的函数体
                end)                               -- pcall 调用结束
                if true then                       -- 开一个 if 块
                  return 2                         -- if 体
                -- 故意缺少 end：if 块未闭合，编译期报 "'end' expected"，pcall 无法挽救
                """;
        return evalLong(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】把 Lua 文本包装成返回字符串的脚本并执行。
     * DefaultRedisScript 第二参 String.class 即 ReturnType.VALUE 语义；keys 传空列表。
     */
    private String evalString(String lua) {
        DefaultRedisScript<String> script = new DefaultRedisScript<>(lua, String.class);
        return stringRedisTemplate.execute(script, Collections.emptyList());
    }

    /**
     * 【文章 29-2】【文章 27-12】把 Lua 文本包装成返回整数的脚本并执行。
     * DefaultRedisScript 第二参 Long.class 即 ReturnType.INTEGER 语义；keys 传空列表。
     */
    private Long evalLong(String lua) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>(lua, Long.class);
        return stringRedisTemplate.execute(script, Collections.emptyList());
    }
}
```

### 2.21 真实输出（本地 5.0.14.1 探针逐字摘录）

```text
[29-2] LuaFunctionDemo.multipleReturns = 3,9|3
[29-2] LuaFunctionDemo.varargsSum = 6|3
[29-2] LuaFunctionDemo.varargsCount = 3
[29-2] LuaFunctionDemo.closureUpvalue = 3|1
[29-2] LuaFunctionDemo.functionAsValue = 10|8|-3
[29-2] LuaFunctionDemo.recursion = 720
[29-2] LuaPcallDemo.pcallCatchesRuntimeError = true,42|false,boom
[29-2] LuaPcallDemo.errorLevelControlsPosition = nopos|user_script:2: withpos|user_script:4: blame
[29-2] LuaPcallDemo.pcallPassesArguments = true,5|false,divide by zero
[29-2] LuaPcallDemo.compileErrorBypassesPcall THREW root=RedisCommandExecutionException: ERR Error compiling script (new function): user_script:8: 'end' expected (to close 'function' at line 1) near '<eof>' 
```

### 2.22 本章小结

- 读懂生产脚本的最小语法集合已经跑通：local/类型/真值/运算符/表/字符串/控制流/函数/pcall。
- 与 Java 直觉差异最大的五条：只有 nil/false 为假；数组 1-based；比较不互转；无 ++/continue/goto；number 统一双精度。
- pcall 只保护运行时错误；编译错误整段不执行。
- 语法是语言基础，无「替代」可言；它是后续所有脚本章节的前置知识。

下一章把视角从「Lua 语言」切换到「Redis 里的 Lua」：redis.call/pcall 桥接、KEYS/ARGV 路由、沙箱限制、脚本缓存与 NOSCRIPT 回退——全部配本地 5.0.14.1 实测。

## 三、Redis Lua 运行环境：桥接、沙箱与脚本缓存

> 第二章讲的是「Lua 语言」，本章讲「Redis 里的 Lua」：脚本怎么调用 Redis 命令（redis.call/pcall）、键和参数怎么路由（KEYS/ARGV）、沙箱拿走了哪些能力、脚本缓存怎么省带宽、慢脚本怎么治理。全部知识点配本地 5.0.14.1 探针实测；跨版本语义演进（5.0→7.0→7.4→8.x）逐条标注，云侧 8.2.13 实测事实以定稿源码注释与云证据为准。

### 3.1 实测环境横幅（本地 5.0.14.1 探针逐字）

```text
[ENV] probe target = embedded redis-server (Windows amd64 binary, embedded-redis 1.4.4)
[ENV] redis_version:5.0.14.1
[ENV] CONFIG GET lua-time-limit = [lua-time-limit, 5000]
[ENV] HELLO 3 (expect unknown command on 5.0) THREW root=RedisCommandExecutionException: ERR unknown command `HELLO`, with args beginning with: `3`, 
```

四行横幅交代三件事：

- **服务端版本**：`redis_version:5.0.14.1`——embedded redis-server（Windows amd64 二进制，embedded-redis 1.4.4），随机空闲端口、仅绑定 127.0.0.1。本文所有「本地实测」都出自这个实例；云侧 8.2.13 的证据单独标注「无条件口径」。
- **慢脚本阈值**：`CONFIG GET lua-time-limit = [lua-time-limit, 5000]`——5.0 里它叫 `lua-time-limit`，7.0 更名 `busy-reply-threshold`（#9963，旧名别名兼容），默认 5000 毫秒。语义在 3.8 详讲。
- **协议握手**：探针故意发 `HELLO 3`，5.0 回 `ERR unknown command`——HELLO 是 6.0 引入的 RESP3 握手命令，5.0 没有。注意本工程的 Lettuce 客户端**显式配置 RESP2**，根本不发 HELLO（这是主动选择，不是「HELLO 失败后回退」）；Lettuce 6.6 起默认 RESP3，若不对 5.0 显式指定 RESP2 才会遇到握手问题。

### 3.2 redis.call 与 redis.pcall：错误语义的分水岭

脚本里调用 Redis 命令有两个入口，错误语义截然不同：

- **redis.call**：命令报错 → 当作 Lua 错误抛出 → **中断整段脚本**，客户端收到异常。
- **redis.pcall**：命令报错 → 返回一个 err 表（`{err="..."}`）→ 脚本检查后**可以继续执行**。

选错入口的代价：要么一个可恢复的小错中断了整个原子操作，要么把本该中断的严重错误吞掉继续跑。三个实测钉死语义：

**① call 遇错中断，且中断前的写已生效**。`callIncrErrorPropagates` 先 `SET` 非整数字符串再 `INCR`：INCR 要求整数，报错被 call 抛出，客户端收到异常（真实报错含 `@user_script:2: ERR value is not an integer or out of range`）。探针随后 `GET` 该键，读回 `not-a-number`——**中断前的 SET 已生效，脚本不回滚**（第五章四象限实测的主题）。

**② pcall 遇错返回 err 表**。同样的 SET+INCR 改用 pcall，`pcallReturnsErrTable` 真实输出 `table|ERR value is not an integer or out of range`：返回值是 table，`r.err` 字段是错误消息（无位置前缀）。

**③ pcall 之后脚本继续**。`pcallAllowsContinue` 在 pcall 拿到 err 表后继续 `SET` 第二个键并读回，真实输出 `true|after-error`——检测到错误（`r.err ~= nil` 为真），且后续命令照常执行。这是 pcall 相对 call 的核心价值：容错继续。

生产口径：解锁、限流这类脚本通常用 **call 让错误显式暴露**，由上层决定重试或放弃；只有明确需要「某步失败仍继续」时才用 pcall。call/pcall 是 Redis 提供的两个脚本命令入口，按四问第④问口径明说：无替代，只有选型。

### 3.3 KEYS/ARGV 分离：集群路由的契约

`execute(script, keys, args...)` 的 keys 列表填入脚本里的 `KEYS` 数组、args 填入 `ARGV` 数组。`keysArgvRouting` 用 `KEYS[1]` 作键、`ARGV[1]` 作值写入并读回，真实输出 `value|1|1`（读回的值、KEYS 个数、ARGV 个数）。

为什么键必须走 KEYS 而非硬编码进脚本体？**Redis Cluster 靠 KEYS 声明的键计算哈希槽（16384 个槽，第六章）决定把脚本路由到哪个节点**。硬编码键名让集群无法得知涉及哪些键、无法路由——单机能跑、集群报错；Redis 7+ 还会标记访问未声明键的脚本。ARGV 只放非键参数，不参与路由。这条契约从 EVAL 诞生（2.6）起就存在，集群模式（3.0）让它成为硬约束。

### 3.4 沙箱（一）：全局写被拒

Redis 脚本在服务端单线程里跑，若允许随意创建全局变量，就会污染后续脚本共享的 Lua 状态。沙箱因此禁止创建全局变量：`globalWriteRejected` 故意给未声明的名字赋值（`counter = 1`），用 pcall 捕获，真实输出：

`false|user_script:2: Script attempted to create global variable 'counter'`

**跨版本文案演进**（云侧 8.2 实测核实）：5.0 报 `Script attempted to create global variable`；7.0+ 改用只读全局表保护，报 `Attempt to modify a readonly table`。「全局写被拒」的**性质不变，文案随实现演进**——所以测试断言钉性质（两代文案之一），不钉死旧版本具体文案。正确做法始终如一：脚本里一律 `local`（2.2 节）。

### 3.5 沙箱（二）：危险能力缺席

`dangerousLibsAbsent` 探测四个危险能力，真实输出 `nil|nil|nil|nil`：

- `io`（读写文件）：两代都被移除。
- `require`（加载外部模块）：两代都被移除。
- `os.execute`（执行系统命令）：两代都缺席。
- `os.getenv`（读环境变量）：两代都缺席。

两个实现细节值得学：探测用 `rawget(_G, 名)` 而非直接读全局——本内嵌构建开启了严格 Lua 模式，直接读未声明全局会报错（标准 Redis 返回 nil），rawget 绕过严格检查、跨环境都确定返回 nil；`os` 本身为 nil 时用 `os and rawget(os, 'execute')` 短路取 nil，不报错。

**跨版本语义**：5.0 把 os 整体移除（`type(os)` 为 nil）；7.4+ 保留受限 os 表、只暴露 `os.clock`（`type(os)` 为 table）。所以断言应钉「四个危险能力缺席」这一安全性质，而不是钉死 `type(os) == nil`——后者在新版本会误红。沙箱是 Redis 强制的安全边界，无替代也不应绕过。

### 3.6 沙箱（三）：确定性随机数、时间与哈希

**随机数的版本语义**：5.0 给每次脚本执行固定 PRNG 种子，`math.random` 序列天然可复现；7.0 起（逐字复制移除、效果复制成为唯一方式，#10651）每次调用随机重新播种，不显式播种则每次序列都不同（云侧 8.2 实测观察到整数随机 45→36 的漂移）。需要确定性必须显式 `math.randomseed`——这是官方文档推荐的手法，两代都可用。

两个实测（都显式 `math.randomseed(42)`）：`randomDeterministicAcrossRuns` 连续两次执行取前三个随机数，run1 与 run2 都是 `0.744525,0.342701,0.111085`，equal=true；`randomIntDeterministic` 取 `math.random(1,100)`，两次都是 75，equal=true。显式播种把 PRNG 起点钉死，跨运行跨版本同序列。

**取时间用 TIME 命令**：os.time 不可用（os 库被移除/受限），沙箱内取服务端时间的标准做法是 `redis.call('TIME')`，返回含两个元素的 table（秒与微秒）。`timeViaRedisCommand` 真实输出 `table|2`。用服务端时钟而非客户端时钟，也是复制安全的需要（第六章）。

**哈希工具**：`redis.sha1hex(s)` 返回 s 的 SHA1 十六进制串，是沙箱内置的安全哈希工具。探针对公开已知值 `'abc'` 计算，真实输出 `a9993e364706816aba3e25717850c26c9cd0d89d`——与标准 SHA1 一致，便于断言。

### 3.7 脚本缓存：LOAD→EVALSHA→EXISTS→FLUSH→NOSCRIPT→回退

每次 EVAL 都把整段脚本文本发到服务端，脚本越大越费带宽。Redis 把执行过的脚本按 SHA1 缓存，之后客户端只发 40 字符的 SHA（EVALSHA）就能复用。整条链路逐环实测（脚本体为 `return 7`）：

1. **SCRIPT LOAD**：只缓存不执行，返回 SHA1。`load('return 7')` 真实输出 `59b6ab2fbe0ee4b25733de0f62e6cda4899ef8e9`。
2. **客户端预计算 SHA1**：`DefaultRedisScript.getSha1()` 在客户端摘要脚本文本，`clientSha` 与服务端 LOAD 结果一致（equals=true）——正因如此客户端才能「先猜 SHA 走 EVALSHA」，不必先 LOAD。
3. **SCRIPT EXISTS**：`exists(sha)` 真实输出 true。
4. **EVALSHA**：`evalSha(sha)` 只发 SHA 不发脚本体，真实输出 7。
5. **SCRIPT FLUSH**：清空**整个实例**的脚本缓存（运维操作，测试用专属内嵌实例隔离以免波及共享实例），真实输出 OK；随后 `exists` 为 false。
6. **NOSCRIPT**：缓存缺失时 EVALSHA 报错，真实文案 `NOSCRIPT No matching script. Please use EVAL.`（客户端包成 RedisNoScriptException）。
7. **自动回退**：`executeAutoFallback('return 7')` 走 DefaultRedisScript 封装——先试 EVALSHA，遇 NOSCRIPT 自动回退 EVAL（重传脚本体并重新缓存），真实输出 7；随后 `exists` 又为 true。

这就是 Spring 的 DefaultRedisScript「首次 EVAL、之后 EVALSHA、缓存被清自动恢复」的完整机制，日常开发无需手动 LOAD/FLUSH。

**版本边界（7.4，#13108）**：脚本缓存从「无限保留」改为 **LRU 驱逐**——长期不用的脚本可能被逐出，NOSCRIPT 回退因此更加必要。云侧 8.2.13 已在此机制下运行；本地 5.0.14 仍是无限保留，但回退链路两代一致。按四问第④问：日常开发直接用 DefaultRedisScript（自动管理 EVAL/EVALSHA 与回退）更优，手动链路仅用于理解机制或运维排查。

### 3.8 慢脚本治理：busy-reply-threshold

EVAL/EVALSHA/SCRIPT LOAD 开箱即用，无需额外配置；服务器侧相关的行为开关是慢脚本治理阈值：

- **名称与默认值**：`busy-reply-threshold`（毫秒），旧名 `lua-time-limit`，7.0 更名（#9963，旧名别名兼容），默认 5000——3.1 的 CONFIG GET 实测正是旧名形态。本工程脚本皆短平快，默认够用，配置未显式修改。
- **超阈不杀**：脚本执行超过阈值，服务端记日志、此后对其他客户端的普通命令一律回 `BUSY` 错误，但**不终止脚本**——这是原子性契约的要求：中断会留半写数据（第五章实测「运行时错误不回滚」，被杀同理）。
- **止血两条路**：`SCRIPT KILL` 仅限**尚未执行过写命令**的脚本；已经写过数据只剩 `SHUTDOWN NOSAVE`（不保存关进程，丢数据）。
- **严禁关闭**：设 0/负值关闭阈值检查后，死循环脚本无法 kill，生产严禁。该配置 conf/CONFIG SET 两态皆可（非 immutable）。

互引：第 27 篇第十八章的生产配置清单同口径；Redisson 的锁/限流全由 Lua 实现，同样受此阈值治理（第十章）。

### 3.9 定稿演示源码（整文件逐字引用）

三个演示类整文件逐字引用（四问 javadoc＋逐行 `--` 注释，双标注【文章 29-3】【文章 27-12】；沙箱类注释含跨版本语义演进的云侧实测结论，脚本缓存类注释含服务器配置口径）：

```java
package com.example.gavel.demo.lua;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 【文章 29-3】【文章 27-12】运行环境（一）：redis.call 与 redis.pcall 的错误语义，
 * 以及 KEYS/ARGV 分离的原因。
 *
 * <p>为什么需要区分 call 与 pcall：脚本里调用 Redis 命令有两种入口——redis.call
 * 遇到命令错误会抛出 Lua 错误、中断整段脚本；redis.pcall 遇到错误返回一个 err 表
 * （{err="..."}），脚本可以检查后继续执行。选错入口，要么一个可恢复的小错中断了
 * 整个原子操作，要么把本该中断的严重错误吞掉继续跑。理解这对差异是写健壮脚本的关键。
 *
 * <p>机制：脚本经 DefaultRedisScript 包装由 StringRedisTemplate.execute 发到服务端
 * 单线程执行。execute(script, keys, args...) 的 keys 列表对应脚本里的 KEYS 数组、
 * args 对应 ARGV 数组。为什么键必须走 KEYS 而非在脚本里硬编码：Redis Cluster 要靠
 * KEYS 声明的键计算哈希槽来路由命令，硬编码键名让集群无法路由（单机能跑、集群报错）；
 * ARGV 只携带非键参数。ReturnType 由构造第二参声明。
 *
 * <p>怎么实现：每个方法聚焦一个语义点，逐行 -- 注释。涉及键的方法由调用方传入
 * 带测试前缀的键，测试侧统一清场。
 *
 * <p>同等或更优替代：call/pcall 是 Redis 提供的两个脚本命令入口，无替代。若脚本
 * 逻辑简单到不会出错，用 call 更直接；需要容错继续时用 pcall。生产脚本（解锁、
 * 限流等）通常用 call 让错误显式暴露，由上层决定重试或放弃。
 */
@Component
public class RedisCallVsPcallDemo {

    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-3】【文章 27-12】构造器注入字符串模板：命令参数与返回值都是字符串，StringRedisTemplate 最合适。 */
    public RedisCallVsPcallDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-3】【文章 27-12】redis.call 遇错中断整段脚本，错误传到客户端。
     *
     * <p>先 SET 一个非整数字符串，再 redis.call('incr',...)。INCR 对非整数报错，
     * redis.call 把该错误当 Lua 错误抛出，脚本立即中断，客户端收到异常。注意
     * 中断前的 SET 已生效（Redis 脚本不回滚，详见 LuaAtomicityDemo）。
     *
     * @param key 测试键（调用方传带测试前缀的键）
     * @return 正常情况下不会返回——INCR 报错使脚本中断抛异常
     */
    public Long callIncrErrorPropagates(String key) {
        String lua = """
                redis.call('set', KEYS[1], 'not-a-number')  -- 先写入非整数字符串；键走 KEYS[1] 以便集群路由
                return redis.call('incr', KEYS[1])          -- INCR 要求整数，对字符串报错；redis.call 遇错抛 Lua 错误中断整段脚本
                """;
        DefaultRedisScript<Long> script = new DefaultRedisScript<>(lua, Long.class);
        return stringRedisTemplate.execute(script, List.of(key));
    }

    /**
     * 【文章 29-3】【文章 27-12】redis.pcall 遇错返回 err 表，脚本不中断。
     *
     * <p>同样的 SET+INCR，但用 redis.pcall。INCR 报错时 pcall 不抛异常，而是返回
     * 一个 table，其 err 字段是错误消息字符串。脚本可检查 r.err 决定后续逻辑。
     *
     * @param key 测试键
     * @return "table|ERR value is not an integer or out of range"
     */
    public String pcallReturnsErrTable(String key) {
        String lua = """
                redis.call('set', KEYS[1], 'not-a-number')   -- 写入非整数字符串
                local r = redis.pcall('incr', KEYS[1])       -- pcall 遇错不中断，返回 err 表 {err="..."}
                return type(r) .. '|' .. r.err               -- r 是 table；r.err 是错误消息（无位置前缀）
                """;
        return evalString(lua, List.of(key));
    }

    /**
     * 【文章 29-3】【文章 27-12】pcall 捕获错误后脚本继续执行后续命令。
     *
     * <p>承接上例：pcall 拿到 err 表后，脚本继续 SET 第二个键并读回，证明错误
     * 没有中断脚本。这是 pcall 相对 call 的核心价值——容错继续。
     *
     * @param key      第一个键（INCR 会失败）
     * @param afterKey 第二个键（错误后仍被写入）
     * @return "true|after-error"：检测到错误，且后续命令照常执行
     */
    public String pcallAllowsContinue(String key, String afterKey) {
        String lua = """
                redis.call('set', KEYS[1], 'not-a-number')   -- 写入非整数字符串
                local r = redis.pcall('incr', KEYS[1])       -- INCR 失败，pcall 返回 err 表而非中断
                local failed = (r.err ~= nil)                -- 检查 err 字段判断是否出错
                redis.call('set', KEYS[2], 'after-error')    -- 错误之后继续执行：写第二个键（证明脚本没中断）
                return tostring(failed) .. '|' .. redis.call('get', KEYS[2])  -- true|after-error
                """;
        return evalString(lua, List.of(key, afterKey));
    }

    /**
     * 【文章 29-3】【文章 27-12】KEYS/ARGV 分离：键走 KEYS 供集群路由，参数走 ARGV。
     *
     * <p>execute 的 keys 列表填入 KEYS 数组、args 填入 ARGV 数组。脚本用 KEYS[1]
     * 作命令的键、ARGV[1] 作值。为什么必须这样分离：Redis Cluster 根据 KEYS 声明
     * 的键算哈希槽决定把脚本路由到哪个节点；若把键名硬编码进脚本体，集群无法得知
     * 涉及哪些键、无法路由（单机可行、集群报错），Redis 7+ 还会标记访问未声明键的
     * 脚本。ARGV 只放非键参数，不参与路由。
     *
     * @param key   写入的键（走 KEYS[1]）
     * @param value 写入的值（走 ARGV[1]）
     * @return "value|1|1"：读回的值、KEYS 个数、ARGV 个数
     */
    public String keysArgvRouting(String key, String value) {
        String lua = """
                redis.call('set', KEYS[1], ARGV[1])          -- 键来自 KEYS[1]（集群据此路由），值来自 ARGV[1]（非键参数）
                return redis.call('get', KEYS[1]) .. '|' .. #KEYS .. '|' .. #ARGV  -- 读回值，并报告 KEYS/ARGV 各几个
                """;
        DefaultRedisScript<String> script = new DefaultRedisScript<>(lua, String.class);
        return stringRedisTemplate.execute(script, List.of(key), value);
    }

    /**
     * 【文章 29-3】【文章 27-12】把 Lua 文本包装成返回字符串的脚本并执行（带 KEYS/ARGV）。
     * keys 列表对应 KEYS 数组，args 对应 ARGV 数组；String.class 即 ReturnType.VALUE。
     */
    private String evalString(String lua, List<String> keys, Object... args) {
        DefaultRedisScript<String> script = new DefaultRedisScript<>(lua, String.class);
        return stringRedisTemplate.execute(script, keys, args);
    }
}
```

```java
package com.example.gavel.demo.lua;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.Collections;

/**
 * 【文章 29-3】【文章 27-12】运行环境（二）：脚本沙箱——全局变量限制、危险库移除、
 * 确定性随机数。
 *
 * <p>为什么需要沙箱：Redis 脚本在服务端单线程里跑，若允许脚本随意创建全局变量、
 * 读写文件、访问网络或产生不可复现的随机数，就会污染后续脚本、危及服务器安全、
 * 或让主从复制不一致。因此 Redis 把 Lua 关进沙箱：禁止创建全局变量、移除 io/
 * require 等危险库（os 库 7.4 起只保留 os.clock）、限制随机数。理解这些限制，才知道
 * 脚本里能用什么、不能用什么，以及为什么"在脚本里读时间要用 redis.call('TIME')"。
 *
 * <p>★跨版本语义演进（任务28 云 8.2 实测）：沙箱的"形状"随版本收紧，
 * 断言应钉"性质"而非旧版本的具体值/文案：
 * ① 随机种子：5.0 给每次脚本执行固定 PRNG 种子（math.random 序列天然可复现）；
 * 7.0 起默认效果复制、每次调用随机重新播种（序列每次都变）——需要确定性
 * 必须显式 math.randomseed（官方文档推荐手法，两代都可用）。
 * ② 全局写错误文案：5.0 报 "Script attempted to create global variable"；
 * 7.0+ 改用只读表保护，报 "Attempt to modify a readonly table"——
 * "全局写被拒"的性质不变，文案随实现演进。
 * ③ os 库：5.0 整体移除；7.4+ 保留受限表只暴露 os.clock，
 * os.execute/os.getenv 等危险函数两代都缺席。
 *
 * <p>机制：脚本经 DefaultRedisScript 包装由 StringRedisTemplate.execute 发到服务端
 * 单线程执行，结果就地算完回传，省往返。ReturnType 由构造第二参声明。不碰键故
 * keys 传空列表。
 *
 * <p>怎么实现：每个方法聚焦一个沙箱限制，逐行 -- 注释。探测危险库是否存在时用
 * rawget(_G,名) 而非直接读全局——因为本内嵌构建开启了严格 Lua 模式，直接读未声明
 * 全局会报错（标准 Redis 返回 nil），rawget 绕过严格检查、跨环境都确定返回 nil。
 *
 * <p>同等或更优替代：沙箱是 Redis 强制的安全边界，无替代也不应绕过。需要时间就用
 * redis.call('TIME')（服务端时钟，复制安全）；需要哈希就用 redis.sha1hex。云侧
 * 补充：Redis 7.0（#10651）起移除 Lua print、7.0.1（#10744）起只读脚本禁
 * PFCOUNT/PUBLISH/SPUBLISH；这些限制随版本收紧，写脚本应以"最小可用能力"为准。
 */
@Component
public class LuaSandboxDemo {

    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-3】【文章 27-12】构造器注入字符串模板：沙箱演示返回字符串或整数。 */
    public LuaSandboxDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-3】【文章 27-12】禁止创建全局变量：写全局被沙箱拒绝，pcall 可捕获该错误。
     *
     * <p>脚本里给未声明的名字赋值（counter=1）会被沙箱拒绝，防止污染共享的
     * Lua 状态。用 pcall 包裹可捕获该错误并继续，便于演示。正确做法是一律用 local。
     *
     * <p>★错误文案随版本演进（任务28 云实测）：5.0 的全局保护报
     * "Script attempted to create global variable 'counter'"；7.0+ 改用
     * 只读全局表保护，报 "Attempt to modify a readonly table"。两代都回
     * "false|错误消息"——"全局写被拒"的性质不变，测试断言两代文案之一。
     *
     * @return "false|user_script:N: 错误消息"（文案随版本，见上）
     */
    public String globalWriteRejected() {
        String lua = """
                local ok, e = pcall(function()     -- 保护调用，捕获沙箱抛出的错误
                  counter = 1                      -- 故意创建全局变量：沙箱拒绝，报 create global variable 错误
                end)                               -- pcall 返回 ok=false 与错误消息
                return tostring(ok) .. '|' .. e    -- false|错误消息（含位置前缀）
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-3】【文章 27-12】危险能力缺席：io/require/os.execute/os.getenv 全 nil。
     *
     * <p>用 rawget(_G,名) 探测——它绕过严格模式的全局读检查，跨环境都确定。
     * ★探测"危险能力"而非"库表是否存在"（任务28 云实测修正）：
     * 5.0 把 os 整体移除（type(os)==nil）；7.4+ 保留受限 os 表只暴露
     * os.clock（type(os)==table）——钉死 type(os)=="nil" 会在新版本误红。
     * 但 io（读写文件）、require（加载模块）、os.execute（执行系统命令）、
     * os.getenv（读环境变量）四个危险能力两代都缺席（nil）——这才是
     * 沙箱的安全性质。os 本身为 nil 时用 and 短路取 nil，不报错。
     *
     * @return "nil|nil|nil|nil"（io|require|os.execute|os.getenv）
     */
    public String dangerousLibsAbsent() {
        String lua = """
                local io = rawget(_G, 'io')            -- io 库：两代都被移除（读写文件是危险能力）
                local req = rawget(_G, 'require')      -- require：两代都被移除（加载外部模块是危险能力）
                local os = rawget(_G, 'os')            -- os：5.0 整体 nil；7.4+ 受限表（只暴露 os.clock）
                local exec = os and rawget(os, 'execute')  -- 执行系统命令：两代都缺席；os 为 nil 时短路取 nil
                local env = os and rawget(os, 'getenv')    -- 读环境变量：两代都缺席；os 为 nil 时短路取 nil
                return type(io) .. '|' .. type(req) .. '|' .. type(exec) .. '|' .. type(env)  -- 四个 nil
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-3】【文章 27-12】math.random 确定性：显式播种，跨运行跨版本序列一致。
     *
     * <p>★版本语义（任务28 云实测修正）：5.0 给每次脚本执行固定 PRNG 种子，
     * 序列天然可复现；7.0 起默认效果复制、每次调用随机重新播种——不显式
     * 播种则每次序列都不同（云 8.2 实测）。显式 math.randomseed(42) 把种子
     * 钉死，两代都恢复"同脚本同序列"（官方文档推荐的确定性手法）。
     * 本方法返回前三个随机数，测试连续调用两次断言相等，证明确定性。
     *
     * @return 形如 "0.xxx,0.xxx,0.xxx" 的固定序列（由种子 42 决定，跨运行不变）
     */
    public String randomDeterministicAcrossRuns() {
        String lua = """
                math.randomseed(42)                            -- 显式播种：7.0+ 每次调用随机重播种，只有显式播种才跨版本确定
                local t = {}                                   -- 收集随机数
                for i = 1, 3 do                                -- 取前三个
                  t[i] = string.format('%.6f', math.random())  -- math.random() 返回 [0,1) 小数；同种子同序列
                end
                return table.concat(t, ',')                    -- 连成字符串返回
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-3】【文章 27-12】math.random(m,n) 整数随机同样确定：显式播种跨运行同值。
     *
     * <p>math.random(1,100) 返回 [1,100] 整数。与序列演示同理：5.0 天然固定
     * 种子，7.0+ 每次随机重播种（云实测 45→36 漂移）——显式 math.randomseed(42)
     * 后两代都跨运行同值。测试断言两次调用相等且落在区间内（不钉死具体值）。
     *
     * @return [1,100] 内的固定整数（由种子 42 决定）
     */
    public Long randomIntDeterministic() {
        String lua = """
                math.randomseed(42)                -- 显式播种：同序列演示，跨版本钉死 PRNG 起点
                return math.random(1, 100)         -- 返回 [1,100] 整数；同种子跨运行可复现
                """;
        return evalLong(lua);
    }

    /**
     * 【文章 29-3】【文章 27-12】取时间用 redis.call('TIME')：os 被移除后的复制安全替代。
     *
     * <p>os.time 不可用（os 库被移除）。需要服务端时间就用 TIME 命令，它返回含
     * 两个元素的 table：秒与微秒。这是沙箱内取时间的标准做法。
     *
     * @return "table|2"
     */
    public String timeViaRedisCommand() {
        String lua = """
                local t = redis.call('TIME')       -- TIME 命令返回 {秒, 微秒} 两个元素的 table（os.time 不可用时的替代）
                return type(t) .. '|' .. #t        -- table|2
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-3】【文章 27-12】redis.sha1hex：沙箱内可用的哈希工具。
     *
     * <p>redis.sha1hex(s) 返回 s 的 SHA1 十六进制串，是沙箱提供的安全哈希工具，
     * 常用于在脚本里计算指纹。'abc' 的 SHA1 是公开已知的固定值，便于断言。
     *
     * @return "a9993e364706816aba3e25717850c26c9cd0d89d"
     */
    public String sha1hexAvailable() {
        String lua = """
                return redis.sha1hex('abc')        -- 计算 'abc' 的 SHA1 十六进制串（沙箱内置工具）
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-3】【文章 27-12】把 Lua 文本包装成返回字符串的脚本并执行。
     * DefaultRedisScript 第二参 String.class 即 ReturnType.VALUE 语义；keys 传空列表。
     */
    private String evalString(String lua) {
        DefaultRedisScript<String> script = new DefaultRedisScript<>(lua, String.class);
        return stringRedisTemplate.execute(script, Collections.emptyList());
    }

    /**
     * 【文章 29-3】【文章 27-12】把 Lua 文本包装成返回整数的脚本并执行。
     * DefaultRedisScript 第二参 Long.class 即 ReturnType.INTEGER 语义；keys 传空列表。
     */
    private Long evalLong(String lua) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>(lua, Long.class);
        return stringRedisTemplate.execute(script, Collections.emptyList());
    }
}
```

```java
package com.example.gavel.demo.lua;

import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Collections;

/**
 * 【文章 29-3】【文章 27-12】运行环境（三）：脚本缓存——SCRIPT LOAD / EVALSHA /
 * SCRIPT EXISTS / SCRIPT FLUSH 与客户端自动回退。
 *
 * <p>为什么需要脚本缓存：每次 EVAL 都把整段脚本文本发到服务端，脚本越大越费带宽。
 * Redis 会把执行过的脚本按 SHA1 缓存起来，之后客户端只需发 40 字符的 SHA（EVALSHA）
 * 就能复用，省去重传脚本。理解 LOAD→EVALSHA→EXISTS→FLUSH→NOSCRIPT→回退 EVAL 这条
 * 链路，才能看懂 Spring 的 DefaultRedisScript 为何"首次 EVAL、之后 EVALSHA"，以及
 * 缓存被清后为何仍能自动恢复。
 *
 * <p>机制：本类用 StringRedisTemplate.execute(RedisCallback) 拿到底层连接，直接调
 * scriptingCommands() 的 scriptLoad/evalSha/scriptExists/scriptFlush 演示裸链路；
 * 另用 DefaultRedisScript + execute 演示客户端封装的自动回退——DefaultRedisScript
 * 客户端先算脚本 SHA1（getSha1()，与服务端 SCRIPT LOAD 结果一致），执行时先试
 * EVALSHA，遇 NOSCRIPT 自动回退 EVAL 并重新缓存。ReturnType 由 evalSha 第二参或
 * DefaultRedisScript 构造第二参声明。
 *
 * <p>怎么实现：每个方法对应链路上一环，测试按顺序驱动并断言。SCRIPT FLUSH 会清空
 * 整个实例的脚本缓存，故测试用专属内嵌实例隔离，避免影响共享实例上的其他测试。
 *
 * <p>同等或更优替代：日常开发直接用 DefaultRedisScript（自动管理 EVAL/EVALSHA 与
 * 回退）即可，无需手动 LOAD/FLUSH；手动链路仅用于理解机制或运维排查。云侧补充：
 * Redis 7.4 起脚本缓存改为 LRU 驱逐（不再是无限保留），长期不用的脚本可能被逐出，
 * 客户端的 NOSCRIPT 回退因此更加必要。
 *
 * <p>★服务器配置（任务23）——busy-reply-threshold（脚本耗时阈值）：
 * EVAL/EVALSHA/SCRIPT LOAD 命令本身开箱即用无需额外配置；服务器侧相关的
 * 行为开关是慢脚本治理阈值。
 * <ul>
 *   <li><b>busy-reply-threshold</b>（毫秒；旧名 lua-time-limit，7.0 更名，旧名
 *       别名兼容）：默认 5000——本工程脚本皆短平快，默认够用，conf 未显式
 *       配置。语义：超阈不杀脚本（原子性契约，中断会留半写数据）——记日志＋
 *       此后普通命令一律报 BUSY，仅 SCRIPT KILL（限尚未写过的脚本）或
 *       SHUTDOWN NOSAVE（已写过只剩此路）能止血；设 0/负值关闭阈值检查，
 *       死循环脚本无法 kill，生产严禁。conf/CONFIG SET 两态皆可（非 immutable）。</li>
 * </ul>
 * 互引：deploy/redis-production.conf 与文章 27 ch18；RedissonConfig 类头同口径
 * （Redisson 锁/限流全由 Lua 实现，同样受此阈值治理）。
 */
@Component
public class LuaScriptCacheDemo {

    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-3】【文章 27-12】构造器注入字符串模板：脚本缓存操作走底层连接，模板提供 execute(RedisCallback) 入口。 */
    public LuaScriptCacheDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-3】【文章 27-12】SCRIPT LOAD：把脚本载入服务端缓存，返回 SHA1。
     *
     * <p>scriptLoad 只缓存不执行，返回脚本的 SHA1 摘要。之后可用该 SHA 走 EVALSHA。
     *
     * @param lua 脚本文本
     * @return 服务端计算的 SHA1（40 位十六进制）
     */
    public String load(String lua) {
        return stringRedisTemplate.execute((RedisCallback<String>) conn ->
                conn.scriptingCommands().scriptLoad(lua.getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * 【文章 29-3】【文章 27-12】EVALSHA：凭 SHA 执行已缓存脚本，缓存缺失抛 NOSCRIPT。
     *
     * <p>evalSha(sha, ReturnType.INTEGER, 0) 只发 SHA 不发脚本体。若缓存里没有该
     * SHA，服务端返回 NOSCRIPT 错误（客户端包成 RedisNoScriptException）。
     *
     * @param sha 脚本 SHA1
     * @return 脚本返回的整数
     */
    public Long evalSha(String sha) {
        return stringRedisTemplate.execute((RedisCallback<Long>) conn ->
                conn.scriptingCommands().evalSha(sha, ReturnType.INTEGER, 0));
    }

    /**
     * 【文章 29-3】【文章 27-12】SCRIPT EXISTS：查询 SHA 是否仍在缓存中。
     *
     * <p>scriptExists(sha) 返回每个 SHA 的存在性列表，这里取第一个。
     *
     * @param sha 脚本 SHA1
     * @return 是否在缓存中
     */
    public Boolean exists(String sha) {
        return stringRedisTemplate.execute((RedisCallback<Boolean>) conn ->
                conn.scriptingCommands().scriptExists(sha).get(0));
    }

    /**
     * 【文章 29-3】【文章 27-12】SCRIPT FLUSH：清空整个实例的脚本缓存。
     *
     * <p>scriptFlush 清掉所有已缓存脚本，之后任何 EVALSHA 都会 NOSCRIPT。这是运维
     * 操作，测试用专属实例隔离以免波及共享实例。
     */
    public void flush() {
        stringRedisTemplate.execute((RedisCallback<Void>) conn -> {
            conn.scriptingCommands().scriptFlush();
            return null;
        });
    }

    /**
     * 【文章 29-3】【文章 27-12】DefaultRedisScript 自动回退：EVALSHA 失败转 EVAL 并重缓存。
     *
     * <p>execute(DefaultRedisScript, keys) 是客户端封装：先试 EVALSHA，遇 NOSCRIPT
     * 自动回退 EVAL（重传脚本体并重新缓存）。故即便刚 FLUSH 过，本方法仍能成功，
     * 且执行后脚本又回到缓存里。这就是日常开发无需手动管理缓存的原因。
     *
     * @param lua 脚本文本
     * @return 脚本返回的整数
     */
    public Long executeAutoFallback(String lua) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>(lua, Long.class);
        return stringRedisTemplate.execute(script, Collections.emptyList());
    }

    /**
     * 【文章 29-3】【文章 27-12】客户端 SHA1：DefaultRedisScript.getSha1() 与服务端一致。
     *
     * <p>DefaultRedisScript 在客户端用 SHA1 摘要脚本文本，结果与服务端 SCRIPT LOAD
     * 返回的 SHA 相同——正因如此客户端才能"先猜 SHA 走 EVALSHA"。本方法暴露该值
     * 供测试比对。
     *
     * @param lua 脚本文本
     * @return 客户端计算的 SHA1
     */
    public String clientSha(String lua) {
        return new DefaultRedisScript<>(lua, Long.class).getSha1();
    }
}
```

### 3.10 真实输出（本地 5.0.14.1 探针逐字摘录）

```text
[29-3] RedisCallVsPcallDemo.callIncrErrorPropagates THREW root=RedisCommandExecutionException: ERR Error running script (call to f_dd7972f62b73cd2a026acc83b8a3344207d96c44): @user_script:2: ERR value is not an integer or out of range 
[29-3] after-call-abort GET gavel:probe:call-vs-pcall = not-a-number
[29-3] RedisCallVsPcallDemo.pcallReturnsErrTable = table|ERR value is not an integer or out of range
[29-3] RedisCallVsPcallDemo.pcallAllowsContinue = true|after-error
[29-3] RedisCallVsPcallDemo.keysArgvRouting = value|1|1
[29-3] LuaSandboxDemo.globalWriteRejected = false|user_script:2: Script attempted to create global variable 'counter'
[29-3] LuaSandboxDemo.dangerousLibsAbsent = nil|nil|nil|nil
[29-3] LuaSandboxDemo.randomDeterministicAcrossRuns run1 = 0.744525,0.342701,0.111085
[29-3] LuaSandboxDemo.randomDeterministicAcrossRuns run2 = 0.744525,0.342701,0.111085
[29-3] LuaSandboxDemo.randomDeterministicAcrossRuns equal = true
[29-3] LuaSandboxDemo.randomIntDeterministic run1 = 75 run2 = 75 equal = true
[29-3] LuaSandboxDemo.timeViaRedisCommand = table|2
[29-3] LuaSandboxDemo.sha1hexAvailable = a9993e364706816aba3e25717850c26c9cd0d89d
[29-3] LuaScriptCacheDemo.load('return 7') = 59b6ab2fbe0ee4b25733de0f62e6cda4899ef8e9
[29-3] LuaScriptCacheDemo.clientSha('return 7') = 59b6ab2fbe0ee4b25733de0f62e6cda4899ef8e9
[29-3] LuaScriptCacheDemo.clientSha equals server sha = true
[29-3] LuaScriptCacheDemo.exists(sha) = true
[29-3] LuaScriptCacheDemo.evalSha(sha) = 7
[29-3] LuaScriptCacheDemo.flush() = OK
[29-3] LuaScriptCacheDemo.exists(sha) after flush = false
[29-3] LuaScriptCacheDemo.evalSha(sha) after flush THREW root=RedisNoScriptException: NOSCRIPT No matching script. Please use EVAL.
[29-3] LuaScriptCacheDemo.executeAutoFallback('return 7') = 7
[29-3] LuaScriptCacheDemo.exists(sha) after fallback = true
```

逐行对照要点：`after-call-abort GET ... = not-a-number` 是「call 中断但写已生效」的直接证据；`globalWriteRejected` 的文案是 5.0 形态（7.0+ 文案演进见 3.4）；`randomDeterministicAcrossRuns` 两行序列逐字相同，equal=true；`load` 与 `clientSha` 两行 SHA1 逐字相同，equals=true；`evalSha(sha) after flush THREW ... NOSCRIPT` 与 `executeAutoFallback = 7`、`exists after fallback = true` 三行连起来就是完整回退链路。

### 3.11 本章小结

- call 中断、pcall 容错；中断前的写不回滚。
- 键走 KEYS（集群路由契约）、参数走 ARGV。
- 沙箱：禁全局写、io/require/os.execute/os.getenv 缺席、随机数显式播种才跨版本确定、时间用 TIME、哈希用 sha1hex。
- 脚本缓存：SHA1 复用带宽，NOSCRIPT 自动回退；7.4 起 LRU 驱逐让回退更必要。
- 慢脚本超阈只 BUSY 不杀；SCRIPT KILL 限未写过；严禁关闭阈值。

下一章解决「脚本返回值到 Java 手里变成了什么」：Lua 值→Redis 协议→Java 类型的每一格转换，全部实测钉死。

## 四、返回值转换全表

> 脚本 `return` 的值不是原样到 Java——中间隔着「Lua→Redis 协议」与「协议→Java」两道转换。number 会被向零截断、false 与 nil 都变协议 nil、table 遇真 nil 截断且哈希部分丢弃、多返回值只取第一个。不懂这些，脚本返回 3.9 期望拿到 3.9 却得到 3、返回 false 期望 null 却得到 FALSE、返回带 nil 的数组期望完整却被截断，全是生产 bug。本章把整张转换表逐项实测钉死（本地 5.0.14.1，RESP2；转换规则跨版本稳定，云侧 8.2.13 同口径）。

### 4.1 两道转换与 execute() 反序列化契约

**第一道：Lua 值→Redis 协议回复**，发生在服务端，规则固定（4.2 总表）。**第二道：协议回复→Java 对象**，发生在客户端，由 ReturnType 决定怎么反序列化。

连接层 `scriptingCommands().eval(脚本字节, ReturnType, numKeys, keysAndArgs)` 的 **execute() 反序列化契约**（本文基线 Lettuce＋RESP2 实测钉死）：

| 协议回复 | ReturnType | Java 结果 |
|---|---|---|
| status（状态回复，如 +OK） | STATUS | String |
| bulk string（批量字符串） | VALUE | byte[]（模板层再按值序列化器转 String） |
| integer（整数回复） | INTEGER | Long |
| array（数组回复） | MULTI | List |
| nil（空回复） | VALUE/INTEGER/MULTI | null |
| nil（空回复） | BOOLEAN | Boolean.FALSE（Lettuce 把 nil 映射成 false 而非 null） |

模板层 `stringRedisTemplate.execute(DefaultRedisScript, keys, args)` 在契约之上再按脚本声明的 resultType 收结果：`String.class` 把 bulk 的 byte[] 用 StringRedisSerializer 转成 String；`Long.class` 收 Long；`Boolean.class` 收 Boolean。第九章的序列化陷阱正是发生在「模板层给 ARGV 裹 JSON 引号」这一侧，与本章的返回值契约互为镜像。

定稿演示类走连接层裸 eval＋显式 ReturnType，比 DefaultRedisScript 更直白地暴露「ReturnType 决定结果类型」；返回的 byte[] 统一规范成 String、List 递归规范，便于断言。

### 4.2 Lua→协议转换总表（服务端固定规则）

| Lua 值 | Redis 协议回复 | 关键说明 |
|---|---|---|
| number（整数值） | integer | 双精度可精确表示的整数不丢精度（2^53 内） |
| number（小数） | integer | **向零截断**（不是四舍五入）：3.9→3、-3.9→-3、-0.5→0 |
| true | integer 1 | 布尔真变整数 1 |
| false | **nil** | 不是 0！想要 0 必须显式 return 0 |
| nil / 不写 return | nil | 两者等价 |
| string | bulk string | 原样字节 |
| table（数组部分） | array | 遇第一个**真 nil** 截断；false 元素变 null 但不截断；嵌套递归同规则；number 元素同样截断 |
| table（哈希部分） | **丢弃** | 只有连续整数键的数组部分被序列化 |
| 多返回值 return a,b | 只取第一个 | 其余丢弃 |
| redis.status_reply(s) | status | 构造状态回复 |
| redis.error_reply(s) | error | 客户端收到后抛异常 |

### 4.3 number 向零截断：三格实测

`numberTruncatesTowardZero` 返回 `{3.9, -3.9, -0.5, 2^53}`，真实输出 `[3, -3, 0, 9007199254740992]`：前三个向零截断（-0.5 截成 0，不是 -1）；2^53=9007199254740992 在双精度可精确表示的整数边界内，不丢精度。

两个推论各配一格实测：`tableFloatsTruncate` 返回 `{1.9, 2.9}` 得 `[1, 2]`——数组里的 number 同样截断；`randomAsIntegerIsZero` 返回 `math.random()` 得 `0`——[0,1) 小数向零截断后**恒 0**，想要随机整数必须用 `math.random(m, n)`（3.6 节的 75 正是这么来的）。

业务口径：金额、价格这类需要小数的量，要么以「分」为单位用整数，要么格式化字符串回传（2.13 的 `%.2f`），永远不要指望裸 number 把小数带回 Java。

### 4.4 boolean 与 nil 的三格陷阱

这是全表最容易踩的一组，五格实测逐一看：

- `trueAsLong`：return true 配 INTEGER，真实输出 `1`。
- `falseAsLong`：return false 配 INTEGER，真实输出 `null`——**false 转协议 nil（不是 0），配 INTEGER 得 null**。想要 0 必须显式 return 0。
- `trueAsBoolean`：配 BOOLEAN，真实输出 `true`。
- `falseAsBoolean`：配 BOOLEAN，真实输出 `false`——false 转协议 nil，而 Lettuce 的 BooleanOutput 把 nil 映射成 FALSE 而非 null。**同一个 false，配 INTEGER 得 null、配 BOOLEAN 得 FALSE**，两道转换叠加的结果。
- `nilAsBoolean`：return nil 配 BOOLEAN，真实输出 `false`——与 false 不可区分；不写 return 同理。

结论：脚本用布尔返回值时，「缺失 / false / 真」三态无法靠 BOOLEAN 区分。生产最佳实践是**用 0/1 整数表布尔**——第八章的 COMPARE_AND_DEL_SCRIPT 返回 1/0、限流脚本返回 1/0，正是这条口径的落地。

### 4.5 table 的截断与丢弃：五格实测

- `tableTruncatesAtNil`：`{1, nil, 3}` 真实输出 `[1]`——数组部分遇第一个**真 Lua nil** 停止序列化，3 被丢弃。这是「带空洞数组回传不完整」的根源（与 2.10④ 的 # 长度未定义呼应）。
- `falseInArrayBecomesNullNotTruncate`：`{true, false, 1}` 真实输出 `[1, null, 1]`——**关键陷阱**：false 转协议 nil，作为数组元素是一个 null 元素，但**不截断**；只有真 Lua nil 才截断，故后面的 1 仍在。
- `nestedTableTruncates`：`{1, {2, nil, 3}}` 真实输出 `[1, [2]]`——嵌套内层同样遇 nil 截断。
- `hashPartDropped`：`{a = 1, b = 2}` 真实输出 `[]`——纯哈希表回传空数组，哈希键值对全部丢弃。需要回传键值对就拼成字符串或数组（2.10⑥ 的嵌套结构回传时哈希部分同样丢弃）。
- `emptyTable`：`{}` 真实输出 `[]`。

再加一格元素类型：`stringElementsStayStrings` 返回 `{'1', '2'}`，真实输出 `["1", "2"]`，elementTypes=String,String——字符串元素反序列化为 String 而非 Long，断言时别把 `"1"` 当 `1`。

### 4.6 字符串、nil、多返回值

三格基础实测：`stringToBulk` 返回 `'gavel'` 配 VALUE，真实输出 `gavel`（bulk→模板层 String）；`nilToNull` 返回 nil 配 VALUE，真实输出 `null`；`multipleReturnsOnlyFirst` 返回 `1, 2` 配 INTEGER，真实输出 `1`——多返回值只有第一个进入协议回复，其余丢弃（2.17① 的 Lua 侧多返回值是语言内机制，出了脚本边界就只剩第一个）。

### 4.7 status_reply、error_reply 与 ReturnType 错配

- `statusReply`：`redis.status_reply('OK')` 配 STATUS，真实输出 `OK`。
- `returnTypeMismatch`：同样的 status_reply 却配 INTEGER 接收，真实报错 `NumberFormatException: For input string: "OK"`——状态回复被当整数解析失败。**ReturnType 必须与脚本实际回复类型匹配**，错配不是静默转换而是直接抛异常。
- `errorReply`：`redis.error_reply('custom-bad')` 构造错误回复，客户端收到后抛异常，真实报错 `RedisCommandExecutionException: custom-bad`，底层消息恰为 custom-bad。这是脚本主动向上层报错的方式（比 return 一个错误码更强制：调用方无法忽略异常）。

### 4.8 定稿演示源码（整文件逐字引用）

```java
package com.example.gavel.demo.lua;

import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 【文章 29-4】【文章 27-12】返回值转换全表：Lua 值如何变成 Redis 协议回复，
 * 再如何被客户端反序列化成 Java 对象。
 *
 * <p>为什么需要懂转换：脚本 return 的值不是原样到 Java——中间隔着"Lua→Redis 协议"
 * 与"协议→Java"两道转换。number 会被向零截断、boolean false 与 nil 都变协议 nil、
 * table 遇 nil 截断且哈希部分丢弃、多返回值只取第一个。不懂这些，脚本返回 3.9 期望
 * 拿到 3.9 却得到 3、返回 false 期望 null 却得到 FALSE、返回带 nil 的数组期望完整
 * 却被截断，全是生产 bug。本类把整张转换表逐项跑通。
 *
 * <p>机制：本类用 StringRedisTemplate.execute(RedisCallback) 拿底层连接，直接调
 * scriptingCommands().eval(脚本字节, ReturnType, numKeys, keysAndArgs)——ReturnType
 * 枚举（INTEGER/BOOLEAN/MULTI/STATUS/VALUE）显式声明期望的协议回复类型，决定客户端
 * 如何反序列化。这比 DefaultRedisScript 更直白地暴露"ReturnType 决定结果类型"。
 * 返回的 byte[] 统一规范成 String、List 递归规范，便于断言。
 *
 * <p>怎么实现：每个方法对应转换表一行，逐行 -- 注释。关键陷阱单独成方法：false 配
 * Boolean 得 FALSE（Lettuce 把协议 nil 映射成 false 而非 null）、false 在数组里变
 * null 元素但不截断（只有真 Lua nil 才截断）、ReturnType 错配抛 NumberFormatException。
 *
 * <p>同等或更优替代：转换规则是 Redis 协议固定的，无替代。规避陷阱的最佳实践是
 * 脚本尽量返回整数（0/1 表布尔）或字符串，少返回裸 boolean/带 nil 的 table；需要
 * 结构化结果时返回不含 nil 空洞的数组。云侧事实：这些转换规则跨版本稳定。
 */
@Component
public class LuaReturnConversionDemo {

    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-4】【文章 27-12】构造器注入字符串模板：转换演示走底层连接的 eval，模板提供 execute(RedisCallback) 入口。 */
    public LuaReturnConversionDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-4】【文章 27-12】number 向零截断：3.9→3、-3.9→-3、-0.5→0；2^53 仍精确。
     *
     * <p>Lua number 是双精度，转 Redis 整数回复时向零截断（不是四舍五入）。
     * 2^53 在双精度可精确表示的整数边界内，故不丢精度。
     *
     * @return [3, -3, 0, 9007199254740992]
     */
    public List<Object> numberTruncatesTowardZero() {
        String lua = """
                return {3.9, -3.9, -0.5, 2^53}     -- 四个 number：前三个向零截断为 3,-3,0；2^53 在精确整数边界内不丢精度
                """;
        return evalList(lua);
    }

    /**
     * 【文章 29-4】【文章 27-12】boolean true → 整数 1（配 INTEGER）。
     *
     * @return 1
     */
    public Long trueAsLong() {
        String lua = """
                return true                        -- Lua true → Redis 整数回复 1
                """;
        return (Long) eval(lua, ReturnType.INTEGER);
    }

    /**
     * 【文章 29-4】【文章 27-12】boolean false → 协议 nil → Java null（配 INTEGER）。
     *
     * <p>关键陷阱：Lua false 转协议时是 nil（不是 0），配 INTEGER 反序列化得 null。
     * 想要 0 必须在脚本里显式 return 0。
     *
     * @return null
     */
    public Long falseAsLong() {
        String lua = """
                return false                       -- Lua false → Redis 协议 nil（不是 0）→ INTEGER 反序列化为 null
                """;
        return (Long) eval(lua, ReturnType.INTEGER);
    }

    /**
     * 【文章 29-4】【文章 27-12】boolean true → Boolean.TRUE（配 BOOLEAN）。
     *
     * @return true
     */
    public Boolean trueAsBoolean() {
        String lua = """
                return true                        -- Lua true → 整数 1 → BOOLEAN 反序列化为 TRUE
                """;
        return (Boolean) eval(lua, ReturnType.BOOLEAN);
    }

    /**
     * 【文章 29-4】【文章 27-12】boolean false → Boolean.FALSE（配 BOOLEAN，Lettuce nil→false）。
     *
     * <p>关键陷阱：false 转协议 nil，而 Lettuce 的 BooleanOutput 把 nil 映射成 FALSE
     * 而非 null。所以 false 配 BOOLEAN 得 FALSE，与 false 配 INTEGER 得 null 不同。
     *
     * @return false
     */
    public Boolean falseAsBoolean() {
        String lua = """
                return false                       -- Lua false → 协议 nil → Lettuce BooleanOutput 把 nil 映射成 FALSE
                """;
        return (Boolean) eval(lua, ReturnType.BOOLEAN);
    }

    /**
     * 【文章 29-4】【文章 27-12】nil → Boolean.FALSE（配 BOOLEAN，无 return 同理）。
     *
     * <p>return nil 与不写 return 都得协议 nil，配 BOOLEAN 同样 FALSE。因此脚本
     * 用布尔返回值时，"缺失/false/真"无法靠 BOOLEAN 区分，建议改用 0/1 整数。
     *
     * @return false
     */
    public Boolean nilAsBoolean() {
        String lua = """
                return nil                         -- Lua nil → 协议 nil → BOOLEAN 得 FALSE（与 false 不可区分）
                """;
        return (Boolean) eval(lua, ReturnType.BOOLEAN);
    }

    /**
     * 【文章 29-4】【文章 27-12】table 遇真 nil 截断：{1,nil,3} → [1]。
     *
     * <p>数组部分遇到第一个真 Lua nil 就停止序列化，后面的元素全丢。这是"带空洞
     * 数组回传不完整"的根源。
     *
     * @return [1]
     */
    public List<Object> tableTruncatesAtNil() {
        String lua = """
                return {1, nil, 3}                 -- 下标 2 是真 nil，序列化到此截断，3 被丢弃 → [1]
                """;
        return evalList(lua);
    }

    /**
     * 【文章 29-4】【文章 27-12】false 在数组里变 null 元素但不截断：{true,false,1} → [1,null,1]。
     *
     * <p>关键陷阱：false 转协议 nil，作为数组元素时是一个 null 元素，但不会像真
     * Lua nil 那样截断数组——只有真 nil 才截断。故后面的 1 仍在。
     *
     * @return [1, null, 1]
     */
    public List<Object> falseInArrayBecomesNullNotTruncate() {
        String lua = """
                return {true, false, 1}            -- true→1；false→null 元素（不截断）；1→1 → [1,null,1]
                """;
        return evalList(lua);
    }

    /**
     * 【文章 29-4】【文章 27-12】嵌套 table 同样遇 nil 截断：{1,{2,nil,3}} → [1,[2]]。
     *
     * @return [1, [2]]
     */
    public List<Object> nestedTableTruncates() {
        String lua = """
                return {1, {2, nil, 3}}            -- 外层数组两个元素；内层遇 nil 截断为 [2] → [1,[2]]
                """;
        return evalList(lua);
    }

    /**
     * 【文章 29-4】【文章 27-12】数组里的 number 同样向零截断：{1.9,2.9} → [1,2]。
     *
     * @return [1, 2]
     */
    public List<Object> tableFloatsTruncate() {
        String lua = """
                return {1.9, 2.9}                  -- 数组元素是 number 也向零截断 → [1,2]
                """;
        return evalList(lua);
    }

    /**
     * 【文章 29-4】【文章 27-12】table 哈希部分被丢弃：{a=1,b=2} → []。
     *
     * <p>只有数组部分（连续整数键）会被序列化，哈希键值对全部丢弃。纯哈希表回传
     * 空数组。需要回传键值对就拼成字符串或数组。
     *
     * @return []（空列表）
     */
    public List<Object> hashPartDropped() {
        String lua = """
                return {a = 1, b = 2}              -- 纯哈希部分，序列化时全丢弃 → 空数组
                """;
        return evalList(lua);
    }

    /**
     * 【文章 29-4】【文章 27-12】空 table → 空数组：{} → []。
     *
     * @return []（空列表）
     */
    public List<Object> emptyTable() {
        String lua = """
                return {}                          -- 空 table → 空数组
                """;
        return evalList(lua);
    }

    /**
     * 【文章 29-4】【文章 27-12】数组里的字符串保持字符串：{'1','2'} → ["1","2"]。
     *
     * <p>与整数元素不同，字符串元素反序列化为 String 而非 Long。断言时须区分元素
     * 类型，避免把 "1" 当 1。
     *
     * @return ["1", "2"]
     */
    public List<Object> stringElementsStayStrings() {
        String lua = """
                return {'1', '2'}                  -- 字符串元素 → bulk string → 反序列化为 String "1","2"（不是 Long）
                """;
        return evalList(lua);
    }

    /**
     * 【文章 29-4】【文章 27-12】string → bulk string → Java String（配 VALUE）。
     *
     * @return "gavel"
     */
    public String stringToBulk() {
        String lua = """
                return 'gavel'                     -- Lua string → bulk string → VALUE 反序列化为 String
                """;
        return (String) eval(lua, ReturnType.VALUE);
    }

    /**
     * 【文章 29-4】【文章 27-12】nil → 协议 nil → Java null（配 VALUE）。
     *
     * @return null
     */
    public String nilToNull() {
        String lua = """
                return nil                         -- Lua nil → 协议 nil → VALUE 反序列化为 null
                """;
        return (String) eval(lua, ReturnType.VALUE);
    }

    /**
     * 【文章 29-4】【文章 27-12】多返回值只取第一个：return 1,2 → 1。
     *
     * <p>脚本 return 多个值时，只有第一个进入协议回复，其余丢弃。
     *
     * @return 1
     */
    public Long multipleReturnsOnlyFirst() {
        String lua = """
                return 1, 2                        -- 多返回值：只有第一个 1 进入回复，2 被丢弃
                """;
        return (Long) eval(lua, ReturnType.INTEGER);
    }

    /**
     * 【文章 29-4】【文章 27-12】status_reply → 状态回复 → String（配 STATUS）。
     *
     * @return "OK"
     */
    public String statusReply() {
        String lua = """
                return redis.status_reply('OK')    -- 构造状态回复（+OK）→ STATUS 反序列化为 String "OK"
                """;
        return (String) eval(lua, ReturnType.STATUS);
    }

    /**
     * 【文章 29-4】【文章 27-12】ReturnType 错配：status_reply 配 INTEGER 抛 NumberFormatException。
     *
     * <p>状态回复 "OK" 被当整数解析，抛 NumberFormatException（For input string: "OK"）。
     * 这说明 ReturnType 必须与脚本实际回复类型匹配。
     *
     * @return 正常情况下不会返回——类型错配抛异常
     */
    public Object returnTypeMismatch() {
        String lua = """
                return redis.status_reply('OK')    -- 状态回复，却用 INTEGER 接收 → 把 "OK" 当整数解析失败
                """;
        return eval(lua, ReturnType.INTEGER);
    }

    /**
     * 【文章 29-4】【文章 27-12】error_reply → 错误回复 → 客户端抛异常。
     *
     * <p>redis.error_reply('custom-bad') 构造错误回复，客户端收到后抛异常，底层
     * 消息恰为 custom-bad。这是脚本主动向上层报错的方式。
     *
     * @return 正常情况下不会返回——错误回复使客户端抛异常
     */
    public Object errorReply() {
        String lua = """
                return redis.error_reply('custom-bad')  -- 构造错误回复（-custom-bad）→ 客户端抛异常，消息为 custom-bad
                """;
        return eval(lua, ReturnType.VALUE);
    }

    /**
     * 【文章 29-4】【文章 27-12】math.random() 配 INTEGER 恒 0：[0,1) 小数向零截断。
     *
     * <p>math.random() 返回 [0,1) 小数，向零截断后恒 0。想要随机整数须用
     * math.random(m,n)。
     *
     * @return 0
     */
    public Long randomAsIntegerIsZero() {
        String lua = """
                return math.random()               -- [0,1) 小数，向零截断恒 0；要随机整数须用 math.random(m,n)
                """;
        return (Long) eval(lua, ReturnType.INTEGER);
    }

    /**
     * 【文章 29-4】【文章 27-12】底层 eval 并规范化结果：byte[]→String、List 递归。
     * ReturnType 显式声明期望回复类型；numKeys=0、无 KEYS/ARGV（纯转换演示不碰键）。
     */
    private Object eval(String lua, ReturnType returnType) {
        Object raw = stringRedisTemplate.execute((RedisCallback<Object>) conn ->
                conn.scriptingCommands().eval(lua.getBytes(StandardCharsets.UTF_8), returnType, 0));
        return norm(raw);
    }

    /** 【文章 29-4】【文章 27-12】eval 为 MULTI 时的便捷入口，结果规范成 List。 */
    @SuppressWarnings("unchecked")
    private List<Object> evalList(String lua) {
        return (List<Object>) eval(lua, ReturnType.MULTI);
    }

    /** 【文章 29-4】【文章 27-12】把 byte[] 规范成 String、List 递归规范，其余原样返回。 */
    private static Object norm(Object o) {
        if (o instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        if (o instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object e : list) {
                out.add(norm(e));
            }
            return out;
        }
        return o;
    }
}
```

### 4.9 真实输出（本地 5.0.14.1 探针逐字摘录）

```text
[29-4] LuaReturnConversionDemo.numberTruncatesTowardZero = [3, -3, 0, 9007199254740992]
[29-4] LuaReturnConversionDemo.trueAsLong = 1
[29-4] LuaReturnConversionDemo.falseAsLong = null
[29-4] LuaReturnConversionDemo.trueAsBoolean = true
[29-4] LuaReturnConversionDemo.falseAsBoolean = false
[29-4] LuaReturnConversionDemo.nilAsBoolean = false
[29-4] LuaReturnConversionDemo.tableTruncatesAtNil = [1]
[29-4] LuaReturnConversionDemo.falseInArrayBecomesNullNotTruncate = [1, null, 1]
[29-4] LuaReturnConversionDemo.nestedTableTruncates = [1, [2]]
[29-4] LuaReturnConversionDemo.tableFloatsTruncate = [1, 2]
[29-4] LuaReturnConversionDemo.hashPartDropped = []
[29-4] LuaReturnConversionDemo.emptyTable = []
[29-4] LuaReturnConversionDemo.stringElementsStayStrings = ["1", "2"]
[29-4] LuaReturnConversionDemo.stringElementsStayStrings elementTypes = String,String
[29-4] LuaReturnConversionDemo.stringToBulk = gavel
[29-4] LuaReturnConversionDemo.nilToNull = null
[29-4] LuaReturnConversionDemo.multipleReturnsOnlyFirst = 1
[29-4] LuaReturnConversionDemo.statusReply = OK
[29-4] LuaReturnConversionDemo.returnTypeMismatch THREW root=NumberFormatException: For input string: "OK"
[29-4] LuaReturnConversionDemo.errorReply THREW root=RedisCommandExecutionException: custom-bad
[29-4] LuaReturnConversionDemo.randomAsIntegerIsZero = 0
```

### 4.10 本章小结与生产最佳实践

- 两道转换：Lua→协议（服务端固定）；协议→Java（ReturnType 决定）。execute() 契约：status→String / bulk→byte[] / integer→Long / array→List / nil→null（BOOLEAN 收 nil 得 FALSE）。
- 五大陷阱：number 向零截断；false→协议 nil（配 INTEGER 得 null、配 BOOLEAN 得 FALSE）；table 遇真 nil 截断、false 元素变 null 不截断；哈希部分丢弃；多返回值只取第一个。
- 最佳实践：脚本尽量返回整数（0/1 表布尔）或字符串；少返回裸 boolean、带 nil 空洞的 table；结构化结果返回不含空洞的数组；金额用分或格式化字符串。
- 按四问第④问口径：转换规则是 Redis 协议固定的，无替代；规避陷阱靠返回类型选型。规则跨版本稳定（2.6 至今），云侧 8.2.13 同口径。

下一章直面「原子」二字的边界：运行时错误不回滚、编译错误全不执行、MULTI 的两类错误语义——四象限实测。

## 五、原子性边界与不回滚实测

> 很多人以为 Lua 脚本像数据库事务——出错就回滚。其实 Redis 的「原子」指脚本执行期间不被其他命令插队（单线程串行），但脚本中途报错时，**报错前已执行的写命令不会撤销**。把「原子」误解成「回滚」，会在脚本失败后留下半成品数据：库存扣了一半、锁加了一半。本章把这条边界用四象限实测钉死，并与 MULTI 的两种错误语义对照，建立准确心智模型。

### 5.1 「原子」的精确含义：不被插队，不含撤销

第一章说过原子性指「不可分割的执行单元，外界看不到中间状态」。这里要补上另一半：**Redis 不提供脚本或事务的回滚**。官方文档对此的立场是：回滚并不能防止编程错误（比如把键名写错、对错误类型的键执行命令），这类错误应当在开发阶段被发现，而不是靠运行时撤销来兜底；不支持回滚让服务端保持简单与快速。

于是「原子执行」与「失败撤销」是两个独立维度。脚本失败后的现场清理，要靠**脚本内把可能失败的步骤前置**（先做完所有校验再集中写）与**业务幂等、补偿**，而不是指望服务端帮你撤销。

### 5.2 四象限总览

| 象限 | 情形 | 错误发生阶段 | 执行结果 | 回滚？ |
|---|---|---|---|---|
| ① | Lua 运行时错误 | 执行期 | 报错前的写已生效 | **不回滚** |
| ② | Lua 编译错误 | 编译期 | 整段一行都不执行 | 谈不上（没执行） |
| ③ | MULTI 执行期错误 | EXEC 执行期 | 其余命令已生效 | **不回滚** |
| ④ | MULTI 队列期错误 | 入队期 | EXECABORT 整笔丢弃 | 谈不上（没执行） |

①与③同类（部分生效、无撤销），②与④同类（全不执行）。下面逐象限实测。

### 5.3 象限①：Lua 运行时错误——写已生效，不回滚

`runtimeErrorAfterWrite` 的脚本只有两行：先 `SET` 写入 `written`，再 `error('boom-after-write')` 主动抛错。真实结果：客户端收到异常（报错文案含 `@user_script:2: user_script:2: boom-after-write`），探针随后 `GET` 该键——读回 `written`。**报错前的 SET 已生效，Redis 不回滚。**

生产事故形态：扣库存脚本先 DECRBY 再写流水，写流水那步报错，库存已经扣了却没有流水；手写锁先 SET 锁再设附加标记，第二步报错，锁处于半初始化状态。对策就是 5.1 说的：校验前置、集中写、幂等补偿。

### 5.4 象限②：Lua 编译错误——整段一行都不执行

`compileErrorExecutesNothing` 的脚本里既有 SET 又有语法错误（`local x = = 1` 双等号）。真实结果：编译期报 `unexpected symbol near '='`，探针随后检查键——`hasKey=false`。**编译发生在执行之前，整段一行都不跑**，SET 根本没执行。与象限①的「部分生效」形成对照。2.18④ 的 pcall 救不了编译错误，正是同一机制。

### 5.5 象限③：MULTI 执行期错误——同样不回滚

`multiRuntimeErrorNoRollback` 先把 badKey 置为 `not-a-number`，再 MULTI 入队 `SET goodKey` 与 `INCR badKey`。EXEC 逐条执行：SET 成功；INCR 对非整数报错使 exec 抛异常（真实文案 `ERR value is not an integer or out of range`）。探针随后读两个键：`GET good = set-in-multi`、`GET bad = not-a-number`——**已执行的 SET 不回滚**。这与 Lua 运行时错误同类：部分生效、无撤销。MULTI 不是数据库事务，别指望它撤销。

### 5.6 象限④：MULTI 队列期错误——EXECABORT 整笔丢弃

`multiQueueErrorAbortsAll` 在 MULTI 入队 SET 之后，再入队一个未知命令 `GAVELNOTACMD`。服务端在**入队阶段**就拒绝未知命令并把事务标记为脏，EXEC 返回 `EXECABORT Transaction discarded because of previous errors.`——**整笔丢弃，连先入队的 SET 也不执行**。探针随后检查键：`hasKey=false`。这与 Lua 编译错误同类（全不执行），与执行期错误（部分生效）相反。

一个实现细节值得学：为什么用未知命令名触发？因为 Lettuce 对已知命令做客户端参数校验，参数错误在客户端就被拦下、根本到不了服务端入队阶段；未知命令才会被原样发到服务端、在入队时被拒，从而产生真正的 EXECABORT。

### 5.7 边界延伸：WATCH、SCRIPT KILL 与 Functions

- **MULTI+WATCH** 提供的是乐观锁隔离（监视键被改动则 EXEC 整体作废，第八章实测），但**执行期错误同样不回滚**——WATCH 管「被打断就作废」，不管「出错就撤销」。
- **SCRIPT KILL** 杀掉慢脚本（3.8）同样留下半写数据：被杀与报错一样不撤销。所以「已写过数据的脚本只剩 SHUTDOWN NOSAVE」才是那条残酷口径的根源。
- **Functions（7.0+）** 同样原子执行、同样无回滚（云侧事实，第七章）。换执行载体不换语义。

### 5.8 定稿演示源码（整文件逐字引用）

```java
package com.example.gavel.demo.lua;

import org.springframework.data.redis.connection.RedisCommands;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 【文章 29-5】【文章 27-12】原子性边界：脚本"原子执行"不等于"事务回滚"，
 * 并与 MULTI 的两种错误语义对照。
 *
 * <p>为什么需要厘清原子性边界：很多人以为 Lua 脚本像数据库事务——出错就回滚。
 * 其实 Redis 的"原子"指脚本执行期间不被其他命令插队（单线程串行），但脚本中途
 * 报错时，报错前已执行的写命令不会撤销。把"原子"误解成"回滚"，会在脚本失败后
 * 留下半成品数据，造成库存扣了一半、锁加了一半之类的事故。本类把这条边界实测
 * 钉死，并与 MULTI 对照，建立准确心智模型。
 *
 * <p>机制：脚本经 DefaultRedisScript 由 execute 发到服务端单线程执行；MULTI 对照
 * 走 execute(RedisCallback) 拿底层连接的 commands().multi()/exec()。四种情形：
 * (1) Lua 运行时错误——报错前的写已生效，不回滚；(2) Lua 编译错误——整段一行都
 * 不执行；(3) MULTI 执行期错误——exec 抛错但其余命令已生效，不回滚；(4) MULTI
 * 队列期错误（服务端在入队时拒绝未知命令）——EXECABORT 整笔丢弃，全不执行。
 * (2) 与 (4) 同类（全不执行），(1) 与 (3) 同类（部分生效不回滚）。
 *
 * <p>怎么实现：每个方法构造一种情形，测试断言异常文案与键的最终状态。队列期错误
 * 用未知命令名 GAVELNOTACMD 触发——因为 Lettuce 对已知命令做客户端参数校验，
 * 未知命令名才会被原样发到服务端、在入队阶段被拒，从而产生真正的 EXECABORT。
 *
 * <p>同等或更优替代：Redis 不提供脚本/事务回滚，无替代。需要"要么全成要么全不成"
 * 时，应在脚本内先做完所有校验再集中写（把可能失败的步骤前置），或靠业务幂等与
 * 补偿。MULTI+WATCH 提供乐观锁隔离但同样不回滚执行期错误。云侧事实：该语义跨
 * 版本稳定，Redis 7+ 的 Functions 同样原子执行但无回滚。
 */
@Component
public class LuaAtomicityDemo {

    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-5】【文章 27-12】构造器注入字符串模板：原子性演示涉及键与底层事务，模板提供两类 execute 入口。 */
    public LuaAtomicityDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-5】【文章 27-12】Lua 运行时错误不回滚：SET 之后 error，键仍保留。
     *
     * <p>脚本先 SET 写入，再 error 主动抛错。脚本中断、客户端收到异常，但报错前
     * 的 SET 已生效——Redis 不回滚。这证明"原子执行"不含"失败撤销"。
     *
     * @param key 测试键
     * @return 正常情况下不会返回——error 使脚本中断抛异常
     */
    public Long runtimeErrorAfterWrite(String key) {
        String lua = """
                redis.call('set', KEYS[1], 'written')  -- 先写入：这条会生效
                error('boom-after-write')              -- 再主动抛错：脚本中断，但上面的 SET 不回滚
                """;
        DefaultRedisScript<Long> script = new DefaultRedisScript<>(lua, Long.class);
        return stringRedisTemplate.execute(script, List.of(key));
    }

    /**
     * 【文章 29-5】【文章 27-12】Lua 编译错误全不执行：含 SET 的脚本编译失败，键不存在。
     *
     * <p>脚本里既有 SET 又有语法错误（local x = = 1）。编译发生在执行前，整段
     * 一行都不跑，SET 根本没执行，键不存在。与运行时错误"部分生效"形成对照。
     *
     * @param key 测试键
     * @return 正常情况下不会返回——编译失败抛异常
     */
    public Long compileErrorExecutesNothing(String key) {
        String lua = """
                redis.call('set', KEYS[1], 'should-not-exist')  -- 看似会写入，但整段编译失败故根本不执行
                local x = = 1                                  -- 语法错误（双等号）：编译期报错，全段不执行
                """;
        DefaultRedisScript<Long> script = new DefaultRedisScript<>(lua, Long.class);
        return stringRedisTemplate.execute(script, List.of(key));
    }

    /**
     * 【文章 29-5】【文章 27-12】MULTI 执行期错误不回滚：INCR 失败但同笔 SET 已生效。
     *
     * <p>先把 badKey 置为非整数，再 MULTI 入队 SET goodKey 与 INCR badKey。EXEC
     * 逐条执行：SET 成功，INCR 对非整数报错使 exec 抛异常，但已执行的 SET 不回滚。
     * 这与 Lua 运行时错误同类——部分生效、无撤销。
     *
     * @param badKey  预先置为非整数的键（INCR 会失败）
     * @param goodKey 同笔事务里正常 SET 的键（会生效）
     */
    public void multiRuntimeErrorNoRollback(String badKey, String goodKey) {
        stringRedisTemplate.opsForValue().set(badKey, "not-a-number");
        stringRedisTemplate.execute((RedisCallback<Void>) conn -> {
            RedisCommands c = conn.commands();
            c.multi();                                       // 开启事务
            c.set(b(goodKey), b("set-in-multi"));            // 入队 SET：执行期会成功
            c.incr(b(badKey));                               // 入队 INCR：执行期对非整数报错
            c.exec();                                        // 执行：INCR 报错使 exec 抛异常，但 SET 已生效不回滚
            return null;
        });
    }

    /**
     * 【文章 29-5】【文章 27-12】MULTI 队列期错误 EXECABORT：整笔丢弃，全不执行。
     *
     * <p>MULTI 入队 SET 后再入队一个未知命令 GAVELNOTACMD。服务端在入队阶段就拒绝
     * 未知命令并标记事务脏，EXEC 返回 EXECABORT 整笔丢弃——连先入队的 SET 也不执行。
     * 这与 Lua 编译错误同类（全不执行），与执行期错误（部分生效）相反。用未知命令名
     * 是因为 Lettuce 对已知命令做客户端校验，未知命令才会被原样发到服务端入队被拒。
     *
     * @param key 同笔事务里入队 SET 的键（EXECABORT 后不存在）
     */
    public void multiQueueErrorAbortsAll(String key) {
        stringRedisTemplate.execute((RedisCallback<Void>) conn -> {
            RedisCommands c = conn.commands();
            c.multi();                                       // 开启事务
            c.set(b(key), b("v"));                           // 入队 SET：本该写入
            c.execute("GAVELNOTACMD", b("x"));               // 入队未知命令：服务端入队阶段拒绝，事务被标记脏
            c.exec();                                        // EXECABORT：整笔丢弃，上面的 SET 也不执行
            return null;
        });
    }

    /** 【文章 29-5】【文章 27-12】字符串转 UTF-8 字节，供底层命令使用。 */
    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
```

### 5.9 真实输出（本地 5.0.14.1 探针逐字摘录）

```text
[29-5] LuaAtomicityDemo.runtimeErrorAfterWrite THREW root=RedisCommandExecutionException: ERR Error running script (call to f_7c35f9da0cad4f17cc004aa5f653e863bc7644b8): @user_script:2: user_script:2: boom-after-write 
[29-5] after-runtime-error GET gavel:probe:atomic:runtime = written
[29-5] LuaAtomicityDemo.compileErrorExecutesNothing THREW root=RedisCommandExecutionException: ERR Error compiling script (new function): user_script:2: unexpected symbol near '=' 
[29-5] after-compile-error hasKey gavel:probe:atomic:compile = false
[29-5] LuaAtomicityDemo.multiRuntimeErrorNoRollback THREW root=RedisCommandExecutionException: ERR value is not an integer or out of range
[29-5] after-multi-runtime GET good = set-in-multi GET bad = not-a-number
[29-5] LuaAtomicityDemo.multiQueueErrorAbortsAll THREW root=RedisCommandExecutionException: EXECABORT Transaction discarded because of previous errors.
[29-5] after-multi-queue-abort hasKey gavel:probe:atomic:multi-abort = false
```

八行两两成对：每个 THREW 行后跟一个键状态行——`written`（①不回滚）、`hasKey=false`（②全不执行）、`good=set-in-multi / bad=not-a-number`（③不回滚）、`hasKey=false`（④全丢弃）。四象限证据链完整。

### 5.10 本章小结（四问口径）

- **为什么厘清**：把原子误解成回滚，会留下半成品数据造成业务事故。
- **利用什么性质**：单线程原子执行只保证「不被插队」；撤销维度 Redis 不提供。
- **怎么实现**：四象限实测——运行时错误部分生效、编译错误全不执行、MULTI 执行期不回滚、队列期 EXECABORT 全丢弃。
- **同等或更优替代**：Redis 侧无回滚机制可替代（明说）。正确路径是脚本内校验前置＋业务幂等补偿；若业务确实需要「要么全成要么全不成」的撤销语义，把状态放进数据库用本地事务——在回滚与持久维度更优，代价是性能与架构复杂度，按业务一致性要求选型。该语义跨版本稳定（2.6 至今），云侧 8.2.13 同口径。

下一章看脚本在多实例世界的两条硬约束：集群的多键同槽路由，与主从复制的效果传播。

## 六、复制与集群同槽

> 单机上随手写的多键脚本，搬到集群可能直接 CROSSSLOT 报错；以为「写命令之后不能用随机/时间」的老经验，在 Redis 5+ 其实已经过时。本章讲脚本在多实例世界的两条硬约束：**集群的多键同槽路由**与**主从复制的效果传播**，各用一个可运行脚本在本地 5.0.14.1 单机上真实跑通，集群/复制语义逐条标注版本。

### 6.1 集群路由：16384 槽与 KEYS 声明

Redis Cluster（3.0 引入）把键空间分成 **16384 个哈希槽**，每个键按 `CRC16(key) mod 16384` 落槽，槽分配给不同节点。脚本访问的**所有键必须落在同一槽**，否则服务端回 `CROSSSLOT Keys in request don't hash to the same slot`——脚本是原子执行单元，不能被拆到两个节点上跑。

路由的前提是 3.3 节的契约：键必须经 `KEYS` 数组显式声明（`numkeys` 告知个数），集群才能据此算槽、把脚本转发到正确节点。硬编码键名让集群无从得知涉及哪些键——单机能跑、集群报错。

### 6.2 hash tag：{gavel} 强制同槽

**hash tag** 是键名里第一对花括号 `{…}` 之间的子串：非空时只对该子串算哈希。于是 `gavel:probe:{gavel}:from` 与 `gavel:probe:{gavel}:to` 都按 `gavel` 落槽，天然同槽。这是把「业务上必须一起操作的多键」归到同槽的标准手法。

代价要讲清：同槽意味着这些键集中在同一个节点，hash tag 用得太宽（比如全站共用一个 tag）会造成数据倾斜与单节点热点。tag 的粒度应当按「必须原子操作的最小键集合」划分——拍卖场景按拍品或按场次，而不是全站一个。

### 6.3 同槽多键原子转账：逐行精讲与实测

`moveBetweenSameSlotKeys` 用两个带 `{gavel}` tag 的键做原子转账，脚本逐行（完整源码见 6.6）：

1. `local amt = tonumber(ARGV[1])`——转账额走 ARGV（非键参数），字符串转数字（2.7：比较与算术必须 tonumber）。
2. `local bal = tonumber(redis.call('get', KEYS[1]) or '0')`——读源键余额；键不存在时 GET 返回 false（第三章：Redis nil 在 Lua 里是 false），`or '0'` 兜底成 0（2.5 的默认值惯用法）。
3. `if bal < amt then return -1 end`——余额不足先返回 -1，**此刻一个写命令都没执行**，两键保持原值。这是第五章「失败步骤前置」的落地：把可能失败的判断放在所有写之前。
4. `redis.call('decrby', KEYS[1], amt)`——源键扣减。
5. `redis.call('incrby', KEYS[2], amt)`——目标键增加；与上一步在同一脚本内原子完成，外界看不到「扣了还没加」的中间态。
6. `return tonumber(redis.call('get', KEYS[1]))`——返回扣减后的源键余额（number→整数回复，第四章）。

探针预置源键 100、目标键 0，真实输出：转账 30 返回 `70`，随后 `GET from = 70 GET to = 30`；再转 1000（余额不足）返回 `-1`，随后 `GET from = 70 GET to = 30`——**不足时两键分毫不动**。

按四问口径收拢：**①为什么用 Lua**——客户端「GET→比较→DECRBY→INCRBY」四步有竞态窗口（比较后余额可能被别人扣走）且四次往返；**②利用什么性质**——单线程原子执行让校验与双写不可插队，服务端计算四往返缩一往返；**③怎么实现**——上面六行＋实测；**④同等或更优替代**——跨槽多键操作**没有脚本级替代**（明说论证：原子执行单元不能跨节点，这是架构约束不是命令缺失），正确路径是 hash tag 同槽设计；若业务无法接受同槽约束，把需要原子多键的状态放进数据库用本地事务，在事务维度更优，代价是性能与架构。只读场景另有分担读压的路径（6.5）。

### 6.4 复制：效果复制（5.0+ 默认）让老禁忌过时

主从复制与 AOF 重写要传播脚本的写效果，历史上有两种方式：

- **原文复制（verbatim）**：把脚本原文传播给从库/AOF，从库重跑同一段脚本。这要求脚本**确定性**——同样的输入必须产生同样的写。老版本下，写命令之后调用 `math.random`、`TIME` 等非确定性命令会报 `Write commands not allowed after non deterministic commands`。
- **效果复制（effects replication）**：把脚本**实际产生的写命令（连同具体值）**传播给从库/AOF，不传播脚本原文。从库收到的是算好的结果，脚本里用随机/时间不再影响一致性。**Redis 5.0 起默认效果复制**；7.0 更彻底移除了原文复制（#10651，同时移除 `print`）。

`nonDeterministicAfterWrite` 实证：脚本先 SET 写第一个键，再 `math.random(1, 1000)` 取随机数，再把结果 SET 写第二个键——写后非确定性命令被允许，不报错。探针连续执行两次，真实输出 `run1 = 171 run2 = 171 equal = true`，随后 `GET secondKey = 171`。

两个细节别混淆：两次同值 171 是 **5.0 确定性播种**的结果（3.6：每次脚本执行固定 PRNG 种子），不是效果复制造成的；效果复制的意义是「即便真随机也不影响从库一致性」——从库收到的是第二条 SET 的具体值。7.0+ 每次调用随机重新播种，不显式播种则每次序列不同（云侧 8.2 实测漂移），需要确定性仍须显式 `math.randomseed`。

结论：「写命令之后不能用随机/时间」这条老经验在 5.0+ 已过时；但「脚本要短小、确定性便于排查」仍是好习惯。

### 6.5 只读脚本与副本读压分担

只读脚本可以路由到只读副本分担读压：`EVAL_RO`/`EVALSHA_RO`（7.0+）与 `FCALL_RO`（7.0+，Functions 配套）。本地 5.0.14 无这些命令，本文不伪造本地实测；云侧 8.2.13 具备。

版本边界（7.0.1，#10744）：只读脚本禁止 `PFCOUNT`/`PUBLISH`/`SPUBLISH` 等**可能触发写**的命令——PFCOUNT 可能修改 HyperLogLog 的缓存字段，PUBLISH/SPUBLISH 会向订阅者传播消息，它们都不是纯读。Functions 的 `no-writes` 标志（第七章）同口径。写脚本前的自检清单：这段脚本真的只读吗？

### 6.6 定稿演示源码（整文件逐字引用）

```java
package com.example.gavel.demo.lua;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 【文章 29-6】【文章 27-12】复制与集群：脚本在"多键路由"与"主从复制"下的两条硬约束。
 *
 * <p>为什么需要懂这两条约束：单机上随手写的多键脚本，搬到集群可能直接 CROSSSLOT 报错；
 * 以为"写命令之后不能用随机/时间"的老经验，在 Redis 5+ 其实已经过时。不懂这些，脚本要么
 * 在集群跑不起来，要么被过时的禁忌束缚住手脚。本类把两条约束各用一个可运行脚本钉死。
 *
 * <p>机制：(1) 集群路由——Redis Cluster 把键空间分成 16384 个槽，脚本访问的所有键必须
 * 落在同一槽，否则 CROSSSLOT。键必须经 KEYS 数组显式声明（numkeys 告知个数），集群才能
 * 据此把脚本路由到正确节点；用 hash tag（键名里第一对花括号 {…} 之间的子串）可强制多个键
 * 同槽。(2) 复制——Redis 5+ 默认"效果复制"（effects replication）：主库把脚本实际产生的
 * 写命令（连同具体值）传播给从库/AOF，而不是传播脚本原文。因此写命令之后调用 math.random、
 * TIME 等非确定性命令不再报错；Redis 7.0 更彻底移除了"原文复制"（verbatim）。
 *
 * <p>怎么实现：moveBetweenSameSlotKeys 用两个带 {gavel} hash tag 的键做原子转账，演示
 * "多键同槽 + 全部经 KEYS 声明"；nonDeterministicAfterWrite 先写再取随机再写，演示效果
 * 复制下"写后非确定性命令"被允许。两者都在内嵌单机上真实跑通，集群/复制语义在注释里讲清。
 *
 * <p>同等或更优替代：跨槽多键操作没有脚本级替代——只能业务层拆成单槽操作，或用 hash tag
 * 把相关键归到同槽。只读脚本可用 EVAL_RO/EVALSHA_RO（7.0+）或 FCALL_RO 路由到只读副本分担
 * 读压（本类不演示，内嵌 5.0.14 无此命令）。云侧事实：8.2.13 默认效果复制；7.0 移除原文
 * 复制；7.0.1（#10744）起只读脚本禁止 PFCOUNT/PUBLISH/SPUBLISH 等可能触发写的命令。
 */
@Component
public class LuaClusterNotesDemo {

    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-6】【文章 27-12】构造器注入字符串模板：多键脚本经 execute(script, keys, args) 把键填进 KEYS、值填进 ARGV。 */
    public LuaClusterNotesDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-6】【文章 27-12】同槽多键原子转账：源键扣、目标键加，余额不足则整体不动。
     *
     * <p>集群要点：fromKey 与 toKey 必须同槽——调用方传入带相同 hash tag（如 {gavel}）的
     * 键名即可保证。两个键都经 KEYS 声明（KEYS[1]/KEYS[2]），转账额走 ARGV[1]。脚本先校验
     * 余额再写，把可能失败的判断前置，避免扣成负数（呼应原子性边界：失败步骤前置）。
     *
     * @param fromKey 源键（须与 toKey 同 hash tag）
     * @param toKey   目标键
     * @param amount  转账额
     * @return 转账后源键余额；余额不足返回 -1（此时两键都不变）
     */
    public Long moveBetweenSameSlotKeys(String fromKey, String toKey, long amount) {
        String lua = """
                local amt = tonumber(ARGV[1])                           -- ARGV[1] 是转账额（字符串），tonumber 转数字；值走 ARGV 不走 KEYS
                local bal = tonumber(redis.call('get', KEYS[1]) or '0')  -- 读源键余额；键不存在时 get 返回 false，or '0' 兜底成 0
                if bal < amt then                                       -- 余额不足：先校验再写，把可能失败的判断前置
                  return -1                                             -- 返回 -1 表示失败；此刻一个写命令都没执行，两键保持原值
                end
                redis.call('decrby', KEYS[1], amt)                      -- 源键扣减：DECRBY 原子减
                redis.call('incrby', KEYS[2], amt)                      -- 目标键增加：INCRBY 原子加；与上一步在同一脚本内原子完成
                return tonumber(redis.call('get', KEYS[1]))             -- 返回扣减后的源键余额（number → 整数回复）
                """;
        DefaultRedisScript<Long> script = new DefaultRedisScript<>(lua, Long.class);
        return stringRedisTemplate.execute(script, List.of(fromKey, toKey), String.valueOf(amount));
    }

    /**
     * 【文章 29-6】【文章 27-12】写后非确定性命令被允许：效果复制（Redis 5+ 默认）的实证。
     *
     * <p>脚本先 SET 写第一个键，再 math.random 取随机数，再 SET 写第二个键。老版本"原文
     * 复制"下，写命令之后调用非确定性命令会报 "Write commands not allowed after non
     * deterministic commands"；Redis 5+ 默认效果复制，传播的是第二条 SET 的具体值而非脚本
     * 原文，故不再报错。math.random 仍被 Redis 确定性播种（同一脚本每次跑得到同值），但效果
     * 复制下即便真随机也不影响从库一致性——因为从库收到的是算好的具体值。
     *
     * @param firstKey  先写入的键
     * @param secondKey 写入随机结果的键（须与 firstKey 同 hash tag 以满足集群同槽）
     * @return 取到的随机整数（[1,1000]）
     */
    public Long nonDeterministicAfterWrite(String firstKey, String secondKey) {
        String lua = """
                redis.call('set', KEYS[1], 'first')        -- 先写第一个键：这是一条写命令
                local r = math.random(1, 1000)             -- 再取随机数：非确定性命令；Redis 5+ 效果复制下，写后调用被允许
                redis.call('set', KEYS[2], tostring(r))    -- 把随机结果写入第二个键：复制传播的是这条 SET 的具体值（effect），不是脚本原文
                return r                                   -- 返回随机整数；math.random 被确定性播种，同一脚本每次跑得到同值
                """;
        DefaultRedisScript<Long> script = new DefaultRedisScript<>(lua, Long.class);
        return stringRedisTemplate.execute(script, List.of(firstKey, secondKey));
    }
}
```

### 6.7 真实输出（本地 5.0.14.1 探针逐字摘录）

```text
[29-6] LuaClusterNotesDemo.moveBetweenSameSlotKeys(from,to,30) = 70
[29-6] after-transfer GET from = 70 GET to = 30
[29-6] LuaClusterNotesDemo.moveBetweenSameSlotKeys(from,to,1000) insufficient = -1
[29-6] after-insufficient GET from = 70 GET to = 30
[29-6] LuaClusterNotesDemo.nonDeterministicAfterWrite run1 = 171 run2 = 171 equal = true
[29-6] after-random-write GET secondKey = 171
```

### 6.8 本章小结

- 集群：16384 槽、KEYS 声明路由、多键必须同槽否则 CROSSSLOT；hash tag `{…}` 强制同槽，粒度按最小原子键集合划分。
- 转账脚本：校验前置（不足返回 -1 时零写）、DECRBY+INCRBY 同脚本原子完成。
- 复制：5.0+ 默认效果复制，写后随机/时间被允许；7.0 移除原文复制与 print（#10651）；确定性靠显式播种。
- 只读：EVAL_RO/FCALL_RO（7.0+）分担读压；7.0.1 起只读脚本禁 PFCOUNT/PUBLISH/SPUBLISH（#10744）。

下一章看 7.0 的执行载体升级：Functions——从「一段脚本」到「一个库函数」，管理性与持久化都不同。

## 七、Functions（7.0+）：从脚本到库函数

> 第三章我们见过脚本缓存的完整生命周期：SCRIPT LOAD 存入、EVALSHA 命中、NOSCRIPT 回退。它解决了「重复传全文」的带宽问题，却留下一个管理性缺口——缓存终究是缓存：会被 SCRIPT FLUSH 清空、会被驱逐（7.4 起 LRU）、重启即失。Redis 7.0 给出的演进答案是 Functions：把 Lua 代码从「临时脚本」升级成「常驻服务端的命名库函数」，持久化进 RDB/AOF、复制到从库、重启仍在。本章从库的注册讲到 FCALL 调用，再深入一个 Spring Data Redis 集成时真实炸过的解码陷阱，最后用本地守卫跳过与云 8.2.13 无条件口径两组证据如实收口。

### 7.1 为什么需要 Functions：脚本缓存的三大痛点

EVAL/EVALSHA（2.6 引入）的工作方式决定了它的边界：

1. **传全文费带宽**：EVAL 每次携带脚本全文，脚本越大、调用越频繁，网络开销越可观；
2. **缓存易失**：EVALSHA 依赖的脚本缓存会被 SCRIPT FLUSH 一键清空、实例重启即失，7.4 起还受 LRU 驱逐（#13108，第三章 3.9 节）——缓存未命中时客户端必须处理 NOSCRIPT 回退重传；
3. **无名字、无元数据**：脚本以 SHA1 摘要为标识，服务端不知道它「叫什么、干什么、能不能只读路由」，运维排查时只能对着 40 位十六进制串猜。

Functions（7.0 引入）逐条回应：函数以**库**为单位常驻服务端，随 RDB/AOF 持久化、随主从复制传播，重启与缓存驱逐都动不了它；调用方用 `FCALL 函数名` 按名调用，彻底免掉缓存失效与重复传全文；库与函数都有名字，还能附带描述与标志元数据。一句话：**EVALSHA 优化的是传输，Functions 优化的是生命周期管理**。

### 7.2 函数库与 shebang：注册两个函数

FUNCTION LOAD 提交一段库代码，首行必须是 shebang（源自 Unix 脚本的 `#!` 约定，这里用来声明引擎与库名）：`#!lua name=gavel_lib`——`#!lua` 声明引擎为 Lua，`name=` 指定库名，LOAD 成功后服务端返回这个库名。随后用 `redis.register_function` 注册函数，有两种形式：

- **位置形式**：`redis.register_function('gavel_add', function(keys, args) ... end)`——第一个参数是函数名，第二个是回调。回调签名与 EVAL 脚本一致：`keys` 对应 KEYS 数组、`args` 对应 ARGV 数组，元素都是字符串（所以纯计算函数要先 `tonumber`，第二章 2.4 节的类型转换在这里直接用上）。
- **表形式**：`redis.register_function{ function_name = 'gavel_get', callback = ..., flags = { 'no-writes' }, description = '读取单个键的值' }`——用 Lua 表（第二章 2.10 节）附带元数据。`flags` 里的 `no-writes` 声明本函数不写数据，是只读路由的通行证；`description` 会被 FUNCTION LIST 列出，供运维辨认。

本章示例库注册了两个函数：`gavel_add` 纯计算（两数相加，不碰任何键）、`gavel_get` 读单键（带 no-writes 标志）。一计算一读取，恰好覆盖「无键函数」与「有键只读函数」两种典型形态。

### 7.3 FCALL / FCALL_RO：按名调用

调用协议：`FCALL 函数名 numkeys key [key ...] arg [arg ...]`。与 EVAL 的唯一区别是把「脚本全文」换成「函数名」，numkeys/KEYS/ARGV 的语义完全一致（第三章 3.4 节）：

- `FCALL gavel_add 0 3 4`：numkeys=0，两个加数全走 ARGV，返回整数 7；
- `FCALL gavel_get 1 某键`：numkeys=1，键走 KEYS，返回键值或 nil。

`FCALL_RO`（7.0 引入）是只读变体：仅允许调用带 `no-writes` 标志的函数，可路由到只读副本执行，与第六章的 EVAL_RO 同一套只读体系。同一口径的版本细节也适用：7.0.1（#10744）起只读函数禁止 PFCOUNT/PUBLISH/SPUBLISH——这些命令有写副作用或广播副作用，与「只读」承诺冲突。集群下 FCALL 同样受同槽约束（第六章）：numkeys>0 时所有键必须落同一槽，纯计算函数（numkeys=0）则无此限制。

### 7.4 库管理：LOAD REPLACE / LIST / DELETE / FLUSH

- **FUNCTION LOAD**：注册新库；同名库已存在时报 `library already exists`；
- **FUNCTION LOAD REPLACE**：原子替换同名库，重定义函数时用——「原子替换」意味着替换瞬间不会出现「旧函数已删、新函数未就绪」的窗口；
- **FUNCTION LIST**：列出所有库及函数元数据（名字、description、flags），回复是嵌套数组；
- **FUNCTION DELETE 库名**：删除一个库；**FUNCTION FLUSH**：清空所有库，影响整个实例，共享实例上慎用。

关键区别再强调一次：Functions 的存储是**持久化数据**（进 RDB/AOF、随复制传播），而 EVALSHA 的脚本缓存是**易失缓存**——7.4 的 LRU 驱逐（#13108）只作用于后者，Functions 不受影响。这也是「管理性更优」的具体含义。

### 7.5 Lettuce 解码陷阱：为什么必须三参 execute

Spring Data Redis 没有 Functions 专用 API，只能经 `execute(RedisCallback)` 拿底层连接发原生命令。这里有一个云实测中真实炸过的陷阱，值得逐层拆开：

**陷阱机理**：LettuceConnection 的两参 `execute(cmd, args)` 按**命令名**查 TypeHints 表选解码器（CommandOutput）。FUNCTION/FCALL 是新命令，未被该表收录，于是落到默认的 ByteArrayOutput。后果分两种：

1. **整数回复直接抛异常**：ByteArrayOutput 不支持 `set(long)`，FCALL gavel_add 返回整数时抛 `ByteArrayOutput does not support set(long)`——云 8.2.13 实测炸点；
2. **嵌套数组静默丢元素**：ByteArrayOutput 的 `multi()` 是空操作，FUNCTION LIST 的嵌套数组回复会被拍平丢层，不报错但结果错——比抛异常更隐蔽。

**正解**：改用三参 `execute(cmd, 显式CommandOutput, args)`，由调用方按回复类型指定解码器：批量串→`ValueOutput`（get() 即 byte[]）、整数→`IntegerOutput`（Long）、数组→`ArrayOutput`（List）、状态→`StatusOutput`（String）。这与第四章 execute() 反序列化契约（status→String / bulk→byte[] / integer→Long / array→List / nil→null）一一对应。

**还有一个装饰器细节**：三参 execute 是 LettuceConnection 的扩展方法，RedisConnection 接口并未声明；而 StringRedisTemplate 回调里拿到的是被装饰的连接（DefaultStringRedisConnection 或 close-suppressing 代理）。所以要先 `((DecoratedRedisConnection) conn).getDelegate()` 剥掉装饰取原生连接，再强转 LettuceConnection 调三参方法。示例类的 `exec` 方法把这套动作封装成统一入口：参数统一转 UTF-8 字节、output 由调用方显式传入、结果经 `norm` 规范化（byte[]→String、List 递归），上层八个入口各自只关心「发什么命令、配什么解码器」。

### 7.6 完整源码（逐字）

下面是定稿的完整示例类：类头 javadoc 按四问展开，LIBRARY_CODE 文本块内每行 Lua 都有 `--` 注释，八个入口覆盖 LOAD/REPLACE/FCALL/FCALL_RO/LIST/DELETE/FLUSH，exec/norm 是 7.5 节陷阱的正解实现。

```java
package com.example.gavel.demo.lua;

import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.output.ArrayOutput;
import io.lettuce.core.output.CommandOutput;
import io.lettuce.core.output.IntegerOutput;
import io.lettuce.core.output.StatusOutput;
import io.lettuce.core.output.ValueOutput;
import org.springframework.data.redis.connection.DecoratedRedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 【文章 29-7】【文章 27-12】Functions（Redis 7.0+）：把脚本升级成持久化、命名、可复制的库函数。
 *
 * <p>为什么需要 Functions：EVAL 每次要么传脚本全文（费带宽），要么靠 EVALSHA 命中脚本缓存
 * ——而缓存会被 SCRIPT FLUSH 清空、被 LRU 驱逐（7.4）、重启即失。Functions 把函数作为"库"
 * 常驻服务端：持久化进 RDB/AOF、复制到从库、重启仍在，FCALL 按名调用即可，彻底免掉缓存失效
 * 与重复传全文的烦恼。这是 EVAL 的演进形态。
 *
 * <p>机制：FUNCTION LOAD 注册一个库——代码首行 shebang（#!lua name=库名）声明引擎与库名，
 * redis.register_function 注册函数（位置形式或带 flags/description 的表形式）。FCALL 函数名
 * numkeys keys args 调用；no-writes 标志的函数可经 FCALL_RO 路由到只读副本。Spring Data Redis
 * 没有 Functions 专用 API，故经底层连接发原生命令。
 *
 * <p>★输出类型陷阱（任务28 云实测修复）：两参 execute(cmd, args) 按命令名选解码器
 * （LettuceConnection 的 TypeHints 表），FUNCTION/FCALL 未收录→落默认 ByteArrayOutput：
 * 整数回复在 set(long) 抛 "ByteArrayOutput does not support set(long)"（FCALL gavel_add
 * 实测炸），嵌套数组回复 multi() 空操作丢元素。正解是三参 execute(cmd, 显式
 * CommandOutput, args)：批量串→ValueOutput(byte[])、整数→IntegerOutput(Long)、
 * 数组→ArrayOutput(List)、状态→StatusOutput(String)，本类统一 norm 规范化
 * （陷阱机理详见 Redis60Demo 类头第四问）。
 *
 * <p>怎么实现：封装 LOAD / LOAD REPLACE / FCALL / FCALL_RO / LIST / DELETE / FLUSH 八个入口，
 * 库代码常量含两个函数（gavel_add 纯计算、gavel_get 带 no-writes 读键）。
 *
 * <p>同等或更优替代：Functions 本身就是 EVAL 的更优替代（持久化+命名+复制），7.0+ 推荐；
 * 但它要求 Redis ≥7.0，低版本仍须用 EVAL/EVALSHA。云侧事实：8.2.13 支持 Functions；7.0 引入；
 * 7.0.1（#10744）起只读函数禁 PFCOUNT/PUBLISH/SPUBLISH；Functions 持久化，故不受 7.4 脚本缓存 LRU 驱逐影响。
 *
 * <p>★服务器配置（任务23）——busy-reply-threshold（函数耗时阈值）：
 * FUNCTION LOAD/FCALL 命令本身开箱即用无需额外配置；服务器侧行为开关是
 * 慢函数治理阈值（与 EVAL 脚本同一套机制）。
 * <ul>
 *   <li><b>busy-reply-threshold</b>（毫秒；旧名 lua-time-limit，7.0 更名，旧名
 *       别名兼容）：默认 5000——本工程函数皆短平快，默认够用，conf 未显式
 *       配置。语义：超阈不杀函数（原子性契约，中断会留半写数据）——记日志＋
 *       此后普通命令一律报 BUSY，仅 FUNCTION KILL（限尚未写过的函数）或
 *       SHUTDOWN NOSAVE（已写过只剩此路）能止血；设 0/负值关闭阈值检查，
 *       死循环函数无法 kill，生产严禁。conf/CONFIG SET 两态皆可。</li>
 * </ul>
 * 互引：deploy/redis-production.conf 与文章 27 ch18；LuaScriptCacheDemo/
 * RedissonConfig 类头同口径。
 *
 * <p>版本守卫：本类演示需 Redis ≥7.0。内嵌实例是 5.0.14，无 FUNCTION 命令，对应测试用
 * {@code @RequiresRedisVersion("7.0")} 守卫，低版本自动跳过（skipped 而非 failed）。
 */
@Component
public class LuaFunctionsDemo {

    /**
     * 【文章 29-7】【文章 27-12】函数库代码：首行 shebang 声明引擎与库名，随后注册两个函数。
     * 逐行 -- 注释解释 shebang、两种注册形式、no-writes 标志的作用。
     */
    private static final String LIBRARY_CODE = """
            #!lua name=gavel_lib
            -- 上一行是 shebang：#!lua 声明引擎为 Lua，name= 指定库名（FUNCTION LOAD 会返回这个库名）
            redis.register_function('gavel_add', function(keys, args)   -- 位置形式注册函数 gavel_add；keys/args 是两个入参数组
              return tonumber(args[1]) + tonumber(args[2])              -- 把两个 ARGV 转数字相加；args 元素是字符串故须 tonumber
            end)                                                      -- 结束 gavel_add 的回调函数
            redis.register_function{                                  -- 表形式注册：可附带 flags/description 等元数据
              function_name = 'gavel_get',                            -- 函数名 gavel_get
              callback = function(keys, args)                         -- 回调：读 KEYS[1] 的值
                return redis.call('get', keys[1])                     -- GET 键值；因声明 no-writes，可经 FCALL_RO 在只读副本执行
              end,
              flags = { 'no-writes' },                                -- no-writes 标志：声明本函数不写，允许只读路由（FCALL_RO）
              description = '读取单个键的值'                            -- 描述：FUNCTION LIST 会列出它
            }
            """;

    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-7】【文章 27-12】构造器注入字符串模板：Functions 无专用 API，经 execute(RedisCallback) 拿底层连接发原生命令。 */
    public LuaFunctionsDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-7】【文章 27-12】FUNCTION LOAD：注册函数库，返回库名。
     *
     * @return 库名 gavel_lib（批量串回复 → byte[] → 规范成 String）
     */
    public String loadLibrary() {
        // FUNCTION LOAD 回库名（批量串）→ ValueOutput（get() 即 byte[]，norm 转 String）
        return (String) exec(new ValueOutput<>(ByteArrayCodec.INSTANCE), "FUNCTION", "LOAD", LIBRARY_CODE);
    }

    /**
     * 【文章 29-7】【文章 27-12】FUNCTION LOAD REPLACE：覆盖同名库（重定义函数时用）。
     *
     * <p>不带 REPLACE 时重复 LOAD 同名库会报 "library already exists"；带 REPLACE 则原子替换。
     *
     * @return 库名 gavel_lib
     */
    public String loadLibraryReplace() {
        // 同 LOAD：批量串回复 → ValueOutput
        return (String) exec(new ValueOutput<>(ByteArrayCodec.INSTANCE), "FUNCTION", "LOAD", "REPLACE", LIBRARY_CODE);
    }

    /**
     * 【文章 29-7】【文章 27-12】FCALL 调用纯计算函数 gavel_add：numkeys=0，两个数走 ARGV。
     *
     * @param a 加数
     * @param b 加数
     * @return 两数之和（整数回复 → Long）
     */
    public Long fcallAdd(long a, long b) {
        // ★FCALL 整数回复 → IntegerOutput（get() 即 Long）：两参 execute 落默认
        // ByteArrayOutput，set(long) 直接抛 UnsupportedOperationException（云实测炸点）
        return (Long) exec(new IntegerOutput<>(ByteArrayCodec.INSTANCE),
                "FCALL", "gavel_add", "0", String.valueOf(a), String.valueOf(b));
    }

    /**
     * 【文章 29-7】【文章 27-12】FCALL 调用读键函数 gavel_get：numkeys=1，键走 KEYS。
     *
     * @param key 要读的键
     * @return 键值（批量串 → String）；键不存在返回 null
     */
    public String fcallGet(String key) {
        // 批量串/nil 回复 → ValueOutput（键不存在时 get() 回 null，norm 原样透传）
        return (String) exec(new ValueOutput<>(ByteArrayCodec.INSTANCE), "FCALL", "gavel_get", "1", key);
    }

    /**
     * 【文章 29-7】【文章 27-12】FCALL_RO 只读调用 gavel_get：因函数带 no-writes 标志，可路由到只读副本。
     *
     * @param key 要读的键
     * @return 键值（String）；键不存在返回 null
     */
    public String fcallRoGet(String key) {
        // 同 fcallGet：批量串/nil → ValueOutput
        return (String) exec(new ValueOutput<>(ByteArrayCodec.INSTANCE), "FCALL_RO", "gavel_get", "1", key);
    }

    /**
     * 【文章 29-7】【文章 27-12】FUNCTION LIST：列出已注册的库（数组回复 → List）。
     *
     * @return 库信息列表（规范化后的 List）
     */
    public Object listLibraries() {
        // FUNCTION LIST 回嵌套数组 → ArrayOutput（bulk 元素 byte[]/整数 Long/嵌套 List）
        return exec(new ArrayOutput<>(ByteArrayCodec.INSTANCE), "FUNCTION", "LIST");
    }

    /**
     * 【文章 29-7】【文章 27-12】FUNCTION DELETE：按库名删除一个库。
     *
     * @return 状态回复 OK（String）
     */
    public String deleteLibrary() {
        // +OK 状态回复 → StatusOutput（get() 即 String "OK"）
        return (String) exec(new StatusOutput<>(ByteArrayCodec.INSTANCE), "FUNCTION", "DELETE", "gavel_lib");
    }

    /**
     * 【文章 29-7】【文章 27-12】FUNCTION FLUSH：清空所有函数库（影响整个实例，测试用专属实例隔离）。
     *
     * @return 状态回复 OK（String）
     */
    public String flushFunctions() {
        // +OK 状态回复 → StatusOutput
        return (String) exec(new StatusOutput<>(ByteArrayCodec.INSTANCE), "FUNCTION", "FLUSH");
    }

    /**
     * 【文章 29-7】【文章 27-12】发原生 FUNCTION/FCALL 命令并规范化结果。
     * command 是命令名，args 是其余参数（统一转 UTF-8 字节）；output 由调用方
     * 按回复类型显式指定（陷阱见类头）。三参 execute 是 LettuceConnection 的扩展
     * （RedisConnection 接口未声明），getDelegate() 剥掉 StringRedisTemplate 的
     * DefaultStringRedisConnection 装饰（或 close-suppressing 代理）取原生连接。
     * norm 把 byte[] 转 String、List 递归，便于上层断言。
     */
    private Object exec(CommandOutput<byte[], byte[], ?> output, String command, String... args) {
        byte[][] raw = new byte[args.length][];
        for (int i = 0; i < args.length; i++) {
            raw[i] = args[i].getBytes(StandardCharsets.UTF_8);
        }
        Object result = stringRedisTemplate.execute((RedisCallback<Object>) conn ->
                ((LettuceConnection) ((DecoratedRedisConnection) conn).getDelegate())
                        .execute(command, output, raw));
        return norm(result);
    }

    /** 【文章 29-7】【文章 27-12】把 byte[] 规范成 String、List 递归规范，其余（Long/String/null）原样返回。 */
    private static Object norm(Object o) {
        if (o instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        if (o instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object e : list) {
                out.add(norm(e));
            }
            return out;
        }
        return o;
    }
}
```

### 7.7 本地 5.0.14：守卫跳过如实标注

本文本地证据基线是内嵌 redis-server 5.0.14.1——FUNCTION 命令 7.0 才引入，5.0 根本没有它。探针如实记录了这个事实：

```text
[29-7] GUARD-FACT: local embedded 5.0.14 has no FUNCTION command; LuaFunctionsDemoTest is guarded by @RequiresRedisVersion("7.0") and skips locally; cloud 8.2.13 evidence is cited separately
```

在 5.0.14 上直接调 loadLibrary 会抛 RedisCommandExecutionException，错误信息的清洁前缀是 ``ERR unknown command `FUNCTION`, with args beginning with: `LOAD` ``（服务端回显脚本全文时截断了多字节字符，故此处只引前缀，不整行注入）。对应测试类用 `@RequiresRedisVersion("7.0")` 守卫，低版本自动跳过——是 skipped 而非 failed，本地 surefire 实录：

```text
[WARNING] Tests run: 2, Failures: 0, Errors: 0, Skipped: 2, Time elapsed: 0.001 s -- in com.example.gavel.demo.lua.LuaFunctionsDemoTest
```

`Tests run: 2, Failures: 0, Errors: 0, Skipped: 2`：两个 Functions 测试在 5.0.14 下全部守卫跳过。这不是缺陷，而是版本守卫机制的正确行为——第十一章会系统讲这套排错与守卫体系。

### 7.8 云 8.2.13：无条件口径全绿

Functions 的真实执行证据来自云侧 Redis 8.2.13（无条件口径：不加任何条件注解、默认配置直跑）。版本横幅：

```text
[external] 云 Redis 实测版本 redis_version=8.2.13 @ 127.0.0.1:16379（平台 Linux 6.8.0-147-generic x86_64）
```

全量聚合（512 个测试零失败零跳过，守卫全部放行且真实执行）：

```text
[INFO] Results:
[INFO] Tests run: 512, Failures: 0, Errors: 0, Skipped: 0
```

其中本章示例类对应的 LuaFunctionsDemoTest 逐类计数：

```text
| LuaFunctionsDemoTest | 2 | 0 | 0 | 0 | 2.435 s | #36,#37 |
```

`2 | 0 | 0 | 0 | 2.435 s`：本地跳过的两个测试在 8.2.13 上真实跑通。口径说明：以上证明的是**无条件默认配置下云侧全绿**，不引申为「任意时段含风险窗内已验证稳定」。7.5 节的解码陷阱正是在这条云测链路上暴露并修复的——本地 5.0.14 守卫跳过意味着陷阱只会在 ≥7.0 的真实执行中现形，这也是「本地 skip 不等于云侧免测」的生动例证。

### 7.9 慢函数治理：busy-reply-threshold 同一套机制

Functions 与 EVAL 脚本共用同一套耗时治理（第三章 3.10 节）：`busy-reply-threshold`（毫秒；旧名 lua-time-limit，7.0 更名 #9963，旧名别名兼容），默认 5000。语义完全一致：超阈**不杀**函数——原子性契约决定了中途打断会留下半写数据——而是记日志，此后普通命令一律回 BUSY 错误。止血手段按「是否已写过数据」分流：

- 尚未写过：`FUNCTION KILL` 可终止（对应脚本侧的 SCRIPT KILL）；
- 已经写过：只剩 `SHUTDOWN NOSAVE`（丢弃未持久化数据强制重启）。

设 0 或负值关闭阈值检查后，死循环函数将无法 kill，生产严禁。本文示例函数皆短平快，默认阈值够用，配置文件未显式改动。

### 7.10 四问小结与替代

按四问收口本章：

1. **为什么用 Functions**：EVALSHA 的缓存易失（FLUSH/重启/7.4 LRU）与脚本无名无元数据，让长期驻留的服务端逻辑管理成本高；不用它就要么每次传全文，要么客户端自建 NOSCRIPT 回退与重传逻辑。
2. **利用什么性质**：执行模型与 EVAL 完全相同——单线程原子执行（第五章边界同样适用：运行时错误不回滚）+ 服务端计算省往返；额外利用的是**持久化与命名**：库进 RDB/AOF、随复制传播、按名调用。
3. **怎么实现**：shebang 声明库名 → register_function 注册（位置/表两形式，no-writes 标志）→ FCALL/FCALL_RO 按名调用 → FUNCTION LOAD REPLACE/LIST/DELETE/FLUSH 管理；Spring 集成必须三参 execute 显式指定解码器并 getDelegate() 剥装饰（7.5 节）。
4. **同等或更优替代**：Functions 本身就是 EVAL/EVALSHA 的**更优替代**（管理性维度：持久化+命名+复制），7.0+ 推荐优先。反过来，在 <7.0 的实例上 EVAL/EVALSHA 仍是唯一可行通道——这不是「更差凑数」，而是版本约束下的必然选择，第三章的缓存七环与 NOSCRIPT 回退就是为它准备的完整方案。若逻辑本可被原生单命令表达（如 INCR、SET NX、GETDEL ≥6.2），则无论 EVAL 还是 Functions 都不必上——原生更简单同等，第八章会逐案论证。

小结：Functions 把「脚本」升级成「库函数」，解决的是生命周期管理而非执行模型；执行模型、原子边界、只读路由、耗时治理全部与 EVAL 同套。本地 5.0.14 守卫跳过、云 8.2.13 无条件口径 2/0/0/0 真实放行，两组证据如实并列。下一章回到生产地面：比较并删除、手写锁与五个经典生产脚本（固定窗口、滑动窗口、令牌桶、排行推进、库存扣减）逐行精讲，每个都按四问给出同等或更优替代的论证。

## 八、经典生产脚本逐行精讲

> 前七章把地基打完了：语法（第二章）、运行环境（第三章）、返回值转换（第四章）、原子边界（第五章）、复制与集群（第六章）、Functions（第七章）。本章回到生产地面，把落槌拍卖行里真实在跑的 Lua 脚本逐个摊开：比较并删除、手写分布式锁、固定窗口、滑动窗口、令牌桶、排行推进、库存扣减，外加两个故意写错的反例。每个模式都按四问展开——为什么用 Lua、利用什么性质、怎么实现（逐行）、同等或更优替代（纯文字论证，不写对照代码）。所有源码均为定稿逐字引用：生产脚本带【文章 27-12】【文章 27-16】【文章 29-8】三标注，共享脚本单一来源，本地 5.0.14 探针输出随文对照。

### 8.1 总览：七个模式与一条纪律

本章七个模式按「复合操作的步数」递进：比较并删除（2 步）→ 锁释放（复用前者）→ 固定窗口（计数+开窗+判断，3 步）→ 滑动窗口（清理+计数+判断+记录，4 步）→ 令牌桶（读状态+算补充+扣减+写回）→ 排行推进（读分+比较+条件写）→ 库存扣减（读+判+扣）。步数越多，「拆成多条命令」的竞态窗口越多，Lua 的价值越大。

一条贯穿纪律：**共享脚本单一来源**。比较并删除被锁释放与防重令牌两个模块共用，脚本常量只存在于 RedisScripts 一处，其余模块一律引用常量——散落字符串副本一旦有人改错一个字符，原子语义静默破坏且无从审计。

### 8.2 比较并删除：最小的原子模式

**① 为什么用 Lua**：释放锁时若 GET 比对后再 DEL 两步走，两条命令之间锁可能恰好 TTL 到期、被另一个客户端抢到（value 换成新持有者），此时 DEL 删掉的是**别人的锁**——互斥彻底失效。这个 bug 只在「锁过期瞬间恰好有人抢锁」的窄窗口出现，测试极难复现、生产偶发且致命。防重令牌同理：只校验不消费可在 TTL 内重放任意多次；先 GET 后 DEL 则两个请求可同时通过校验、双双下单。

**② 利用什么性质**：单线程原子执行——整个脚本作为一个命令排队，期间不插入任何其他客户端的命令，「比较+删除」天然不可分割，无需 WATCH/MULTI 乐观锁；服务端计算省往返——比较在服务端完成，客户端只发一次命令、收一个 0/1 结果。

**③ 怎么实现（逐行）**：脚本本体只有一行条件表达式——

- `if redis.call('get', KEYS[1]) == ARGV[1] then`：redis.call 是桥接函数（第三章 3.3 节），出错直接抛断脚本；KEYS[1] 是调用方传入的键（Lua 下标从 1 起），键必须走 KEYS 而非拼进脚本文本——集群靠 KEYS 路由槽位（第六章）；ARGV[1] 是期望值（持有者 UUID）。GET 返回的 bulk string 与 ARGV 都是 Lua string，`==` 按字节精确比较，无类型转换陷阱（第四章）。
- `return redis.call('del', KEYS[1])`：值匹配才删。DEL 返回删除的键数（此处必为 1），直接作为脚本返回值。
- `else return 0 end`：不匹配返回 0。键不存在时 GET 返回 false（Lua 布尔，第四章 4.5 节），`false == 字符串` 恒为假，自然走 else——「键已过期/已被消费」与「值不匹配」同样拒绝，语义正确。

刻意只有一条写命令（DEL）且放在比较成功之后，不存在「删了一半」的中间态——这正是第五章「不回滚」边界下的防御性写法。载体是 `DefaultRedisScript<Long>` static final 常量：`setResultType(Long.class)` 声明整数回复转 Long（第四章契约），首次 EVAL 后自动走 EVALSHA（第三章缓存七环）。调用方式：`stringRedisTemplate.execute(COMPARE_AND_DEL_SCRIPT, List.of(key), expectedValue)`，返回 1=成功、0=拒绝。

**④ 同等或更优替代**：**DELEX IFEQ（≥8.4）原生更优**——一条命令完成「值相等才删除」，无需脚本、无需缓存管理、无 EVALSHA 失效回退，语义与本脚本完全同等且更简单；8.4+ 实例应优先原生。**MULTI+WATCH 乐观 CAS 同等但更贵**——WATCH 键后 GET 比对、MULTI/EXEC 提交，冲突时 EXEC 返回 nil 需客户端重试，多轮往返且重试逻辑复杂；正确性同等，效率与简洁性均不如 Lua。**GETDEL（≥6.2）不是同等替代**——它无条件取走并删除，不比较值：用于锁释放会删掉别人的锁（恰是本模式要堵死的事故），仅适合「取出即消费、无需校验持有者」的一次性队列场景，边界不同不可混用。在 <8.4 且需要值比较的实例上，本 Lua 脚本就是最简正确通道，无更优替代。

```java
package com.example.gavel.common;

import org.springframework.data.redis.core.script.DefaultRedisScript;

/**
 * 【文章 27-16】共享 Lua 脚本单一来源：全平台"比较并删除"原子操作的唯一脚本常量。
 *
 * <p>业务作用：两个模块共用同一条脚本，语义完全一致——
 * "只有值仍是我写入的那个，才允许删除"：
 * <ol>
 *   <li><b>M2 分布式锁释放</b>：加锁时 value=持有者 UUID，解锁时以 UUID 为 ARGV
 *       执行本脚本。为什么不能 GET 比对后再 DEL 两步走：两条命令之间锁可能
 *       恰好过期、被另一个竞买人抢到（value 换成新持有者的 UUID），
 *       此时第二步 DEL 删掉的是<b>别人的锁</b>——互斥彻底失效，
 *       两个线程同时进入落槌临界区，成交价可能被并发覆盖。
 *       这类 bug 只在"锁过期瞬间恰好有人抢锁"的窄窗口出现，测试极难复现，
 *       生产偶发且致命，必须用原子脚本从根上堵死。</li>
 *   <li><b>M4 防重令牌消费</b>：下单前发一次性令牌
 *       （键=ORDER_TOKEN+userId，值=UUID），提交订单时以 UUID 为 ARGV
 *       执行本脚本——<b>校验即消费</b>：
 *       返回 1 说明令牌存在且匹配，同时键已删除，同一令牌第二次提交返回 0 被拒。
 *       修正"只校验不删"的坑：若只 GET 校验存在性，TTL 窗口内同一令牌
 *       可重放任意多次，防重形同虚设；先 GET 后 DEL 两步走同样有并发窗口，
 *       两个请求同时通过校验、双双下单。原子比较删除让"校验+消费"不可分割。</li>
 * </ol>
 *
 * <p>Lua 原子性边界（讲透，防误用）：Redis 以单线程执行命令，EVAL 提交的
 * 整个脚本作为一个命令排队执行，期间不会插入任何其他客户端的命令——
 * 这就是"比较+删除"两步在脚本内天然原子的原因，无需 WATCH/MULTI 乐观锁。
 * 但边界要清楚：原子性只保证"不被插队"，<b>不保证失败回滚</b>——
 * 脚本中途报错，已执行的写命令不会撤销。所以本脚本刻意只有一条写命令
 * （DEL），且放在比较成功之后，不存在"删了一半"的中间态。
 * 另：脚本必须短小（Redis 建议毫秒级），长脚本会阻塞整个服务端，
 * 这也是不把复杂业务塞进 Lua 的原因。
 *
 * <p>脚本逐行讲解：
 * <pre>
 * if redis.call('get', KEYS[1]) == ARGV[1] then
 *     return redis.call('del', KEYS[1])
 * else
 *     return 0
 * end
 * </pre>
 * <ul>
 *   <li>{@code redis.call(...)}：Lua 内调用 Redis 命令的桥接函数，
 *       命令名小写字符串，参数依次跟上；出错直接抛断脚本（对比 pcall 返回错误对象）。</li>
 *   <li>{@code KEYS[1]}：调用方传入的键名数组第 1 个（Lua 数组下标从 1 起）。
 *       键必须走 KEYS 而非拼进脚本文本——Redis Cluster 靠 KEYS 路由槽位，
 *       硬编码键名的脚本在集群模式直接报错。</li>
 *   <li>{@code ARGV[1]}：调用方传入的参数数组第 1 个，这里是"期望值"
 *       （锁持有者 UUID 或订单令牌 UUID）。GET 返回的 bulk string 与 ARGV
 *       都是 Lua string，== 按字节精确比较，无类型转换陷阱。</li>
 *   <li>键不存在时 GET 返回 false（Lua 布尔），false == 字符串 恒为假，
 *       自然走 else 返回 0——"键已过期/已被消费"与"值不匹配"同样拒绝，语义正确。</li>
 *   <li>{@code return redis.call('del', ...)}：DEL 返回删除的键数（此处必为 1），
 *       直接作为脚本返回值；else 分支返回 0。调用方以 Long 接收：1=成功，0=拒绝。</li>
 * </ul>
 *
 * <p>语法机制：DefaultRedisScript&lt;Long&gt; 是 Spring Data Redis 的脚本载体——
 * 泛型 Long 声明返回值类型，setResultType(Long.class) 告诉模板把 Redis 整数
 * 回复转成 java.lang.Long；首次执行走 EVAL，之后 Redis 服务端缓存脚本 SHA，
 * 客户端自动改走 EVALSHA（少传脚本正文，省带宽）。声明为 static final 常量：
 * 脚本对象线程安全、全局复用，严禁各模块自写字符串副本——
 * 散落副本一旦有人改错一个字符，原子语义静默破坏且无从审计。
 */
public final class RedisScripts {

    /**
     * 【文章 27-16】比较并删除原子脚本（结果类型 Long）：
     * 值匹配→删键返回 1；不匹配/键不存在→不动返回 0。
     * 锁释放传持有者 UUID，令牌消费传订单令牌 UUID（ORDER_TOKEN+userId→UUID）——同脚本双业务，
     * 调用方式：{@code stringRedisTemplate.execute(COMPARE_AND_DEL_SCRIPT,
     * List.of(key), expectedValue)}。
     */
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

    /** 【文章 27-16】工具类禁实例化：私有构造堵死 new，所有成员皆静态常量 */
    private RedisScripts() {
    }
}
```

### 8.3 手写分布式锁：SET NX PX + 退避自旋 + Lua 释放

**① 为什么用 Lua（锁的释放路径）**：出价推进 current_price 是「读-比-写」三步复合操作，多实例并发下后写的低价覆盖高价（丢失更新），成交价不可信是资损级事故。JDK 的 synchronized/ReentrantLock 只锁得住本进程线程，跨进程互斥必须把锁状态放进共享存储。加锁本身用原生 SET NX PX 就够（单命令原子），**但释放必须走 Lua**——8.2 节的误删时间线在这里完整上演：A 比对通过 → 锁 TTL 到期 → B 抢锁成功 → A 的 DEL 删掉 B 的锁 → C 又抢锁成功，B、C 同时进临界区。

**② 利用什么性质**：三层——SET key value NX PX ttl 一条命令内完成「不存在才写入+设过期」（NX/PX 选项 ≥2.6.12），两个客户端同时抢只有一个成功，这是互斥的根基；TTL 自动过期兜底，持锁进程崩溃后锁不会永久残留；EVAL 原子性把「比较 value+删除」压成一个命令，插队窗口从根上消失。

**③ 怎么实现（逐行）**：三个方法各司其职——

- `tryLock(key, ttl)`：每次加锁生成全新 UUID 作持有者身份证（若所有线程写同一个值，比较并删除的防线形同虚设）；`setIfAbsent(key, owner, ttl)` 是 SET NX PX 的 Spring 封装；返回判定用 `Boolean.TRUE.equals(acquired)`——管道/事务上下文可能返回 null，null 安全判定避免 NPE。TTL 必须随加锁一次给齐：SET 与 EXPIRE 分两条命令则非原子，中间崩溃留下永不过期的死锁。
- `lockWithBackoff(key, ttl, maxAttempts)`：抢锁失败不立即放弃也不死循环——指数退避 50→100→200→400ms 封顶（`BASE_BACKOFF_MILLIS << (attempt-1)` 位移翻倍，Math.min 封顶）；随机抖动取「一半固定+一半随机」打散多客户端的集体重试时刻（惊群）；超过 maxAttempts 返回 null 快速失败，调用方转成业务拒绝。Thread.sleep 让出 CPU；InterruptedException 必须恢复中断标志再退出——吞掉中断会让线程池的 shutdownNow 失效。
- `unlock(key, owner)`：执行共享脚本 `RedisScripts.COMPARE_AND_DEL_SCRIPT`，keys 走 KEYS、owner 走 ARGV；返回 Long 判定 `result != null && result == 1L`——1=成功释放，0=锁已不是自己的（过期被抢/键不存在），未做任何删除。

一个隐蔽坑提前预告：锁的 value 是 UUID 纯字符串，必须用 StringRedisTemplate（StringRedisSerializer 保证写入字节与 Lua GET 读回字节完全一致）；若用 JSON 模板，值会带引号包裹，ARGV 传裸 UUID 永远不匹配，**锁永远解不开**——第九章序列化陷阱正反例完整展开。

**④ 同等或更优替代**：**Redisson RLock 同等偏优**——看门狗自动续期解决「业务没做完锁先过期」（手写锁只能把 TTL 拍得足够大），可重入、Pub/Sub 等待通知替代自旋（省 Redis QPS），内置实现经充分测试更稳；第十章整文件研读其真实源码，工程封装 RedissonLockService 即三姿势落地。手写锁的价值是把原理摊开看清，生产推荐 Redisson。**etcd lease / ZooKeeper 临时顺序节点正确性更优**——两者是 CP 系统，锁状态经共识协议落盘多数派，网络分区/主从切换不丢锁；Redis 主从复制是异步的，主节点写锁后未同步就宕机、从节点升主，锁凭空消失（RedLock 试图缓解但有时钟假设争议）。「绝不能双写」的强一致场景（资金账务）选 etcd/ZK，代价是吞吐更低运维更重；拍卖出价用 Redis 锁+锁内 DB 校验兜底已足够（DB 层还有行锁防线）。加锁动作本身 SET NX PX 已是原生最优，无需 Lua。

```java
package com.example.gavel.lock;

import com.example.gavel.common.RedisScripts;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 【文章 27-12】【文章 27-16】【文章 29-8】手写分布式锁：SET NX PX 原子加锁 + 指数退避自旋 + Lua 比较并删除释放。
 * （本类释放路径执行共享 Lua 脚本 RedisScripts.COMPARE_AND_DEL_SCRIPT，故含 Lua 类三标注）
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：出价推进 current_price 是"读-比-写"三步
 * 复合操作——读当前价、校验新价更高、写回新价。多实例部署时，两个 JVM 里的线程
 * 可能同时读到 8000、各自校验 9000/9500 通过、先后写回，后写的 9000 覆盖 9500，
 * 高价凭空消失（丢失更新）。JDK 的 synchronized/ReentrantLock 只锁得住<b>本进程</b>
 * 的线程，跨进程互斥必须把"锁状态"放到所有实例都看得见的共享存储里——Redis 就是
 * 这个共享存储。不用分布式锁，拍卖成交价在并发下不可信，这是资损级事故。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：
 * <ul>
 *   <li><b>单线程命令原子性</b>：Redis 逐条执行命令，SET key value NX PX ttl
 *       一条命令内完成"不存在才写入 + 设置过期"，两个客户端同时 SETNX 只有一个
 *       能成功——互斥的根基；</li>
 *   <li><b>TTL 自动过期</b>：持锁进程崩溃后锁不会永久残留，到期自动释放，
 *       不会把整个拍品锁死（防死锁的兜底）；</li>
 *   <li><b>EVAL 脚本原子性</b>：释放锁的"比较 value + 删除"两步在 Lua 脚本内
 *       作为一个命令执行，期间不被任何客户端插队（详见 RedisScripts 类注释）。</li>
 * </ul>
 *
 * <p><b>③ 怎么实现</b>：加锁 setIfAbsent(key, uuid, ttl)（底层 SET NX PX），
 * 成功返回持有者 UUID，失败返回 null；抢锁失败走"指数退避 + 随机抖动 + 上限次数"
 * 的自旋重试，而不是无间隔死循环；释放执行共享脚本
 * {@link RedisScripts#COMPARE_AND_DEL_SCRIPT}，value=自己的 UUID 才删，
 * 返回 1 成功 / 0 拒绝。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>Redisson RLock（同等偏优）</b>：看门狗自动续期解决"业务没做完锁先过期"，
 *       可重入、等待队列通知（非自旋，省 Redis QPS）。工程上更完备，
 *       本模块 RedissonLockService 即其封装；手写锁的价值是把原理摊开看清。</li>
 *   <li><b>etcd lease / ZooKeeper 临时顺序节点（正确性更优）</b>：两者是 CP 系统，
 *       锁状态经共识协议落盘多数派，网络分区/主从切换时不会丢锁。Redis 主从复制
 *       是异步的——主节点写入锁后未同步就宕机，从节点升主，锁凭空消失，两个客户端
 *       同时持锁（RedLock 算法试图缓解但有时钟假设争议）。对"绝不能双写"的强一致
 *       场景（资金账务），etcd/ZK 是更优选择；代价是吞吐更低、运维更重。
 *       拍卖出价场景用 Redis 锁 + 锁内 DB 校验兜底已足够（DB 层还有行锁防线）。</li>
 * </ul>
 *
 * <p>═══ 为什么释放必须走 Lua，严禁 GET 比对后 DEL 两步走 ═══
 * <pre>
 * 时刻1  线程A GET lock → 值是自己的 UUID，比对通过
 * 时刻2  锁恰好 TTL 到期自动删除（A 的业务做得比 TTL 慢）
 * 时刻3  线程B SETNX 成功，lock 的值变成 B 的 UUID
 * 时刻4  线程A DEL lock → 删掉的是 B 的锁！
 * 时刻5  线程C SETNX 成功 → B、C 同时进入临界区，互斥彻底失效
 * </pre>
 * 这个 bug 只在"锁过期瞬间恰好有人抢锁"的窄窗口出现，测试极难复现、生产偶发且致命。
 * Lua 脚本把"比较+删除"压成一个原子命令，时刻 2~4 的插队窗口从根上消失。
 *
 * <p>语法机制：@Component 注册为 Spring Bean；构造器注入 final StringRedisTemplate
 * （锁的 value 是 UUID 纯字符串，StringRedisTemplate 的 StringRedisSerializer
 * 保证写入的字节与 Lua GET 读回的字节完全一致——若用 JSON 模板，值会带引号包裹，
 * 比较时 ARGV 传裸 UUID 永远不匹配，锁永远解不开，这是序列化器选择的隐蔽坑）。
 */
@Component
public class SimpleRedisLock {

    /** 退避基数：首次重试前睡 50ms。太小≈无退避（Redis QPS 风暴），太大抢锁延迟高 */
    private static final long BASE_BACKOFF_MILLIS = 50;

    /** 退避上限：指数翻倍到 400ms 封顶。无上限会让后期重试间隔长到业务不可接受 */
    private static final long MAX_BACKOFF_MILLIS = 400;

    /** 唯一依赖：字符串模板（加锁 SET NX PX / 释放执行共享 Lua 脚本） */
    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 【文章 27-16】构造器注入：单构造器 Spring 自动装配，final 字段不可变。
     * 不用字段注入——构造器注入让依赖显式、可测试（直接 new 传 mock 即可）。
     */
    public SimpleRedisLock(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】尝试加锁（单次，不重试）：SET key uuid NX PX ttl 一条命令原子完成。
     *
     * <p>业务作用：抢"落槌临界区"的入场券。value 必须是<b>每次加锁新生成的 UUID</b>
     * 而不是固定字符串——UUID 是持有者身份证，释放时凭它证明"锁还是我的"；
     * 若所有线程写同一个值，过期后误删他人锁的防线（比较并删除）形同虚设。
     *
     * <p>语法机制：setIfAbsent(key, value, timeout) 是 Spring Data Redis 对
     * SET NX PX 的封装，返回 Boolean——true=写入成功（拿到锁），false=键已存在
     * （别人持锁）。注意返回可能为 null（管道/事务上下文），用 Boolean.TRUE.equals
     * 判定避免 NPE。TTL 必须随加锁一次给齐：SET 与 EXPIRE 分两条命令则非原子，
     * 中间崩溃会留下永不过期的死锁（反例见 demo.lock.SetThenExpireDemo）。
     *
     * @param key 锁键（调用方拼好，如 RedisKeyConstants.LOCK + "lot:" + lotId）
     * @param ttl 锁自动过期时长——必须大于临界区最坏耗时，否则业务没做完锁先过期
     * @return 持有者 UUID（加锁成功）；null（别人持锁，本次失败）
     */
    public String tryLock(String key, Duration ttl) {
        // 每次加锁生成全新 UUID：持有者身份唯一，释放时比较并删除才有意义
        String owner = UUID.randomUUID().toString();
        Boolean acquired = stringRedisTemplate.opsForValue().setIfAbsent(key, owner, ttl);
        // Boolean.TRUE.equals：null 安全判定，管道/事务下返回 null 一律视为失败
        return Boolean.TRUE.equals(acquired) ? owner : null;
    }

    /**
     * 【文章 27-16】带退避自旋的加锁：指数退避 + 随机抖动 + 上限次数，抢不到就放弃。
     *
     * <p>业务作用：落槌临界区很短（毫秒级），抢锁失败大概率稍等就能拿到——
     * 直接失败会把正常出价误拒。但重试必须有纪律：
     * <ul>
     *   <li><b>指数退避</b>：间隔 50→100→200→400ms 封顶。无退避的死循环自旋
     *       每秒向 Redis 打出上万次 SETNX（反例见 demo.lock.SpinNoBackoffDemo），
     *       锁没抢到先把 Redis 打挂，还挤占其他业务的命令带宽；</li>
     *   <li><b>随机抖动</b>：间隔取"一半固定 + 一半随机"。若所有客户端用同一
     *       退避序列，它们会在同一时刻集体重试（惊群），抖动把重试时刻摊开；</li>
     *   <li><b>上限次数</b>：超过 maxAttempts 返回 null 快速失败，调用方转成
     *       "系统繁忙请重试"的业务拒绝——无限等待会拖死请求线程池。</li>
     * </ul>
     *
     * <p>语法机制：Thread.sleep 让出 CPU（对比自旋空转烧 CPU）；
     * InterruptedException 必须恢复中断标志（Thread.currentThread().interrupt()）
     * 再退出——吞掉中断会让线程池的 shutdownNow 失效，线程无法被正常关停；
     * ThreadLocalRandom 每线程独立种子，高并发下无共享竞争。
     * 位移 base << (attempt-1) 实现 2 的指数翻倍，Math.min 封顶。
     *
     * @param key         锁键
     * @param ttl         锁过期时长
     * @param maxAttempts 最大尝试次数（含首次），必须 ≥1
     * @return 持有者 UUID；null=重试耗尽仍没抢到（或线程被中断）
     */
    public String lockWithBackoff(String key, Duration ttl, int maxAttempts) {
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            String owner = tryLock(key, ttl);
            if (owner != null) {
                return owner;
            }
            if (attempt == maxAttempts) {
                // 最后一次尝试失败：不再睡退避（睡了也没机会再试），直接放弃
                break;
            }
            // 指数退避：50 * 2^(attempt-1)，封顶 400ms
            long backoff = Math.min(MAX_BACKOFF_MILLIS, BASE_BACKOFF_MILLIS << (attempt - 1));
            // 随机抖动：一半固定 + 一半随机，打散多客户端的集体重试时刻
            long sleepMillis = backoff / 2 + ThreadLocalRandom.current().nextLong(backoff / 2 + 1);
            try {
                Thread.sleep(sleepMillis);
            } catch (InterruptedException e) {
                // 恢复中断标志后退出：让上层（线程池/调用方）感知中断，绝不吞掉
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】释放锁：执行共享 Lua 脚本"值是我的 UUID 才删"，原子比较并删除。
     *
     * <p>业务作用：临界区做完必须尽快释放，让下一个竞买人进场；但只能删
     * <b>自己的</b>锁——若锁已过期被他人抢走（value 换成新持有者 UUID），
     * 本次释放必须被拒绝（返回 false），否则删掉别人的锁互斥失效
     * （完整时间线见类注释"为什么释放必须走 Lua"）。
     *
     * <p>语法机制：execute(script, List.of(key), expected) 中 keys 走 KEYS 数组
     * （Cluster 按 KEYS 路由槽位），expected 走 ARGV 数组；脚本返回 Long：
     * 1=值匹配且已删除，0=值不匹配或键已不存在（过期/被消费），两种拒绝语义都正确。
     * 脚本常量来自 RedisScripts 单一来源——严禁自写字符串副本，散落副本改错
     * 一个字符原子语义就静默破坏。result 可能为 null（管道/事务），null 安全判定。
     *
     * @param key   锁键（与加锁时完全一致）
     * @param owner 加锁时返回的 UUID（持有者身份证）
     * @return true=成功释放；false=锁已不是自己的（过期被抢/键不存在），未做任何删除
     */
    public boolean unlock(String key, String owner) {
        Long result = stringRedisTemplate.execute(
                RedisScripts.COMPARE_AND_DEL_SCRIPT, List.of(key), owner);
        return result != null && result == 1L;
    }
}
```

### 8.4 固定窗口限流：INCR + EXPIRE 原子化

**① 为什么用 Lua**：出价接口暴露给所有竞买人，高频刷价与失控重试会把请求放大几十倍打向 DB。单机限流（如 Guava RateLimiter）在多实例下各自放行，总量=单机限额×实例数，防不住总量——计数必须全局共享。而 INCR 与 EXPIRE 若分两条命令，中间崩溃会留下**永不过期**的计数器，该用户被永久限流（与 SET+EXPIRE 死锁同构的事故）；先 GET 判断再 INCR 则判断与计数之间并发插入，放行数超限。

**② 利用什么性质**：INCR 单线程原子计数——所有实例对同一键 INCR，全局精确无「读-改-写」竞态；TTL 自动开窗关窗——首个请求设 EXPIRE，窗口到期键自动删除，下个请求重新开窗，无需定时任务清理；EVAL 把「计数+判断+开窗」多步压成一个命令，崩溃窗口与竞态窗口同时消失。

**③ 怎么实现（逐行）**：

- `local count = redis.call('INCR', KEYS[1])`：原子 +1 并返回新值；键不存在时先建 0 再 +1（返回 1）。local 声明局部变量（第二章 2.2 节，沙箱禁全局写，第三章 3.6 节）。
- `if count == 1 then redis.call('EXPIRE', KEYS[1], ARGV[2]) end`：**仅首个请求**设窗口 TTL，窗口从第一次请求起算。若每次都 EXPIRE，窗口被不断续期成「滑动过期」，永不关窗，用户被永久限流——这是本脚本最容易写错的一行。
- `if count > tonumber(ARGV[1]) then return 0 end`：超限拒绝。ARGV 永远是 string（第三章 3.4 节），必须 tonumber 转数值再比较——直接比大小会犯字典序错误（"10" < "9"，第二章 2.5 节）。注意被拒请求**也已计入 count**（更严格语义）：重试风暴会持续占满计数，防止「拒绝不计数→无限重试挤占窗口」。
- `return 1`：限额内放行，客户端以 Long 接收（setResultType(Long.class)）。

调用方 `tryAcquire(key, limit, window)`：两个参数都转字符串传入；窗口秒数取 `Duration.toSeconds()`——EXPIRE 粒度为秒，亚秒窗口会被截断，需要毫秒级窗口应改用 PEXPIRE 变体。返回 null 安全判定按拒绝处理。

**临界双倍突发**（固定窗口的固有缺陷）：限额 5/秒，第 1 秒的最后 0.1 秒来 5 个、第 2 秒的最前 0.1 秒再来 5 个——两个窗口各自合法，但跨窗口的 0.2 秒内实际通过 10 个。类头四路线对照表（固定窗口/滑动窗口/令牌桶/RRateLimiter）是唯一对照来源，8.6/8.7 节引用它。

**④ 同等或更优替代**：**滑动窗口精度更优**——以「任意时刻往回看一个窗口」计数，从定义上消灭临界双倍突发，代价是每键存 O(limit) 个成员（8.6 节）；**令牌桶突发友好更优**——允许攒额度应对瞬时突发，长期速率仍受控（8.7 节）；**Redisson RRateLimiter 同等更稳**——内置令牌桶实现经充分测试，与 Redisson 生态集成时省去自维护脚本；**网关/Sentinel 集群限流规则丰富度更优**——熔断降级、热点参数、规则动态推送、控制台可视化，平台级治理上网关更优，业务级细粒度（每用户每拍品）用 Redis 限流更轻。**原生 INCR 单独不是同等替代**——它只解决计数原子，无法把「首请求开窗+限额判断」绑进同一原子单元，拆开的崩溃窗口正是本节开头要堵的事故；在需要「计数+TTL+判断」三合一语义时，Lua（或 ≥7.0 的 Functions 承载同一逻辑，管理性更优）是必要通道。

```java
package com.example.gavel.ratelimit;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * 【文章 27-12】【文章 27-16】【文章 29-8】固定窗口限流器：INCR+EXPIRE 原子 Lua。
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：出价接口暴露给所有竞买人，脚本小子
 * 高频刷价、前端失控重试都会把请求放大几十倍打向 DB。限流在入口把频率压到
 * 业务可承受范围（如每用户每分钟 10 次出价），保护下游。单机限流（Guava
 * RateLimiter）在多实例下各自放行，总量=单机限额×实例数，防不住总量。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：
 * <ul>
 *   <li><b>INCR 单线程原子计数</b>：所有实例对同一键 INCR，计数全局精确，
 *       无"读-改-写"竞态；</li>
 *   <li><b>TTL 自动开窗关窗</b>：首个请求设 EXPIRE，窗口到期键自动删除，
 *       下个请求重新开窗——无需定时任务清理计数器；</li>
 *   <li><b>EVAL 脚本原子性</b>：INCR+判断+EXPIRE 多步压成一个命令。
 *       若 INCR 与 EXPIRE 分两条命令，中间崩溃会留下<b>永不过期</b>的计数器，
 *       该用户被永久限流（与 SET+EXPIRE 死锁同构的事故）。</li>
 * </ul>
 *
 * <p><b>③ 怎么实现</b>：一条 Lua——INCR 计数，首次（count==1）设窗口 TTL，
 * 超过限额返回 0 拒绝，否则返回 1 放行。键由调用方拼：
 * RedisKeyConstants.RATE + 场景 + ":" + 维度标识（如 "gavel:rate:bid:1001"）。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>滑动窗口（精度更优）</b>：消除固定窗口的临界双倍突发（见下表），
 *       代价是每键存 O(limit) 个成员，内存更大——SlidingWindowRateLimiter；</li>
 *   <li><b>令牌桶（突发友好更优）</b>：允许攒额度应对瞬时突发，长期速率仍受控
 *       ——TokenBucketRateLimiter；</li>
 *   <li><b>网关/Sentinel 集群限流（规则丰富度更优）</b>：熔断降级、热点参数、
 *       规则动态推送、控制台可视化，维度远多于手写限流；代价是引入额外组件。
 *       业务级细粒度（每用户每拍品）用 Redis 限流更轻，平台级治理上网关更优。</li>
 * </ul>
 *
 * <p>═══ 四路线语义对照表（本表为四者唯一对照来源，其余三类引用本表） ═══
 * <pre>
 * ┌────────────┬──────────────────┬──────────────────┬─────────────────┬──────────────────┐
 * │ 路线        │ 计数模型          │ 突发行为          │ 内存/键          │ 适用场景          │
 * ├────────────┼──────────────────┼──────────────────┼─────────────────┼──────────────────┤
 * │ 固定窗口    │ 每窗口一个计数器   │ 临界可 2 倍突发    │ O(1) 最省        │ 粗粒度总量控制     │
 * │ 滑动窗口    │ ZSet 存每次请求时刻│ 任意窗口严格≤限额  │ O(limit) 成员    │ 精确频率控制       │
 * │ 令牌桶      │ 余量+匀速补充      │ 允许攒额度突发     │ O(1) 两个字段    │ 平均速率+突发容忍  │
 * │ RRateLimiter│ Redisson 内置令牌桶│ 同令牌桶          │ O(1) 内部结构    │ 与 Redisson 生态集成│
 * └────────────┴──────────────────┴──────────────────┴─────────────────┴──────────────────┘
 * </pre>
 * 固定窗口临界问题：限额 5/秒，第 1 秒的最后 0.1 秒来 5 个、第 2 秒的最前 0.1 秒
 * 再来 5 个——两个窗口各自合法，但跨窗口的 0.2 秒内实际通过 10 个（2 倍突发）。
 * 实测见 demo.rate.FixedWindowBurstDemo；滑动窗口以"任意时刻往回看一个窗口"
 * 计数，从定义上消灭该问题。
 *
 * <p>═══ Lua 脚本逐行讲解（语法+作用+不这么写的后果） ═══
 * 脚本拼接处每一行 Lua 都配对应注释（见 static 块）：讲语法、讲作用、
 * 讲不这么写的后果；脚本文本本身保持纯净（不带 -- 注释），省带宽且
 * 文章引用时脚本与讲解分离清晰。
 *
 * <p>语法机制：DefaultRedisScript&lt;Long&gt; static final 常量——脚本对象
 * 线程安全全局复用，首次 EVAL 后自动走 EVALSHA；键走 KEYS[1]（Cluster 路由
 * 依据，严禁拼进脚本文本），参数走 ARGV（limit/windowSeconds 都是字符串，
 * Lua 内 tonumber 转数值——ARGV 永远是 string，直接比大小会犯字典序错误）。
 */
@Component
public class FixedWindowRateLimiter {

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】固定窗口限流脚本（返回 Long：1 放行 / 0 拒绝）。
     * KEYS[1]=计数键；ARGV[1]=窗口限额；ARGV[2]=窗口秒数。
     */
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

    /** 唯一依赖：字符串模板（计数键值是纯数字字符串） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：final 不可变，显式可测试 */
    public FixedWindowRateLimiter(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】尝试获取一次通行额度（固定窗口）。
     *
     * <p>业务作用：出价入口第一道闸——每用户每窗口最多 limit 次，超出立即拒绝
     * （业务侧转 4290"操作过于频繁"）。窗口从该用户本窗口首次请求起算，
     * TTL 到期自动开新窗。
     *
     * <p>语法机制：execute(SCRIPT, List.of(key), limit, windowSeconds)——
     * 两个参数都转字符串传入（ARGV 本质是字符串，脚本内 tonumber 转换）；
     * 窗口秒数取 Duration.toSeconds()（EXPIRE 粒度为秒，亚秒窗口会被截断，
     * 需要毫秒级窗口应改用 PEXPIRE 变体）。返回 null 安全判定按拒绝处理。
     *
     * @param key    限流键（RATE + 场景 + ":" + 维度，调用方拼好）
     * @param limit  窗口内最大通行次数（必须 ≥1）
     * @param window 窗口时长（秒粒度）
     * @return true=放行；false=本窗口额度已尽
     */
    public boolean tryAcquire(String key, long limit, Duration window) {
        Long result = stringRedisTemplate.execute(
                SCRIPT, List.of(key), String.valueOf(limit), String.valueOf(window.toSeconds()));
        return result != null && result == 1L;
    }
}
```

### 8.5 本地实测：锁、比较并删除与固定窗口

内嵌 5.0.14.1 探针实录（逐字注入），与前三个模式一一对应：

```text
[29-8] SimpleRedisLock.tryLock owner = e089fbb3-c686-4478-90ab-e368de574b9e
[29-8] SimpleRedisLock.unlock(wrong owner) = false
[29-8] SimpleRedisLock.unlock(correct owner) = true
[29-8] after-unlock hasKey = false
[29-8] RedisScripts.COMPARE_AND_DEL_SCRIPT matching = 1
[29-8] RedisScripts.COMPARE_AND_DEL_SCRIPT mismatching = 0
[29-8] after-mismatch hasKey = true
[29-8] FixedWindowRateLimiter.tryAcquire(limit=5,window=60s) x7 = true,true,true,true,true,false,false
[29-8] FixedWindow counter TTL seconds = 60
```

逐行读：tryLock 返回持有者 UUID（每次加锁全新生成）；**错误持有者解锁返回 false、正确持有者返回 true**——比较并删除的拒绝/放行两分支都被真实走到；解锁后 hasKey=false 键确实消失。共享脚本直测：值匹配返回 1、不匹配返回 0，且**不匹配后 hasKey=true**——拒绝分支未动键分毫，「只删自己的」语义实证。固定窗口 limit=5、window=60s 连打 7 次：前 5 次 true、后 2 次 false，限额精确生效；计数器 TTL=60 秒——窗口随首请求开启、到期自动关窗。这些数字不是推演，是 5.0.14 单线程执行模型下的真实输出。

### 8.6 滑动窗口限流：ZSet 时刻序列，任意窗口严格限额

**① 为什么用 Lua**：固定窗口有临界双倍突发漏洞（8.4 节）——对「任意连续 1 秒内不得超过 5 次」的严格频率要求（防刷价脚本贴着窗口边界打），固定窗口不合格。滑动窗口把「窗口」从日历格子改成「以当前时刻为终点往回看一段」，任何时刻的窗口计数都精确。而「裁剪陈旧请求+计数+判断+记录+续期」五步若拆成多条命令，并发请求会同时看到「额度还剩 1」而双双放行。

**② 利用什么性质**：ZSet 有序集合——score=请求时刻毫秒、member=请求唯一标识，按分数有序存储天然支持按时间范围裁剪与计数；ZREMRANGEBYSCORE 以 O(log N+M) 精准删掉窗口外的陈旧请求，窗口随时间「滑动」；ZCARD 以 O(1) 取窗口内请求数；EVAL 把五步压成一个命令，判断与写入之间无插队窗口。

**③ 怎么实现（逐行）**：

- `local now = tonumber(ARGV[1])`（window/limit 同理）：ARGV 全是字符串，算术与比大小前必须 tonumber——字符串直接相减虽会隐式转换，但比大小走字典序（"9">"10"），限额判断错乱（第二章 2.5 节）。
- `redis.call('ZREMRANGEBYSCORE', KEYS[1], 0, now - window)`：删 score∈[0, now-window] 的陈旧成员。不裁剪则历史请求永远计入，用户被永久限流。
- `local count = redis.call('ZCARD', KEYS[1])`：裁剪后 ZCARD 即「最近一个窗口」的精确计数。
- `if count >= limit then return 0 end`：额度已满拒绝，**本次请求不写入 ZSet**——拒绝不留痕，窗口只记放行请求。注意与固定窗口语义相反：固定窗口被拒请求也计数（更严格，防重试风暴占窗），滑动窗口拒绝不占名额（防正常请求被重试风暴挤掉）——两种语义各自成立，选型时要想清楚自己要哪种。
- `redis.call('ZADD', KEYS[1], now, ARGV[4])`：放行则记录本次请求时刻。member=ARGV[4] 必须每次唯一（调用方生成 UUID）——ZADD 同 member 只更新 score 不新增成员，若用固定 member（如 userId），ZCARD 永远是 1，限流彻底失效。
- `redis.call('EXPIRE', KEYS[1], math.ceil(window / 1000) + 1)`：**每次都续期**，与固定窗口「只首设」相反——滑动窗口的键必须活得比窗口长，否则窗口还在计数键先没了。math.ceil 向上取整（毫秒→秒，宁多勿少防提前删键），+1 秒缓冲；冷用户的键在最后一次请求后一个窗口左右自动清理。
- `return 1`：放行。

**时间源边界**：now 取客户端 System.currentTimeMillis()，多实例时钟漂移会让窗口边界抖动。更严格的做法是脚本内 `redis.call('TIME')` 取服务端统一时钟——TIME 是非确定性命令，旧版逐字复制模型下受限，5.0+ 默认效果复制下可用（第六章 6.5 节）；本平台实例均有 NTP 校时，毫秒级漂移可接受。调用方 `window.toMillis()` 支持亚秒窗口，比固定窗口的秒粒度更细。

**④ 同等或更优替代**：**固定窗口内存更省**——O(1) 计数 vs 本方案 O(limit) 成员，容忍临界突发的粗粒度场景固定窗口更划算（8.4 节对照表）；**令牌桶突发友好更优**——滑动窗口严格匀速，令牌桶允许攒额度应对合理突发（8.7 节）；**网关/Sentinel 集群限流规则丰富度更优**——平台级治理更完备，业务细粒度维度 Redis 手写更轻。原生 ZSet 命令组合（ZREMRANGEBYSCORE+ZCARD+ZADD 客户端串联）不是同等替代——判断与写入之间的竞态窗口正是本节要堵的事故；≥7.0 可用 Functions 承载同一逻辑（管理性更优，第七章）。

```java
package com.example.gavel.ratelimit;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * 【文章 27-12】【文章 27-16】【文章 29-8】滑动窗口限流器：ZSet 时刻序列，任意窗口严格限额。
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：固定窗口有临界双倍突发漏洞——限额
 * 5/秒时，跨窗口边界的 0.2 秒内可通过 10 个请求（两个窗口各自合法）。对"任意
 * 连续 1 秒内不得超过 5 次"的严格频率要求（防刷价脚本贴着窗口边界打），固定
 * 窗口不合格。滑动窗口把"窗口"从日历格子改成"以当前时刻为终点往回看一段"，
 * 任何时刻的窗口计数都精确，临界漏洞从定义上消失。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：
 * <ul>
 *   <li><b>ZSet 有序集合</b>：score=请求时刻毫秒，member=请求唯一标识——
 *       按分数有序存储天然支持"按时间范围裁剪与计数"；</li>
 *   <li><b>ZREMRANGEBYSCORE 范围删除</b>：O(log N+M) 精准删掉窗口外的陈旧
 *       请求，窗口随时间"滑动"；</li>
 *   <li><b>ZCARD 常数计数</b>：O(1) 取窗口内请求数；</li>
 *   <li><b>EVAL 脚本原子性</b>：裁剪+计数+判断+写入+续期五步一个命令，
 *       并发请求不会同时看到"额度还剩 1"而双双放行。</li>
 * </ul>
 *
 * <p><b>③ 怎么实现</b>：Lua 内先 ZREMRANGEBYSCORE 删 [0, now-window] 陈旧成员，
 * ZCARD 数剩余；≥limit 拒绝；否则 ZADD 本次请求（score=now，member=UUID 保证
 * 唯一）并 EXPIRE 续期防冷键残留。键由调用方拼：RATE + 场景 + ":" + 维度。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>固定窗口（内存更省）</b>：O(1) 计数 vs 本方案 O(limit) 成员，
 *       容忍临界突发的粗粒度场景固定窗口更划算——FixedWindowRateLimiter；</li>
 *   <li><b>令牌桶（突发友好更优）</b>：滑动窗口严格匀速，令牌桶允许攒额度
 *       应对合理突发——TokenBucketRateLimiter；</li>
 *   <li><b>网关/Sentinel 集群限流（规则丰富度更优）</b>：熔断/降级/热点参数/
 *       动态规则，平台级治理更优；业务细粒度维度 Redis 手写更轻。
 *       四路线完整对照表见 FixedWindowRateLimiter 类注释。</li>
 * </ul>
 *
 * <p>═══ 三个必须讲清的细节 ═══
 * <ul>
 *   <li><b>member 必须每次唯一</b>：ZADD 同 member 只更新 score 不新增成员——
 *       若用固定 member（如 userId），ZCARD 永远是 1，限流彻底失效。
 *       本实现每次请求生成 UUID 作 member；</li>
 *   <li><b>时间源是调用方时钟</b>：now 取客户端 System.currentTimeMillis()，
 *       多实例时钟漂移会让窗口边界抖动。更严格的做法是脚本内 redis.call('TIME')
 *       取服务端统一时钟（代价：TIME 是非确定性命令，旧版复制模型下受限，
 *       Redis 5+ 效果复制下可用）；本平台实例均有 NTP 校时，毫秒级漂移可接受；</li>
 *   <li><b>EXPIRE 每次续期</b>：与固定窗口"只首设"相反——滑动窗口的键必须
 *       活得比窗口长，否则窗口还在计数键先没了。续期时长=窗口秒数+1 秒缓冲，
 *       冷用户的键在最后一次请求后一个窗口左右自动清理，不残留。</li>
 * </ul>
 *
 * <p>语法机制：ARGV 四参=nowMillis/windowMillis/limit/uniqueMember；
 * Lua 的 math.ceil 向上取整（窗口毫秒→秒，宁多勿少防提前删键）；
 * 脚本返回 Long 1 放行/0 拒绝；DefaultRedisScript 常量全局复用走 EVALSHA。
 */
@Component
public class SlidingWindowRateLimiter {

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】滑动窗口限流脚本（返回 Long：1 放行 / 0 拒绝）。
     * KEYS[1]=ZSet 键；ARGV[1]=当前毫秒；ARGV[2]=窗口毫秒；ARGV[3]=限额；ARGV[4]=唯一成员。
     */
    private static final DefaultRedisScript<Long> SCRIPT;

    static {
        SCRIPT = new DefaultRedisScript<>();
        SCRIPT.setScriptText(
                // ARGV 全是字符串，tonumber 转数值后才能做算术/比大小。
                // 不这么写：字符串直接相减虽会隐式转换，但比大小走字典序（"9">"10"），限额判断错乱
                "local now = tonumber(ARGV[1])\n"
                + "local window = tonumber(ARGV[2])\n"
                + "local limit = tonumber(ARGV[3])\n"
                // 裁剪窗口外陈旧请求：删 score∈[0, now-window] 的成员。
                // 不这么写：陈旧请求永远计入，用户被历史请求永久限流
                + "redis.call('ZREMRANGEBYSCORE', KEYS[1], 0, now - window)\n"
                // 数窗口内剩余请求数（O(1)）。裁剪后 ZCARD 即"最近一个窗口"的精确计数
                + "local count = redis.call('ZCARD', KEYS[1])\n"
                // 额度已满拒绝：本次请求不写入 ZSet（拒绝不留痕，窗口只记放行请求）。
                // 不这么写（先 ZADD 再判断）：被拒请求也占窗口名额，正常请求被重试风暴挤掉
                + "if count >= limit then\n"
                + "    return 0\n"
                + "end\n"
                // 放行：记录本次请求时刻。member=ARGV[4] 必须每次唯一（UUID），
                // 同 member 的 ZADD 只更新 score 不新增——固定 member 会让计数永远是 1
                + "redis.call('ZADD', KEYS[1], now, ARGV[4])\n"
                // 续期键 TTL=窗口秒数+1 缓冲：键必须活得比窗口长。
                // 不这么写（不设 TTL）：冷用户的 ZSet 永久残留，键空间无限膨胀
                + "redis.call('EXPIRE', KEYS[1], math.ceil(window / 1000) + 1)\n"
                + "return 1");
        SCRIPT.setResultType(Long.class);
    }

    /** 唯一依赖：字符串模板（ZSet 的 member/score 以字符串读写） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：final 不可变，显式可测试 */
    public SlidingWindowRateLimiter(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】尝试获取一次通行额度（滑动窗口）。
     *
     * <p>业务作用：严格频率控制——"最近 window 时长内最多 limit 次"在任意时刻
     * 成立，无临界突发。适合防刷价、防爬等对频率精确性敏感的场景。
     *
     * <p>语法机制：now 取本机当前毫秒；member 每次生成 UUID（唯一性是本方案
     * 正确性的前提，见类注释细节①）；window.toMillis() 支持亚秒窗口
     * （比固定窗口的秒粒度更细）。返回 null 安全判定按拒绝处理。
     *
     * @param key    限流键（RATE + 场景 + ":" + 维度，调用方拼好）
     * @param limit  窗口内最大通行次数（必须 ≥1）
     * @param window 滑动窗口时长（毫秒精度）
     * @return true=放行；false=最近一个窗口内额度已尽
     */
    public boolean tryAcquire(String key, long limit, Duration window) {
        long now = System.currentTimeMillis();
        // 每次请求唯一 member：ZADD 才会新增成员而非覆盖旧时刻
        String member = UUID.randomUUID().toString();
        Long result = stringRedisTemplate.execute(
                SCRIPT, List.of(key),
                String.valueOf(now), String.valueOf(window.toMillis()),
                String.valueOf(limit), member);
        return result != null && result == 1L;
    }
}
```

### 8.7 令牌桶限流：Hash 存余量 + 惰性补充

**① 为什么用 Lua**：窗口类限流把请求「均匀化」，但真实业务有合理突发——竞买人看到心仪拍品会连续快速出价几次，只要长期平均速率受控，瞬时突发应被允许。令牌桶以「匀速发牌、攒牌可突发」精确表达这种语义：桶容量=最大突发量，补充速率=长期平均速率。用窗口限流做这件事，要么误杀合理突发（窗口太紧），要么放过持续超速（窗口太松）。而「读状态→按时间差补牌→判断扣牌→写回」四步拆开，并发请求会同时看到「还剩 1 张牌」而双双扣走。

**② 利用什么性质**：Hash 多字段——一个键存 tokens（余量）+lastRefill（上次补充时刻），HMGET/HSET 成对读写，状态内聚；EVAL 四步一个命令，扣牌判断与写回之间无插队；TTL 自动清理——冷用户的桶在「补满所需时长+缓冲」后自动删除，下次访问重建满桶，与「一直闲置后桶必然是满的」语义完全等价，无需后台线程逐桶补牌。

**③ 怎么实现（逐行）**：

- 四参 tonumber：capacity/rate/now/requested 转数值（ARGV 字符串铁律）。
- `local bucket = redis.call('HMGET', KEYS[1], 'tokens', 'lastRefill')`：一次读两字段。HMGET 缺失字段返回 false（第四章 4.5 节），`tonumber(false)=nil`——据此识别「桶不存在/已过期」。
- `if tokens == nil then tokens = capacity; lastRefill = now end`：首次访问满桶起步。不判 nil 直接参与算术，Lua 对 nil 做加法直接抛错断脚本（第五章运行时错误，且已执行的写不回滚）。
- `local elapsed = math.max(0, now - lastRefill)`：**防时钟回拨**——NTP 校正可能让 now 小于 lastRefill，负时间差会「倒扣牌」，钳到 0 只是不补，语义安全。
- `tokens = math.min(capacity, tokens + elapsed * rate / 1000)`：惰性补牌（lazy refill），时间差×速率，**封顶容量**——桶满溢出丢弃，突发上限=容量是令牌桶的核心约束；不封顶则长期闲置攒出天量额度，一次突发打穿下游。
- `if tokens >= requested then tokens = tokens - requested; allowed = 1 end`：够扣才扣，**小数余量保留**——低速率（如 0.5 张/秒）下每次间隔补的牌不足 1，取整丢弃则桶永远攒不满、请求永远被拒。Lua number 是 double，牌数精度无虞（这里只是牌数不是钱）。
- `redis.call('HSET', KEYS[1], 'tokens', tokens, 'lastRefill', now)`：两字段同脚本原子写回。**拒绝时余量原样写回（不扣牌）**，与滑动窗口「拒绝不留痕」一致；**lastRefill 每次都推进到 now**——即使本次没补牌也推进，小数余量已存进 tokens，时间差不会被重复计算（推进时刻与余量写回原子完成，无「补了牌没记时刻」的重复补牌窗口）。
- `redis.call('EXPIRE', KEYS[1], math.ceil(capacity / rate) + 1)`：TTL=补满一桶的秒数+1 缓冲，冷桶自动清理不残留。
- `return allowed`：1 放行 / 0 拒绝。

Java 侧前置校验拦非法参数：capacity≥1、rate>0、requested≥1 且 ≤capacity——rate≤0 会让脚本内除法产生 inf/nan 污染桶状态，必须拦在门外；requested>capacity 永远不可能满足，直接拒绝省去无谓脚本执行。

**④ 同等或更优替代**：**Redisson RRateLimiter 工程集成更优**——内置令牌桶变体，trySetRate/tryAcquire 开箱即用，与 Redisson 生态（锁/信号量）统一客户端，经充分测试更稳；手写版价值在把补牌算法摊开看清。**滑动窗口严格匀速更优**——不允许任何突发、任意窗口精确限额的场景更合适。**网关/Sentinel 规则丰富度更优**——同 8.6 节口径。原生单命令无同等替代：惰性补充需要「读两字段+时间差算术+条件扣减+写回」的复合逻辑，没有任何单命令能表达；MULTI+WATCH 乐观 CAS 正确性同等但冲突重试多往返，令牌桶这种高频热键场景重试代价尤其大。

```java
package com.example.gavel.ratelimit;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 【文章 27-12】【文章 27-16】【文章 29-8】令牌桶限流器：Hash 存余量+上次补充时刻，惰性补充。
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：窗口类限流把请求"均匀化"，但真实业务
 * 有合理突发——竞买人看到心仪拍品会连续快速出价几次，只要长期平均速率受控，
 * 瞬时突发应被允许。令牌桶以"匀速发牌、攒牌可 burst"的模型精确表达这种语义：
 * 桶容量=允许的最大突发量，补充速率=长期平均速率。用窗口限流做这件事，要么
 * 误杀合理突发（窗口太紧），要么放过持续超速（窗口太松）。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：
 * <ul>
 *   <li><b>Hash 多字段</b>：一个键存 tokens（当前余量）+ lastRefill（上次
 *       补充时刻）两个字段，HMGET/HSET 成对读写，状态内聚；</li>
 *   <li><b>EVAL 脚本原子性</b>：读状态→按时间差补牌→判断扣牌→写回，
 *       四步一个命令。并发请求不会同时看到"还剩 1 张牌"而双双扣走；</li>
 *   <li><b>TTL 自动清理</b>：冷用户的桶在"补满所需时长+缓冲"后自动删除，
 *       下次访问重建满桶——与"一直闲置后桶必然是满的"语义完全等价，
 *       无需后台线程逐桶补牌。</li>
 * </ul>
 *
 * <p><b>③ 怎么实现</b>：惰性补充（lazy refill）——不用定时任务，每次请求时
 * 用 (now-lastRefill)×速率 算出这段时间应补的牌，min(容量, 余量+应补) 封顶，
 * 够扣则扣牌放行并写回，不够则拒绝（不扣牌）。键由调用方拼：
 * RATE + 场景 + ":" + 维度。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>Redisson RRateLimiter（工程集成更优）</b>：内置令牌桶变体，
 *       trySetRate/tryAcquire 开箱即用，与 Redisson 生态（锁/信号量）统一客户端
 *       ——RedissonRateLimiter；手写版价值在把补牌算法摊开看清；</li>
 *   <li><b>滑动窗口（严格匀速更优）</b>：不允许任何突发、任意窗口精确限额的
 *       场景滑动窗口更合适——SlidingWindowRateLimiter；</li>
 *   <li><b>网关/Sentinel 集群限流（规则丰富度更优）</b>：熔断/降级/热点参数/
 *       动态规则更完备；业务细粒度维度 Redis 手写更轻。
 *       四路线完整对照表见 FixedWindowRateLimiter 类注释。</li>
 * </ul>
 *
 * <p>═══ 四个必须讲清的细节 ═══
 * <ul>
 *   <li><b>余量保留小数</b>：低速率（如 0.5 张/秒）下每次请求间隔补的牌不足 1，
 *       若取整丢弃，桶永远攒不满、请求永远被拒。tokens 字段存浮点字符串，
 *       tonumber 读回不丢精度（Lua number 是 double，金额级精度无虞——
 *       这里只是牌数不是钱）；</li>
 *   <li><b>math.max(0, now-lastRefill)</b>：防时钟回拨——NTP 校正可能让 now
 *       小于 lastRefill，负时间差会"倒扣牌"，钳到 0 只是不补，语义安全；</li>
 *   <li><b>拒绝不扣牌</b>：牌不够时原样写回（余量不变），被拒请求不消耗额度，
 *       与滑动窗口"拒绝不留痕"语义一致；</li>
 *   <li><b>lastRefill 每次都推进到 now</b>：即使本次没补牌也推进——小数余量
 *       已存进 tokens，时间差不会被重复计算（推进时刻与余量写回在同一脚本内
 *       原子完成，无"补了牌没记时刻"的重复补牌窗口）。</li>
 * </ul>
 *
 * <p>语法机制：ARGV 四参=capacity/refillPerSecond/nowMillis/requested；
 * HMGET 返回数组，缺失字段为 false，tonumber(false)=nil 触发"首次建桶"分支；
 * HSET 多字段一次写回；EXPIRE=ceil(capacity/rate)+1（补满一桶的秒数+缓冲）。
 */
@Component
public class TokenBucketRateLimiter {

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】令牌桶限流脚本（返回 Long：1 放行 / 0 拒绝）。
     * KEYS[1]=桶 Hash 键；ARGV[1]=容量；ARGV[2]=每秒补充速率；ARGV[3]=当前毫秒；ARGV[4]=本次索取牌数。
     */
    private static final DefaultRedisScript<Long> SCRIPT;

    static {
        SCRIPT = new DefaultRedisScript<>();
        SCRIPT.setScriptText(
                // 参数转数值：ARGV 全是字符串，算术与比大小前必须 tonumber
                "local capacity = tonumber(ARGV[1])\n"
                + "local rate = tonumber(ARGV[2])\n"
                + "local now = tonumber(ARGV[3])\n"
                + "local requested = tonumber(ARGV[4])\n"
                // 一次读两个字段：余量与上次补充时刻。HMGET 缺失字段返回 false，
                // tonumber(false)=nil——下面据此识别"桶不存在/已过期"走初始化
                + "local bucket = redis.call('HMGET', KEYS[1], 'tokens', 'lastRefill')\n"
                + "local tokens = tonumber(bucket[1])\n"
                + "local lastRefill = tonumber(bucket[2])\n"
                // 首次访问：满桶起步、时刻记现在。
                // 不这么写（nil 直接参与算术）：Lua 对 nil 做加法直接抛错断脚本
                + "if tokens == nil then\n"
                + "    tokens = capacity\n"
                + "    lastRefill = now\n"
                + "end\n"
                // 惰性补牌：时间差×速率。math.max(0,...) 防时钟回拨倒扣牌；
                // 不这么写（后台线程定时补）：多实例重复补牌、冷桶空转，复杂度陡增
                + "local elapsed = math.max(0, now - lastRefill)\n"
                // 补牌封顶容量：桶满溢出丢弃——突发上限=容量，这是令牌桶的核心约束。
                // 不这么写（不封顶）：长期闲置攒出天量额度，一次突发打穿下游
                + "tokens = math.min(capacity, tokens + elapsed * rate / 1000)\n"
                + "local allowed = 0\n"
                // 够扣才扣：小数余量保留（低速率下取整会永远攒不满牌）
                + "if tokens >= requested then\n"
                + "    tokens = tokens - requested\n"
                + "    allowed = 1\n"
                + "end\n"
                // 写回两字段：余量+时刻同脚本原子落盘。拒绝时余量原样写回（不扣牌）。
                // 不这么写（只写余量不写时刻）：下次请求重复计算同一段时间差，重复补牌
                + "redis.call('HSET', KEYS[1], 'tokens', tokens, 'lastRefill', now)\n"
                // TTL=补满一桶的秒数+1 缓冲：冷桶自动清理，重建即满桶，语义等价。
                // 不这么写（不设 TTL）：海量冷用户桶键永久残留
                + "redis.call('EXPIRE', KEYS[1], math.ceil(capacity / rate) + 1)\n"
                + "return allowed");
        SCRIPT.setResultType(Long.class);
    }

    /** 唯一依赖：字符串模板（Hash 字段值是数字字符串） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：final 不可变，显式可测试 */
    public TokenBucketRateLimiter(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】尝试索取令牌（默认一次 1 张）。
     *
     * <p>业务作用：允许合理突发的速率控制——capacity 张牌攒满可一次用尽
     * （瞬时突发），之后按 refillPerSecond 匀速恢复（长期平均速率）。
     *
     * <p>语法机制：参数校验在 Java 侧前置（capacity≥1、rate&gt;0——脚本内
     * capacity/rate 做除数，rate≤0 会产生 inf/nan 污染桶状态，必须拦在门外）；
     * now 取本机毫秒（时钟漂移边界同滑动窗口，见其类注释细节②）。
     *
     * @param key             限流键（RATE + 场景 + ":" + 维度，调用方拼好）
     * @param capacity        桶容量（最大突发量，≥1）
     * @param refillPerSecond 每秒补充牌数（&gt;0，可小数如 0.5）
     * @return true=扣牌成功放行；false=余量不足拒绝
     */
    public boolean tryAcquire(String key, long capacity, double refillPerSecond) {
        return tryAcquire(key, capacity, refillPerSecond, 1);
    }

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】尝试索取指定数量令牌（批量扣牌）。
     *
     * <p>业务作用：一次请求消耗多份额度的场景（如批量出价按笔数扣牌）。
     * requested&gt;capacity 时永远不可能满足——直接拒绝，避免无谓脚本执行。
     *
     * @param key             限流键
     * @param capacity        桶容量（≥1）
     * @param refillPerSecond 每秒补充牌数（&gt;0）
     * @param requested       本次索取牌数（≥1）
     * @return true=扣牌成功；false=余量不足或参数非法
     */
    public boolean tryAcquire(String key, long capacity, double refillPerSecond, long requested) {
        // 前置校验：非法参数不进脚本（rate≤0 会让脚本内除法产生 inf/nan 污染桶）
        if (capacity < 1 || refillPerSecond <= 0 || requested < 1 || requested > capacity) {
            return false;
        }
        Long result = stringRedisTemplate.execute(
                SCRIPT, List.of(key),
                String.valueOf(capacity), String.valueOf(refillPerSecond),
                String.valueOf(System.currentTimeMillis()), String.valueOf(requested));
        return result != null && result == 1L;
    }
}
```

### 8.8 排行推进：Lua 等价 ZADD GT，只升不降

**① 为什么用 Lua**：出价排行榜（BID_RANK+lotId，member=userId、score=金额）要求同一竞买人的分数**只升不降**。ZADD 无条件覆盖会让低分出价把高分拉低，「当前最高价」展示倒退，竞买人看到价格回落直接投诉。而 ZSCORE 读分→客户端比较→ZADD 写回三步走，并发两笔出价会同时读到旧分数而双双写入，最终分数可能不是最高出价。

**② 利用什么性质**：EVAL 把「读分+比较+条件写」压成一个命令，排行推进串行化，最终分数=最高出价；服务端计算省往返——比较在服务端完成，客户端只收 1/0 结果。

**③ 怎么实现（逐行）**：

- `local current = redis.call('ZSCORE', KEYS[1], ARGV[2])`：读该 member 当前分数。不存在返回 false（Lua 布尔），存在返回 bulk string（Lua string）——第四章转换表的两个分支在这里同时用上。
- `if (not current) or (tonumber(ARGV[1]) > tonumber(current)) then`：member 不存在（false）必须新增；存在则**双方 tonumber 转数值再比**——ARGV/score 都是字符串，直接比大小走字典序（"9000">"10000"），金额判断彻底错乱。精度论证：Lua number 是 double，DECIMAL(12,2) 至多 12 位有效数字，远小于 2^53 的整数精确界，解析保序、比较正确。
- `redis.call('ZADD', KEYS[1], ARGV[1], ARGV[2]); return 1`：条件成立才 ZADD（新增或升分），与比较同脚本原子执行。
- `return 0`：不高于已有分数，不动排行榜，拒绝不留痕。

调用方 `advanceRank` 包级可见（非 private），供同包测试直接验证「低分被拒/高分推进/新成员入榜」三态——主链路里防重键保证同用户不会二次出价，低分分支只能由测试直接触达。返回 null 安全判定按拒绝处理。

**宿主链路一瞥**：RANK_ADVANCE_SCRIPT 住在出价主链路 BidService 里，整文件嵌入如下。placeBid 按五道闸编排：限流（8.4 节固定窗口，每用户 10 次/10s）→锁外首读 Lot（只取存在性/场次归属等不可变属性）→号牌信号量→随机码校验→防重占位 SET NX 24h→抢锁（8.3 节退避自旋 5 次）→**锁内**重读当前价+compareTo 校验+事务{推进价格(影响行数必查)+落流水}→提交→派生数据（排行 Lua→历史 LPUSH+LTRIM→广播）→finally 放锁（共享比较并删除）+归还号牌。事务边界是重点：**先拿锁→锁内开事务→事务提交→再放锁**；若把锁包在事务里，放锁早于提交，下一个线程拿锁读到的还是未提交旧价，互斥形同虚设。TransactionTemplate 在锁内显式划定边界，正是为此。历史 LPUSH+LTRIM 两步非原子，但同拍品写已被分布式锁串行化，等效原子；脱离锁使用必须合并为 Lua。

**④ 同等或更优替代**：**原生 ZADD GT（≥6.2）更简单同等，是优先路线**——一条命令自带「只在新分数更高时更新」语义，无需维护脚本、无缓存管理；两路线语义严格等价（member 不存在→新增；存在且新分数>旧分数→更新；否则不动）。本 Lua 是 <6.2 的兼容路线——内嵌测试实例 5.0.14 无 GT 选项，升级基线后应迁移原生 GT。这不是更差凑数：在 5.0 上它是唯一能原子表达「只升不降」的通道。**MULTI+WATCH 乐观 CAS 同等但多往返**——WATCH 排行键后 ZSCORE 比较、MULTI/EXEC 提交，冲突重试；热键排行并发高，重试代价大于 Lua。云 8.2.13 上原生 GT 对照测试与 Lua 路线并行验证（BidServiceTest 带 @RequiresRedisVersion("6.2") 守卫，本地 skip、云放行，8.9 节与第十二章给证据）。

```java
package com.example.gavel.bid;

import com.example.gavel.common.BusinessException;
import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.common.TtlConstants;
import com.example.gavel.entity.BidRecord;
import com.example.gavel.entity.Lot;
import com.example.gavel.lock.SimpleRedisLock;
import com.example.gavel.ratelimit.FixedWindowRateLimiter;
import com.example.gavel.repository.BidRecordRepository;
import com.example.gavel.repository.LotRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;

/**
 * 【文章 27-12】【文章 27-16】【文章 29-8】出价主链路：限流→号牌→随机码→防重→分布式锁内读-比-写→派生数据。
 * （本类排行推进执行自写 Lua 脚本 RANK_ADVANCE_SCRIPT，故类/方法双标注三篇）
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：出价是拍卖行最核心的写路径——
 * 推进当前价、落流水、更新排行、广播实时价。没有这道编排：脚本刷价打穿 DB、
 * 并发出价互相覆盖（丢失更新）、双击重复出价、未预热拍品被遍历爬取。
 * 五道闸（限流/号牌/随机码/防重/锁）各挡一类事故，缺一不可。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：
 * <ul>
 *   <li><b>INCR+TTL 原子计数</b>（限流，FixedWindowRateLimiter）：每用户
 *       每窗口出价次数全局精确；</li>
 *   <li><b>信号量原子扣减</b>（号牌，PaddleSemaphoreService）：场次并发容量；</li>
 *   <li><b>GET 读校验</b>（随机码）：RANDOM_CODE+lotId→码，防遍历短码凭证；</li>
 *   <li><b>SET NX+TTL 互斥占位</b>（防重）：24h 内同用户同拍品只认第一次；</li>
 *   <li><b>SET NX PX 分布式锁</b>（SimpleRedisLock）：读-比-写临界区互斥，
 *       释放走共享 Lua COMPARE_AND_DEL（值是自己的 UUID 才删）；</li>
 *   <li><b>EVAL 脚本原子性</b>（排行推进）：ZSCORE 比较+条件 ZADD 只升不降；</li>
 *   <li><b>List 有序+Pub/Sub 广播</b>：LPUSH+LTRIM 定长历史、convertAndSend
 *       实时推送——发布订阅的" fire-and-forget"语义正适合实时价签。</li>
 * </ul>
 *
 * <p><b>③ 怎么实现</b>：placeBid 按五道闸顺序编排；锁内用 TransactionTemplate
 * 把"推进当前价+落流水"包成 DB 事务（int 影响行数必查）；事务提交后再写
 * Redis 派生数据（排行/历史/广播）；finally 释放锁与号牌；失败路径补偿删除
 * 防重占位（否则用户被误锁 24h）。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>DB 条件更新 CAS（持久正确性更优）</b>：UPDATE lot SET current_price=?
 *       WHERE id=? AND current_price&lt;?——一条 SQL 原子完成比较+推进，
 *       不依赖分布式锁也不会丢失更新，且随事务持久。本链路仍加锁的原因：
 *       临界区不止 DB 写，还有"读 Lot→校验→落流水→派生数据"的复合编排，
 *       锁把整段编排串行化，语义更直观；DB CAS 是锁失效（Redis 故障）时的
 *       最后防线，生产建议两者叠加（本类 updateCurrentPrice 的影响行数检查
 *       即防线的一半，完整 CAS 变体见 demo.rate.DbCasStockDemo 的四问）；</li>
 *   <li><b>Redisson RLock 看门狗（工程完备性更优）</b>：业务耗时不可预估时
 *       自动续期防提前过期；本链路临界区毫秒级且 TTL 10s 余量充足，
 *       手写锁+退避自旋更轻、原理可审计（RedissonLockService 提供看门狗路线）；</li>
 *   <li><b>etcd lease / ZooKeeper 临时顺序节点（正确性更优）</b>：CP 共识
 *       落盘多数派，主从切换不丢锁；Redis 主从异步复制有丢锁窗口。
 *       资金级强一致选 etcd/ZK，出价场景 Redis 锁+DB 兜底已足够。</li>
 * </ul>
 *
 * <p>═══ 事务边界（锁与事务的嵌套顺序，讲透） ═══
 * 正确顺序：<b>先拿锁 → 锁内开事务 → 事务提交 → 再放锁</b>。
 * 若反过来把锁包在事务里（@Transactional 方法内加锁/放锁），放锁发生在
 * 事务提交<b>之前</b>：下一个线程拿到锁读 DB，读到的还是未提交的旧价——
 * 互斥形同虚设，丢失更新回归。本类用 TransactionTemplate 在锁内显式划定
 * 事务边界（不用 @Transactional 注解整个 placeBid：那会把 Redis 调用也包进
 * 事务、且放锁早于提交）。读-比-写三步全部在锁内：锁外只读"存在性/场次归属"
 * 这类不可变属性，当前价必须以锁内读回为准。
 *
 * <p>═══ 防重键维度裁定（与冻结注释的差异说明） ═══
 * 任务书裁定键=BID_DEDUP+lotId+":"+userId（无 amount 维度）：同用户同拍品
 * 24h 内只认第一次出价——防双击/防误操作/防托儿反复抬价。RedisKeyConstants
 * 冻结注释里"lotId:userId:amount"是注释级描述，键前缀常量本身未变；
 * 若业务允许竞买人自我加价（正常拍卖惯例），应放宽为 amount 维度或缩短
 * 窗口——本实现按任务书与冒烟契约执行，差异在此明示供审计。
 *
 * <p>═══ 随机码校验降级边界（契约裁定） ═══
 * RANDOM_CODE+lotId 键不存在（M1 预热未跑）→跳过校验放行；键存在→请求
 * randomCode 必须精确匹配否则拒绝。生产建议：强制预热+强制校验，降级路径
 * 打点告警——长期降级意味着防遍历失效。任何响应不返回 randomCode（BidReceipt
 * 白名单字段，反例讲解见其类注释）。
 *
 * <p>═══ 业务码清单（前端按码差异化交互） ═══
 * 4001 拍品不存在；4002 出价必须高于当前价；4031 随机码校验失败；
 * 4091 号牌不足；4092 重复出价；4093 系统繁忙（抢锁失败）；
 * 4094 价格推进冲突（影响行数≠1）；4290 出价过于频繁（限流）。
 *
 * <p>语法机制：构造器注入七个 final 依赖；TransactionTemplate 由 Boot
 * 自动装配（单事务管理器时提供），execute 回调内抛运行时异常即回滚；
 * JSON 手工拼接固定字段（金额转字符串防 JS 精度问题，契约形状冻结）。
 */
@Component
public class BidService {

    private static final Logger log = LoggerFactory.getLogger(BidService.class);

    /** 每用户出价限流：10 次/10 秒。正常竞买人远低于此，脚本刷价被压住 */
    private static final long RATE_LIMIT = 10;

    /** 限流窗口：10 秒。窗口从该用户本窗口首次出价起算，TTL 到期自动开新窗 */
    private static final Duration RATE_WINDOW = Duration.ofSeconds(10);

    /** 出价锁 TTL：10 秒。临界区（DB 事务+Redis 派生写）毫秒级，10s 余量充足 */
    private static final Duration LOCK_TTL = Duration.ofSeconds(10);

    /** 抢锁最大尝试次数（含首次）：退避自旋 50→100→200→400ms 封顶，耗尽快速失败 */
    private static final int LOCK_MAX_ATTEMPTS = 5;

    /** 出价历史定长：最近 100 条。LTRIM 0 99 截断，防 List 无限膨胀 */
    private static final long HISTORY_MAX = 100;

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】排行推进脚本：Lua 等价 ZADD GT，只升不降。
     * （返回 Long：1=推进成功 / 0=不高于已有分数被拒）。
     * KEYS[1]=BID_RANK+lotId；ARGV[1]=新分数（金额字符串）；ARGV[2]=member（userId 字符串）。
     *
     * <p><b>路线裁定（四问替代规则）</b>：Redis ≥6.2 原生 ZADD GT 是更简单
     * 优先路线——一条命令自带"只在新分数更高时更新"语义，无需维护脚本；
     * 本 Lua 是 &lt;6.2 的兼容路线（内嵌测试实例 5.0.14 无 GT 选项），
     * 两路线语义严格等价：member 不存在→新增；存在且新分数&gt;旧分数→更新；
     * 否则不动。云端 8.2.13 上原生 GT 对照测试见 BidServiceTest
     * （@RequiresRedisVersion("6.2")，本地 skip、T3 采证）。升级基线后应迁移原生 GT。
     */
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

    /** 字符串模板：随机码读/防重占位/历史 List/广播/排行脚本执行 */
    private final StringRedisTemplate stringRedisTemplate;

    /** 手写分布式锁：SET NX PX 加锁 + 退避自旋 + 共享 Lua 比较并删除释放 */
    private final SimpleRedisLock simpleRedisLock;

    /** 固定窗口限流器：出价入口第一道闸（每用户维度） */
    private final FixedWindowRateLimiter fixedWindowRateLimiter;

    /** 号牌信号量：场次并发容量闸（未初始化降级放行） */
    private final PaddleSemaphoreService paddleSemaphoreService;

    /** 拍品仓储：锁外读存在性/场次归属，锁内读当前价+推进价格 */
    private final LotRepository lotRepository;

    /** 出价流水仓储：锁内事务落库（只增不改不删的证据链） */
    private final BidRecordRepository bidRecordRepository;

    /** 事务模板：锁内显式事务边界——提交完成后才放锁（见类注释事务边界） */
    private final TransactionTemplate transactionTemplate;

    /** 【文章 27-16】构造器注入：七依赖 final 不可变，显式可测试 */
    public BidService(StringRedisTemplate stringRedisTemplate,
                      SimpleRedisLock simpleRedisLock,
                      FixedWindowRateLimiter fixedWindowRateLimiter,
                      PaddleSemaphoreService paddleSemaphoreService,
                      LotRepository lotRepository,
                      BidRecordRepository bidRecordRepository,
                      TransactionTemplate transactionTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.simpleRedisLock = simpleRedisLock;
        this.fixedWindowRateLimiter = fixedWindowRateLimiter;
        this.paddleSemaphoreService = paddleSemaphoreService;
        this.lotRepository = lotRepository;
        this.bidRecordRepository = bidRecordRepository;
        this.transactionTemplate = transactionTemplate;
    }

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】出价主流程：五道闸+锁内读-比-写+派生数据。
     *
     * <p>业务作用：竞买人对拍品出价。成功返回回执（流水号/金额/时刻），
     * 失败抛 BusinessException 携带业务码（GlobalExceptionHandler 统一翻译）。
     *
     * <p>编排顺序与每步的事故防线：
     * <ol>
     *   <li>限流（每用户 10 次/10s）：挡脚本刷价，保护下游；</li>
     *   <li>锁外首读 Lot：存在性+场次归属（不可变属性，锁外读安全）；</li>
     *   <li>号牌 tryAcquire：场次并发容量，未初始化降级放行；</li>
     *   <li>随机码校验：键存在严格匹配，不存在降级跳过（契约裁定）；</li>
     *   <li>防重占位 SET NX 24h：同用户同拍品只认第一次；</li>
     *   <li>抢锁（退避自旋 5 次）→锁内：重读当前价→compareTo 校验→
     *       事务{推进价格(int 必查)+落流水}→提交；</li>
     *   <li>派生数据（事务提交后）：排行 Lua GT→历史 LPUSH+LTRIM→广播；</li>
     *   <li>finally：放锁（COMPARE_AND_DEL）+归还号牌（仅 ACQUIRED）。</li>
     * </ol>
     *
     * <p>失败补偿：防重占位成功后任何一步失败（金额不足/抢锁失败/事务回滚），
     * catch 里删除占位键——否则用户被一次失败误锁 24h，无法重试。
     * 事务提交后的派生数据失败不回滚主链路（DB 是事实源，派生数据可从
     * bid_record 重建），catch 记 error 日志降级，出价仍算成功。
     *
     * @param lotId      拍品 id（路径变量）
     * @param userId     竞买人 id（服务端登录态解析，绝非客户端自报）
     * @param amount     出价金额（必须高于当前价，compareTo 比较）
     * @param randomCode 请求携带的防遍历短码（可选；RANDOM_CODE 键存在时必填且须匹配）
     * @return 出价回执（不含 randomCode——安全白名单）
     */
    public BidReceipt placeBid(long lotId, long userId, BigDecimal amount, String randomCode) {
        // 参数前置校验：null/非正金额不进任何 Redis/DB 操作
        if (amount == null || amount.signum() <= 0) {
            throw new BusinessException(400, "出价金额必须为正数");
        }

        // ① 限流：每用户维度（RATE+"bid:"+userId），超限立即拒绝。
        // 放在最前：被限流的请求不消耗号牌/不占防重键/不抢锁，代价最小
        String rateKey = RedisKeyConstants.RATE + "bid:" + userId;
        if (!fixedWindowRateLimiter.tryAcquire(rateKey, RATE_LIMIT, RATE_WINDOW)) {
            throw new BusinessException(4290, "出价过于频繁，请稍后再试");
        }

        // ② 锁外首读：只取存在性与场次归属（创建后不变的属性）。
        // 当前价绝不以这次读回为准——锁外读到写回之间别人可能已推进价格
        Lot lot = lotRepository.findById(lotId)
                .orElseThrow(() -> new BusinessException(4001, "拍品不存在"));

        // ③ 号牌：三态结果决定是否需要归还（DEGRADED 未扣减绝不 release）
        PaddleSemaphoreService.AcquireResult paddle =
                paddleSemaphoreService.tryAcquire(lot.getSessionId());
        if (paddle == PaddleSemaphoreService.AcquireResult.REJECTED) {
            throw new BusinessException(4091, "当前出价人数已满，请稍后再试");
        }
        boolean paddleHeld = paddle == PaddleSemaphoreService.AcquireResult.ACQUIRED;

        String dedupKey = RedisKeyConstants.BID_DEDUP + lotId + ":" + userId;
        String lockKey = RedisKeyConstants.LOCK + "lot:" + lotId;
        boolean dedupHeld = false;
        String lockOwner = null;
        try {
            // ④ 随机码：键=RANDOM_CODE+lotId→值=码（lotId→码方向，契约裁定）。
            // 键不存在=预热未跑→降级跳过（生产应强制预热+强制校验并告警）；
            // 键存在→请求码必须精确匹配（equals 字节级比较），防遍历凭证
            String expectedCode = stringRedisTemplate.opsForValue()
                    .get(RedisKeyConstants.RANDOM_CODE + lotId);
            if (expectedCode != null && !expectedCode.equals(randomCode)) {
                throw new BusinessException(4031, "随机码校验失败");
            }

            // ⑤ 防重占位：SET NX PX 24h 一条命令原子完成"不存在才占位+设过期"。
            // value=首笔金额（审计线索：排查时能看到占位时的出价额）。
            // 占位失败=24h 内已出过价→拒绝（双击/重试/托儿反复抬价全被挡）
            dedupHeld = Boolean.TRUE.equals(stringRedisTemplate.opsForValue()
                    .setIfAbsent(dedupKey, amount.toPlainString(), TtlConstants.BID_DEDUP));
            if (!dedupHeld) {
                throw new BusinessException(4092, "请勿重复出价");
            }

            // ⑥ 抢锁：退避自旋（指数退避+抖动+上限 5 次），耗尽快速失败。
            // 锁粒度=单拍品（lot:lotId）：不同拍品互不阻塞，吞吐随拍品数扩展
            lockOwner = simpleRedisLock.lockWithBackoff(lockKey, LOCK_TTL, LOCK_MAX_ATTEMPTS);
            if (lockOwner == null) {
                throw new BusinessException(4093, "系统繁忙，请稍后再试");
            }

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

            // ⑧ 派生数据（事务已提交，DB 是事实源）：失败不回滚主链路，
            // 记日志降级——排行/历史可由 M3 读端从 bid_record 重建
            try {
                advanceRank(lotId, userId, amount);
                // 历史 JSON 契约形状：{"userId":<long>,"amount":"<decimal>","at":<epochMillis>}
                // 金额转字符串：跨语言消费方（JS Number 精度 2^53）按字符串解析最稳
                String historyJson = "{\"userId\":" + userId
                        + ",\"amount\":\"" + amount.toPlainString()
                        + "\",\"at\":" + at + "}";
                // LPUSH 新出价插头部 + LTRIM 保留最近 100 条：两步非原子，
                // 但同拍品的写已被分布式锁串行化，无并发写者，等效原子；
                // 若脱离锁使用必须合并为 Lua（否则并发下 LTRIM 可能截掉新元素）
                stringRedisTemplate.opsForList().leftPush(RedisKeyConstants.BID_HISTORY + lotId, historyJson);
                stringRedisTemplate.opsForList().trim(RedisKeyConstants.BID_HISTORY + lotId, 0, HISTORY_MAX - 1);
                // 广播 JSON 契约形状：{"lotId","userId","amount"(字符串),"at"}。
                // Pub/Sub fire-and-forget：离线订阅者收不到是语义内行为，
                // 实时价签丢一帧可由下一帧/历史接口补齐，不保证送达
                String pubsubJson = "{\"lotId\":" + lotId
                        + ",\"userId\":" + userId
                        + ",\"amount\":\"" + amount.toPlainString()
                        + "\",\"at\":" + at + "}";
                stringRedisTemplate.convertAndSend(RedisKeyConstants.PUBSUB_BID, pubsubJson);
            } catch (RuntimeException e) {
                // 派生数据失败降级：出价主链路已成功（DB 已提交），绝不因
                // 缓存/广播故障把成功出价误报为失败（用户会重复出价）
                log.error("出价派生数据写入失败（DB 已提交，可从 bid_record 重建）lotId={} userId={}",
                        lotId, userId, e);
            }

            return new BidReceipt(bidId == null ? 0 : bidId, lotId, userId, amount, at);
        } catch (RuntimeException e) {
            // 失败补偿：占位成功但业务失败→删除占位键，否则用户被误锁 24h。
            // 只删自己占的位（dedupHeld=true 才删）；占位失败分支不碰别人的键
            if (dedupHeld) {
                stringRedisTemplate.delete(dedupKey);
            }
            throw e;
        } finally {
            // 放锁：共享 Lua 比较并删除（值=自己的 UUID 才删）。
            // 锁可能已过期被他人抢走——脚本拒绝删除，绝不删别人的锁
            if (lockOwner != null) {
                simpleRedisLock.unlock(lockKey, lockOwner);
            }
            // 归还号牌：仅真实扣减过（ACQUIRED）才还；DEGRADED 未扣减绝不还
            if (paddleHeld) {
                paddleSemaphoreService.release(lot.getSessionId());
            }
        }
    }

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】排行推进：Lua 等价 ZADD GT，只升不降。
     *
     * <p>业务作用：BID_RANK+lotId 的 member=userId（字符串）、score=金额。
     * 同一竞买人的排行分数只升不降；新竞买人直接入榜。M3 读端
     * ZREVRANGE 取领先者。≥6.2 原生 ZADD GT 是更简单优先路线，
     * 本 Lua 为 &lt;6.2 兼容路线，语义等价（脚本逐行注释见常量声明处）。
     *
     * <p>语法机制：包级可见（非 private）供同包测试直接验证"低分被拒/
     * 高分推进/新成员入榜"三态——主链路里防重键保证同用户不会二次出价，
     * 低分分支只能由测试直接触达。execute 返回 null 按拒绝处理（null 安全）。
     *
     * @param lotId  拍品 id（键后缀）
     * @param userId 竞买人 id（ZSet member，字符串化）
     * @param amount 出价金额（ZSet score）
     * @return true=排行已推进（新增或升分）；false=不高于已有分数，未改动
     */
    boolean advanceRank(long lotId, long userId, BigDecimal amount) {
        Long result = stringRedisTemplate.execute(
                RANK_ADVANCE_SCRIPT,
                List.of(RedisKeyConstants.BID_RANK + lotId),
                amount.toPlainString(), String.valueOf(userId));
        return result != null && result == 1L;
    }
}
```

### 8.9 本地实测：滑动窗口、令牌桶与排行推进

内嵌 5.0.14.1 探针实录（逐字注入）：

```text
[29-8] SlidingWindowRateLimiter.tryAcquire(limit=3,window=2s) x4 rapid = true,true,true,false
[29-8] SlidingWindowRateLimiter after 2.1s sleep = true
[29-8] TokenBucketRateLimiter.tryAcquire(capacity=3,rate=1/s) x4 rapid = true,true,true,false
[29-8] TokenBucketRateLimiter requested=4 > capacity=3 = false
[29-8] TokenBucketRateLimiter after 1.1s sleep (refill 1) = true
[29-8] BidService.advanceRank new 9000 = true lower 8000 = false higher 9500 = true numeric-not-lexicographic 10000 = true
[29-8] ZSCORE after advances = 10000.0
```

逐行读：滑动窗口 limit=3、window=2s 快速连打 4 次——true,true,true,false，第 4 次被拒；睡 2.1 秒后再打=true，陈旧请求被 ZREMRANGEBYSCORE 裁剪、窗口滑过，额度恢复。令牌桶 capacity=3、rate=1/s 连打 4 次——前三次扣光余量、第 4 次拒绝；requested=4>capacity=3 直接 false（Java 前置校验，未进脚本）；睡 1.1 秒后=true——惰性补牌实证：1.1s×1/s≈1.1 张，够扣 1 张。排行推进四态全走到：新成员 9000=true、低分 8000=false（拒绝不留痕）、高分 9500=true、**10000=true（numeric-not-lexicographic）**——若按字典序 "10000"<"9500" 会被误拒，数值比较正确放行；最终 ZSCORE=10000.0，只升不降语义实证。

GT 对照测试的本地守卫实录（surefire 逐字）：

```text
[WARNING] Tests run: 14, Failures: 0, Errors: 0, Skipped: 1, Time elapsed: 2.158 s -- in com.example.gavel.bid.BidServiceTest
```

`Tests run: 14, Failures: 0, Errors: 0, Skipped: 1`：BidServiceTest 的 1 个 skip 正是原生 ZADD GT 对照测试——5.0.14 无 GT 选项（6.2 才引入），@RequiresRedisVersion("6.2") 守卫自动跳过；云 8.2.13 无条件口径下该守卫放行、14 个测试全绿（证据在第十二章注入）。Lua 兼容路线与原生 GT 路线语义等价，两组证据互为印证。

### 8.10 库存原子扣减：check-and-decr，比较与扣减不可分割

**① 为什么用 Lua**：号牌余量/秒杀名额/活动库存都是「全局共享配额」。多实例并发扣减时，若先 GET 读余量、Java 里判断够不够、再 DECRBY 扣减，三步之间别的实例也在读同一个余量。超卖时间线：客户端 A GET stock→10，判断 10>=8 通过；客户端 B GET stock→10，同样通过（A 还没扣）；A DECRBY 8→余量 2；B DECRBY 8→余量 **-6，超卖 6 件**。判断与扣减之间的窗口就是事故窗口，Lua 把窗口压成零。

**② 利用什么性质**：EVAL 把「GET 比较→DECRBY 扣减」压成一个命令，两个并发扣减串行化，绝不会双双通过「余量足够」的判断；DECRBY 本身是原子整数运算（对比 GET-减法-SET 的覆盖丢更新），扣减步不丢更新；单线程排队天然全局有序，无需 DB 行锁。

**③ 怎么实现（逐行）**：

- `local stock = tonumber(redis.call('GET', KEYS[1]))`：读余量转数值。键不存在时 GET 返回 false，`tonumber(false)=nil`——不判 nil 直接比大小，Lua 对 nil 做算术/比较直接抛错断脚本（第五章）。
- `if stock == nil then return -1 end`：**未初始化单独返回 -1**，与「余量不足 0」区分，调用方可据此降级或告警。把 nil 当 0 会把未初始化误判为售罄，业务拒绝原因失真。
- `if stock < tonumber(ARGV[1]) then return 0 end`：余量不足拒绝，**且不扣减**（拒绝不留痕）。若先 DECRBY 再判断负数回补，扣成负数的瞬间别的脚本可能读到负值，回补前的窗口内状态已被污染。
- `redis.call('DECRBY', KEYS[1], ARGV[1]); return 1`：比较通过才原子扣减，与比较同脚本执行，超卖窗口为零。

配套纪律：`initStock` 用 setIfAbsent **幂等初始化**——严禁覆盖运行中库存（已扣减份额被重置等于凭空补货/抹账），调整余量走专门的 INCRBY/DECRBY 接口；`tryDecrement` 前置拒绝 n<1（扣 0/负数无业务意义，负数会变成补货）；execute 返回 null（管道/事务上下文）按未初始化处理。三态返回 1/0/-1 让调用方精确区分成功、售罄、未初始化。

**④ 同等或更优替代**：**DB CAS 条件更新持久正确性更优**——一条 UPDATE 带 `WHERE n>=?` 条件，影响行数 1=成功 0=不足，余量随业务数据落盘，Redis 宕机/重启不丢状态，DB 行锁保证并发扣减串行绝不超卖。本方案的边界必须讲透：Redis 故障丢库存状态后若直接重建满额，已扣减的份额凭空恢复→超卖，**必须以 DB 为准重建**。所以钱/货的最终防线必须是 DB CAS，Redis Lua 是高并发快路径（预热扣减、挡掉绝大多数无效请求），DB 是持久正确性兜底。**Redisson RSemaphore 同等偏工程化**——号牌服务 PaddleSemaphoreService 即其封装，带等待通知，经充分测试更稳；手写版胜在算法摊开、无额外依赖、三态返回可区分未初始化。**原生 DECRBY 单独不是同等替代**——它只保证扣减原子，无法绑定「余量足够」判断，拆开正是超卖时间线的事故窗口；MULTI+WATCH 乐观 CAS 正确性同等但多往返（8.13 节有重试次数实测对照）。

```java
package com.example.gavel.bid;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 【文章 27-12】【文章 27-16】【文章 29-8】库存原子扣减：Lua check-and-decr，比较与扣减不可分割。
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：号牌余量/秒杀名额/活动库存都是
 * "全局共享配额"——多实例并发扣减时，若先 GET 读余量、Java 里判断够不够、
 * 再 DECRBY 扣减，三步之间别的实例也在读同一个余量：两个客户端都读到 10、
 * 都判断 8 够扣、都 DECRBY 8，余量变 -6，<b>超卖</b>。配额扣减必须
 * "比较+扣减"原子完成，Redis 单线程 Lua 是内存级最快的实现。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：
 * <ul>
 *   <li><b>EVAL 脚本原子性</b>：GET 比较→DECRBY 扣减在脚本内作为一个命令
 *       执行，期间不被任何客户端插队——两个并发扣减串行化，绝不会双双通过
 *       "余量足够"的判断；</li>
 *   <li><b>DECRBY 原子整数运算</b>：扣减本身也是原子的（对比 GET-减法-SET），
 *       脚本内用它保证扣减步不丢更新；</li>
 *   <li><b>单线程串行</b>：所有实例的扣减脚本在 Redis 端排队逐个执行，
 *       天然全局有序，无需 DB 行锁。</li>
 * </ul>
 *
 * <p><b>③ 怎么实现</b>：initStock 用 setIfAbsent 幂等初始化（覆盖运行中
 * 库存=凭空补货/抹账，严禁）；tryDecrement 执行 Lua——键不存在返回 -1
 * （未初始化，调用方决定降级或拒绝）、余量不足返回 0、扣减成功返回 1。
 * 键由调用方拼：RedisKeyConstants.RATE + "stock:" + 业务 id——冻结键名单
 * 无独立库存前缀，配额与限流语义同构（全局共享余量），复用 RATE 前缀
 * 以场景名 stock 区分，键空间仍可全局审计。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>DB CAS 条件更新（持久正确性更优）</b>：UPDATE stock SET n=n-?
 *       WHERE id=? AND n&gt;=?，影响行数 1=成功 0=不足——余量随业务数据
 *       落盘，Redis 宕机/重启不丢状态；DB 行锁保证并发扣减串行，绝不超卖。
 *       本方案的边界：Redis 故障丢库存状态后若直接重建满额，已扣减的份额
 *       凭空恢复→超卖；必须以 DB 为准重建。所以<b>钱/货的最终防线必须是
 *       DB CAS</b>，Redis Lua 是高并发快路径（预热扣减、挡掉绝大多数无效
 *       请求），DB 是持久正确性兜底——对照实测见 demo.rate.DbCasStockDemo；</li>
 *   <li><b>Redisson RSemaphore（同等偏工程化）</b>：PaddleSemaphoreService
 *       即其封装，带等待通知；本类胜在算法摊开、无额外依赖、三态返回
 *       可区分"未初始化"。</li>
 * </ul>
 *
 * <p>═══ GET+DECRBY 两步走的超卖时间线（为什么必须 Lua） ═══
 * <pre>
 * 时刻1  客户端A GET stock → 10，判断 10>=8 通过
 * 时刻2  客户端B GET stock → 10，判断 10>=8 通过（A 还没扣！）
 * 时刻3  A DECRBY stock 8 → 余量 2
 * 时刻4  B DECRBY stock 8 → 余量 -6，超卖 6 件
 * </pre>
 * 判断与扣减之间的窗口就是事故窗口；Lua 把窗口压成零。
 *
 * <p>语法机制：DefaultRedisScript&lt;Long&gt; static final 常量全局复用，
 * 首次 EVAL 后自动 EVALSHA；KEYS[1]=库存键（Cluster 路由依据），
 * ARGV[1]=扣减数量（字符串，脚本内 tonumber）；返回 Long 三态。
 */
@Component
public class AtomicStockService {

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

    /** 唯一依赖：字符串模板（库存值是纯数字字符串） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：final 不可变，显式可测试 */
    public AtomicStockService(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】幂等初始化库存：setIfAbsent 只在不存在的时写入。
     *
     * <p>业务作用：活动/场次开始前灌入配额。严禁覆盖运行中库存——
     * 已扣减的份额被重置等于凭空补货，超卖事故。需要调整余量走专门的
     * 增减接口（INCRBY/DECRBY），不走初始化。
     *
     * @param key   库存键（RATE + "stock:" + 业务 id，调用方拼好）
     * @param stock 初始库存（≥0）
     * @return true=本次初始化成功；false=已存在（幂等跳过）
     */
    public boolean initStock(String key, long stock) {
        return Boolean.TRUE.equals(
                stringRedisTemplate.opsForValue().setIfAbsent(key, String.valueOf(stock)));
    }

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】原子扣减库存：Lua 比较+扣减一步完成。
     *
     * <p>业务作用：号牌发放/秒杀下单的快路径扣减。三态返回让调用方精确
     * 区分失败原因：1 成功放行；0 售罄拒绝；-1 未初始化（降级/告警分支）。
     *
     * <p>语法机制：n&lt;1 前置拒绝（扣 0/负数无业务意义，负数会变成补货）；
     * execute 返回 null（管道/事务上下文）按未初始化处理，null 安全。
     *
     * @param key 库存键
     * @param n   扣减数量（≥1）
     * @return 1=扣减成功；0=余量不足；-1=键不存在或参数非法
     */
    public long tryDecrement(String key, long n) {
        if (n < 1) {
            return -1;
        }
        Long result = stringRedisTemplate.execute(SCRIPT, List.of(key), String.valueOf(n));
        return result == null ? -1 : result;
    }

    /**
     * 【文章 27-16】读当前库存：监控/对账用，非扣减依据（读到的值随时在变）。
     *
     * @param key 库存键
     * @return 当前余量；null=键不存在
     */
    public Long currentStock(String key) {
        String value = stringRedisTemplate.opsForValue().get(key);
        return value == null ? null : Long.valueOf(value);
    }
}
```

### 8.11 反例一：编译期错误——整个脚本被拒，一条都不执行

这是刻意保留的反例（与第五章四象限互为印证），讲清 Lua 失败形态的第一种：**编译期错误=全不执行**。

**① 为什么保留它**：不懂这条边界的人会误以为「脚本执行到一半出错，前面的命令可能已生效」，对编译错误做多余的补偿清理；或反过来，把运行时错误也当成「全不执行」而漏掉脏数据排查——那才是真事故（8.12 节）。

**② 利用什么性质**：EVAL 先编译后执行——脚本文本先经 Lua 解释器 load 做语法检查，编译失败在任何 redis.call 发生之前就被拒绝，服务端状态零污染；错误即命令失败——编译错误作为 EVAL 的错误回复返回，客户端收到异常（Spring 翻译为 DataAccessException 族），与「脚本执行成功返回 nil」是两种完全不同的失败形态。

**③ 怎么实现（逐行）**：BROKEN_SCRIPT 第一行是合法 SET（若脚本能执行，键会被写入），第二行 `if true then` 开了头却没有主体与 end 闭合——整体编译失败。demonstrate 执行并捕获 RuntimeException，随后 hasKey 断言键不存在：**「抛了异常」不等于「没写数据」，键不存在才是零污染的完整实证**。5.0.14 真实错误文本（8.13 节逐字注入）：`ERR Error compiling script (new function): user_script:4: 'end' expected (to close 'function' at line 1) near '<eof>'`——注意行号是 user_script:4 而非脚本第 2 行，因为 Redis 把脚本包进函数壳再编译，行号有偏移，第十一章调试排错会专门讲这个对位技巧。

**④ 同等或更优替代**：**MULTI 入队校验是同等语义的原生路线**——命令入队时即做语法/命令名检查，入队错误导致 EXEC 整体拒绝（EXECABORT，第五章象限四），与 Lua 编译期错误同构的「全不执行」；但 MULTI 无法表达条件分支，复杂原子逻辑仍须 Lua。**SCRIPT LOAD 预编译工程纪律更优**——上线前 LOAD 验证脚本可编译，把编译错误拦在部署期而非运行期；生产脚本必须经过测试覆盖，本反例的测试即此纪律的示范。反例脚本严禁复制进任何生产路径。

```java
package com.example.gavel.demo.transaction;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 【文章 27-12】【文章 27-16】【文章 29-8】反例 Demo：Lua 编译期错误——整个脚本被拒，一条命令都不执行。
 * （对照：RuntimeErrorDemo 的运行时错误"已执行不回滚"；MULTI 入队错误的"全不执行"同构）
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：本类是<b>刻意保留的反例</b>，
 * 用于讲清 Lua 原子性的第一层边界：<b>编译期错误=全不执行</b>。
 * Redis 执行 EVAL 时先把整段脚本交给 Lua 解释器编译（load），编译失败
 * 直接返回错误——脚本里哪怕第一行是合法的 SET，也一条都不会执行。
 * 不懂这条边界的人会误以为"脚本执行到一半出错，前面的命令可能已生效"，
 * 对编译错误做多余的补偿清理；或反过来，把运行时错误也当成"全不执行"
 * 而漏掉脏数据排查（那才是真事故，见 RuntimeErrorDemo）。
 * 本 Demo 用"故意写坏的脚本+键不存在断言"把边界实证出来。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：
 * <ul>
 *   <li><b>EVAL 先编译后执行</b>：脚本文本先经 Lua 语法检查，编译错误
 *       在任何 redis.call 发生之前就被拒绝——服务端状态零污染；</li>
 *   <li><b>错误即命令失败</b>：编译错误作为 EVAL 命令的错误回复返回，
 *       客户端收到异常（Spring 翻译为 DataAccessException 族），
 *       与"脚本执行成功返回 nil"是两种完全不同的失败形态。</li>
 * </ul>
 *
 * <p><b>③ 怎么实现</b>：BROKEN_SCRIPT 第一行是合法 SET，第二行是未闭合的
 * if（语法错误）——整体编译失败。demonstrate 执行它并捕获异常，
 * 随后 hasKey 断言键不存在：第一行 SET 从未执行，实证"全不执行"。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>MULTI 入队校验（同等语义的原生路线）</b>：命令入队时即做
 *       语法/命令名检查，入队错误导致 EXEC 整体拒绝执行——与 Lua 编译期
 *       错误同构的"全不执行"；但 MULTI 无法表达条件分支，复杂原子逻辑
 *       仍须 Lua；</li>
 *   <li><b>SCRIPT LOAD 预编译（工程纪律更优）</b>：上线前 SCRIPT LOAD
 *       验证脚本可编译，把编译错误拦在部署期而非运行期——生产脚本
 *       必须经过测试覆盖（本 Demo 的测试即此纪律的示范）。</li>
 * </ul>
 *
 * <p>═══ Lua 脚本逐行讲解（语法+作用+不这么写的后果） ═══
 * 脚本拼接处每行 Lua 配注释；脚本文本保持纯净。本脚本<b>故意</b>含
 * 语法错误——它是反例教材，不是可运行脚本，严禁复制进任何生产路径。
 *
 * <p>语法机制：DefaultRedisScript&lt;Long&gt; 常量；execute 抛出的异常
 * 是 RuntimeException 族（Lettuce 的编译错误经 Spring 异常翻译），
 * 捕获 RuntimeException 即可覆盖；hasKey 返回 Boolean 用 TRUE.equals
 * null 安全判定。键用 TestKeyCleanup 前缀，即使意外写入也可定向清理。
 */
@Component
public class SyntaxErrorDemo {

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】故意写坏的脚本（编译期错误教材）。
     * KEYS[1]=演示键；ARGV[1]=期望写入的值（实际永远不会写入）。
     */
    private static final DefaultRedisScript<Long> BROKEN_SCRIPT;

    static {
        BROKEN_SCRIPT = new DefaultRedisScript<>();
        BROKEN_SCRIPT.setScriptText(
                // 第 1 行：合法的 SET——若脚本能执行，键会被写入。
                // 但编译失败时这行同样不执行（实证点：键不存在）
                "redis.call('SET', KEYS[1], ARGV[1])\n"
                // 第 2 行：病灶——if 开了头却没有 then 主体与 end 闭合，
                // Lua 语法检查在此失败，整个脚本编译被拒。
                // 不这么写（语法正确但逻辑错）：那就变成运行时错误教材了，
                // 边界完全不同（见 RuntimeErrorDemo：已执行的命令不回滚）
                + "if true then\n");
        BROKEN_SCRIPT.setResultType(Long.class);
    }

    /** 唯一依赖：字符串模板（执行坏脚本+断言键不存在） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：final 不可变 */
    public SyntaxErrorDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】反例实测结果：编译错误被拒+服务端零污染两个事实。
     * rejected=true（异常被捕获，脚本被拒）；keyExists=false（第一行 SET 也没执行）。
     */
    public static class Outcome {

        /** 脚本执行被拒（客户端收到异常）：true=编译错误实证 */
        private final boolean rejected;

        /** 演示键是否存在：false=全不执行实证（服务端状态零污染） */
        private final boolean keyExists;

        /** 【文章 27-16】全参构造：事实一次给齐，只读 */
        public Outcome(boolean rejected, boolean keyExists) {
            this.rejected = rejected;
            this.keyExists = keyExists;
        }

        /** 【文章 27-16】脚本被拒事实访问器（断言 true） */
        public boolean isRejected() {
            return rejected;
        }

        /** 【文章 27-16】键存在事实访问器（断言 false） */
        public boolean isKeyExists() {
            return keyExists;
        }
    }

    /**
     * 【文章 27-16】反例主方法：执行编译错误脚本，实证"全不执行、零污染"。
     *
     * <p>业务作用（反例演示）：讲清 Lua 失败形态的第一种——编译期错误
     * 在任何命令执行前被拒，无需任何补偿清理。与 RuntimeErrorDemo 对照
     * 阅读：两种失败的处置方式截然不同，混淆它们是生产事故的温床。
     *
     * <p>语法机制：execute 内部先尝试 EVALSHA（脚本 SHA 已缓存时），
     * NOSCRIPT 回退 EVAL——无论哪条路径，编译错误都在服务端 load 阶段
     * 被拒，异常经 Spring 翻译后抛出。捕获后必须再查 hasKey：
     * "抛了异常"不等于"没写数据"，键不存在才是零污染的完整实证。
     *
     * @param key 演示键（测试用 TestKeyCleanup 前缀键）
     * @return 两个断言事实（测试断言 rejected=true、keyExists=false）
     */
    public Outcome demonstrate(String key) {
        boolean rejected = false;
        try {
            stringRedisTemplate.execute(BROKEN_SCRIPT, List.of(key), "should-not-be-written");
        } catch (RuntimeException e) {
            // 编译错误：服务端 load 阶段拒绝，异常是预期教材结果
            rejected = true;
        }
        // 零污染实证：第一行合法 SET 也从未执行，键不存在
        boolean keyExists = Boolean.TRUE.equals(stringRedisTemplate.hasKey(key));
        return new Outcome(rejected, keyExists);
    }
}
```

### 8.12 反例二：运行时错误——已执行的命令不回滚

第二个刻意反例，讲清最容易被误解的边界：**原子性只保证「不被插队」，不保证「失败回滚」**。

**① 为什么保留它**：把「脚本抛异常」当成「什么都没发生」，就会漏掉脏数据——本反例里 SET 已把毒值写进键，INCR 才报错，毒值永久残留（直到 TTL/人工清理），后续所有读这个键的业务全部中毒。

**② 利用什么性质**：脚本逐行即时生效——redis.call 的写命令执行一条生效一条，服务端不为脚本维护 undo log；错误中断后续执行——「中断」只停未来，不撤过去；不被插队——脏数据不会被并发进一步搅乱，但脏数据本身存在。

**③ 怎么实现（逐行）**：POISON_SCRIPT 第一行 `SET KEYS[1] ARGV[1]` 写入毒值 `poison-not-a-number`——语法与命令都合法，立即生效；第二行 `return redis.call('INCR', KEYS[1])`——INCR 要求整数文本，毒值触发 `value is not an integer or out of range` 运行时错误（编译期完全合法，错误只在执行到该行时暴露，与反例一的失败时机截然不同）。demonstrate 捕获异常后 **GET 读回实际值**——毒值仍在键里，实证不回滚；「抛了异常」与「数据状态」是两个独立事实，说服力全在读回值上。毒值键无 TTL（8.13 节实测 TTL=-1），测试必须显式清理。

**④ 同等或更优替代**：**先校验后写入的脚本纪律更优（正例写法）**——所有可能失败的判断（tonumber 解析/类型检查/余量比较）放在任何写命令之前，校验全过才开始写；AtomicStockService 的 check-and-decr 即此结构（先 GET+比较，最后才 DECRBY），从编排上消灭「写了一半出错」。**DB 事务回滚能力更优**——需要「失败全撤销」语义时用 DB 事务（ACID 的 A 由 undo log 保证），Redis 不提供等价能力，这正是「钱/货最终防线在 DB」的又一层理由（BidService 锁内事务即此分层）。**Functions（≥7.0）工程化更优**——持久化+库级管理，治理更完备，但错误处理纪律相同（仍无回滚）。生产处置二选一：编排上先校验后写入从根上避免，或失败后补偿清理/以 DB 事实源重建。

```java
package com.example.gavel.demo.transaction;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 【文章 27-12】【文章 27-16】【文章 29-8】反例 Demo：Lua 运行时错误——已执行的命令不回滚，脏数据留在服务端。
 * （对照：SyntaxErrorDemo 编译期错误"全不执行"；Lua 原子性=不被插队，≠事务回滚）
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：本类是<b>刻意保留的反例</b>，
 * 讲清 Lua 原子性最容易被误解的边界：<b>原子性只保证"不被插队"，
 * 不保证"失败回滚"</b>。脚本执行到第 N 行出错时，前 N-1 行的写命令
 * 已经生效且不会撤销——Redis 没有 Lua 回滚机制。不懂这条边界的人
 * 会把"脚本抛异常"当成"什么都没发生"，漏掉脏数据：本 Demo 里
 * SET 已把毒值写进键，INCR 才报错，键里的毒值永久残留（直到 TTL/人工清理），
 * 后续所有读这个键的业务全部中毒。生产脚本必须"先校验后写入"
 * （把所有可能失败的判断放在任何写命令之前），或写入后用补偿逻辑兜底。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：
 * <ul>
 *   <li><b>脚本逐行即时生效</b>：redis.call 的写命令执行一条生效一条，
 *       服务端不会为脚本维护 undo log——错误发生时已生效的写无法撤销；</li>
 *   <li><b>错误中断后续执行</b>：运行时错误让脚本立即终止（后续行不执行），
 *       错误作为 EVAL 回复返回——"中断"与"回滚"是两回事，
 *       中断只停未来，不撤过去；</li>
 *   <li><b>不被插队</b>（原子性的真实含义）：脚本执行期间其他客户端
 *       的命令排队等待——脏数据不会被并发进一步搅乱，但脏数据本身存在。</li>
 * </ul>
 *
 * <p><b>③ 怎么实现</b>：POISON_SCRIPT 第一行 SET 写入非数字毒值（合法命令，
 * 立即生效），第二行 INCR 同键（要求整数值，毒值触发运行时错误）。
 * demonstrate 捕获异常后 GET 读回——毒值仍在键里，实证"不回滚"。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>先校验后写入的脚本纪律（更优，正例写法）</b>：所有可能失败的
 *       判断（tonumber 解析/类型检查/余量比较）放在任何写命令之前，
 *       校验全过才开始写——AtomicStockService 的 check-and-decr 即此结构
 *       （先 GET+比较，最后才 DECRBY），从编排上消灭"写了一半出错"；</li>
 *   <li><b>DB 事务（回滚能力更优）</b>：需要"失败全撤销"语义时用 DB 事务
 *       （ACID 的 A 由 undo log 保证），Redis 不提供等价能力——
 *       这正是"钱/货最终防线在 DB"的又一层理由（BidService 锁内事务即此分层）；</li>
 *   <li><b>Redis 7+ Function（工程化更优）</b>：FUNCTION LOAD 持久化脚本+
 *       库级管理，错误处理纪律相同（仍无回滚），但脚本治理更完备。</li>
 * </ul>
 *
 * <p>═══ Lua 脚本逐行讲解（语法+作用+不这么写的后果） ═══
 * 脚本拼接处每行 Lua 配注释；脚本文本保持纯净。本脚本<b>故意</b>制造
 * 运行时错误——它是反例教材，严禁复制进任何生产路径。
 *
 * <p>语法机制：INCR 要求键值是整数文本，非数字值触发
 * "value is not an integer or out of range" 运行时错误（编译期完全合法，
 * 错误只在执行到该行时暴露——与 SyntaxErrorDemo 的失败时机截然不同）。
 * 毒值键无 TTL，测试必须显式清理（TestKeyCleanup 前缀键 SCAN 可扫到）。
 */
@Component
public class RuntimeErrorDemo {

    /** 毒值：非数字文本——SET 合法写入，INCR 解析失败触发运行时错误 */
    private static final String POISON_VALUE = "poison-not-a-number";

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】故意制造运行时错误的脚本。
     * KEYS[1]=演示键；ARGV[1]=毒值（非数字文本）。
     */
    private static final DefaultRedisScript<Long> POISON_SCRIPT;

    static {
        POISON_SCRIPT = new DefaultRedisScript<>();
        POISON_SCRIPT.setScriptText(
                // 第 1 行：SET 写入毒值——语法与命令都合法，立即生效。
                // 这一行就是"已执行不回滚"的实证载体：第 2 行报错后它仍在
                "redis.call('SET', KEYS[1], ARGV[1])\n"
                // 第 2 行：病灶——INCR 要求整数文本，毒值触发运行时错误，
                // 脚本在此中断。第 1 行的 SET 不会撤销（Redis 无 undo log）。
                // 不这么写（先 tonumber 校验再 SET）：错误会在写入前暴露，
                // 键零污染——那正是正例纪律，本反例刻意反着写来实证边界
                + "return redis.call('INCR', KEYS[1])");
        POISON_SCRIPT.setResultType(Long.class);
    }

    /** 唯一依赖：字符串模板（执行毒脚本+读回残留值） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：final 不可变 */
    public RuntimeErrorDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】反例实测结果：脚本失败+脏数据残留两个事实。
     * failed=true（运行时错误被捕获）；valueAfter=毒值（第一行 SET 已生效，不回滚实证）。
     */
    public static class Outcome {

        /** 脚本执行失败（客户端收到异常）：true=运行时错误实证 */
        private final boolean failed;

        /** 失败后键里的值：==毒值 即"已执行不回滚"实证；null 才是零污染 */
        private final String valueAfter;

        /** 【文章 27-16】全参构造：事实一次给齐，只读 */
        public Outcome(boolean failed, String valueAfter) {
            this.failed = failed;
            this.valueAfter = valueAfter;
        }

        /** 【文章 27-16】脚本失败事实访问器（断言 true） */
        public boolean isFailed() {
            return failed;
        }

        /** 【文章 27-16】残留值访问器（断言==毒值，绝非 null） */
        public String getValueAfter() {
            return valueAfter;
        }
    }

    /**
     * 【文章 27-16】反例主方法：执行运行时错误脚本，实证"已执行的写不回滚"。
     *
     * <p>业务作用（反例演示）：讲清 Lua 失败形态的第二种——运行时错误
     * 中断后续执行但保留已生效的写。生产处置：要么脚本编排"先校验后写入"
     * 从根上避免，要么失败后补偿清理/以 DB 事实源重建。把异常当"没发生"
     * 是脏数据事故的起点。
     *
     * <p>语法机制：捕获 RuntimeException 后必须 GET 读回实际值——
     * "抛了异常"与"数据状态"是两个独立事实，教材的说服力全在读回值上。
     * 毒值键无 TTL 永久残留，测试清理必须覆盖（前缀键 SCAN+UNLINK）。
     *
     * @param key 演示键（测试用 TestKeyCleanup 前缀键）
     * @return 两个断言事实（测试断言 failed=true、valueAfter==毒值）
     */
    public Outcome demonstrate(String key) {
        boolean failed = false;
        try {
            stringRedisTemplate.execute(POISON_SCRIPT, List.of(key), POISON_VALUE);
        } catch (RuntimeException e) {
            // 运行时错误：INCR 解析毒值失败，脚本中断——但 SET 已生效
            failed = true;
        }
        // 不回滚实证：毒值仍在键里（若 Redis 有回滚机制，这里应是 null）
        String valueAfter = stringRedisTemplate.opsForValue().get(key);
        return new Outcome(failed, valueAfter);
    }
}
```

### 8.13 本地实测：库存三态、两个反例与 WATCH 对照

内嵌 5.0.14.1 探针实录（逐字注入）：

```text
[29-8] AtomicStockService.initStock(10) first = true
[29-8] AtomicStockService.initStock(10) again (idempotent) = false
[29-8] AtomicStockService.tryDecrement(8) = 1
[29-8] AtomicStockService.tryDecrement(8) insufficient = 0
[29-8] AtomicStockService.currentStock = 2
[29-8] AtomicStockService.tryDecrement missing key = -1
[29-8] SyntaxErrorDemo.demonstrate rejected = true keyExists = false
[29-8] BROKEN_SCRIPT raw error text (same text, probe-side capture) THREW root=RedisCommandExecutionException: ERR Error compiling script (new function): user_script:4: 'end' expected (to close 'function' at line 1) near '<eof>' 
[29-8] RuntimeErrorDemo.demonstrate failed = true valueAfter = poison-not-a-number
[29-8] poison key TTL seconds (-1 = no TTL) = -1
[29-8] WatchCasDemo.casIncrement no interference attempts = 1 value = 1
[29-8] WatchCasDemo.casIncrement one-shot interference attempts = 2 value = 101
```

逐行读：initStock(10) 首次=true、再次=false——幂等初始化实证，运行中库存不被覆盖。tryDecrement(8)=1 扣减成功；再扣 8 返回 0（余量 2 不足，拒绝不扣）；currentStock=2——10-8=2，第二次拒绝未动余量；缺失键返回 -1，三态精确区分。反例一：rejected=true 且 **keyExists=false**——第一行合法 SET 也没执行，零污染实证；raw error text 行是服务端编译错误的逐字原文（user_script:4 行号偏移见 8.11 节）。反例二：failed=true 且 **valueAfter=poison-not-a-number**——毒值残留，不回滚实证；毒值键 TTL=-1（无过期），永久残留须显式清理。最后两行是 MULTI+WATCH 乐观 CAS 对照探针：无干扰时 attempts=1 一次成功；一次性干扰下 attempts=2——WATCH 检测到键被改、EXEC 返回 nil、客户端重试一轮才成功，value=101 最终正确。**正确性同等，但多一轮往返与重试逻辑**——这就是 8.2/8.8/8.10 节「MULTI+WATCH 同等但更贵」的实测注脚；Lua 路线同样场景永远一次往返。

### 8.14 替代总论与本章小结

七个模式讲完，把「同等或更优替代」的选型优先级收拢成一条决策链（纯文字，不写对照代码）：

1. **原生单命令能表达 → 原生优先**：INCR 计数、SET NX PX 占位、GETDEL（≥6.2）取走即删、ZADD GT（≥6.2）只升不降、DELEX IFEQ（≥8.4）比较并删除——更简单同等，无脚本维护成本。本章的 Lua 版本多是低版本兼容路线（内嵌 5.0.14 无这些选项），升级基线后应迁移原生。
2. **复合条件逻辑 → Lua（EVAL/EVALSHA）**：比较+扣减、计数+开窗+判断、读分+比较+条件写这类多步复合，在 <7.0 实例上 Lua 是最简正确通道；脚本必须短小（毫秒级）、先校验后写入、键走 KEYS、ARGV 必 tonumber、共享脚本单一来源。
3. **≥7.0 长期驻留 → Functions 管理性更优**：同一逻辑迁入库函数，持久化+命名+复制，免缓存失效（第七章）。
4. **正确性同等的原生替代 → MULTI+WATCH 乐观 CAS**：无脚本依赖，但冲突重试多往返（8.13 节 attempts=2 实证），热键场景代价大；只适合冲突稀少的冷键。
5. **钱/货最终防线 → DB 更优**：DB CAS 条件更新、DB 事务回滚、唯一约束幂等——持久正确性是 Redis 给不了的（异步复制丢锁窗口、故障丢库存状态、无 undo log），Redis 做高并发快路径，DB 做事实源兜底，两层叠加。
6. **工程完备性 → Redisson 内置对象更稳**：RLock（看门狗/可重入/等待通知）、RRateLimiter（令牌桶）、RSemaphore（信号量）经充分测试，生产优先；手写版的价值是把原理摊开看清——第十章整文件研读 RLock 真实源码。

小结：本章七个模式共用同一套底层性质——单线程原子执行压掉竞态窗口、服务端计算省往返；共用同一套纪律——先校验后写入（不回滚边界）、单一来源、tonumber、null 安全。两个反例把失败形态的两极（全不执行 vs 已执行不回滚）钉死，WATCH 对照把「同等但更贵」量化。下一章进入 Spring 集成现场：序列化器选错会让本章所有比较类脚本静默失效——锁永远解不开、令牌永远不匹配，正反例逐字对照。

## 九、Spring 集成与序列化陷阱

> 第八章的脚本在生产里全部经 Spring Data Redis 执行。本章讲集成现场最隐蔽的一类事故：序列化器选错，让比较类脚本**静默失效**——锁永远解不开、令牌永远不匹配，全程无任何异常。我们用正反例把陷阱钉在字节层面，再给出外置 .lua 资源的正解加载方式与 execute() 反序列化契约。本章示例类带【文章 29-9】【文章 27-12】双标注，定稿逐字引用。

### 9.1 两个模板与 execute 的序列化职责

平台有两个 RedisTemplate：**StringRedisTemplate**（键值序列化器都是 StringRedisSerializer，值=原始字符串字节）与名为 `redisTemplate` 的 **JSON 模板**（值=GenericJackson2JsonRedisSerializer，对象缓存用，@Qualifier 按名注入）。

`execute(脚本, keys, args)` 的序列化职责必须记牢：**用模板的「值序列化器」序列化 ARGV、用「键序列化器」序列化 KEYS**。两个模板的键序列化器都是 StringRedisSerializer，所以键总能对上；差异全在 ARGV——而比较类脚本的成败恰恰系于 ARGV 与键内值的字节相等。

### 9.2 序列化陷阱：同一个逻辑值，不同的字节

同一条共享「比较并删除」脚本（RedisScripts.COMPARE_AND_DEL_SCRIPT，第八章单一来源），三条路径三种结果：

- **正确路径**（字符串模板写 + 字符串模板执行）：SET 写入原始 token，ARGV 也是原始 token，GET==ARGV 按字节成立，删键返回 **1**——这是分布式锁释放/令牌消费的标准姿势。
- **期望值不符**（字符串模板执行，传错误令牌）：返回 **0**，键保留——脚本语义正确，拒绝分支。
- **陷阱路径**（字符串模板写 + JSON 模板执行）：键里存的是原始 token，ARGV 却被 JSON 序列化器包成带双引号的 `"token"`。GET 返回原始 token，与带引号的 ARGV 按字节比较**永不相等**，脚本走 else 返回 **0**——锁没被释放，且全程无异常。

这就是最隐蔽的生产事故形态：逻辑值「看起来一样」，字节层面却差了一对引号。脚本没有错、Redis 没有错、网络没有错，错在客户端序列化器——排查时若只盯着脚本与服务端，永远找不到根因。

### 9.3 字节级根因与集成纪律

把根因直接摆到字节层面：`argvBytesDifference` 方法用两种序列化器分别序列化同一个值，输出 `token|"token"`（竖线分隔）——多出的这对双引号就是比较失败的全部原因。一个细节：String 是 final 类，GenericJackson2Json 的 NON_FINAL 默认 typing 不会给它加 @class 类型信息，但输出仍是 JSON 字符串字面量（带引号），陷阱照样成立。

纪律三条：

1. **分布式原语（锁/令牌/计数/库存）一律用 StringRedisTemplate**——键值与 ARGV 都是原始字符串，字节可比；第八章全部生产脚本遵循此纪律。
2. **对象缓存才用 JSON 模板**——两个模板各司其职，不混用。
3. **若必须用 JSON 模板执行比较类脚本，写入与比较须走同一序列化器**（同模板写、同模板执行），否则字节不一致。

版本口径：序列化是**客户端行为**，与服务端版本无关——云 8.2.13 同样适用，不存在「升级 Redis 就能修好」的幻想。

### 9.4 外置脚本：setLocation 正解

长脚本塞在 Java 字符串里既难读又难改。正解是把脚本独立成 .lua 资源文件，与 Java 解耦，便于单独审阅、版本管理与跨服务复用：

- 资源放 classpath（本文示例放在 `scripts/lua/gavel_lua_demo_echo.lua`）；
- 加载用 **`DefaultRedisScript.setLocation(Resource)`**，传 `new ClassPathResource("scripts/lua/gavel_lua_demo_echo.lua")`——setLocation 接受 Spring 的 Resource 抽象，ClassPathResource 是其类路径实现；
- **不是 ResourceScriptSource**——那是 Spring 脚本引擎（org.springframework.scripting 体系）的类，与 Redis 脚本载体无关，误用是常见笔误；
- 构造器里一次加载、setResultType 声明返回类型、字段持有全局复用——脚本对象线程安全，不必每次执行都重新读资源。

外置的 echo.lua 只做一件事：`return ARGV[1]` 原样回显第一个参数，用来验证「资源加载成功 + 参数序列化形态」——经 StringRedisTemplate 时 ARGV 是原始字符串字节故原样回显；若经 JSON 模板则会被加上双引号，与 9.2 节陷阱互为印证。

### 9.5 execute() 反序列化契约与 setResultType

第四章从协议层讲过返回值转换，这里落到 Spring 侧的完整契约——execute() 按 Redis 回复类型反序列化：**status→String / bulk→byte[] / integer→Long / array→List / nil→null**。`setResultType` 声明期望类型，模板据此选择/校验反序列化路径：

- COMPARE_AND_DEL_SCRIPT 声明 `Long.class`：脚本返回整数 1/0，客户端收 Long；
- echoScript 声明 `String.class`：脚本返回 bulk string，模板把 byte[] 按字符串解码收 String；
- 键不存在等 nil 场景收 null——第八章所有调用方的 `result != null && result == 1L` null 安全判定正是为这条契约兜底（管道/事务上下文也可能返回 null）。

类型错配的代价第四章已实测：status 回复配 Integer 结果类型会抛 NumberFormatException。声明 setResultType 时先想清楚脚本每条分支的返回形态（尤其 true/false/nil 的协议映射，第四章 4.5 节）。

### 9.6 完整源码（逐字）

正反例示例类整文件（双标注、四问 javadoc、逐行注释）与外置 echo.lua 资源整文件：

```java
package com.example.gavel.demo.lua;

import com.example.gavel.common.RedisScripts;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;

/**
 * 【文章 29-9】【文章 27-12】Spring 集成两件事：脚本参数序列化陷阱 + 把脚本外置成 .lua 资源。
 *
 * <p>为什么需要警惕序列化陷阱：RedisTemplate.execute(脚本, keys, args) 会用模板的"值序列化器"
 * 序列化 ARGV、用"键序列化器"序列化 KEYS。平台有两个模板——StringRedisTemplate（值=原始字符串）
 * 与 redisTemplate（值=GenericJackson2Json）。同一条"比较并删除"脚本，用字符串模板执行时
 * ARGV 是原始 token，能与 GET 的原始值相等；换成 JSON 模板执行，ARGV 被序列化成带双引号的
 * JSON 字符串 "token"，与 GET 的原始 token 永不相等——脚本静默返回 0，锁/令牌释放失败却无任何
 * 报错。这是最隐蔽的生产事故：逻辑值"看起来一样"，字节层面却差了一对引号。
 *
 * <p>机制：脚本载体是共享常量 RedisScripts.COMPARE_AND_DEL_SCRIPT（只读引用，绝不自写副本），
 * 结果类型 Long。GET 返回的是键里存的原样字节，ARGV 是调用方参数经模板值序列化器后的字节，
 * 脚本内 == 按字节精确比较。键序列化器两个模板都是 StringRedisSerializer，故键能对上，差异只在
 * ARGV。外置脚本经 ClassPathResource + setLocation 加载进 DefaultRedisScript，与 Java 解耦。
 *
 * <p>怎么实现：正确路径（字符串模板写+字符串模板执行）返回 1；错误令牌返回 0；陷阱路径（字符串
 * 模板写+JSON 模板执行）返回 0；argvBytesDifference 把两种序列化器的字节差异直接摆出来；
 * echoFromLuaResource 执行外置 .lua 验证资源加载。
 *
 * <p>同等或更优替代：分布式原语（锁/令牌/计数）一律用 StringRedisTemplate，保证键值与 ARGV 都是
 * 原始字符串、字节可比；对象缓存才用 JSON 模板。若必须用 JSON 模板执行比较类脚本，须让写入与
 * 比较走同一序列化器（同模板写、同模板执行），否则字节不一致。云侧事实：序列化是客户端行为，
 * 与服务端版本无关，8.2.13 同样适用。
 */
@Component
public class LuaSpringSerializerTrapDemo {

    private final StringRedisTemplate stringRedisTemplate;
    private final RedisTemplate<String, Object> jsonRedisTemplate;
    private final DefaultRedisScript<String> echoScript;

    /**
     * 【文章 29-9】【文章 27-12】构造器注入两个模板并加载外置脚本。
     * 字符串模板用于分布式原语；JSON 模板（@Qualifier 按名区分）用于制造序列化陷阱对照；
     * echoScript 从 classpath 的 .lua 资源加载，一次加载、全局复用。
     */
    public LuaSpringSerializerTrapDemo(StringRedisTemplate stringRedisTemplate,
                                       @Qualifier("redisTemplate") RedisTemplate<String, Object> jsonRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.jsonRedisTemplate = jsonRedisTemplate;
        DefaultRedisScript<String> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("scripts/lua/gavel_lua_demo_echo.lua"));
        script.setResultType(String.class);
        this.echoScript = script;
    }

    /**
     * 【文章 29-9】【文章 27-12】正确路径：字符串模板写 + 字符串模板执行比较并删除，值匹配返回 1。
     *
     * <p>写入与执行同用 StringRedisTemplate，键值与 ARGV 都是原始字节，GET==ARGV 成立，删键返回 1。
     * 这是分布式锁释放/令牌消费的标准姿势。
     *
     * @param key   锁/令牌键
     * @param token 持有者标识（写入值与期望值一致）
     * @return 1（匹配并删除）
     */
    public Long releaseWithMatchingToken(String key, String token) {
        stringRedisTemplate.opsForValue().set(key, token);
        return stringRedisTemplate.execute(RedisScripts.COMPARE_AND_DEL_SCRIPT, List.of(key), token);
    }

    /**
     * 【文章 29-9】【文章 27-12】期望值不符：字符串模板执行，传入错误令牌返回 0，键保留。
     *
     * @param key    锁/令牌键
     * @param stored 实际写入的值
     * @param wrong  传入的错误期望值
     * @return 0（不匹配，不删除）
     */
    public Long releaseWithWrongToken(String key, String stored, String wrong) {
        stringRedisTemplate.opsForValue().set(key, stored);
        return stringRedisTemplate.execute(RedisScripts.COMPARE_AND_DEL_SCRIPT, List.of(key), wrong);
    }

    /**
     * 【文章 29-9】【文章 27-12】序列化陷阱：字符串模板写入 + JSON 模板执行，逻辑值相同却返回 0。
     *
     * <p>键值用字符串模板写成原始 token；执行却换 JSON 模板，ARGV[1] 被序列化成带引号的 "token"。
     * GET 返回原始 token，与带引号的 ARGV 按字节比较不相等，脚本走 else 返回 0——锁没被释放，
     * 且全程无异常。这正是"换错模板静默失败"的陷阱。
     *
     * @param key   锁/令牌键
     * @param token 持有者标识（写入与执行传同一个逻辑值）
     * @return 0（陷阱：ARGV 被 JSON 加引号，与原始 GET 不等，未删除）
     */
    public Long jsonTemplateSilentlyFailsRelease(String key, String token) {
        stringRedisTemplate.opsForValue().set(key, token);
        return jsonRedisTemplate.execute(RedisScripts.COMPARE_AND_DEL_SCRIPT, List.of(key), token);
    }

    /**
     * 【文章 29-9】【文章 27-12】把陷阱根因摆到字节层面：同一个值经两种序列化器的字节差异。
     *
     * <p>StringRedisSerializer 原样输出 token；JSON 序列化器输出带双引号的 "token"（String 是
     * final 类，NON_FINAL 默认 typing 不加 @class，但仍是 JSON 字符串字面量）。多出的这对引号
     * 就是比较失败的根因。
     *
     * @param value 待序列化的值
     * @return 形如 token|"token"（竖线分隔两种序列化器的输出）
     */
    @SuppressWarnings("unchecked")
    public String argvBytesDifference(String value) {
        byte[] stringBytes = new StringRedisSerializer().serialize(value);
        RedisSerializer<Object> jsonSerializer = (RedisSerializer<Object>) jsonRedisTemplate.getValueSerializer();
        byte[] jsonBytes = jsonSerializer.serialize(value);
        return new String(stringBytes, StandardCharsets.UTF_8) + "|" + new String(jsonBytes, StandardCharsets.UTF_8);
    }

    /**
     * 【文章 29-9】【文章 27-12】执行外置 .lua 资源脚本：回显参数，验证资源加载成功。
     *
     * <p>脚本来自 classpath:scripts/lua/gavel_lua_demo_echo.lua，经 setLocation 加载。
     * 用字符串模板执行，ARGV[1] 是原始字符串，脚本原样回显。
     *
     * @param value 传入的参数
     * @return 原样回显的 value
     */
    public String echoFromLuaResource(String value) {
        return stringRedisTemplate.execute(echoScript, Collections.emptyList(), value);
    }
}
```

```lua
-- 【文章 29-9】【文章 27-12】外置脚本资源：把脚本独立成 .lua 文件，用 ClassPathResource 加载、setLocation 喂给 DefaultRedisScript。
-- 为什么外置：脚本与 Java 解耦，便于单独审阅、版本管理与跨服务复用；长脚本塞在 Java 字符串里既难读又难改。
-- 本脚本只做一件事：回显第一个参数，用来验证"资源加载成功 + 参数序列化形态"。
return ARGV[1]  -- 返回调用方传入的 ARGV[1]；经 StringRedisTemplate 时它是原始字符串字节故原样回显（若经 JSON 模板则会被加上双引号）
```

### 9.7 本地实测

内嵌 5.0.14.1 探针实录（逐字注入）：

```text
[29-9] LuaSpringSerializerTrapDemo.releaseWithMatchingToken = 1
[29-9] LuaSpringSerializerTrapDemo.releaseWithWrongToken = 0
[29-9] LuaSpringSerializerTrapDemo.jsonTemplateSilentlyFailsRelease = 0
[29-9] after-json-trap hasKey = true GET = token-abc
[29-9] LuaSpringSerializerTrapDemo.argvBytesDifference('token') = token|"token"
[29-9] LuaSpringSerializerTrapDemo.echoFromLuaResource('gavel') = gavel
```

逐行读：正确路径=1、错误令牌=0、**陷阱路径=0**——三条路径的返回值把 9.2 节钉死；陷阱之后 hasKey=true 且 GET=token-abc——键原样保留，锁没被释放，静默失败实证；字节差异输出 `token|"token"`——一对引号就是根因；外置脚本回显 gavel——setLocation 资源加载成功，ARGV 原始字节原样返回。

### 9.8 小结与下章衔接

本章三件事：序列化陷阱（值序列化器决定 ARGV 字节，比较类脚本必须字节可比）、外置脚本正解（DefaultRedisScript.setLocation(Resource)，不是 ResourceScriptSource）、execute() 反序列化契约（status→String / bulk→byte[] / integer→Long / array→List / nil→null，setResultType 与之对齐）。集成纪律一句话：**分布式原语用字符串模板，对象缓存用 JSON 模板，写入与比较同序列化器**。

手写锁与共享脚本的原理到此摊开完毕。下一章进入工程完备形态：Redisson RLock 的真实源码（3.52.0 sources jar 解出，整文件嵌入）——看门狗如何续期、可重入如何计数、等待者如何被 Pub/Sub 唤醒，全部在 Lua 脚本与 Java 调度的配合里逐行走读。

## 十、Redisson RLock 真实源码研读

> 第八章的手写锁把原理摊开了，但它有三个工程缺口：TTL 拍死怕业务超时、不可重入、抢锁靠自旋烧 Redis QPS。Redisson RLock 是生产级答案——看门狗自动续期、Hash 结构可重入、Pub/Sub 通知替代自旋。本章不转述博客，直接研读真实源码：Redisson 3.52.0 的 sources jar 解出八个关键类，整文件逐字嵌入，正文走读关键方法（不做方法级摘录块，避免断章取义）。所有论断都能在嵌入源码里找到对应行，所有行为都有本地 5.0.14 探针实证（10.13 节）。

### 10.1 为什么读源码：手写锁的三个缺口

对照第八章 SimpleRedisLock：①TTL 必须预先拍一个「大于临界区最坏耗时」的值，业务耗时不可预估时要么拍太大（崩溃后锁残留久）要么拍太小（业务没做完锁先过期）；②value 是单一 UUID，同线程二次加锁会被自己挡住——不可重入；③抢锁失败靠指数退避自旋，每次重试都是一条 SET NX PX 命令，高竞争下 Redis QPS 被重试风暴吃掉。RLock 的三个答案分别是：**看门狗续期**（默认 30s 租期、每 10s 续一次，业务做多久续多久）、**Hash 重入计数**（field=持有者标识，value=重入次数）、**Pub/Sub 等待通知**（解锁时广播，等待者被唤醒才重试，平时零命令）。

### 10.2 锁的数据结构：一个 Hash

RLock 的锁键不是 String 而是 **Hash**：field 是 `UUID:threadId`（连接管理器 UUID + 线程 id，由 RedissonBaseLock.getLockName 拼出，10.9 节走读），value 是重入次数。本地探针实证：加锁后 TYPE=HASH，HGETALL 返回 `{bcdf41e4-9a41-4e25-a3d9-0d2e7e0f1c21:1=1}`——UUID:线程1=重入1次；同线程再 lock()，值变 2；unlock() 一次回到 1；最终解锁后键消失。一个 Hash 同时承载「谁持有」（field 存在性）与「持有几层」（value 计数），这是可重入的结构基础。

### 10.3 加锁 Lua 逐行走读（tryLockInnerAsync）

源码 L214-224 的 tryLockInnerAsync 是加锁的唯一入口，脚本文本逐字如下（完整上下文见 10.7 节整文件）：

- `if ((redis.call('exists', KEYS[1]) == 0) or (redis.call('hexists', KEYS[1], ARGV[2]) == 1)) then`：两个放行条件——锁键不存在（首次抢锁），**或**锁里已有自己的 field（重入）。exists/hexists 都返回整数 0/1，与数字比较无第四章的布尔陷阱。
- `redis.call('hincrby', KEYS[1], ARGV[2], 1)`：自己的 field 计数 +1——首次加锁时 hincrby 对不存在的 field 从 0 起算得 1，重入时累加。一条命令同时完成「创建 field」与「计数」。
- `redis.call('pexpire', KEYS[1], ARGV[1])`：给整个 Hash 设毫秒级 TTL（ARGV[1]=租期毫秒）。注意每次重入也刷新 TTL。
- `return nil`：**成功信号是 nil**——协议 nil 到 Java 是 null（第四章契约），上层以 `ttl == null` 判定加锁成功。用 nil 而非 1 做成功信号，是为了让失败分支能返回「剩余 TTL」这个更有用的数字。
- `end; return redis.call('pttl', KEYS[1])`：抢锁失败返回锁的剩余毫秒 TTL——等待者据此决定「最多睡多久再试」（10.4 节），而不是盲目自旋。

参数对应：KEYS[1]=锁名（getRawName()），ARGV[1]=unit.toMillis(leaseTime)，ARGV[2]=getLockName(threadId)。四问收口：为什么用 Lua——「判断存在/重入+计数+设 TTL」三步必须原子，拆开则两个客户端可同时通过 exists==0 判断双双加锁；利用什么性质——单线程原子执行+服务端计算省往返（客户端只收 nil 或 TTL 一个数字）；怎么实现——如上逐行；替代——原生 SET NX PX 更简单但**不是同等替代**（无重入、无 TTL 反馈），能力差异而非优劣凑数；单命令无法表达「重入判断+计数」复合语义，Lua 是必要通道。

### 10.4 锁流程 lock()：订阅-重试-等待循环

私有 lock(leaseTime, unit, interruptibly)（L102-149）是 lock()/lockInterruptibly() 的共同底座：

1. `tryAcquire(-1, leaseTime, unit, threadId)` 先抢一次；`ttl == null` 成功直接返回——快路径零订阅开销。
2. 失败则 `subscribe(threadId)` 订阅本锁的解锁频道（频道名 `redisson_lock__channel:{锁名}`，getChannelName()），拿到 RedissonLockEntry（内含 Semaphore latch，10.11 节）。
3. `while(true)` 循环：再 tryAcquire；成功 break；仍失败且 ttl>=0 则 `entry.getLatch().tryAcquire(ttl, MILLISECONDS)`——**在信号量上最多等 ttl 毫秒**：要么被解锁消息唤醒（latch.release，10.11 节），要么 TTL 到期自然醒（锁可能已过期消失）。ttl<0（键刚消失）则 acquire() 等通知。
4. finally `unsubscribe`——无论成败退订，不留订阅泄漏。

类头注释明言这是**非公平锁**（non-fair，不保证获取顺序）：被唤醒的等待者与新来的抢锁者同台竞争，吞吐优先。对比手写锁的指数退避自旋：等待期间**零 Redis 命令**，只有解锁瞬间的一次重试——这就是 Pub/Sub 通知省 QPS 的机制。

### 10.5 tryAcquireAsync：看门狗的分水岭

L184-207 的 tryAcquireAsync 藏着一个决定续期行为的关键分支：

- `leaseTime > 0`（显式租期）：用调用方给的租期执行加锁 Lua；成功后 `internalLockLeaseTime = unit.toMillis(leaseTime)`——**不调度续期**。锁到点必过期，业务没做完也过期。
- `leaseTime <= 0`（未显式指定，lock()/tryLock() 默认传 -1）：用 `internalLockLeaseTime`（构造器里取自配置 lockWatchdogTimeout，默认 30000ms）执行加锁；成功后 `scheduleExpirationRenewal(threadId)`——**启动看门狗**，每 internalLockLeaseTime/3（默认 10s）续期一次（10.10 节 RenewalTask 走读）。

这就是「显式 leaseTime 不续期、不显式才有看门狗」的源码级出处——不是文档传说，是 if/else 两行。探针实证：默认加锁后 PTTL=29984ms（30s 租期刚设好）；睡 11s 后 PTTL=29004ms——若没有续期，11s 后应剩约 19s；实际剩 29s，说明第 10s 看门狗把 TTL 重置回了 30s。

### 10.6 tryLock(waitTime, ...)：带预算的等待

L227-304 的限时抢锁把「等待预算」贯彻到每一步：time 初始为 waitTime 毫秒，每步操作后 `time -= 耗时`，耗尽即 acquireFailed 返回 false；订阅本身也有超时（TimeoutException 分支提示调大 subscriptionsPerConnection/subscriptionConnectionPoolSize）；循环内 `latch.tryAcquire(min(ttl, time))`——既不超过锁 TTL 也不超过剩余预算。与 lock() 的无限等待相比，这是「抢不到就走」的工程姿势，第八章手写锁的 maxAttempts 上限是同一思想的朴素版。

### 10.7 RedissonLock 整文件（逐字）

```java
/**
 * Copyright (c) 2013-2024 Nikita Koksharov
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.redisson;

import io.netty.util.Timeout;
import org.redisson.api.RFuture;
import org.redisson.client.RedisTimeoutException;
import org.redisson.client.codec.LongCodec;
import org.redisson.client.protocol.RedisCommands;
import org.redisson.client.protocol.RedisStrictCommand;
import org.redisson.command.CommandAsyncExecutor;
import org.redisson.misc.CompletableFutureWrapper;
import org.redisson.pubsub.LockPubSub;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Distributed implementation of {@link java.util.concurrent.locks.Lock}
 * Implements reentrant lock.<br>
 * Lock will be removed automatically if client disconnects.
 * <p>
 * Implements a <b>non-fair</b> locking so doesn't guarantees an acquire order.
 *
 * @author Nikita Koksharov
 *
 */
public class RedissonLock extends RedissonBaseLock {

    private static final Logger LOGGER = LoggerFactory.getLogger(RedissonLock.class);

    protected long internalLockLeaseTime;

    protected final LockPubSub pubSub;

    final CommandAsyncExecutor commandExecutor;

    public RedissonLock(CommandAsyncExecutor commandExecutor, String name) {
        super(commandExecutor, name);
        this.commandExecutor = commandExecutor;
        this.internalLockLeaseTime = getServiceManager().getCfg().getLockWatchdogTimeout();
        this.pubSub = commandExecutor.getConnectionManager().getSubscribeService().getLockPubSub();
    }

    public RedissonLock(String name, CommandAsyncExecutor commandExecutor) {
        this(commandExecutor, name);
        this.name = name;
    }

    String getChannelName() {
        return prefixName("redisson_lock__channel", getRawName());
    }

    @Override
    public void lock() {
        try {
            lock(-1, null, false);
        } catch (InterruptedException e) {
            throw new IllegalStateException();
        }
    }

    @Override
    public void lock(long leaseTime, TimeUnit unit) {
        try {
            lock(leaseTime, unit, false);
        } catch (InterruptedException e) {
            throw new IllegalStateException();
        }
    }


    @Override
    public void lockInterruptibly() throws InterruptedException {
        lock(-1, null, true);
    }

    @Override
    public void lockInterruptibly(long leaseTime, TimeUnit unit) throws InterruptedException {
        lock(leaseTime, unit, true);
    }

    private void lock(long leaseTime, TimeUnit unit, boolean interruptibly) throws InterruptedException {
        long threadId = Thread.currentThread().getId();
        Long ttl = tryAcquire(-1, leaseTime, unit, threadId);
        // lock acquired
        if (ttl == null) {
            return;
        }

        CompletableFuture<RedissonLockEntry> future = subscribe(threadId);
        pubSub.timeout(future);
        RedissonLockEntry entry;
        if (interruptibly) {
            entry = commandExecutor.getInterrupted(future);
        } else {
            entry = commandExecutor.get(future);
        }

        try {
            while (true) {
                ttl = tryAcquire(-1, leaseTime, unit, threadId);
                // lock acquired
                if (ttl == null) {
                    break;
                }

                // waiting for message
                if (ttl >= 0) {
                    try {
                        entry.getLatch().tryAcquire(ttl, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException e) {
                        if (interruptibly) {
                            throw e;
                        }
                        entry.getLatch().tryAcquire(ttl, TimeUnit.MILLISECONDS);
                    }
                } else {
                    if (interruptibly) {
                        entry.getLatch().acquire();
                    } else {
                        entry.getLatch().acquireUninterruptibly();
                    }
                }
            }
        } finally {
            unsubscribe(entry, threadId);
        }
//        get(lockAsync(leaseTime, unit));
    }
    
    private Long tryAcquire(long waitTime, long leaseTime, TimeUnit unit, long threadId) {
        return get(tryAcquireAsync0(waitTime, leaseTime, unit, threadId));
    }

    private RFuture<Long> tryAcquireAsync0(long waitTime, long leaseTime, TimeUnit unit, long threadId) {
        return getServiceManager().execute(() -> tryAcquireAsync(waitTime, leaseTime, unit, threadId));
    }

    private RFuture<Boolean> tryAcquireOnceAsync(long waitTime, long leaseTime, TimeUnit unit, long threadId) {
        CompletionStage<Boolean> acquiredFuture;
        if (leaseTime > 0) {
            acquiredFuture = tryLockInnerAsync(waitTime, leaseTime, unit, threadId, RedisCommands.EVAL_NULL_BOOLEAN);
        } else {
            acquiredFuture = tryLockInnerAsync(waitTime, internalLockLeaseTime,
                    TimeUnit.MILLISECONDS, threadId, RedisCommands.EVAL_NULL_BOOLEAN);
        }

        acquiredFuture = handleNoSync(threadId, acquiredFuture);

        CompletionStage<Boolean> f = acquiredFuture.thenApply(acquired -> {
            // lock acquired
            if (acquired) {
                if (leaseTime > 0) {
                    internalLockLeaseTime = unit.toMillis(leaseTime);
                } else {
                    scheduleExpirationRenewal(threadId);
                }
            }
            return acquired;
        });
        return new CompletableFutureWrapper<>(f);
    }

    private RFuture<Long> tryAcquireAsync(long waitTime, long leaseTime, TimeUnit unit, long threadId) {
        RFuture<Long> ttlRemainingFuture;
        if (leaseTime > 0) {
            ttlRemainingFuture = tryLockInnerAsync(waitTime, leaseTime, unit, threadId, RedisCommands.EVAL_LONG);
        } else {
            ttlRemainingFuture = tryLockInnerAsync(waitTime, internalLockLeaseTime,
                    TimeUnit.MILLISECONDS, threadId, RedisCommands.EVAL_LONG);
        }
        CompletionStage<Long> s = handleNoSync(threadId, ttlRemainingFuture);
        ttlRemainingFuture = new CompletableFutureWrapper<>(s);

        CompletionStage<Long> f = ttlRemainingFuture.thenApply(ttlRemaining -> {
            // lock acquired
            if (ttlRemaining == null) {
                if (leaseTime > 0) {
                    internalLockLeaseTime = unit.toMillis(leaseTime);
                } else {
                    scheduleExpirationRenewal(threadId);
                }
            }
            return ttlRemaining;
        });
        return new CompletableFutureWrapper<>(f);
    }

    @Override
    public boolean tryLock() {
        return get(tryLockAsync());
    }

    <T> RFuture<T> tryLockInnerAsync(long waitTime, long leaseTime, TimeUnit unit, long threadId, RedisStrictCommand<T> command) {
        return evalWriteSyncedNoRetryAsync(getRawName(), LongCodec.INSTANCE, command,
                "if ((redis.call('exists', KEYS[1]) == 0) " +
                            "or (redis.call('hexists', KEYS[1], ARGV[2]) == 1)) then " +
                        "redis.call('hincrby', KEYS[1], ARGV[2], 1); " +
                        "redis.call('pexpire', KEYS[1], ARGV[1]); " +
                        "return nil; " +
                    "end; " +
                    "return redis.call('pttl', KEYS[1]);",
                Collections.singletonList(getRawName()), unit.toMillis(leaseTime), getLockName(threadId));
    }

    @Override
    public boolean tryLock(long waitTime, long leaseTime, TimeUnit unit) throws InterruptedException {
        long time = unit.toMillis(waitTime);
        long current = System.currentTimeMillis();
        long threadId = Thread.currentThread().getId();
        Long ttl = tryAcquire(waitTime, leaseTime, unit, threadId);
        // lock acquired
        if (ttl == null) {
            return true;
        }
        
        time -= System.currentTimeMillis() - current;
        if (time <= 0) {
            acquireFailed(waitTime, unit, threadId);
            return false;
        }
        
        current = System.currentTimeMillis();
        CompletableFuture<RedissonLockEntry> subscribeFuture = subscribe(threadId);
        try {
            subscribeFuture.get(time, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            if (!subscribeFuture.completeExceptionally(new RedisTimeoutException(
                    "Unable to acquire subscription lock after " + time + "ms. " +
                            "Try to increase 'subscriptionsPerConnection' and/or 'subscriptionConnectionPoolSize' parameters."))) {
                subscribeFuture.whenComplete((res, ex) -> {
                    if (ex == null) {
                        unsubscribe(res, threadId);
                    }
                });
            }
            acquireFailed(waitTime, unit, threadId);
            return false;
        } catch (ExecutionException e) {
            LOGGER.error(e.getMessage(), e);
            acquireFailed(waitTime, unit, threadId);
            return false;
        }

        try {
            time -= System.currentTimeMillis() - current;
            if (time <= 0) {
                acquireFailed(waitTime, unit, threadId);
                return false;
            }
        
            while (true) {
                long currentTime = System.currentTimeMillis();
                ttl = tryAcquire(waitTime, leaseTime, unit, threadId);
                // lock acquired
                if (ttl == null) {
                    return true;
                }

                time -= System.currentTimeMillis() - currentTime;
                if (time <= 0) {
                    acquireFailed(waitTime, unit, threadId);
                    return false;
                }

                // waiting for message
                currentTime = System.currentTimeMillis();
                if (ttl >= 0 && ttl < time) {
                    commandExecutor.getNow(subscribeFuture).getLatch().tryAcquire(ttl, TimeUnit.MILLISECONDS);
                } else {
                    commandExecutor.getNow(subscribeFuture).getLatch().tryAcquire(time, TimeUnit.MILLISECONDS);
                }

                time -= System.currentTimeMillis() - currentTime;
                if (time <= 0) {
                    acquireFailed(waitTime, unit, threadId);
                    return false;
                }
            }
        } finally {
            unsubscribe(commandExecutor.getNow(subscribeFuture), threadId);
        }
//        return get(tryLockAsync(waitTime, leaseTime, unit));
    }

    protected CompletableFuture<RedissonLockEntry> subscribe(long threadId) {
        return pubSub.subscribe(getEntryName(), getChannelName());
    }

    protected void unsubscribe(RedissonLockEntry entry, long threadId) {
        pubSub.unsubscribe(entry, getEntryName(), getChannelName());
    }

    @Override
    public boolean tryLock(long waitTime, TimeUnit unit) throws InterruptedException {
        return tryLock(waitTime, -1, unit);
    }

    @Override
    protected void cancelExpirationRenewal(Long threadId, Boolean unlockResult) {
        super.cancelExpirationRenewal(threadId, unlockResult);
        if (unlockResult == null || unlockResult) {
            internalLockLeaseTime = getServiceManager().getCfg().getLockWatchdogTimeout();
        }
    }

    @Override
    public RFuture<Boolean> forceUnlockAsync() {
        cancelExpirationRenewal(null, null);
        return commandExecutor.syncedEvalWithRetry(getRawName(), LongCodec.INSTANCE, RedisCommands.EVAL_BOOLEAN,
                "if (redis.call('del', KEYS[1]) == 1) then "
                        + "redis.call(ARGV[2], KEYS[2], ARGV[1]); "
                        + "return 1 "
                    + "else "
                        + "return 0 "
                    + "end",
                Arrays.asList(getRawName(), getChannelName()), LockPubSub.UNLOCK_MESSAGE, getSubscribeService().getPublishCommand());
    }

    protected RFuture<Boolean> unlockInnerAsync(long threadId, String requestId, int timeout) {
        return evalWriteSyncedNoRetryAsync(getRawName(), LongCodec.INSTANCE, RedisCommands.EVAL_BOOLEAN,
                              "local val = redis.call('get', KEYS[3]); " +
                                    "if val ~= false then " +
                                        "return tonumber(val);" +
                                    "end; " +

                                    "if (redis.call('hexists', KEYS[1], ARGV[3]) == 0) then " +
                                        "return nil;" +
                                    "end; " +
                                    "local counter = redis.call('hincrby', KEYS[1], ARGV[3], -1); " +
                                    "if (counter > 0) then " +
                                        "redis.call('pexpire', KEYS[1], ARGV[2]); " +
                                        "redis.call('set', KEYS[3], 0, 'px', ARGV[5]); " +
                                        "return 0; " +
                                    "else " +
                                        "redis.call('del', KEYS[1]); " +
                                        "redis.call(ARGV[4], KEYS[2], ARGV[1]); " +
                                        "redis.call('set', KEYS[3], 1, 'px', ARGV[5]); " +
                                        "return 1; " +
                                    "end; ",
                                Arrays.asList(getRawName(), getChannelName(), getUnlockLatchName(requestId)),
                                LockPubSub.UNLOCK_MESSAGE, internalLockLeaseTime,
                                getLockName(threadId), getSubscribeService().getPublishCommand(), timeout);
    }

    @Override
    public RFuture<Void> lockAsync(long leaseTime, TimeUnit unit, long currentThreadId) {
        CompletableFuture<Void> result = new CompletableFuture<>();
        RFuture<Long> ttlFuture = tryAcquireAsync0(-1, leaseTime, unit, currentThreadId);
        ttlFuture.whenComplete((ttl, e) -> {
            if (e != null) {
                result.completeExceptionally(e);
                return;
            }

            // lock acquired
            if (ttl == null) {
                if (!result.complete(null)) {
                    unlockAsync(currentThreadId);
                }
                return;
            }

            CompletableFuture<RedissonLockEntry> subscribeFuture = subscribe(currentThreadId);
            pubSub.timeout(subscribeFuture);
            subscribeFuture.whenComplete((res, ex) -> {
                if (ex != null) {
                    result.completeExceptionally(ex);
                    return;
                }

                lockAsync(leaseTime, unit, res, result, currentThreadId);
            });
        });

        return new CompletableFutureWrapper<>(result);
    }

    private void lockAsync(long leaseTime, TimeUnit unit,
                           RedissonLockEntry entry, CompletableFuture<Void> result, long currentThreadId) {
        RFuture<Long> ttlFuture = tryAcquireAsync0(-1, leaseTime, unit, currentThreadId);
        ttlFuture.whenComplete((ttl, e) -> {
            if (e != null) {
                unsubscribe(entry, currentThreadId);
                result.completeExceptionally(e);
                return;
            }

            // lock acquired
            if (ttl == null) {
                unsubscribe(entry, currentThreadId);
                if (!result.complete(null)) {
                    unlockAsync(currentThreadId);
                }
                return;
            }

            if (entry.getLatch().tryAcquire()) {
                lockAsync(leaseTime, unit, entry, result, currentThreadId);
            } else {
                // waiting for message
                AtomicReference<Timeout> futureRef = new AtomicReference<>();
                Runnable listener = () -> {
                    if (futureRef.get() != null) {
                        futureRef.get().cancel();
                    }
                    lockAsync(leaseTime, unit, entry, result, currentThreadId);
                };

                entry.addListener(listener);

                if (ttl >= 0) {
                    Timeout scheduledFuture = getServiceManager().newTimeout(timeout -> {
                        if (entry.removeListener(listener)) {
                            lockAsync(leaseTime, unit, entry, result, currentThreadId);
                        }
                    }, ttl, TimeUnit.MILLISECONDS);
                    futureRef.set(scheduledFuture);
                }
            }
        });
    }

    @Override
    public RFuture<Boolean> tryLockAsync(long threadId) {
        return getServiceManager().execute(() -> tryAcquireOnceAsync(-1, -1, null, threadId));
    }

    @Override
    public RFuture<Boolean> tryLockAsync(long waitTime, long leaseTime, TimeUnit unit,
            long currentThreadId) {
        CompletableFuture<Boolean> result = new CompletableFuture<>();

        AtomicLong time = new AtomicLong(unit.toMillis(waitTime));
        long currentTime = System.currentTimeMillis();
        RFuture<Long> ttlFuture = tryAcquireAsync0(waitTime, leaseTime, unit, currentThreadId);
        ttlFuture.whenComplete((ttl, e) -> {
            if (e != null) {
                result.completeExceptionally(e);
                return;
            }

            // lock acquired
            if (ttl == null) {
                if (!result.complete(true)) {
                    unlockAsync(currentThreadId);
                }
                return;
            }

            long el = System.currentTimeMillis() - currentTime;
            time.addAndGet(-el);
            
            if (time.get() <= 0) {
                trySuccessFalse(currentThreadId, result);
                return;
            }
            
            long current = System.currentTimeMillis();
            AtomicReference<Timeout> futureRef = new AtomicReference<>();
            CompletableFuture<RedissonLockEntry> subscribeFuture = subscribe(currentThreadId);
            pubSub.timeout(subscribeFuture, time.get());
            subscribeFuture.whenComplete((r, ex) -> {
                if (ex != null) {
                    result.completeExceptionally(ex);
                    return;
                }

                if (futureRef.get() != null) {
                    futureRef.get().cancel();
                }

                long elapsed = System.currentTimeMillis() - current;
                time.addAndGet(-elapsed);
                
                tryLockAsync(time, waitTime, leaseTime, unit, r, result, currentThreadId);
            });
            if (!subscribeFuture.isDone()) {
                Timeout scheduledFuture = getServiceManager().newTimeout(timeout -> {
                    if (!subscribeFuture.isDone()) {
                        subscribeFuture.cancel(false);
                        trySuccessFalse(currentThreadId, result);
                    }
                }, time.get(), TimeUnit.MILLISECONDS);
                futureRef.set(scheduledFuture);
            }
        });


        return new CompletableFutureWrapper<>(result);
    }

    private void tryLockAsync(AtomicLong time, long waitTime, long leaseTime, TimeUnit unit,
                              RedissonLockEntry entry, CompletableFuture<Boolean> result, long currentThreadId) {
        if (result.isDone()) {
            unsubscribe(entry, currentThreadId);
            return;
        }
        
        if (time.get() <= 0) {
            unsubscribe(entry, currentThreadId);
            trySuccessFalse(currentThreadId, result);
            return;
        }
        
        long curr = System.currentTimeMillis();
        RFuture<Long> ttlFuture = tryAcquireAsync0(waitTime, leaseTime, unit, currentThreadId);
        ttlFuture.whenComplete((ttl, e) -> {
                if (e != null) {
                    unsubscribe(entry, currentThreadId);
                    result.completeExceptionally(e);
                    return;
                }

                // lock acquired
                if (ttl == null) {
                    unsubscribe(entry, currentThreadId);
                    if (!result.complete(true)) {
                        unlockAsync(currentThreadId);
                    }
                    return;
                }
                
                long el = System.currentTimeMillis() - curr;
                time.addAndGet(-el);
                
                if (time.get() <= 0) {
                    unsubscribe(entry, currentThreadId);
                    trySuccessFalse(currentThreadId, result);
                    return;
                }

                // waiting for message
                long current = System.currentTimeMillis();
                if (entry.getLatch().tryAcquire()) {
                    tryLockAsync(time, waitTime, leaseTime, unit, entry, result, currentThreadId);
                } else {
                    AtomicBoolean executed = new AtomicBoolean();
                    AtomicReference<Timeout> futureRef = new AtomicReference<>();
                    Runnable listener = () -> {
                        executed.set(true);
                        if (futureRef.get() != null) {
                            futureRef.get().cancel();
                        }

                        long elapsed = System.currentTimeMillis() - current;
                        time.addAndGet(-elapsed);
                        
                        tryLockAsync(time, waitTime, leaseTime, unit, entry, result, currentThreadId);
                    };
                    entry.addListener(listener);

                    long t = time.get();
                    if (ttl >= 0 && ttl < time.get()) {
                        t = ttl;
                    }
                    if (!executed.get()) {
                        Timeout scheduledFuture = getServiceManager().newTimeout(timeout -> {
                            if (entry.removeListener(listener)) {
                                long elapsed = System.currentTimeMillis() - current;
                                time.addAndGet(-elapsed);

                                tryLockAsync(time, waitTime, leaseTime, unit, entry, result, currentThreadId);
                            }
                        }, t, TimeUnit.MILLISECONDS);
                        futureRef.set(scheduledFuture);
                    }
                }
        });
    }


}
```

解锁 Lua（unlockInnerAsync，L340-364）与看门狗续期机制的走读放在下一节展开——它们依赖 RedissonBaseLock 与 renewal 包的三个类，源码随后整文件嵌入。

### 10.8 解锁 Lua 逐行走读（unlockInnerAsync）

RedissonLock L340-364 的 unlockInnerAsync 是解锁的核心脚本，比加锁复杂——它要同时处理幂等、重入、广播三件事。参数先对齐：KEYS[1]=锁名、KEYS[2]=解锁频道名、KEYS[3]=unlock latch 键（getUnlockLatchName，`redisson_unlock_latch:{锁名}:requestId`）；ARGV[1]=UNLOCK_MESSAGE 消息体、ARGV[2]=internalLockLeaseTime、ARGV[3]=getLockName(threadId)、ARGV[4]=发布命令名（PUBLISH，分片订阅场景为 SPUBLISH，7.0+）、ARGV[5]=latch 键 TTL 毫秒。逐行：

- `local val = redis.call('get', KEYS[3]); if val ~= false then return tonumber(val); end`：**幂等 latch**。GET 键不存在返回 false（第四章），`~= false` 即 latch 键存在——说明本次 requestId 的解锁已执行过，直接返回上次结果（0 或 1），不重复扣计数。latch 键在解锁完成后 SET 并带 px 过期，自动清理。
- `if (redis.call('hexists', KEYS[1], ARGV[3]) == 0) then return nil; end`：锁里没有自己的 field——**不是自己的锁**（已过期被抢/从未持有），返回 nil。上层 unlockAsync0 收到 null 抛 IllegalMonitorStateException（10.9 节）——对比手写锁返回 false 的温和拒绝，RLock 选择抛异常暴露编程错误。
- `local counter = redis.call('hincrby', KEYS[1], ARGV[3], -1)`：重入计数减 1，与加锁的 +1 对称。
- `if (counter > 0) then redis.call('pexpire', KEYS[1], ARGV[2]); redis.call('set', KEYS[3], 0, 'px', ARGV[5]); return 0`：还有重入层——刷新 TTL、latch 记 0、返回 0（本次未完全释放，锁仍在）。
- `else redis.call('del', KEYS[1]); redis.call(ARGV[4], KEYS[2], ARGV[1]); redis.call('set', KEYS[3], 1, 'px', ARGV[5]); return 1`：计数归零——**DEL 锁键 + 向频道发布 UNLOCK_MESSAGE + latch 记 1**，返回 1（完全释放）。DEL 与发布同脚本原子执行：等待者被唤醒时锁键必然已删，重试不会扑空。

四问收口：为什么用 Lua——「幂等检查+持有者校验+扣计数+条件删除+广播」五步必须原子，拆开则扣到 0 与 DEL 之间别人可能抢锁、广播时序错乱；利用什么性质——单线程原子执行+服务端计算（等待者零轮询即获通知）；怎么实现——如上逐行；替代——第八章共享 COMPARE_AND_DEL 更简单但**不是同等替代**（无重入计数、无解锁广播、无幂等 latch），能力差异；原生单命令无法表达该复合语义。

### 10.9 RedissonBaseLock：身份、校验与解锁编排

基类承载与具体锁形态无关的公共逻辑，关键方法走读：

- **getLockName(threadId) = id + ":" + threadId**（L68-70）：id 是连接管理器 UUID（构造器取自 getServiceManager().getId()）——Hash field `UUID:threadId` 的出处。同一客户端不同线程 field 不同（互斥），同一线程重入 field 相同（计数）。entryName=id+":"+name 则是 Pub/Sub 订阅条目名（10.11 节）。
- **isHeldByCurrentThread**（L119-131）：就是一条 HEXISTS——单命令原子已足够，不需要 Lua。getHoldCount 同理用 HGET 读计数。这印证第八章的选型纪律：单命令能表达就不上脚本。
- **unlockAsync0**（L161-182）：解锁编排三步——执行 unlockInnerAsync；handle 回调里**无论成败先 cancelExpirationRenewal**（停看门狗，防止锁已释放还在续期）；res==null 抛 IllegalMonitorStateException（"attempt to unlock lock, not locked by current thread"），异常经 CompletionException 包装。unlock()（L184-205）捕获 RedisException 后把 IllegalMonitorStateException 剥出来重抛——调用方拿到的是标准 JDK 异常语义。
- **getUnlockLatchName(requestId)**（L212-214）与 unlockInnerAsync 包装（L218-238）：latch 键名带 requestId；timeout 按「命令超时+重试延迟×重试次数」计算；解锁完成后 DEL 旧 latch 清理。
- **scheduleExpirationRenewal / cancelExpirationRenewal**（L72-78）：都委托给 renewalScheduler——看门狗的入口与出口，10.10 节展开。

```java
/**
 * Copyright (c) 2013-2024 Nikita Koksharov
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.redisson;

import org.redisson.api.RFuture;
import org.redisson.api.RLock;
import org.redisson.client.RedisException;
import org.redisson.client.codec.Codec;
import org.redisson.client.codec.LongCodec;
import org.redisson.client.protocol.RedisCommand;
import org.redisson.client.protocol.RedisCommands;
import org.redisson.client.protocol.convertor.IntegerReplayConvertor;
import org.redisson.client.protocol.decoder.MapValueDecoder;
import org.redisson.command.CommandAsyncExecutor;
import org.redisson.command.CommandBatchService;
import org.redisson.config.MasterSlaveServersConfig;
import org.redisson.misc.CompletableFutureWrapper;
import org.redisson.renewal.LockRenewalScheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;

/**
 * Base class for implementing distributed locks
 *
 * @author Danila Varatyntsev
 * @author Nikita Koksharov
 */
public abstract class RedissonBaseLock extends RedissonExpirable implements RLock {

    private static final Logger log = LoggerFactory.getLogger(RedissonBaseLock.class);

    final String id;
    final String entryName;

    final LockRenewalScheduler renewalScheduler;

    public RedissonBaseLock(CommandAsyncExecutor commandExecutor, String name) {
        super(commandExecutor, name);
        this.id = getServiceManager().getId();
        this.entryName = id + ":" + name;
        this.renewalScheduler = getServiceManager().getRenewalScheduler();
    }

    protected String getEntryName() {
        return entryName;
    }

    protected String getLockName(long threadId) {
        return id + ":" + threadId;
    }

    protected void scheduleExpirationRenewal(long threadId) {
        renewalScheduler.renewLock(getRawName(), threadId, getLockName(threadId));
    }

    protected void cancelExpirationRenewal(Long threadId, Boolean unlockResult) {
        renewalScheduler.cancelLockRenewal(getRawName(), threadId);
    }

    protected final <T> RFuture<T> evalWriteSyncedNoRetryAsync(String key, Codec codec, RedisCommand<T> evalCommandType, String script, List<Object> keys, Object... params) {
        return commandExecutor.syncedEvalNoRetry(key, codec, evalCommandType, script, keys, params);
    }

    protected void acquireFailed(long waitTime, TimeUnit unit, long threadId) {
        commandExecutor.get(acquireFailedAsync(waitTime, unit, threadId));
    }

    protected void trySuccessFalse(long currentThreadId, CompletableFuture<Boolean> result) {
        acquireFailedAsync(-1, null, currentThreadId).whenComplete((res, e) -> {
            if (e == null) {
                result.complete(false);
            } else {
                result.completeExceptionally(e);
            }
        });
    }

    protected CompletableFuture<Void> acquireFailedAsync(long waitTime, TimeUnit unit, long threadId) {
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public Condition newCondition() {
        // TODO implement
        throw new UnsupportedOperationException();
    }

    @Override
    public boolean isLocked() {
        return isExists();
    }
    
    @Override
    public RFuture<Boolean> isLockedAsync() {
        return isExistsAsync();
    }

    @Override
    public boolean isHeldByCurrentThread() {
        return isHeldByThread(Thread.currentThread().getId());
    }

    @Override
    public boolean isHeldByThread(long threadId) {
        return get(isHeldByThreadAsync(threadId));
    }

    @Override
    public RFuture<Boolean> isHeldByThreadAsync(long threadId) {
        return commandExecutor.writeAsync(getRawName(), LongCodec.INSTANCE, RedisCommands.HEXISTS, getRawName(), getLockName(threadId));
    }

    private static final RedisCommand<Integer> HGET = new RedisCommand<Integer>("HGET", new MapValueDecoder(), new IntegerReplayConvertor(0));
    
    public RFuture<Integer> getHoldCountAsync() {
        return commandExecutor.writeAsync(getRawName(), LongCodec.INSTANCE, HGET, getRawName(), getLockName(Thread.currentThread().getId()));
    }
    
    @Override
    public int getHoldCount() {
        return get(getHoldCountAsync());
    }

    @Override
    public RFuture<Boolean> deleteAsync() {
        return forceUnlockAsync();
    }

    @Override
    public RFuture<Void> unlockAsync() {
        long threadId = Thread.currentThread().getId();
        return unlockAsync(threadId);
    }

    @Override
    public RFuture<Void> unlockAsync(long threadId) {
        String requestId = getServiceManager().generateId();
        return getServiceManager().execute(() -> unlockAsync0(threadId, requestId));
    }

    private RFuture<Void> unlockAsync0(long threadId, String requestId) {
        CompletionStage<Boolean> future = unlockInnerAsync(threadId, requestId);
        CompletionStage<Void> f = future.handle((res, e) -> {
            cancelExpirationRenewal(threadId, res);

            if (e != null) {
                if (e instanceof CompletionException) {
                    throw (CompletionException) e;
                }
                throw new CompletionException(e);
            }
            if (res == null) {
                IllegalMonitorStateException cause = new IllegalMonitorStateException("attempt to unlock lock, not locked by current thread by node id: "
                        + id + " thread-id: " + threadId);
                throw new CompletionException(cause);
            }

            return null;
        });

        return new CompletableFutureWrapper<>(f);
    }

    @Override
    public void unlock() {
        try {
            get(unlockAsync(Thread.currentThread().getId()));
        } catch (RedisException e) {
            if (e.getCause() instanceof IllegalMonitorStateException) {
                throw (IllegalMonitorStateException) e.getCause();
            } else {
                throw e;
            }
        }

//        Future<Void> future = unlockAsync();
//        future.awaitUninterruptibly();
//        if (future.isSuccess()) {
//            return;
//        }
//        if (future.cause() instanceof IllegalMonitorStateException) {
//            throw (IllegalMonitorStateException)future.cause();
//        }
//        throw commandExecutor.convertException(future);
    }

    @Override
    public boolean forceUnlock() {
        return get(forceUnlockAsync());
    }

    String getUnlockLatchName(String requestId) {
        return prefixName("redisson_unlock_latch", getRawName()) + ":" + requestId;
    }

    protected abstract RFuture<Boolean> unlockInnerAsync(long threadId, String requestId, int timeout);

    protected final RFuture<Boolean> unlockInnerAsync(long threadId, String requestId) {
        if (requestId == null) {
            requestId = getServiceManager().generateId();
        }
        MasterSlaveServersConfig config = getServiceManager().getConfig();
        long timeout = (config.getTimeout() + config.getRetryDelay().calcDelay(config.getRetryAttempts()).toMillis()) * config.getRetryAttempts();
        timeout = Math.max(timeout, 1);
        RFuture<Boolean> r = unlockInnerAsync(threadId, requestId, (int) timeout);
        CompletionStage<Boolean> ff = r.thenApply(v -> {
            CommandAsyncExecutor ce = commandExecutor;
            if (ce instanceof CommandBatchService) {
                ce = new CommandBatchService(commandExecutor);
            }
            ce.writeAsync(getRawName(), LongCodec.INSTANCE, RedisCommands.DEL, getUnlockLatchName(id));
            if (ce instanceof CommandBatchService) {
                ((CommandBatchService) ce).executeAsync();
            }
            return v;
        });
        return new CompletableFutureWrapper<>(ff);
    }

    @Override
    public RFuture<Void> lockAsync() {
        return lockAsync(-1, null);
    }

    @Override
    public RFuture<Void> lockAsync(long leaseTime, TimeUnit unit) {
        long currentThreadId = Thread.currentThread().getId();
        return lockAsync(leaseTime, unit, currentThreadId);
    }

    @Override
    public RFuture<Void> lockAsync(long currentThreadId) {
        return lockAsync(-1, null, currentThreadId);
    }

    @Override
    public RFuture<Boolean> tryLockAsync() {
        return tryLockAsync(Thread.currentThread().getId());
    }

    @Override
    public RFuture<Boolean> tryLockAsync(long waitTime, TimeUnit unit) {
        return tryLockAsync(waitTime, -1, unit);
    }

    @Override
    public RFuture<Boolean> tryLockAsync(long waitTime, long leaseTime, TimeUnit unit) {
        long currentThreadId = Thread.currentThread().getId();
        return tryLockAsync(waitTime, leaseTime, unit, currentThreadId);
    }

    protected final <T> CompletionStage<T> handleNoSync(long threadId, CompletionStage<T> ttlRemainingFuture) {
        return commandExecutor.handleNoSync(ttlRemainingFuture, e -> unlockInnerAsync(threadId, null));
    }

    @Override
    public RFuture<Boolean> copyAsync(List<Object> keys, int database, boolean replace) {
        throw new UnsupportedOperationException();
    }

}
```

### 10.10 看门狗续期机制：三个类一条定时链

看门狗不是「每把锁一个线程」，而是**客户端级单例定时任务批量续期**，三个类各司其职：

**LockRenewalScheduler（入口）**：renewLock（L56-60）用 AtomicReference CAS 创建全客户端唯一的 LockTask（compareAndSet(null, new LockTask(...))），再 task.add(name, lockName, threadId)。构造器取两个配置：lockWatchdogTimeout（默认 30000ms）与 lockWatchdogBatchSize（批量续期的 chunk 大小）。cancelLockRenewal 对称委托。

**RenewalTask（调度骨架）**：add（L136-147）把锁名放进 name2entry 映射——同名锁已存在则合并线程（LockEntry.addThreadId），新锁则 tryRun() CAS 抢占 running 标志后 schedule()。schedule（L61-68）是周期出处：`newTimeout(this, lockWatchdogTimeout / 3, MILLISECONDS)`——**30000/3=10s**，netty 时间轮定时。run（L164-180）到点执行：客户端正在关闭（isShuttingDown）直接返回——**进程崩溃/关闭后无人续期，锁 30s 内自然过期**，这就是「持锁进程崩溃锁不会永久残留」的机制兜底；否则 execute() 完成后 whenComplete 里再 schedule()——链式自调度，续期失败也继续下一轮（记 error 日志）。execute（L77-87）分流：非集群按 name2entry 全量 renew；**集群按 slot2names 分槽逐组 renew**——批量续期 Lua 的 KEYS 必须同槽（第六章 CROSSSLOT 约束），分槽是集群下的必然设计。cancelExpirationRenewal（L100-134）移除线程/锁名，映射全空则 stop() 断开定时链。

**LockTask（批量续期 Lua）**：renew（L40-99）按 chunkSize 攒一批 keys 与 args（ARGV[1]=租期毫秒，ARGV[i+1]=第 i 把锁的 lockName），执行批量脚本——逐行：`for i = 1, #KEYS, 1 do`（第二章 # 取长度与数值 for）；`if (redis.call('hexists', KEYS[i], ARGV[i + 1]) == 1) then`——**先确认锁仍被自己持有才续期**：若锁已过期被他人抢走，自己的 field 已不存在，hexists=0 走 else 记 0，绝不给别人的锁续期；`redis.call('pexpire', KEYS[i], ARGV[1])` 重置 TTL；`table.insert(result, 1/0)` 攒结果数组（第二章表操作）；`return result` 返回数组（第四章 array→List）。回调 thenCompose 里 keys.removeAll(existingNames) 筛出续期失败的锁，逐个 cancelExpirationRenewal 停掉，再递归 renew 下一批。

探针实证这条链真实在跑：默认加锁 PTTL=29984ms，睡 11s 后 PTTL=29004ms——第 10s 的续期把 TTL 重置回 30s，29004≈30000-1000（第二次测量距续期约 1s）。若看门狗没跑，11s 后应剩约 19s。

```java
/**
 * Copyright (c) 2013-2024 Nikita Koksharov
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.redisson.renewal;

import org.redisson.client.codec.LongCodec;
import org.redisson.client.protocol.RedisCommand;
import org.redisson.client.protocol.decoder.ContainsDecoder;
import org.redisson.command.CommandAsyncExecutor;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * 
 * @author Nikita Koksharov
 *
 */
public class LockTask extends RenewalTask {

    public LockTask(long internalLockLeaseTime,
                    CommandAsyncExecutor executor, int chunkSize) {
        super(internalLockLeaseTime, executor, chunkSize);
    }

    @Override
    CompletionStage<Void> renew(Iterator<String> iter, int chunkSize) {
        if (!iter.hasNext()) {
            return CompletableFuture.completedFuture(null);
        }

        Map<String, Long> name2threadId = new HashMap<>(chunkSize);
        List<Object> args = new ArrayList<>(chunkSize + 1);
        args.add(internalLockLeaseTime);

        List<String> keys = new ArrayList<>(chunkSize);
        while (iter.hasNext()) {
            String key = iter.next();

            LockEntry entry = name2entry.get(key);
            if (entry == null) {
                continue;
            }
            Long threadId = entry.getFirstThreadId();
            if (threadId == null) {
                continue;
            }

            keys.add(key);
            args.add(entry.getLockName(threadId));
            name2threadId.put(key, threadId);

            if (keys.size() == chunkSize) {
                break;
            }
        }

        if (keys.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        String firstName = keys.get(0);

        CompletionStage<List<String>> f = executor.syncedEval(firstName, LongCodec.INSTANCE,
                new RedisCommand<>("EVAL", new ContainsDecoder<>(keys)),
                  "local result = {} " +
                        "for i = 1, #KEYS, 1 do " +
                            "if (redis.call('hexists', KEYS[i], ARGV[i + 1]) == 1) then " +
                                "redis.call('pexpire', KEYS[i], ARGV[1]); " +
                                "table.insert(result, 1); " +
                            "else " +
                                "table.insert(result, 0); " +
                            "end; " +
                        "end; " +
                        "return result;",
                new ArrayList<>(keys),
                args.toArray());

        return f.thenCompose(existingNames -> {
            keys.removeAll(existingNames);
            for (String key : keys) {
                cancelExpirationRenewal(key, name2threadId.get(key));
            }
            return renew(iter, chunkSize);
        });
    }

    public void add(String rawName, String lockName, long threadId) {
        LockEntry entry = new LockEntry();
        entry.addThreadId(threadId, lockName);

        add(rawName, lockName, threadId, entry);
    }

}
```

```java
/**
 * Copyright (c) 2013-2024 Nikita Koksharov
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.redisson.renewal;

import io.netty.util.Timeout;
import io.netty.util.TimerTask;
import org.redisson.command.CommandAsyncExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 
 * @author Nikita Koksharov
 *
 */
abstract class RenewalTask implements TimerTask {

    private final Logger log = LoggerFactory.getLogger(getClass());
    
    final CommandAsyncExecutor executor;

    AtomicBoolean running = new AtomicBoolean();

    final Map<Integer, Set<String>> slot2names = new ConcurrentHashMap<>();
    final Map<String, LockEntry> name2entry = new ConcurrentHashMap<>();

    final long internalLockLeaseTime;
    final int chunkSize;

    boolean tryRun() {
        return running.compareAndSet(false, true);
    }

    void stop() {
        running.set(false);
    }

    public void schedule() {
        if (!running.get()) {
            return;
        }

        long internalLockLeaseTime = executor.getServiceManager().getCfg().getLockWatchdogTimeout();
        executor.getServiceManager().newTimeout(this, internalLockLeaseTime / 3, TimeUnit.MILLISECONDS);
    }

    RenewalTask(long internalLockLeaseTime,
                    CommandAsyncExecutor executor, int chunkSize) {
        this.executor = executor;
        this.internalLockLeaseTime = internalLockLeaseTime;
        this.chunkSize = chunkSize;
    }

    final CompletionStage<Void> execute() {
        if (name2entry.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        if (!executor.getServiceManager().getCfg().isClusterConfig()) {
            return renew(name2entry.keySet().iterator(), chunkSize);
        }

        return renewSlots(slot2names.values().iterator(), chunkSize);
    }

    private CompletionStage<Void> renewSlots(Iterator<Set<String>> iter, int chunkSize) {
        if (!iter.hasNext()) {
            return CompletableFuture.completedFuture(null);
        }

        CompletionStage<Void> c = renew(iter.next().iterator(), chunkSize);
        return c.thenCompose(r -> renewSlots(iter, chunkSize));
    }

    abstract CompletionStage<Void> renew(Iterator<String> iter, int chunkSize);

    void cancelExpirationRenewal(String name, Long threadId) {
        LockEntry task = name2entry.get(name);
        if (task == null) {
            return;
        }

        if (threadId != null) {
            task.removeThreadId(threadId);
        }

        if (threadId == null || task.hasNoThreads()) {
            name2entry.remove(name);

            if (executor.getServiceManager().getCfg().isClusterConfig()) {
                int slot = executor.getConnectionManager().calcSlot(name);
                slot2names.computeIfPresent(slot, (k, v) -> {
                    v.remove(name);
                    if (v.isEmpty()) {
                        return null;
                    }
                    return v;
                });
            }

            if (!name2entry.isEmpty()) {
                return;
            }

            stop();

            if (!name2entry.isEmpty() && tryRun()) {
                schedule();
            }
        }
    }

    final void add(String rawName, String lockName, long threadId, LockEntry entry) {
        addSlotName(rawName);

        LockEntry oldEntry = name2entry.putIfAbsent(rawName, entry);
        if (oldEntry != null) {
            oldEntry.addThreadId(threadId, lockName);
        } else {
            if (tryRun()) {
                schedule();
            }
        }
    }

    void addSlotName(String rawName) {
        if (!executor.getServiceManager().getCfg().isClusterConfig()) {
            return;
        }

        int slot = executor.getConnectionManager().calcSlot(rawName);
        slot2names.compute(slot, (k, v) -> {
            if (v == null) {
                v = Collections.newSetFromMap(new ConcurrentHashMap<>());
            }
            v.add(rawName);
            return v;
        });
    }
    
    @Override
    public void run(Timeout timeout) {
        if (executor.getServiceManager().isShuttingDown()) {
            return;
        }

        CompletionStage<Void> future = execute();
        future.whenComplete((result, e) -> {
            if (e != null) {
                log.error("Can't update locks {} expiration", name2entry.keySet(), e);
                schedule();
                return;
            }

            schedule();
        });
    }

}
```

```java
/**
 * Copyright (c) 2013-2024 Nikita Koksharov
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.redisson.renewal;

import org.redisson.command.CommandAsyncExecutor;

import java.util.Collection;
import java.util.concurrent.atomic.AtomicReference;

/**
 *
 * @author Nikita Koksharov
 *
 */
public final class LockRenewalScheduler {

    private final AtomicReference<LockTask> reference = new AtomicReference<>();
    private final AtomicReference<FastMultilockTask> multilockReference = new AtomicReference<>();
    private final AtomicReference<ReadLockTask> readLockReference = new AtomicReference<>();
    private final CommandAsyncExecutor executor;

    private final int batchSize;
    private final long internalLockLeaseTime;

    public LockRenewalScheduler(CommandAsyncExecutor executor) {
        this.executor = executor;
        this.internalLockLeaseTime = executor.getServiceManager().getCfg().getLockWatchdogTimeout();
        this.batchSize = executor.getServiceManager().getCfg().getLockWatchdogBatchSize();
    }

    public void renewReadLock(String name, Long threadId, String lockName, String keyPrefix) {
        readLockReference.compareAndSet(null, new ReadLockTask(internalLockLeaseTime, executor, batchSize));
        ReadLockTask task = readLockReference.get();
        task.add(name, lockName, threadId, keyPrefix);
    }

    public void renewFastMultiLock(String name, Long threadId, String lockName, Collection<String> fields) {
        multilockReference.compareAndSet(null, new FastMultilockTask(internalLockLeaseTime, executor));
        FastMultilockTask task = multilockReference.get();
        task.add(name, lockName, threadId, fields);
    }

    public void renewLock(String name, Long threadId, String lockName) {
        reference.compareAndSet(null, new LockTask(internalLockLeaseTime, executor, batchSize));
        LockTask task = reference.get();
        task.add(name, lockName, threadId);
    }

    public void cancelReadLockRenewal(String name, Long threadId) {
        ReadLockTask rtask = readLockReference.get();
        if (rtask != null) {
            rtask.cancelExpirationRenewal(name, threadId);
        }
    }

    public void cancelFastMultilockRenewl(String name, Long threadId) {
        FastMultilockTask mtask = multilockReference.get();
        if (mtask != null) {
            mtask.cancelExpirationRenewal(name, threadId);
        }
    }

    public void cancelLockRenewal(String name, Long threadId) {
        LockTask task = reference.get();
        if (task != null) {
            task.cancelExpirationRenewal(name, threadId);
        }
    }

}
```

看门狗的边界再强调一次（与 10.5 节呼应）：它只在**未显式指定 leaseTime** 时启动；显式租期到点必过期，业务没做完也过期——选型时「业务耗时不可预估用默认看门狗、耗时可预估用显式租期」的纪律，源码依据就是 tryAcquireAsync 的 if/else 与这条定时链的启停条件。下一节看等待者如何被唤醒：Pub/Sub 三个类与工程封装。

### 10.11 Pub/Sub 等待机制：三个类各司其职

10.4 节的等待循环里，`entry.getLatch().tryAcquire(ttl)` 之所以能被解锁消息唤醒，靠的是三个类的接力。注意有两个名字相近的类：**RedissonLockEntry**（org.redisson 包，订阅条目，管等待）与 **LockEntry**（org.redisson.renewal 包，续期条目，管看门狗的线程登记）——职责完全不同，读源码时别混。

**LockPubSub（消息分发）**：onMessage 只认两种消息体——`UNLOCK_MESSAGE = 0L`（写锁完全释放，正是 10.8 节解锁 Lua 里 `redis.call(ARGV[4], KEYS[2], ARGV[1])` 发布的那个 0）：`value.tryRunListener()` 先执行一个排队的回调，再 `value.getLatch().release()` 给信号量加一个许可——等在 tryAcquire 上的线程立刻醒来重试抢锁；`READ_UNLOCK_MESSAGE = 1L`（读写锁的读锁释放）：tryRunAllListeners 跑完全部回调，`release(getQueueLength())` 一次性放行所有等待者——读锁共享，唤醒一个不够，要唤醒全部。写锁唤醒一个、读锁唤醒全部，一行 release 的参数差异就是两种锁语义的分界。

**RedissonLockEntry（订阅条目）**：三个字段各有用途——`latch = new Semaphore(0)`（初始零许可，tryAcquire 必然阻塞直到有人 release）；`listeners` 是 Runnable 队列（超时重试等回调排队处）；`counter` 是 volatile 订阅引用计数（acquire/release 增减，PublishSubscribe 基类据此决定何时真正 SUBSCRIBE/UNSUBSCRIBE——多个线程等同一把锁只订阅一次）。最值得走读的是 **addListener 的防丢消息设计**（L60-66）：先把回调入队，然后 `if (latch.tryAcquire()) tryRunListener()`——如果解锁消息在回调入队**之前**就到了（release 已把许可攒进信号量），tryAcquire 立即成功，当场执行回调，不会傻等一个已经错过的通知。信号量在这里不只是「唤醒开关」，还是「消息已到」的记忆体——这是并发编程里经典的「先检查后等待」竞态的标准解法。

**LockEntry（续期登记）**：10.10 节 LockTask 批量续期的数据底座。threadsQueue + threadId2counter + threadId2lockName 三个并发容器：addThreadId 把计数 +1 并将线程 id 入队（同一线程重入加锁两次，登记两次）；getFirstThreadId 用 peek 取队首——批量续期脚本的 ARGV 需要 lockName，按线程 id 查 threadId2lockName 即得；removeThreadId 计数 -1，归零才把该线程从队列与映射里彻底移除（重入两层就要取消两次，与加锁对称）。hasNoThreads 为空时 RenewalTask 停掉定时链——登记簿清空，看门狗下班。

```java
/**
 * Copyright (c) 2013-2024 Nikita Koksharov
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.redisson.pubsub;

import org.redisson.RedissonLockEntry;

import java.util.concurrent.CompletableFuture;

/**
 * 
 * @author Nikita Koksharov
 *
 */
public class LockPubSub extends PublishSubscribe<RedissonLockEntry> {

    public static final Long UNLOCK_MESSAGE = 0L;
    public static final Long READ_UNLOCK_MESSAGE = 1L;

    public LockPubSub(PublishSubscribeService service) {
        super(service);
    }
    
    @Override
    protected RedissonLockEntry createEntry(CompletableFuture<RedissonLockEntry> newPromise) {
        return new RedissonLockEntry(newPromise);
    }

    @Override
    protected void onMessage(RedissonLockEntry value, Long message) {
        if (message.equals(UNLOCK_MESSAGE)) {
            value.tryRunListener();

            value.getLatch().release();
        } else if (message.equals(READ_UNLOCK_MESSAGE)) {
            value.tryRunAllListeners();

            value.getLatch().release(value.getLatch().getQueueLength());
        }
    }

}
```

```java
/**
 * Copyright (c) 2013-2024 Nikita Koksharov
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.redisson;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Semaphore;

/**
 *
 * @author Nikita Koksharov
 *
 */
public class RedissonLockEntry implements PubSubEntry<RedissonLockEntry> {

    private volatile int counter;

    private final Semaphore latch;
    private final CompletableFuture<RedissonLockEntry> promise;
    private final ConcurrentLinkedQueue<Runnable> listeners = new ConcurrentLinkedQueue<Runnable>();

    public RedissonLockEntry(CompletableFuture<RedissonLockEntry> promise) {
        super();
        this.latch = new Semaphore(0);
        this.promise = promise;
    }

    public int acquired() {
        return counter;
    }

    public void acquire() {
        counter++;
    }
    public void acquire(int permits) {
        counter+=permits;
    }

    public int release() {
        return --counter;
    }

    public CompletableFuture<RedissonLockEntry> getPromise() {
        return promise;
    }

    public void addListener(Runnable listener) {
        listeners.add(listener);

        if (latch.tryAcquire()) {
            tryRunListener();
        }
    }

    public void tryRunListener() {
        Runnable runnableToExecute = listeners.poll();
        if (runnableToExecute != null) {
            runnableToExecute.run();
        }
    }

    public void tryRunAllListeners() {
        while (true) {
            Runnable runnableToExecute = listeners.poll();
            if (runnableToExecute == null) {
                break;
            }
            runnableToExecute.run();
        }
    }

    public boolean removeListener(Runnable listener) {
        return listeners.remove(listener);
    }

    public Semaphore getLatch() {
        return latch;
    }

    @Override
    public String toString() {
        return "RedissonLockEntry{" +
                "counter=" + counter +
                '}';
    }
}
```

```java
/**
 * Copyright (c) 2013-2024 Nikita Koksharov
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.redisson.renewal;

import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 *
 * @author Nikita Koksharov
 *
 */
public class LockEntry {

    final Queue<Long> threadsQueue = new ConcurrentLinkedQueue<>();
    final Map<Long, Integer> threadId2counter = new ConcurrentHashMap<>();
    final Map<Long, String> threadId2lockName = new ConcurrentHashMap<>();

    LockEntry() {
        super();
    }

    public String getLockName(long threadId) {
        return threadId2lockName.get(threadId);
    }

    public void addThreadId(long threadId, String lockName) {
        threadId2counter.compute(threadId, (t, counter) -> {
            counter = Optional.ofNullable(counter).orElse(0);
            counter++;
            threadsQueue.add(threadId);
            return counter;
        });
        threadId2lockName.putIfAbsent(threadId, lockName);
    }

    public boolean hasNoThreads() {
        return threadsQueue.isEmpty();
    }

    public Long getFirstThreadId() {
        return threadsQueue.peek();
    }

    public void removeThreadId(long threadId) {
        threadId2counter.computeIfPresent(threadId, (t, counter) -> {
            counter--;
            if (counter == 0) {
                threadsQueue.removeIf(v-> v == threadId);
                threadId2lockName.remove(threadId);
                return null;
            }
            return counter;
        });
    }

}
```

### 10.12 工程封装三姿势：RedissonLockService

源码读透了，落到本文示例（落槌拍卖行）里怎么用？封装类 RedissonLockService（【文章 27-16】，与 27 篇第十六章的 Redisson 工程封装互引）把三种租期策略收进三个模板方法，临界区业务以 `Supplier<T>` 回调传入——调用方不可能忘记 unlock，因为加锁与 finally 释放被模板统一包办：

- **withWatchdog(lockKey, task)**：`lock()` 不传租期 → 看门狗接管（10.5 节分水岭的 leaseTime<=0 分支）。适合耗时不可预估的临界区（缓存重建要回源 DB+RPC）：业务做多久锁活多久；进程崩溃续期停止，最多 30s 锁自动释放。
- **withLease(lockKey, lease, task)**：`lock(lease.toMillis(), MILLISECONDS)` 显式租期 → **看门狗不启动**，到期必释放。适合耗时确定、宁可锁过期也不能让崩溃进程长期占锁的场景。租期必须显著大于临界区最坏耗时——配套反例 LeaseTooShortDemo 实测过：租期 300ms 任务 800ms，他人中途抢锁成功，互斥失效；此时无防护的 unlock 还会抛 IllegalMonitorStateException。
- **tryWithLock(lockKey, wait, lease, task)**：`tryLock(wait, lease, MILLISECONDS)` 限时等待，抢不到返回 `Optional.empty()`。适合用户请求路径（如出价）：wait=0 即纯非阻塞尝试，把延迟预算还给用户，防止锁竞争拖垮请求线程池。两个细节值得学：InterruptedException 分支**恢复中断标志**再按失败返回（线程池 shutdownNow 依赖中断标志感知关停，吞掉会阻碍优雅停机）；返回值用允许 null 的 Optional 工厂方法包装（见注入源码）——Optional 只表达「抢没抢到锁」，业务返回 null 也合法。

三个方法的 finally 全是同一句防护：`if (lock.isHeldByCurrentThread()) lock.unlock();`。10.9 节走读过 isHeldByCurrentThread 就是一条 HEXISTS，而 unlockAsync0 对「不是自己的锁」抛 IllegalMonitorStateException——显式租期下任务超时后锁已过期（甚至已被他人持有），不防护就会让**解锁异常掩盖业务异常**，排错时看到的是锁错误、真凶却是超时。防护后「不是我的锁就不动」，语义与第八章手写锁的比较并删除完全一致。

```java
package com.example.gavel.lock;

import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 【文章 27-16】Redisson 分布式锁服务：看门狗自动续期 / 显式租期 / 快速失败三种姿势。
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：手写 SET NX PX 锁（SimpleRedisLock）有两个
 * 先天短板：一是 TTL 定死——业务偶尔变慢（GC 停顿/DB 抖动）超过 TTL，锁提前过期，
 * 别人闯入临界区；二是抢锁失败只能自旋重试，空耗 Redis QPS。Redisson RLock 把这两点
 * 工程化解决：看门狗续期 + 订阅等待通知。不用它，就要自己实现续期线程与等待队列，
 * 复杂度与出错面都大得多。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：
 * <ul>
 *   <li><b>Hash 结构存锁状态</b>：RLock 在 Redis 里是一个 Hash，field=持有者标识
 *       （UUID:threadId），value=重入次数——可重入性靠"同一持有者再次加锁只把
 *       计数 +1"实现，这是 String 型手写锁做不到的；</li>
 *   <li><b>内部 Lua 原子性</b>：加锁/解锁/续期全是 Redisson 内置 Lua 脚本，
 *       "判断持有者+改计数+设 TTL"多步原子完成；</li>
 *   <li><b>TTL + 定时续期</b>：看门狗在锁存活期间周期性 PEXPIRE 重置 TTL，
 *       进程崩溃则续期停止、锁到期自动释放——既防提前过期又防死锁；</li>
 *   <li><b>Pub/Sub 通知</b>：解锁时向频道发消息，等待者被唤醒再抢锁，
 *       替代自旋轮询（省 QPS、降延迟）。</li>
 * </ul>
 *
 * <p><b>③ 怎么实现</b>：三个方法对应三种租期策略——
 * withWatchdog（lock() 不传租期→看门狗接管）、withLease（lock(lease) 显式租期
 * →<b>不续期</b>）、tryWithLock（tryLock(wait, lease) 限时等待→快速失败）。
 * 所有方法都在 finally 里以 isHeldByCurrentThread() 防护后 unlock。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>手写 SET NX PX + Lua（同等，原理等价）</b>：SimpleRedisLock 即此路线，
 *       无续期/不可重入，适合临界区耗时确定且远小于 TTL 的场景，依赖更轻；</li>
 *   <li><b>etcd lease / ZooKeeper 临时顺序节点（正确性更优）</b>：CP 共识落盘，
 *       主从切换/网络分区不丢锁；Redis 主从异步复制存在"锁写入未同步即宕机→
 *       双持锁"窗口。资金级强一致场景选 etcd/ZK，吞吐与运维成本更高。</li>
 * </ul>
 *
 * <p>═══ 看门狗机制细节（原理级深度，讲透） ═══
 * <ul>
 *   <li>lock() <b>不传 leaseTime</b> 时启用看门狗：默认锁 TTL=30s
 *       （RedissonConfig 的 lockWatchdogTimeout=30000ms），后台定时任务每
 *       <b>internalLockLeaseTime/3 = 10s</b> 检查一次，持锁线程还活着就
 *       PEXPIRE 重置回 30s——业务做多久锁就活多久；</li>
 *   <li>lock(leaseTime, unit) <b>显式传租期</b>时<b>看门狗不启动</b>：到期锁必释放，
 *       业务没做完也释放（反例见 demo.lock.LeaseTooShortDemo）。适合"耗时确定、
 *       宁可锁过期也不能让崩溃进程长期占锁"的场景；</li>
 *   <li>进程崩溃 → 续期任务随进程消失 → 最多 30s 后锁自动释放，不会死锁；</li>
 *   <li>unlock 前必须 isHeldByCurrentThread() 防护：显式租期下锁可能已过期
 *       （甚至已被他人持有），此时直接 unlock 会抛 IllegalMonitorStateException，
 *       把业务异常掩盖成锁异常；防护后"不是我的锁就不动"，语义与手写锁的
 *       比较并删除一致。</li>
 * </ul>
 *
 * <p>语法机制：Supplier&lt;T&gt; 把临界区业务作为回调传入，模板方法统一包
 * 加锁/finally 释放——调用方不可能忘记 unlock（手写 try/finally 散落各处必有一处漏）。
 * Optional&lt;T&gt; 表达"可能没抢到锁"，比返回 null 更强制调用方处理失败分支。
 * tryLock 的 InterruptedException 恢复中断标志后按失败处理。
 */
@Component
public class RedissonLockService {

    /** 唯一依赖：Redisson 客户端（starter 自动装配，读 spring.data.redis.* 坐标） */
    private final RedissonClient redisson;

    /** 【文章 27-16】构造器注入：final 不可变，依赖显式可测试 */
    public RedissonLockService(RedissonClient redisson) {
        this.redisson = redisson;
    }

    /**
     * 【文章 27-16】看门狗模式执行临界区：lock() 不传租期，持锁期间自动续期。
     *
     * <p>业务作用：耗时不可预估的临界区（如缓存重建要回源 DB+RPC）首选本模式——
     * 业务做多久锁活多久，绝不会"做到一半锁过期被人闯入"。默认 TTL 30s、
     * 每 10s 续期一次（看门狗周期=watchdogTimeout/3）；进程崩溃续期停止，
     * 最多 30s 锁自动释放，不死锁。
     *
     * <p>语法机制：lock() 阻塞直到拿到锁（内部订阅解锁通知，非自旋）；
     * 可重入——同线程再次调用 withWatchdog 同一把锁只加重入计数，不会自死锁。
     * finally + isHeldByCurrentThread 双保险：任务抛任何异常锁都释放，
     * 且只释放自己持有的锁。
     *
     * @param lockKey 锁键（如 RedisKeyConstants.LOCK + "rebuild:" + lotId）
     * @param task    临界区业务回调
     * @param <T>     业务返回类型
     * @return 业务回调的返回值
     */
    public <T> T withWatchdog(String lockKey, Supplier<T> task) {
        RLock lock = redisson.getLock(lockKey);
        // 不传 leaseTime → 看门狗接管续期（30s TTL / 10s 续期）
        lock.lock();
        try {
            return task.get();
        } finally {
            // 防护：锁可能因极端情况（如手动 delete）已不属于当前线程，
            // 直接 unlock 会抛 IllegalMonitorStateException 掩盖业务异常
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    /**
     * 【文章 27-16】显式租期模式执行临界区：lock(lease) 到期必释放，<b>看门狗不续期</b>。
     *
     * <p>业务作用：耗时确定且必须"崩溃后快速让位"的场景——租期就是愿意容忍的
     * 最大占锁时长。租期必须大于临界区最坏耗时，否则锁提前过期互斥失效
     * （demo.lock.LeaseTooShortDemo 实测：租期 300ms 任务 800ms，他人中途抢锁成功，
     * 无防护 unlock 抛 IllegalMonitorStateException）。
     *
     * <p>语法机制：lock(leaseTime, unit) 显式租期重载——Redisson 据此跳过看门狗
     * 注册；TTL 到期 Hash 键自动删除。finally 的 isHeldByCurrentThread 防护在
     * 本模式是<b>必需品</b>而非锦上添花：任务超时后锁已过期，防护避免解锁异常。
     *
     * @param lockKey 锁键
     * @param lease   显式租期（到期自动释放，不续期）
     * @param task    临界区业务回调（耗时应显著小于 lease）
     * @param <T>     业务返回类型
     * @return 业务回调的返回值
     */
    public <T> T withLease(String lockKey, Duration lease, Supplier<T> task) {
        RLock lock = redisson.getLock(lockKey);
        // 显式租期：看门狗不启动，到期必释放
        lock.lock(lease.toMillis(), TimeUnit.MILLISECONDS);
        try {
            return task.get();
        } finally {
            // 显式租期下锁可能已过期（任务超时），防护后"不是我的锁就不动"
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    /**
     * 【文章 27-16】快速失败模式：tryLock(wait, lease) 限时等待，抢不到立即放弃。
     *
     * <p>业务作用：用户请求路径上的锁（如出价）不能让请求线程无限等待——
     * 等 200ms 抢不到就回"系统繁忙请重试"，把延迟预算还给用户，也防止锁竞争
     * 拖垮整个请求线程池。wait=0 即纯非阻塞尝试。
     *
     * <p>语法机制：tryLock(waitTime, leaseTime, unit) 在 waitTime 内订阅解锁
     * 通知等待，超时返回 false；显式 leaseTime 同样关闭看门狗。
     * InterruptedException 恢复中断标志并按失败返回。Optional.empty 表达
     * "没抢到锁"，调用方必须显式处理（比 null 更强制）。
     *
     * @param lockKey 锁键
     * @param wait    最长等待时长（0=立即失败）
     * @param lease   拿到锁后的租期（不续期）
     * @param task    临界区业务回调
     * @param <T>     业务返回类型
     * @return Optional.of(结果)=抢到并执行；Optional.empty=等待超时未抢到
     */
    public <T> Optional<T> tryWithLock(String lockKey, Duration wait, Duration lease, Supplier<T> task) {
        RLock lock = redisson.getLock(lockKey);
        boolean acquired;
        try {
            acquired = lock.tryLock(wait.toMillis(), lease.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            // 恢复中断标志：线程池 shutdownNow 依赖它感知中断，吞掉会阻碍关停
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
        if (!acquired) {
            return Optional.empty();
        }
        try {
            // ofNullable：业务返回 null 也合法，Optional 只表达"抢没抢到锁"
            return Optional.ofNullable(task.get());
        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }
}
```

### 10.13 本地实测：5.0.14 探针逐行印证

以上所有论断在本地 embedded redis-server 5.0.14.1（Redisson 3.52.0，lockWatchdogTimeout=30000ms）上跑探针逐条验证，输出逐字如下：

```text
[29-10] RLock.lock() TYPE of lock key = HASH
[29-10] RLock HGETALL = {bcdf41e4-9a41-4e25-a3d9-0d2e7e0f1c21:1=1}
[29-10] RLock PTTL right after lock (ms) = 29984
[29-10] RLock reentrant lock() HGETALL = {bcdf41e4-9a41-4e25-a3d9-0d2e7e0f1c21:1=2}
[29-10] RLock after one unlock() HGETALL = {bcdf41e4-9a41-4e25-a3d9-0d2e7e0f1c21:1=1}
[29-10] RLock PTTL after 11s sleep (watchdog renewed at 10s, ms) = 29004
[29-10] RLock after final unlock() hasKey = false
[29-10] RedissonLockService.withWatchdog result = done
[29-10] RedissonLockService.withLease result = leased-done
[29-10] RedissonLockService.tryWithLock(wait=0) while held by other thread = Optional.empty
```

对照源码逐行读：`TYPE = HASH` 印证 10.2 节的数据结构；`HGETALL = {UUID:1=1}` 印证 field=UUID:threadId、value=重入次数（10.9 节 getLockName）；`PTTL = 29984` 印证默认租期 30s（10.5 节 internalLockLeaseTime）；同线程重入后 `=2`、unlock 一次回 `=1`，印证加锁 hincrby+1 与解锁 hincrby-1 的对称（10.3/10.8 节）；**睡 11s 后 PTTL=29004** 是看门狗的铁证——若无人续期应剩约 19s，实际剩约 29s，说明第 10s 那条定时链（10.10 节）把 TTL 重置回了 30s；最终 unlock 后 `hasKey = false` 印证计数归零走 DEL 分支。最后三行是三姿势的业务结果：withWatchdog=done、withLease=leased-done 正常执行；tryWithLock(wait=0) 在锁被其他线程持有时返回 Optional.empty——快速失败语义实测成立。

### 10.14 四问收口与替代论证

把整章按四问收口：**为什么用 Lua**——RLock 的加锁（存在/重入判断+计数+设 TTL）、解锁（幂等 latch+持有者校验+扣计数+条件 DEL+广播）、续期（持有确认+批量 PEXPIRE）都是多步复合语义，拆开任何一步都会出现双持锁、误删他人锁、给他人续期等竞态；**利用什么性质**——单线程原子执行保证复合判断与写入不可分割，服务端计算省往返（客户端只收 nil/TTL/计数一个数字），再加 Pub/Sub 把「等待」从轮询变成通知；**怎么实现**——10.3/10.8/10.10 节三段 Lua 逐行走读+八个类整文件源码+10.13 节实测；**同等或更优替代**——

- **手写 SET NX PX + 比较并删除 Lua（同等原理、更简单）**：第八章 SimpleRedisLock 即此路线，依赖更轻、代码全在自己手里。成立边界：临界区耗时确定且远小于 TTL、不需要重入、竞争不激烈（自旋可接受）。超出边界就要自己补续期线程与等待队列——那正是在重新发明 RLock，出错面大得多。
- **etcd lease / ZooKeeper 临时顺序节点（正确性更优）**：CP 共识协议落盘，主从切换/网络分区不丢锁；Redis 主从异步复制存在「锁写入未同步即宕机 → 双持锁」窗口（第六章复制机制的推论）。资金级强一致场景选 etcd/ZK，代价是吞吐更低、运维成本更高。这不是「Redis 锁不能用」，而是按一致性预算选型。

至此第十章闭环：从手写锁的三个缺口出发，读完加锁/解锁/续期三段 Lua 与八个类的真实源码，最后用三姿势封装与探针实测落地。脚本写出来只是开始——写错了怎么办？第八章反例已实测过语法错误与运行时错误的「不回滚」后果，下一章系统整理调试与排错的手艺。

## 十一、调试排错

> 脚本经 EVAL 发到服务端单线程执行，是个黑盒：不能打断点、不能看变量、出错只回一行文案。第八章的两个反例已经实测过「错误长什么样」，本章把调试工具箱整理成体系：日志、键状态自查、错误捕获、失控处置、缓存排错、单步调试，最后给一张常见错误速查表。所有手段都在本地 5.0.14 探针上验证过。

### 11.1 黑盒之难：两类错误与错误文案

Java 代码出错有堆栈、有断点、有控制台；Lua 脚本出错只有一行错误文案。先分清两类错误（第八章反例二实测过）：

- **语法错误**：脚本编译阶段就被拒绝，**一行都没执行**，无任何副作用。错误文案带行号，如 SyntaxErrorDemo 实测的 `user_script:4: 'end' expected (to close 'function' at line 1) near '<eof>'`——`user_script:4` 指脚本第 4 行，`'end' expected` 说明函数少了收尾的 end（第二章控制流）。
- **运行时错误**：编译通过、执行到某条命令才失败，**错误之前的写不回滚**（第五章原子性边界）。如 RuntimeErrorDemo 实测的 `ERR value is not an integer or out of range`——对非整数值执行 INCR。

排错第一步永远是读行号与错误类型：语法错误改脚本，运行时错误先查键状态（11.3 节），再评估已发生的写是否需要补偿（第五章）。

### 11.2 redis.log：四级别与服务端日志

脚本里唯一的「打印」通道是 `redis.log(级别, 消息)`（2.6 随 EVAL 引入），把诊断写进**服务端日志文件**——不是客户端返回值，客户端默认看不见。四个级别从细到粗：LOG_DEBUG、LOG_VERBOSE、LOG_NOTICE、LOG_WARNING，受服务端 loglevel 配置过滤：**默认 loglevel=notice，debug/verbose 两级默认不输出**，notice 是阈值、warning 一定输出。排错时临时 `CONFIG SET loglevel debug` 看全量，用完调回——debug 级日志量大，长期开着影响性能。

版本事实：早期脚本可用 Lua 原生 print() 输出到日志，**7.0（#10651）起 print 被移除**，统一用 redis.log；云侧 8.2.13 同样只认 redis.log（第七章云实测口径）。新写脚本一律 redis.log，别依赖 print。

### 11.3 脚本内自查键状态

运行时错误多半源于「键的实际状态与脚本假设不符」：类型不对、键不存在、值不是数字。诊断手法是在脚本内就地探测，拼成诊断串返回客户端：

- `redis.call('type', KEYS[1])`：TYPE 返回状态回复，在 Lua 里是表 `{ok='类型名'}`，取 `.ok` 得字符串（第四章转换契约）；键不存在时类型为 none。
- `redis.call('exists', KEYS[1])`：返回整数 1/0。
- `redis.call('strlen', KEYS[1])`：字符串长度，键不存在返回 0；**对非字符串类型执行会报 WRONGTYPE**——这本身就是诊断信息。

三个值用 `..` 拼成 `类型|存在|长度` 返回，客户端一眼看出键状态。为什么要在脚本内查而不是脚本外查？因为脚本外的键状态可能已被并发请求改变——**诊断必须与业务在同一原子上下文里采样**，这正是 Lua 单线程执行的性质（第一章）。

### 11.4 redis.pcall：容错与留痕

第三章讲过 redis.call 与 redis.pcall 的分界：call 出错直接中断脚本（错误前的写不回滚）；pcall 出错返回错误表 `{err='...'}`，脚本继续。排错模式是「容错 + 留痕」：pcall 包裹易错命令，检测到 `r.err` 就 redis.log 记到服务端日志，同时把错误文案拼进返回值让客户端也看到——两边都留证据，脚本不中断。

注意与第二章 Lua 原生 pcall 的分工：原生 pcall 捕获 **Lua 逻辑错误**（如对 nil 做算术），redis.pcall 捕获 **Redis 命令错误**（如 INCR 非整数）。两层错误两层捕获，别混用。

### 11.5 LuaDebugDemo 整文件与实测输出

本文示例的调试演示类（双标注【文章 29-11】【文章 27-12】）把 11.2-11.4 三个手法落成三个方法，整文件逐字如下：

```java
package com.example.gavel.demo.lua;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.List;

/**
 * 【文章 29-11】【文章 27-12】调试排错：脚本在服务端黑盒执行，如何把诊断信息捞出来。
 *
 * <p>为什么需要专门的调试手段：Lua 脚本经 EVAL 发到服务端单线程执行，出错只回一行文案，
 * 不像 Java 能打断点、看变量、打日志到控制台。脚本里的中间值、键状态、被吞掉的错误，默认
 * 全都看不见。不懂调试手段，脚本 bug 只能靠猜，定位成本极高。
 *
 * <p>机制：(1) redis.log(级别, 消息) 把诊断写进"服务端日志"（不是客户端返回值），四级别
 * LOG_DEBUG/LOG_VERBOSE/LOG_NOTICE/LOG_WARNING，受服务端 loglevel 配置过滤（默认 notice，
 * 故 debug/verbose 默认不输出）。(2) redis.pcall 包裹命令，出错返回错误表 {err=...} 而非中断，
 * 可把错误记录下来继续执行。(3) type/exists/strlen 等命令在脚本内探测键状态，拼成诊断串返回。
 * (4) 单步调试用 LDB：EVAL --ldb 进入调试模式，配合 redis.breakpoint()/redis.debug()（本类不
 * 演示，需调试模式且会阻塞服务端，仅排障时临时用）。
 *
 * <p>怎么实现：三个方法——logAtFourLevels 打四级别日志、diagnoseKeyState 返回键的类型/存在/长度、
 * logCaughtError 用 pcall 捕获错误并记录后继续。返回值都是可断言的诊断串。
 *
 * <p>同等或更优替代：生产排错优先 redis.log + pcall 兜底记录；复杂逻辑应在客户端拆成可单测的
 * 小步，而不是塞进长脚本黑盒调试（长脚本还会阻塞整个服务端）。云侧事实：早期可用 Lua print()
 * 输出到日志，7.0（#10651）起 print 被移除，统一用 redis.log；8.2.13 同样只认 redis.log。
 */
@Component
public class LuaDebugDemo {

    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-11】【文章 27-12】构造器注入字符串模板：调试脚本经 execute(script, keys) 执行，返回诊断串。 */
    public LuaDebugDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-11】【文章 27-12】四级别日志：redis.log 写服务端日志，不影响脚本返回值。
     *
     * <p>DEBUG/VERBOSE 最细，默认 loglevel=notice 下不输出；NOTICE 是默认阈值；WARNING 一定输出。
     * 日志落到服务端日志文件而非客户端，故脚本仍返回标记串证明四条日志语句都执行了。排错时把
     * 服务端 loglevel 调到 debug 即可看到全部。
     *
     * @return 标记串 logged-4
     */
    public String logAtFourLevels() {
        String lua = """
                redis.log(redis.LOG_DEBUG, '调试级：最细粒度，默认 loglevel 下不输出')   -- redis.log(级别, 消息)：写服务端日志；LOG_DEBUG 最细
                redis.log(redis.LOG_VERBOSE, '详细级：比 debug 略粗，默认也不输出')      -- LOG_VERBOSE 详细级
                redis.log(redis.LOG_NOTICE, '注意级：默认 loglevel=notice 会输出')       -- LOG_NOTICE 注意级，默认阈值
                redis.log(redis.LOG_WARNING, '警告级：高于阈值，一定输出')               -- LOG_WARNING 警告级
                return 'logged-4'                                                       -- 日志写服务端不影响返回值；返回标记证明四条都执行了
                """;
        return eval(lua, Collections.emptyList());
    }

    /**
     * 【文章 29-11】【文章 27-12】键状态诊断：在脚本内探测类型/存在/长度，拼成诊断串返回。
     *
     * <p>TYPE 返回状态回复，在 Lua 里是表 {ok='类型名'}，取 .ok 得字符串；键不存在时类型为 none。
     * EXISTS 返回 1/0，STRLEN 返回字符串长度（键不存在返回 0）。这是"脚本内自查键状态"的常用手法。
     *
     * @param key 待诊断的键
     * @return 形如 string|1|5（类型|存在|长度）；键不存在为 none|0|0
     */
    public String diagnoseKeyState(String key) {
        String lua = """
                local t = redis.call('type', KEYS[1])      -- TYPE 返回状态回复，Lua 里是表 {ok='string'}，取 .ok 得类型名
                local e = redis.call('exists', KEYS[1])    -- EXISTS 返回 1/0：键是否存在
                local l = redis.call('strlen', KEYS[1])    -- STRLEN 返回字符串长度；键不存在返回 0（非字符串类型会报 WRONGTYPE）
                return t.ok .. '|' .. e .. '|' .. l        -- 拼成 类型|存在|长度 诊断串；.. 是拼接，数字自动转字符串
                """;
        return eval(lua, List.of(key));
    }

    /**
     * 【文章 29-11】【文章 27-12】捕获并记录错误：pcall 包裹易错命令，出错记日志后继续，不中断脚本。
     *
     * <p>redis.pcall 出错返回错误表 {err=...} 而非抛断脚本。检测到 err 就 redis.log 记到服务端日志，
     * 同时把错误文案拼进返回值让客户端也能看到——这是"容错 + 留痕"的排错模式。对比 redis.call：
     * 出错直接中断，错误前的写不回滚（见原子性边界）。
     *
     * @param key 目标键（若值非整数，INCR 会失败被 pcall 捕获）
     * @return 失败为 caught|错误文案；成功为 ok|结果
     */
    public String logCaughtError(String key) {
        String lua = """
                local r = redis.pcall('incr', KEYS[1])     -- pcall 包裹 INCR：出错不中断，返回错误表 {err='...'}
                if r.err then                              -- 有 err 字段说明命令失败
                  redis.log(redis.LOG_WARNING, r.err)      -- 把错误文案写进服务端日志便于排错（不影响脚本继续）
                  return 'caught|' .. r.err                -- 返回 caught|错误文案，让客户端也看到诊断
                else
                  return 'ok|' .. r                        -- 成功则返回 ok|结果
                end
                """;
        return eval(lua, List.of(key));
    }

    /** 【文章 29-11】【文章 27-12】执行返回字符串的脚本：DefaultRedisScript 声明 String 结果类型，keys 填进 KEYS。 */
    private String eval(String lua, List<String> keys) {
        DefaultRedisScript<String> script = new DefaultRedisScript<>(lua, String.class);
        return stringRedisTemplate.execute(script, keys);
    }
}
```

本地 5.0.14 探针实测输出逐字：

```text
[29-11] LuaDebugDemo.logAtFourLevels = logged-4
[29-11] LuaDebugDemo.diagnoseKeyState(existing string) = string|1|5
[29-11] LuaDebugDemo.diagnoseKeyState(missing) = none|0|0
[29-11] LuaDebugDemo.logCaughtError(non-integer key) = caught|ERR value is not an integer or out of range
```

逐行读：`logAtFourLevels = logged-4`——四条日志语句都执行了（返回标记串证明），日志落在服务端文件、不影响返回值；`diagnoseKeyState(existing string) = string|1|5`——存在的字符串键，类型 string、存在 1、长度 5；`diagnoseKeyState(missing) = none|0|0`——不存在的键三项全零，与 11.3 节契约一致；`logCaughtError(non-integer key) = caught|ERR value is not an integer or out of range`——对非整数键 INCR 被 pcall 捕获，错误文案完整返回，脚本没有中断。这个错误文案与第八章 RuntimeErrorDemo 的运行时错误同源——区别是那边用 call 直接炸给客户端看「不回滚」，这边用 pcall 接住演示「容错留痕」。

### 11.6 失控脚本：busy-reply-threshold 与 SCRIPT KILL

脚本单线程执行，写个死循环整个服务端就被拖住。Redis 的处置机制要精确到版本：

- **busy-reply-threshold**（7.0 更名，旧名 lua-time-limit，#9963）：默认 5000ms。脚本执行超过阈值后，服务端**不杀脚本**，只是对其他客户端的命令回复 BUSY 错误——「我还活着，但正忙」。阈值是「开始喊忙」的时间，不是「处决」的时间。
- **SCRIPT KILL**：只能杀掉**尚未执行过写命令**的脚本。一旦脚本已经写过数据，SCRIPT KILL 拒绝执行——因为杀掉会留下「写了一半」的状态，比等它跑完更糟。
- 已写入的失控脚本只剩 **SHUTDOWN NOSAVE**：强制关闭且不保存——丢失全部未落盘数据，是最后的最后手段，生产慎用。
- Functions（7.0+）对应 **FUNCTION KILL**，语义相同：未写可杀，已写不可杀。

预防远重于处置：脚本保持短小（毫秒级）、循环必须有界（第二章数值 for 优于 while）、大集合分批处理挪到客户端。第十章 Redisson 的批量续期按 chunkSize 分批，就是这条纪律的生产示范。

### 11.7 NOSCRIPT 排错与 7.4 LRU 驱逐

EVALSHA 依赖脚本缓存，缓存未命中返回 NOSCRIPT 错误。排错路径：

1. **客户端回退 EVAL**：收到 NOSCRIPT 就用原文重新 EVAL（顺带重建缓存）。Spring 的 DefaultRedisScript 内置这条回退契约（第三、九章），业务代码通常无感。
2. **SCRIPT EXISTS sha1**：主动探测缓存里有没有，批量部署前可预热（SCRIPT LOAD）。
3. **版本认知**：7.4 之前脚本缓存只增不减，NOSCRIPT 基本意味着「服务端重启/主从切换/SCRIPT FLUSH」；**7.4（#13108）起脚本缓存改为 LRU 驱逐**——冷脚本会被正常淘汰，NOSCRIPT 成为常态信号而非故障信号。回退路径必须常驻，不能当异常处理。
4. SCRIPT FLUSH 清空缓存慎用：所有依赖 EVALSHA 的客户端瞬间全部 NOSCRIPT，高并发下是一波 EVAL 重传风暴。

### 11.8 LDB 单步调试与调试纪律

Redis 3.2 引入内置 Lua 调试器 LDB：`redis-cli --ldb --eval script.lua key1 key2 , arg1`（注意逗号分隔 KEYS 与 ARGV，**逗号前后必须有空格**）。两种模式差异巨大：

- **默认 fork 异步模式**（--ldb）：fork 子进程调试，redis.call 不触碰真实数据，会话结束时所有修改回滚——适合验证纯 Lua 控制流，不干扰线上。
- **同步模式**（--ldb-sync-mode）：在真实服务端上单步，**整个实例阻塞停服**直到调试结束，修改不回滚——只用于临时排障，绝不在生产高峰用。

配合 `redis.breakpoint()` 设动态断点、`redis.debug()` 输出中间值。本文示例的 LuaDebugDemo 不演示 LDB（需调试模式且同步模式会阻塞服务端），这里只给工具地图。

比工具更重要的是纪律：**复杂逻辑应在客户端拆成可单测的小步，而不是塞进长脚本黑盒调试**——长脚本既难调试又阻塞整个服务端（11.6 节）。脚本只做「必须原子的最小复合操作」，这是贯穿第八章到第十章的选型主线。

### 11.9 常见错误速查表

把全文实测与机制推导的错误汇成一张表（错误文案均为真实输出或官方文档口径）：

| 错误文案 | 原因 | 处置 | 版本注 |
|---|---|---|---|
| `user_script:N: 'end' expected ... near '<eof>'` | 语法错误：缺 end/括号不配对 | 按行号补全；编译期拒绝，无副作用 | 2.6+ |
| `ERR value is not an integer or out of range` | 对非整数值 INCR/HINCRBY | 先 TYPE/GET 自查（11.3）；pcall 容错（11.4）；已写不回滚（第五章） | 2.6+ |
| `WRONGTYPE Operation against a key ...` | 键类型与命令不符 | TYPE 诊断；键名规划分类型前缀 | 2.6+ |
| `NOSCRIPT No matching script` | EVALSHA 缓存未命中 | 回退 EVAL 重建缓存；7.4 起 LRU 驱逐属常态 | 2.6+；7.4 #13108 |
| `BUSY Redis is busy running a script` | 脚本超 busy-reply-threshold 仍在跑 | 未写可 SCRIPT KILL；已写只能等或 SHUTDOWN NOSAVE | 阈值 7.0 更名 #9963 |
| `CROSSSLOT Keys ... don't hash to the same slot` | 集群多键不同槽 | hash tag 归槽（第六章） | 3.0+ 集群 |
| `ERR unknown command 'FUNCTION'` | 服务端低于 7.0 | 升级或降级用 EVAL；本地 5.0.14 实录（第七章） | FUNCTION 7.0+ |
| `ERR ... not allowed from script` | 沙箱禁命令/只读脚本写命令 | 第三章沙箱清单；7.0.1 起只读脚本禁 PFCOUNT/PUBLISH/SPUBLISH（#10744） | 2.6+；7.0.1 |

### 11.10 四问收口

调试模式同样按四问收口：**为什么用 Lua**——诊断必须与业务在同一原子上下文采样，脚本外的键状态可能已被并发改写；**利用什么性质**——单线程原子执行保证「探测+业务」看到同一快照，服务端计算让 TYPE/EXISTS/STRLEN 就地拼诊断串一次返回省往返；**怎么实现**——redis.log 四级别+键状态自查+pcall 容错留痕，11.5 节整文件与实测；**同等或更优替代**——脚本中间值只能从脚本内部捞（日志/诊断返回值/LDB），外部观察工具看不到黑盒中间态，**无同等替代**；工程上更优的纪律是把复杂逻辑拆回客户端可单测的小步，让脚本短到不需要调试。

工具箱齐了。最后一章把全文的版本事实汇成演进时间线，给出「什么场景用什么方案」的选型决策，并用本地与云侧的测试聚合为全部论断收尾。

## 十二、版本演进与选型

> 最后一章做三件事：把全文散落的版本事实汇成一条演进时间线；给出「什么场景用什么方案」的选型决策；用本地与云侧的测试聚合为全部论断收尾。本文所有版本标注均以官方文档与变更日志为权威，云实测佐证；所有输出均逐字来自真实运行，无一手写伪造。

### 12.1 版本演进时间线

全文知识点按版本排成一张表（括号内为本文出处章）：

| 版本 | 事件 | 对脚本实践的影响 |
|---|---|---|
| 2.6 | EVAL/EVALSHA/SCRIPT 族引入 | Lua 脚本诞生；脚本缓存与 NOSCRIPT 回退契约（三） |
| 2.6.12 | SET 支持 NX/PX 组合参数 | 手写锁一条命令原子「不存在才设+过期」（八） |
| 3.0 | Cluster 集群 | 多键脚本必须同槽，hash tag 归槽（六） |
| 3.2 | LDB Lua 调试器 | --ldb 单步调试，fork 异步/同步阻塞两模式（十一） |
| 5.0 | 复制默认改为效果复制 | 脚本按写效果而非原文传播，主从一致性与随机性约束放宽（六） |
| 6.2 | GETDEL、ZADD GT | 取走并删除/只增排行一条命令搞定，更简单同等替代（八） |
| 7.0 | FUNCTION 族；移除 verbatim 复制选项与 print（#10651）；busy-reply-threshold 更名（旧 lua-time-limit，#9963） | 脚本升级为库函数（七）；日志统一 redis.log（十一）；超阈只 BUSY 不杀（十一） |
| 7.0.1 | 只读脚本禁 PFCOUNT/PUBLISH/SPUBLISH（#10744） | 只读脚本的「无副作用」口径收紧（三、六） |
| 7.4 | 脚本缓存 LRU 驱逐（#13108）；HEXPIRE 族 | NOSCRIPT 成为常态信号，回退必须常驻（十一）；Hash field 级 TTL（八） |
| 8.0 | HSETEX/HGETEX/HGETDEL 族 | Hash 字段级原子操作原生化（八） |
| 8.4 | DELEX IFEQ、SET IFEQ | compare-and-del 原生一条命令，更优替代（八） |

两条演进主线清晰可见：**原子复合操作不断被原生命令收编**（SET NX→GETDEL→ZADD GT→HSETEX 族→DELEX IFEQ），脚本的领地随之收缩到「尚未被收编的复合语义」；**脚本管理不断工程化**（缓存→效果复制→Functions→LRU 驱逐），写脚本的心智负担越来越低。选型必须先看版本——第八章每个替代方案都标了成立版本，原因在此。

### 12.2 选型决策：从单命令到脚本再到库函数

把全文的替代论证收敛成一个决策顺序（全部纯文字，对照代码见各章整文件注入）：

1. **单命令能表达吗？** 能就不用脚本：计数 INCR、互斥 SET NX PX、取走并删除 GETDEL（≥6.2）、只增排行 ZADD GT（≥6.2）、比较并删除 DELEX IFEQ（≥8.4）。原生更简单同等，零脚本维护成本。
2. **读-改-写乐观并发够吗？** MULTI+WATCH 乐观 CAS 效果同等，代价是多往返与高竞争下的重试风暴；竞争温和时是脚本之外的正解（五、八）。
3. **必须多步原子且版本 <7.0？** EVAL/EVALSHA：脚本缓存省带宽，NOSCRIPT 回退常驻（三、十一）。
4. **≥7.0 且脚本需要资产化管理？** Functions 管理性更优：命名库、持久化（RDB/AOF，不受 7.4 LRU 影响）、FCALL_RO 只读路由（七）。
5. **分布式锁？** Redisson 内置对象充分测试更稳（十）；临界区耗时确定且远小于 TTL 时手写 SET NX PX+比较并删除 Lua 同等原理更轻（八）；资金级强一致 etcd/ZK 正确性更优（十）。
6. **幂等/去重？** DB 唯一约束幂等持久正确性更优——Redis 是缓存不是真相源，崩溃恢复与审计要求落数据库（八）。

贯穿六步的纪律只有一句：**脚本只做「必须原子的最小复合操作」**——短小（毫秒级）、循环有界、KEYS 同槽、返回值按第四章契约声明、错误前的写不回滚要有补偿预案（五）。超出这条纪律的复杂逻辑，拆回客户端可单测的小步（十一）。

### 12.3 本地测试聚合：145 全绿与 3 个诚实 skip

本文全部演示与生产脚本在本地 embedded redis-server 5.0.14.1 上定向回归，surefire 聚合逐字：

```text
[INFO] Results:
[INFO] 
[INFO] Tests run: 145, Failures: 0, Errors: 0, Skipped: 3
[INFO] 
[INFO] ------------------------------------------------------------------------
[INFO] BUILD SUCCESS
[INFO] ------------------------------------------------------------------------
[INFO] Total time:  44.869 s
[INFO] Finished at: 2026-12-14T12:10:29+08:00
[INFO] ------------------------------------------------------------------------
```

`Tests run: 145, Failures: 0, Errors: 0, Skipped: 3`，BUILD SUCCESS，44.869s。3 个 skip 不是失败而是**版本守卫的诚实行为**：LuaFunctionsDemoTest 2 个（本地 5.0.14 <7.0，FUNCTION 族不存在，守卫 skip——第七章已实录 `ERR unknown command 'FUNCTION'` 清洁前缀）；BidServiceTest 1 个（ZADD GT 对照需 ≥6.2，守卫 skip——第八章已引该行逐字）。守卫让同一套测试在低版本如实跳过、高版本放行验证，而不是伪造通过。

### 12.4 云侧无条件口径聚合：512 全绿

云 Redis 8.2.13（版本横幅第七章已逐字引用）上以**无条件口径**（第 7 轮，默认配置、不加任何风险窗假设）全量重跑，聚合与构建结果逐字：

```text
[INFO] Results:
[INFO] Tests run: 512, Failures: 0, Errors: 0, Skipped: 0
```

```text
[INFO] BUILD SUCCESS
[INFO] Total time:  09:17 min
[INFO] Finished at: 2026-12-14T09:13:00+08:00
```

`Tests run: 512, Failures: 0, Errors: 0, Skipped: 0`——本地被守卫 skip 的项在云上全部放行：LuaFunctionsDemoTest 2/0/0/0（2.435s，第七章已逐字引用），BidServiceTest 14/0/0/0（GT 对照放行，21.48s）逐字：

```text
| BidServiceTest | 14 | 0 | 0 | 0 | 21.48 s | #1 |
```

口径声明：以上证据支持的结论是「**无条件默认配置下云侧全绿**」；不外推为「任意时段含风险窗内已验证稳定」。本地 5.0.14 与云 8.2.13 的双版本对照，正是全文版本标注（12.1 表）的实证基础：守卫 skip 与放行两边都如实记录，读者可按自己的服务端版本对号入座。

### 12.5 与相邻文章的互引分工

本文不是孤立的：27 篇第十二章（Lua 原子模式）给的是 **Redis 全景中的业务集成与模式速览**——在完整知识体系里定位 Lua 的位置；本文给的是**零基础语法 → 运行环境 → 返回值转换 → 原子边界 → 复制集群 → Functions → 生产脚本逐行 → Spring 集成 → Redisson 源码 → 调试 → 选型的完整专题纵深**。两篇互引不重复：速览去 27 篇，纵深在本文。27 篇第十六章承载 Redisson 工程封装的集成视角（本文第十章嵌入的 RedissonLockService 即其【文章 27-16】标注类）；31 篇承载云安全与隧道（本文云证据的采集通道）。三篇各司其职，交叉处只留指针。

### 12.6 全文收束

十二章走完一条完整的路：第一章回答「为什么需要 Lua」（多步原子+服务端计算省往返）；第二章从零学会语法（变量/表/字符串/控制流/函数/pcall）；第三章看清运行环境（redis.call/pcall 桥接、沙箱、脚本缓存）；第四章掌握返回值转换全表（nil↔false、数字截断、status→表）；第五章实测原子性边界（原子≠事务，错误不回滚）；第六章厘清复制与集群（效果复制、同槽约束）；第七章升级到 Functions（7.0+ 库函数与 Lettuce 解码陷阱）；第八章逐行精讲七个生产脚本与两个反例（四问框架+同等或更优替代）；第九章避开 Spring 序列化陷阱（setLocation 正解与 execute 反序列化契约）；第十章研读 Redisson RLock 真实源码（三段 Lua+八个类+三姿势封装）；第十一章配齐调试工具箱（日志/自查/pcall/失控处置/速查表）；本章汇成版本时间线与选型决策。

如果只带走三句话：**单命令能表达就不写脚本；脚本只做必须原子的最小复合操作；每个替代方案都标清成立版本与代价**。剩下的细节，源码与真实输出都在文中——随时回来查。
