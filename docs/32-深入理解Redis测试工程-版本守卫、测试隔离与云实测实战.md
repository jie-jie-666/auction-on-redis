# 深入理解Redis测试工程——版本守卫、测试隔离与云实测实战

> **虚构声明**：本文全部业务代码、键名、接口与数据均属虚构演示域「落槌拍卖行」（gavel-auction），只用于讲解 Redis 测试工程方法，不对应任何真实产品、真实服务器或真实账号。文中口令一律占位（`<REDIS_DEMO_PASS>`、`CHANGE_ME`、`<你的服务器IP>`、`<你的用户名>`、`<你的私钥路径>`）；演示密码 `123456` 仅演示，绝不用于任何真实环境。源码与日志中的内部迭代编号、评审角色称谓已做中性化处理，工作区路径以 `<WORKSPACE>` 占位，脱敏口径在正文相应处披露。
>
> **技术基线**：JDK 21（Temurin 21.0.13.1+2）· Spring Boot 3.5.16 · Maven 3.9.9 · Lettuce 6.6.0.RELEASE（显式 RESP2，不发 HELLO）· Redisson 3.52.0 · Spring Session 3.5.7 · embedded-redis 1.4.4 · JUnit 5.12 · JaCoCo 0.8.13 · H2 2.3.x。本地测试进程跑在 Windows 22H2；云实测目标为 Redis 8.2.13（Linux）。完整版本矩阵与「执行版本 vs 特性适用版本」双标注见第二章。
>
> **诚实声明**：本文证据分两套口径，绝不混用——① 本地 default 轮：内嵌 Redis 5.0.14.1（Windows 二进制），512 tests / 0 failures / 0 errors / 37 skipped，JaCoCo 行覆盖 0.8172；② 云 external 轮：Redis 8.2.13 经 SSH 隧道，无条件口径第 7 轮 512 / 0 / 0 / 0，JaCoCo 行覆盖 0.940184。37 个版本守卫在本地 SKIP、在云全放行真跑，故云覆盖率更高。两项非阻塞保留（退出瞬时 1 个 TTL≈120s 的瞬态 latch 键自然归零、历史风险窗内未直接验证）在第七章如实披露，不美化。
>
> **系列分工**：通用测试金字塔、JUnit 5 / Mockito / 切片测试、Surefire-Failsafe 机制见 23 篇；Redis 服务器侧配置与危险命令治理见 27 篇；环境文件与占位符纪律见 30 篇；安全组与 SSH 隧道见 31 篇；Lua 专题见 29 篇；33 / 34 篇按编号互引。本文聚焦「测试工程」本身——版本守卫、测试隔离、多轮修复链、云实测与正确性保障，与上述各篇不重复。
>
> **本文讲什么**：九章——① 测试金字塔与分层（测的是什么功能）；② ★测试拓扑与全量版本矩阵；③ 测试基础设施（内嵌 Redis / 版本守卫 / 类级闸门 / 超时继承）；④ 测试隔离实战（H2 污染 / 键台账 / 限流 flaky / 退出钩子）；⑤ 多轮修复链实录（从 407 个 error 到双端全绿）；⑥ 测试版本一致性；⑦ 云实测（SSH 隧道 / db15 隔离 / 云安全卫生）；⑧ ★正确性保障与本地运行有效性；⑨ 质量门禁、反模式与自检清单（84 个【复杂】测试标注汇总）。

## 一、测试金字塔与分层：测的是什么功能

### 1.1 三层金字塔：单元 / 集成 / 冒烟

通用测试金字塔（单元→集成→端到端的比例与取舍）、JUnit 5 生命周期、Mockito 打桩、Spring 切片测试（`@WebMvcTest`/`@DataJpaTest`）以及 Surefire-Failsafe 的分工机制，已在 23 篇系统讲过，本文不重复。这里只交代落槌拍卖行（gavel-auction）这套测试**实际分成的三层**，以及每层「测的是什么」：

- **单元 / 镜像测试**：以生产服务类为被测对象，协作对象用 Mockito 打桩或用手写内存替身，逐分支验证单类逻辑。之所以叫「镜像」，是因为测试断言与生产实现逐条对齐——生产走哪条分支、测试就钉哪条分支的输入输出，连异常码值都不放过。
- **集成测试**：拉起**真实内嵌 redis-server 进程** + H2 内存库 + 完整 Spring 容器，验证跨组件契约（连接工厂装配、序列化往返、事务落槌的 DB+Redis 三产出、限流切面在真实 CGLIB 代理链上的织入）。这一层不 mock Redis——Redis 的语义（原子性、TTL、阻塞、跨版本命令差异）只有真进程才测得准。
- **冒烟测试**：把应用打成可执行 fat jar，`java -jar` **真启动**，用 HTTP 探针打端到端主链路（登录→详情→出价→排行），确认「装起来能跑、契约没破」。冒烟不追求分支覆盖，只追求「主链路活体可用」。

本地 default 轮（内嵌 Redis 5.0.14.1）的权威计数是：**115 个测试类、512 个 test、475 绿、0 failure、0 error、37 skipped**。其中 84 个类带【复杂】标注、31 个为简单类（84 + 31 = 115）。37 个 skip 全部是版本守卫在低版本内嵌实例上的**主动跳过**，不是失败——对账见第三章。

### 1.2 ★测的是什么功能：M1–M6 覆盖矩阵

这套测试不是「为覆盖率而写」，而是围绕六个功能模块（M1–M6）+ 横切契约 + 冒烟组织。每个模块测的是**真实 Redis 语义在该业务场景下的正确性**：

| 模块 | 功能域 | 代表测试类 | 核心验证要点 |
|---|---|---|---|
| **M1 缓存预热与一致性** | Cache-Aside、逻辑过期、防雪崩/穿透/击穿、缓存总开关 | LotCacheServiceTest、HotLotServiceTest、LotConsistencyServiceTest、RandomTtlAntiAvalancheTest、WarmupServiceTest、CategoryServiceTest、BigKeyDemoTest、RebuildEvolutionDemoTest、KeysBlockingDemoTest、ScanIteratorDemoTest、CacheSwitchNativeInterceptorDemoTest、RedisCacheUtilTest、RedisCacheSwitchOffTest | 三层防线逐层实证、异步重建编排、延迟双删时序、100 键 TTL 离散统计学断言、布隆位图同生命周期、五类键预热幂等+锁互斥、大 key 分片与 UNLINK/DEL 对照、互斥重建计数恒 1 |
| **M2 锁·限流·出价** | 分布式锁、五种限流路线、出价全链路、原子扣减 | SimpleRedisLockTest、RedissonLockServiceTest、ReadWriteLockCacheServiceTest、IdempotentTokenServiceTest、FixedWindowRateLimiterTest、SlidingWindowRateLimiterTest、TokenBucketRateLimiterTest、RedissonRateLimiterTest、RateLimitAspectTest、BidServiceTest、AtomicStockServiceTest、AuctionStartLatchServiceTest、PaddleSemaphoreServiceTest、DbCasStockDemoTest、FixedWindowBurstDemoTest、demo.lock 四类 | SET NX PX 原子加锁、看门狗 TTL 测量窗口、读写锁防击穿双重检查、Lua 校验即消费、8 线程并发锁串行化、20 线程 CyclicBarrier 超卖窗口、开拍闸门跨线程 Pub/Sub 唤醒、DB CAS 影响行数裁决 |
| **M3 场景·消息·数据结构** | Set/HLL/GEO/号段、Stream/延时队列/可靠队列/Pub-Sub、各版本新命令、乐观 CAS | TagServiceTest、UvServiceTest、VenueServiceTest、IdServiceTest、WatchlistServiceTest、DealStreamServiceTest、DelayQueueServiceTest、DelayTaskDispatcherTest、ReliableListQueueTest、BidBroadcastListenerTest、PipelineBatchServiceTest、RedissonDelayQueueServiceTest、BrpopTimeoutDemoTest、Redis60/62/70/74/80/82DemoTest、RMapCacheDemoTest、ShardedPubSubDemoTest、SnowflakeDemoTest、VectorSetDemoTest、WatchCasDemoTest、RuntimeErrorDemoTest、SyntaxErrorDemoTest、HammerFallServiceTest | 概率结构误差带断言、52 位 GEO 量化容差、消费组 PEL 确认认领、BRPOP 真阻塞测量、固定时钟确定性、跨版本命令守卫、WATCH 冲突注入、事务落槌三产出原子事实 |
| **M4 认证·会话·结算** | 发证销证、社交授权码、会话三键、拦截器门禁、结算幂等 | TokenAuthServiceTest、SocialLoginServiceTest、SessionUserServiceTest、TokenInterceptorTest、SettlementServiceTest、JdkSerializerKeyDemoTest、TokenCheckOnlyDemoTest、TokenNoLogoutDemoTest | 授权码一次性消费时序安全、TTL 测量学容忍窗口、会话固定防护、ThreadLocal 清理时序、supplyAsync 三源并行编排、支付幂等闭环、反例对照单一变量纪律 |
| **M5 Web 契约·持久化·冒烟** | 冻结 API 契约、JPA 仓库、序列化往返、元测试 | BidControllerTest、BidControllerRateLimitIntegrationTest、RankViewContractTest、SettlementControllerTest、UvControllerTest、VenueControllerTest、WatchlistControllerTest、LotControllerTest、七个 *RepositoryTest、H2SchemaSmokeTest、EntityJacksonRoundTripTest、RedisTemplateJacksonRoundTripTest、CommonInfrastructureTest、EmbeddedRedisStartupTest、VersionGuardTest、RedissonLockSmokeTest | Result 三字段壳、HTTP 恒 200、BigDecimal 精度陷阱、排行四字段、真实容器织入、H2 schema 冒烟、TypeHints/@class 指纹、内嵌启动与版本守卫「元测试」 |
| **M6 Lua** | 原子性边界、沙箱、类型映射、脚本缓存、Functions、集群同槽 | LuaAtomicityDemoTest、LuaSandboxDemoTest、LuaReturnConversionDemoTest、LuaScriptCacheDemoTest、LuaFunctionsDemoTest、LuaFunctionDemoTest、LuaClusterNotesDemoTest、RedisCallVsPcallDemoTest、LuaSpringSerializerTrapDemoTest、LuaControlFlowDemoTest、LuaSyntaxDemoTest、LuaTableDemoTest、LuaStringDemoTest、LuaDebugDemoTest、LuaPcallDemoTest、RedisScriptsTest | 原子执行≠回滚、四象限失败形态、Lua→RESP→Java 三层类型转换、SCRIPT FLUSH 类专属实例、FUNCTION 全局对象生命周期、集群同槽多键、call/pcall 错误传播、共享 COMPARE_AND_DEL 契约 |

**版本守卫的模块归属**：37 个 `@RequiresRedisVersion` 守卫按功能落在 M2×1（出价 ZADD GT 原生等价护栏）+ M3×34（数据结构/场景/消息的跨版本命令）+ M6×2（Lua Functions），合计 37。这条对账在第三章 37 skip 对账与第八章云守卫矩阵两处独立复核。

### 1.3 横切所有模块的契约

有些断言不属于任何单一模块，而是**横切全平台**的冻结契约，测试在多处重复钉死：

- **Result 壳**：所有 HTTP 响应体恰好 `{code, message, data}` 三字段，不多不少（冒烟探针 W1b/W2d/W6e 逐一核验字段集合）。
- **HTTP 恒 200**：业务错误（如未登录 401、限流 4290）走 `Result.code`，HTTP 状态码恒 200——这是平台级约定，无 token 出价探针 W4a/W4b/W4c 专门钉死「HTTP 200 但 code=401、data=null」。
- **键名单一来源**：全平台键前缀/通道名集中在 `RedisKeyConstants`（`gavel:*`），测试键统一加 `TEST_PREFIX = "gavel:test:"` + runId 命名空间，杜绝键名漂移与跨测试串扰（详见第四章）。
- **序列化契约**：`BigDecimal` 金额直达 Jackson 不得带浮点尾巴（排行 amount ≤2 位小数）；`GenericJackson2JsonRedisSerializer` 的 `@class` TypeHints 指纹是无类型往返的命门。
- **版本守卫**：`@RequiresRedisVersion` 把「特性适用版本」绑进测试，低版本主动 SKIP、高版本真跑（第三章）。

### 1.4 冒烟：真启动四探针

冒烟层把 fat jar（61,509,192 字节）真启动，内嵌 redis-server 落在随机端口（run5 为 59697），四探针打主链路：`POST /api/auth/login` 拿 token → `GET /api/lots/1` 详情（无 token 也放行、randomCode 为 null）→ `POST /api/lots/1/bids` 出价（currentPrice+1000）→ `GET /api/lots/1/rank` 排行（bidder_a 在榜、金额干净）。四探针的 HTTP body 逐字证据见第八章。冒烟还配套 W1–W8 动态接线核验（容器坐标真的接到了内嵌实例、Pub/Sub 有活订阅、延时队列冒烟期为空、退出残留为 0），同样在第八章展开。

### 1.5 为什么本地有 37 个 skip

本地 default 轮用内嵌 Redis 5.0.14.1（embedded-redis 1.4.4 的 Windows 二进制），而 37 个守卫测试要求 Redis ≥ 6.0/6.2/7.0/7.4/8.0/8.2。守卫求值发现实际版本低于门槛，**主动 SKIP 并给出原因**（`需要 Redis >= X，实际 5.0.14.1（127.0.0.1:59427），跳过`）。这不是测试缺陷，而是「一次只测一个版本」纪律的体现——同一套测试在云 8.2.13 上这 37 个全放行真跑。版本一致性纪律见第六章，37 skip 的逐条对账见第三章。

## 二、★测试拓扑与全量版本矩阵

> 本章是全文的「坐标系」：先把**测试跑在哪、用什么版本、怎么测**一次讲清，后面各章的守卫、隔离、修复链、云实测都挂在这套坐标上。关于拓扑与版本的疑问，整理成一问一答放在最前。

### 2.1 对话：测试到底跑在哪、用什么版本

> **问**：这套测试的 Redis 是本地装的，还是连云？项目、JVM、测试进程分别在哪？
> **答**：项目代码、JVM、mvn 测试进程**都在本地一台 Windows 22H2**。Redis 分两轮跑：**default 轮**在 JVM 内拉起内嵌 redis-server 5.0.14.1（随机端口，免安装免 Docker）；**external 轮**连云上 Redis 8.2.13，经 SSH 隧道把本机 `127.0.0.1:16379` 转发到云的 6379（云侧回环绑定）。H2 始终是**本地内存库**，不上云。
>
> **问**：Java 版本呢？系统默认 `java` 好像是 8。
> **答**：对，系统默认 `java` 是 JDK8，但测试用 **JDK21（Temurin 21.0.13.1+2）**，靠**会话级 `JAVA_HOME` 切换**，不改系统默认、不污染其他终端。下面 env-check 证据里 `JAVA_HOME(current)=…jdk8` 与 `jdk21 exists=True` 并存，正是这个意思。
>
> **问**：本地为什么有 37 个 skip？是测试没写完吗？
> **答**：不是。37 个是**版本守卫主动跳过**：它们的「特性适用版本」要求 Redis ≥ 6.0/6.2/7.0/7.4/8.0/8.2，而本地「执行版本」是内嵌 5.0.14.1，低于门槛就 SKIP 并写明原因。同一套测试在云 8.2.13 上这 37 个**全放行真跑**。这就是「执行版本 vs 特性适用版本」双标注的由来。
>
> **问**：Lettuce 6.6 默认不是 RESP3 吗？内嵌 5.0.14.1 连 HELLO 都没有，怎么握手？
> **答**：要区分两个 scope。**工程侧**显式定制 RESP2（`RedisConfig` 的协议定制器**不发 HELLO**），所以对着 5.0.14.1 也能正常跑；**Lettuce 库默认**确实会先试 RESP3 握手（`tryHandshakeResp3`）、失败再回退——但那是库的默认行为，不是本工程的实际线路。下面裸 RESP 探针实证：对 5.0.14.1 发 `HELLO 3`/`HELLO 2` 都回 `-ERR unknown command`，而工程靠显式 RESP2 绕开了这一步。

### 2.2 测试拓扑图

```text
[本地 Windows 22H2]  项目代码 + JVM(JDK21 会话级) + mvn 测试进程(Surefire fork)
   |
   +-- H2 内存库 (jdbc:h2:mem:gavel, MODE=MySQL, DB_CLOSE_DELAY=-1)  ← 两轮都在本地
   |
   +-- default 轮: EmbeddedRedisContextInitializer 动态接线
   |      └── 内嵌 redis-server 5.0.14.1 (随机端口, JVM 内拉起, 退出即销毁)
   |
   +-- external 轮: SPRING_PROFILES_ACTIVE=external
          └── Lettuce / Redisson → 127.0.0.1:16379
                 |
                 | SSH 隧道 (Node ssh2, MFA: publickey + password)
                 | 本机 16379 ──转发──> 云 6379 (云侧回环绑定)
                 v
          [云 Redis 8.2.13]  standalone, jemalloc 5.3.0, Ubuntu noble
          db15 + gavel:test:<runId>: 前缀隔离 (详见第七章)
```

要点：**受控变量是 Redis 版本与部署形态，不是「本地 vs 云」本身**。两轮共用同一套测试代码、同一份生产代码、同一个本地 H2；唯一切换的是 Redis 坐标（内嵌随机端口 / 隧道 16379）与 profile。SSH 隧道的建立、MFA、db15 隔离与云安全卫生在第七章展开；安全组与隧道通用原理见 31 篇。

### 2.3 全量版本矩阵（执行版本 vs 特性适用版本双标注）

| 组件 | 执行版本（本次实测） | 特性适用版本 / 约束 | 来源 |
|---|---|---|---|
| JDK | Temurin **21.0.13.1+2**（会话级切换，系统默认 java 为 JDK8） | Boot 3.5 最低 17，这里用 21 取虚拟线程/模式匹配 | env-check + pom `java.version` |
| Maven | **3.9.9** | — | env-check `mvn` 路径 |
| Spring Boot | **3.5.16** | parent BOM 仲裁数百依赖，子模块不写版本号防漂移 | pom parent |
| Lettuce | **6.6.0.RELEASE**（Boot BOM 仲裁） | 工程**显式 RESP2**：不发 HELLO，规避 5.0 无 HELLO | RedisConfig 协议定制器 |
| Redisson | **3.52.0**（捆绑 redisson-spring-data-35） | 须与 Spring Data Redis 3.5 线精确匹配，选错模块运行期 NoSuchMethodError | pom `redisson.version` |
| Spring Session | **3.5.7**（Boot BOM，indexed 仓库） | 会话落 Redis，namespace `gavel:session` | pom + yml |
| embedded-redis | **1.4.4** | 二进制矩阵：Win amd64=5.0.14.1 / Linux amd64=6.2.6-v5 / arm64=6.2.7 / 386=6.2.7 / Darwin amd64·arm64=6.2.6-v5 | pom + resp-probe |
| 内嵌 Redis（default 轮执行） | **5.0.14.1**（Windows amd64，1,856,000 B） | 37 守卫特性适用 ≥6.0~8.2 → 本地 SKIP | resp-probe `INFO server` |
| 云 Redis（external 轮执行） | **8.2.13**（standalone，jemalloc 5.3.0，Linux） | 37 守卫全放行真跑 | 云版本横幅 |
| H2 | **2.3.x**（Boot BOM，MySQL 兼容模式） | `DB_CLOSE_DELAY=-1` 共享内存库（跨类污染源，第四章） | pom + yml |
| JUnit | **5.12**（Boot BOM） | — | pom starter-test |
| Mockito / AssertJ | Boot BOM 仲裁 | Mockito 以**静态 agent** 加载（JDK21+ 警告动态自附着） | pom `argLine` |
| JaCoCo | **0.8.13**（构建号 0.8.13.202504020838） | 行覆盖门禁 BUNDLE LINE ≥ **0.80** | pom + 报告 footer |
| OS（本地） | **Windows 22H2** | 默认 GBK → 三个 encoding 参数统一 UTF-8 | env-check |
| OS（云） | **Ubuntu noble**（内核 6.8.0-147-generic x86_64） | — | 云版本横幅 |

**双标注为什么重要**：「执行版本」是这次真跑出来的版本，「特性适用版本」是某个命令/语义**从哪个版本起才有**。守卫注解绑的是后者。几个容易记错的精确边界（与 27/29 篇口径一致）：

- `HSETEX` / `HGETEX` / `HGETDEL`（Hash 字段级 TTL 命令族）适用 **8.0.0**，不是 7.4——7.4 只有 `HEXPIRE` 系列字段过期，命令族不同。
- Lua `print` 移除适用 **7.0**（redis#10651）；只读脚本（`FCALL_RO`/`EVAL_RO`）禁 `PFCOUNT`/`PUBLISH`/`SPUBLISH` 适用 **7.0.1**（redis#10744）。
- 这些边界若记错，守卫门槛就会设错版本，导致「该跳没跳」或「该放没放」。第三章的 `RedisVersionCondition` 用分段数值比较正是为了把这类边界钉准。

### 2.4 怎么测：mvn verify + 四探针 + 动态接线 + 守卫 + 隔离

一条 `mvn verify` 串起整套质量关卡：**Surefire** 跑 `*Test`（单元/集成）、**Failsafe** 跑 `*IT`（集成，失败不立刻中断、走完清理再到 verify 汇总）、**JaCoCo** prepare-agent 插桩 → report 出报告 → check 判门禁。任何一环失败构建即失败。构建声明是这套关卡的单一入口，整文件如下（注释里的内部编号已中性化为「迭代/评审」，代码逐字）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <!-- ============================================================
         gavel-auction：落槌拍卖行在线竞拍（虚构场景，与任何真实业务无关）
         【文章 27-18】构建声明：本文件是整套质量关卡的入口。
         - parent 继承 spring-boot-starter-parent：统一管理数百个依赖版本
           （BOM 机制），子模块声明依赖时不写版本号，避免版本漂移。
         - Surefire 跑单元测试（*Test）、Failsafe 跑集成测试（*IT）、
           JaCoCo 统计覆盖率并执行质量门禁，任何一环失败构建即失败。
         ============================================================ -->
    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>3.5.16</version>
        <relativePath/>
    </parent>

    <groupId>com.example.gavel</groupId>
    <artifactId>gavel-auction</artifactId>
    <version>1.0.0</version>
    <name>gavel-auction</name>
    <description>落槌拍卖行在线竞拍：Redis 全景实战（缓存/锁/数据结构/消息/会话/异步编排）</description>

    <properties>
        <!-- 【文章 27-18】JDK 21：Boot 3.5 的最低要求是 17，这里用 21
             以获得虚拟线程、模式匹配等现代语法支持 -->
        <java.version>21</java.version>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
        <project.reporting.outputEncoding>UTF-8</project.reporting.outputEncoding>
        <!-- 【文章 27-18】覆盖率门禁阈值抽成属性：默认 0.80（行覆盖率不低于 80%）；
             命令行 -Dcoverage.line.minimum=0.99 可临时抬高阈值，
             用来验证"门禁真的会拦下不达标的构建" -->
        <coverage.line.minimum>0.80</coverage.line.minimum>
        <!-- 【文章 27-16】Redisson 版本：3.52.0 捆绑 redisson-spring-data-35，
             与 Spring Boot 3.5.x 的 Spring Data Redis 3.5 线精确匹配。
             Redisson 官方按 Spring Data 版本分模块（-33/-34/-35...），
             选错模块会在运行期抛 NoSuchMethodError，这里锁定 3.52.0 -->
        <redisson.version>3.52.0</redisson.version>
        <!-- 【文章 27-16】embedded-redis：测试期在 JVM 内拉起真实 redis-server
             二进制（Windows 内置 5.0.14），免安装、免 Docker -->
        <embedded-redis.version>1.4.4</embedded-redis.version>
    </properties>

    <dependencies>
        <!-- 【文章 27-16】Web 层：内嵌 Tomcat + Spring MVC，提供 REST 接口。
             没有它应用只能跑命令行逻辑，无法承接 HTTP 请求 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-web</artifactId>
        </dependency>
        <!-- 【文章 27-16】数据访问层：JdbcTemplate + DataSource 事务管理。
             拍品/出价/订单的持久化底座，也是 @Transactional 的支撑 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-jdbc</artifactId>
        </dependency>
        <!-- 【文章 27-16】Redis 主力 starter：自动装配 Lettuce 连接工厂 +
             RedisTemplate/StringRedisTemplate。注意 Redisson starter 内部
             排除了 lettuce-core，这里显式声明保证 Lettuce 仍在类路径，
             双客户端（Lettuce 模板 + Redisson 分布式对象）共存 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-data-redis</artifactId>
        </dependency>
        <!-- 【文章 27-16】参数校验：@Valid/@NotBlank 等 Bean Validation 注解的
             运行时实现（Hibernate Validator）。缺了它注解只是摆设不生效 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-validation</artifactId>
        </dependency>
        <!-- 【文章 27-16】AOP starter：@Aspect/@Around 注解式切面需要 aspectjweaver
             （starter-aop 带入 spring-aop + aspectjweaver，版本走 parent BOM 不写死）。
             仅 spring-aop 时只能用原生 MethodInterceptor+Advisor 等效写法——
             两条路线等价（同为运行期动态代理织入），本工程生产用注解式、
             演示层保留原生对照。背景：M1 实测冻结 pom 缺 aspectjweaver
             导致 @Aspect 无法编译，评审裁定最小解冻补入本依赖 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-aop</artifactId>
        </dependency>
        <!-- 【文章 27-18】运维端点：/actuator/health 健康检查，
             部署脚本与负载均衡靠它判断进程存活 -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-actuator</artifactId>
        </dependency>
        <!-- 【文章 27-16】Spring Session + Redis：把 HttpSession 从单机内存
             挪到 Redis，多实例部署时登录态共享；配合 namespace 隔离键空间 -->
        <dependency>
            <groupId>org.springframework.session</groupId>
            <artifactId>spring-session-data-redis</artifactId>
        </dependency>
        <!-- 【文章 27-16】 commons-pool2：Lettuce 连接池的底层实现。
             application.yml 配了 lettuce.pool 就必须有这个 jar，
             否则池配置静默失效（每次操作新建连接，性能骤降） -->
        <dependency>
            <groupId>org.apache.commons</groupId>
            <artifactId>commons-pool2</artifactId>
        </dependency>
        <!-- 【文章 27-16】spring-security-crypto：只要 BCryptPasswordEncoder
             这一个类，不引入整套 Spring Security 过滤器链。
             版本走 Boot BOM 仲裁，与框架其余部分保持一致 -->
        <dependency>
            <groupId>org.springframework.security</groupId>
            <artifactId>spring-security-crypto</artifactId>
        </dependency>
        <!-- 【文章 27-16】Redisson starter：分布式锁/限流器/信号量/延时队列等
             高级分布式对象。自动装配读取 spring.data.redis.* 属性，
             并以 RedissonConnectionFactory 接管 Spring Data Redis 连接 -->
        <dependency>
            <groupId>org.redisson</groupId>
            <artifactId>redisson-spring-boot-starter</artifactId>
            <version>${redisson.version}</version>
        </dependency>
        <!-- 【文章 27-18】H2 内存数据库（MySQL 兼容模式）：开发与测试免安装。
             runtime 作用域 = 编译主代码不需要它，运行时才加载驱动 -->
        <dependency>
            <groupId>com.h2database</groupId>
            <artifactId>h2</artifactId>
            <scope>runtime</scope>
        </dependency>
        <!-- 【文章 27-18】MySQL 驱动：生产 profile 使用；同样 runtime 作用域 -->
        <dependency>
            <groupId>com.mysql</groupId>
            <artifactId>mysql-connector-j</artifactId>
            <scope>runtime</scope>
        </dependency>
        <!-- 【文章 27-18】测试套餐：JUnit 5 + Mockito + AssertJ + Spring Test -->
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-test</artifactId>
            <scope>test</scope>
        </dependency>
        <!-- 【文章 27-16】embedded-redis：测试期真实 redis-server 进程。
             必须排除它传递的 jedis 3.8.0：Boot BOM 管理的 jedis 是 5.x 线，
             两条 jedis 同时在类路径会造成版本仲裁混乱与 API 不兼容 -->
        <dependency>
            <groupId>com.github.codemonstur</groupId>
            <artifactId>embedded-redis</artifactId>
            <version>${embedded-redis.version}</version>
            <scope>test</scope>
            <exclusions>
                <exclusion>
                    <groupId>redis.clients</groupId>
                    <artifactId>jedis</artifactId>
                </exclusion>
            </exclusions>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <!-- 【文章 27-18】dependency:properties：把每个依赖的本地仓库路径
                 暴露为 ${groupId:artifactId:type} 属性（initialize 阶段）。
                 用途：下方 Surefire/Failsafe 的 -javaagent:${org.mockito:mockito-core:jar}
                 需要真实 jar 路径——不跑这个目标属性不会被解析，
                 fork JVM 直接报 Error opening zip file（实测踩坑） -->
            <plugin>
                <groupId>org.apache.maven.plugins</groupId>
                <artifactId>maven-dependency-plugin</artifactId>
                <executions>
                    <execution>
                        <id>expose-dependency-paths</id>
                        <phase>initialize</phase>
                        <goals>
                            <goal>properties</goal>
                        </goals>
                    </execution>
                </executions>
            </plugin>
            <!-- 【文章 27-18】Surefire：绑定 test 阶段，跑单元测试（*Test）。
                 版本由 Boot 父 POM 统一管理，这里只声明命名规则：
                 只把 *Test 当作单元测试，*IT 留给 Failsafe -->
            <plugin>
                <groupId>org.apache.maven.plugins</groupId>
                <artifactId>maven-surefire-plugin</artifactId>
                <configuration>
                    <includes>
                        <include>**/*Test.java</include>
                    </includes>
                    <!-- @{argLine} 晚绑定接住 JaCoCo 注入的探针参数（${argLine}
                         是早绑定，在 JaCoCo 设置属性前就固化会丢探针）；
                         -javaagent:mockito-core 把 Mockito 以静态 agent 加载：
                         JDK 21+ 警告动态自附着、未来 JDK 将默认禁止，
                         路径用 Boot 父 POM 的依赖属性定位本地仓库 jar；
                         -Xmx512m 给测试 fork 限堆，防低内存机器 malloc 失败；
                         三个 encoding 参数统一 UTF-8：Windows 默认 GBK，
                         不显式指定会导致中文断言消息与日志乱码 -->
                    <argLine>@{argLine} -javaagent:${org.mockito:mockito-core:jar} -Xmx512m -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8</argLine>
                </configuration>
            </plugin>
            <!-- 【文章 27-18】Failsafe：绑定 integration-test / verify 阶段，
                 跑集成测试（*IT）。与 Surefire 的关键区别：测试失败不立刻中断
                 构建，先走完 post-integration-test（给清理资源的机会），
                 到 verify 阶段才汇总判定失败 -->
            <plugin>
                <groupId>org.apache.maven.plugins</groupId>
                <artifactId>maven-failsafe-plugin</artifactId>
                <configuration>
                    <includes>
                        <include>**/*IT.java</include>
                    </includes>
                    <!-- 与 Surefire 同理：接住探针参数、Mockito 静态 agent、限堆、统一 UTF-8 -->
                    <argLine>@{argLine} -javaagent:${org.mockito:mockito-core:jar} -Xmx512m -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8</argLine>
                </configuration>
                <executions>
                    <execution>
                        <goals>
                            <goal>integration-test</goal>
                            <goal>verify</goal>
                        </goals>
                    </execution>
                </executions>
            </plugin>
            <!-- 【文章 27-18】JaCoCo：覆盖率统计 + 质量门禁。
                 prepare-agent 在测试 JVM 启动前注入探针（字节码插桩），
                 report 汇总生成人类可读报告，check 按阈值判定通过/失败 -->
            <plugin>
                <groupId>org.jacoco</groupId>
                <artifactId>jacoco-maven-plugin</artifactId>
                <version>0.8.13</version>
                <configuration>
                    <excludes>
                        <!-- 启动类只有 main 方法，集成测试已覆盖其装配职责，
                             不计入覆盖率统计，避免无意义的数字游戏 -->
                        <exclude>com/example/gavel/GavelAuctionApplication.class</exclude>
                    </excludes>
                </configuration>
                <executions>
                    <execution>
                        <id>prepare-agent</id>
                        <goals>
                            <goal>prepare-agent</goal>
                        </goals>
                    </execution>
                    <execution>
                        <id>report</id>
                        <phase>verify</phase>
                        <goals>
                            <goal>report</goal>
                        </goals>
                    </execution>
                    <execution>
                        <id>coverage-gate</id>
                        <phase>verify</phase>
                        <goals>
                            <goal>check</goal>
                        </goals>
                        <configuration>
                            <rules>
                                <rule>
                                    <element>BUNDLE</element>
                                    <limits>
                                        <limit>
                                            <counter>LINE</counter>
                                            <value>COVEREDRATIO</value>
                                            <minimum>${coverage.line.minimum}</minimum>
                                        </limit>
                                    </limits>
                                </rule>
                            </rules>
                        </configuration>
                    </execution>
                </executions>
            </plugin>
            <!-- 【文章 27-18】repackage：把业务类 + 全部依赖打进可执行 fat jar，
                 部署侧 java -jar 一条命令即可运行 -->
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

几个易踩的构建细节都在 pom 注释里钉死了：`@{argLine}` **晚绑定**接住 JaCoCo 探针（`${argLine}` 早绑定会丢探针）；`-javaagent:${org.mockito:mockito-core:jar}` 需要 `dependency:properties` 在 initialize 阶段先把依赖路径暴露成属性，否则 fork JVM 报 `Error opening zip file`；三个 `-D*.encoding=UTF-8` 治 Windows GBK 乱码；embedded-redis 必须排除传递的 jedis 3.8.0（与 Boot BOM 的 jedis 5.x 冲突）。

默认配置（本地开发 / 自动化测试）整文件如下——注意 Redis 默认指向本机 6379，**测试侧由 Initializer 动态覆盖 host/port 到内嵌随机端口，本文件无需为测试改动**：

```yaml
# ============================================================
# 【文章 27-16】gavel-auction 默认配置（本地开发 / 自动化测试）
# 数据库走 H2 内存库（MySQL 兼容模式），Redis 默认指向本机 6379；
# 测试侧由 EmbeddedRedisContextInitializer 动态覆盖 host/port 到
# 随机端口的内嵌 redis-server，本文件无需为测试改动。
# ============================================================
spring:
  application:
    # 应用名：进入日志 MDC 与 actuator info，多服务排查时标识来源
    name: gavel-auction

  datasource:
    # 【文章 27-16】H2 内存库 + MySQL 兼容模式：
    # MODE=MySQL 让 AUTO_INCREMENT/反引号等 MySQL 语法可用，
    # DB_CLOSE_DELAY=-1 防止最后一个连接关闭即清库（连接池切换瞬间会丢数据），
    # DATABASE_TO_LOWER=TRUE 表名统一小写，与 MySQL 大小写习惯对齐
    url: jdbc:h2:mem:gavel;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE
    username: sa
    password: ""
    driver-class-name: org.h2.Driver

  sql:
    init:
      # 【文章 27-16】启动即建表 + 灌种子数据：schema 与 data 分离，
      # encoding 必须显式 UTF-8——Windows 默认 GBK，不指定则中文种子数据乱码
      schema-locations: classpath:schema.sql
      data-locations: classpath:data.sql
      encoding: UTF-8

  data:
    redis:
      host: localhost
      port: 6379
      database: 0
      # 命令超时：超过 5s 未响应即抛异常，防止慢命令拖死调用线程
      timeout: 5s
      lettuce:
        # 【文章 27-16】Lettuce 连接池。两个易错点：
        # 1) 池实现依赖 commons-pool2，pom 缺 jar 则本节配置静默失效；
        # 2) 客户端是 Lettuce 就必须配 lettuce.pool——配成 jedis.pool
        #    属无效配置反例：属性绑定不到任何客户端，池参数全部落空。
        pool:
          max-active: 8
          max-idle: 8
          min-idle: 0
          # -1ms = 借连接无限等待；生产可按延迟预算改为有限值快速失败
          max-wait: -1ms

  session:
    # 【文章 27-16】Spring Session 落 Redis：多实例共享登录态。
    # namespace 与 RedisKeyConstants.SESSION_NAMESPACE 保持一致，
    # 键形如 gavel:session:sessions:<id>，与其他业务键天然隔离
    redis:
      namespace: gavel:session
    timeout: 30m

server:
  port: 8080

management:
  endpoints:
    web:
      exposure:
        # 【文章 27-18】只暴露 health/info：env/beans 等端点会泄漏配置细节，
        # 生产最小暴露面原则，其余端点按需再开
        include: health,info

logging:
  level:
    com.example.gavel: INFO
```

`mvn verify` 之外，还有一条**真启动冒烟流水线**（pipeline）：打 fat jar → `java -jar` 真启动 → 四探针打主链路 → W1–W8 动态接线核验 → 退出清残留。流水线三步控制台与四探针 body 逐字证据见第八章。本地与云两轮的命令（会话级切 JDK21 + UTF-8）：

```powershell
# 本地 default 轮（内嵌 5.0.14.1）
$env:JAVA_HOME = "D:\software\jdk21"      # 会话级切换，不改系统默认 JDK8
$env:MAVEN_OPTS = "-Dfile.encoding=UTF-8"
mvn -B -ntp verify

# 云 external 轮（隧道 16379 → 云 8.2.13，db15 隔离）
$env:JAVA_HOME = "D:\software\jdk21"
$env:REDIS_HOST = "127.0.0.1"; $env:REDIS_PORT = "16379"; $env:REDIS_DATABASE = "15"
$env:REDIS_PASSWORD = "<REDIS_DEMO_PASS>"  # 占位；真实口令仅运行时读，绝不落盘
$env:SPRING_PROFILES_ACTIVE = "external"
mvn -B -ntp verify -Dspring.profiles.active=external
```

「动态接线 + 守卫 + 隔离」三件套是这套测试能**同一套代码跑两个版本**的关键：Initializer 把容器坐标接到内嵌实例（第三章）、`@RequiresRedisVersion` 按版本放行/跳过（第三章）、键台账与独占基址段保证跨类不串扰（第四章）。

### 2.5 环境自检与 JDK 会话级切换

测试前先做环境自检（**只记变量名与存在性，敏感值绝不落盘**）。下面这份自检实证了「系统默认 java 是 JDK8、JDK21 另在、16379/6379/8080 无监听、node 进程为 0」的干净起跑态：

```text
=== ENV CHECK (names only, values never logged) ===
time: 2026-12-14 02:36:27
ENV AICODING_GPU_DISABLED_BY_USER present=True
ENV ALLUSERSPROFILE present=True
ENV FPS_BROWSER_USER_PROFILE_STRING present=True
ENV LOGONSERVER present=True
ENV NODE_HOME present=True
ENV USERDOMAIN present=True
ENV USERDOMAIN_ROAMINGPROFILE present=True
ENV USERNAME present=True
ENV USERPROFILE present=True
=== JAVA / MAVEN ===
JAVA_HOME(current)=D:\software\jdk8
jdk21 exists=True
mvn=D:\software\maven\bin\mvn.cmd
node=D:\software\nodejs\node.exe
bash=NOT FOUND
ssh=C:\Windows\System32\OpenSSH\ssh.exe
=== LISTENERS 16379/6379/8080 ===
no listeners on 16379/6379/8080
=== node processes ===
node process count=0
```

`JAVA_HOME(current)=D:\software\jdk8` 与 `jdk21 exists=True` 并存，说明 JDK21 是**会话级**启用（测试脚本里临时设 `JAVA_HOME`），系统默认仍是 8。`bash=NOT FOUND` 也解释了为什么所有自动化脚本走 PowerShell 5.1（禁 `&&`、禁 `*>` 重定向，用 `;` 分隔）。环境文件与占位符的通用纪律见 30 篇。

### 2.6 内嵌二进制矩阵与裸 RESP 探针

embedded-redis 1.4.4 的 jar 里**按平台内置了多个 redis-server 二进制**，这就是「同一套测试在不同 OS 上执行版本不同」的根源。下面探针先列二进制清单，再对 Windows 内嵌实例发**裸 RESP** 命令，实证 5.0.14.1 连 HELLO 都没有：

```text
=== POINT 1: embedded-redis 1.4.4 jar binary inventory ===
jar=C:\Users\<USER>\.m2\repository\com\github\codemonstur\embedded-redis\1.4.4\embedded-redis-1.4.4.jar exists=True
ENTRY redis-server-5.0.14.1-windows-amd64.exe  bytes=1856000
ENTRY redis-server-6.2.6-v5-darwin-amd64  bytes=5635808
ENTRY redis-server-6.2.6-v5-darwin-arm64  bytes=1829888
ENTRY redis-server-6.2.6-v5-linux-amd64  bytes=9701528
ENTRY redis-server-6.2.7-linux-386  bytes=4238724
ENTRY redis-server-6.2.7-linux-arm64  bytes=3547712
EXTRACTED redis-server-5.0.14.1-windows-amd64.exe -> <WORKSPACE>\tmp\resp-probe\redis-server.exe
=== POINT 2: raw RESP inline probes vs embedded Windows 5.0.14.1 ===
port=64392
READY=True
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
os:Windows  
arch_bits:64
process_id:12172
tcp_port:64392
executable:<WORKSPACE>\tmp\resp-probe\redis-server.exe<<<
CLEANUP proc-exited=True temp-removed=True
RESIDUAL redis-server count=0
```

读这份探针要抓三点：① 二进制矩阵——Windows amd64 是 **5.0.14.1**（1,856,000 B），Linux amd64 是 **6.2.6-v5**（9,701,528 B），Linux arm64/386 是 **6.2.7**，Darwin 是 6.2.6-v5。**所以「本地内嵌版本」取决于 OS**：Windows 本地跑只能到 5.0.14.1，Linux CI 上内嵌会到 6.2.x，守卫 skip 数随之变化（第三章给出 Linux CI 的预期 skip 推断）。② `HELLO 3` 与 `HELLO 2` 都回 `-ERR unknown command`——5.0 根本没有 HELLO（HELLO 是 6.0 引入）。③ `INFO server` 回 `redis_version:5.0.14.1`、`os:Windows`、`arch_bits:64`，坐实执行版本。工程显式 RESP2 不发 HELLO，正是为了在这种低版本内嵌实例上也能正常握手；定向 RESP2 回归 7/7 绿的证据见第六章。

## 三、测试基础设施：内嵌 Redis、版本守卫与类级闸门（37 skip 对账）

第二章交代了「跑在哪、用什么版本」，本章拆解**让同一套测试在两个版本上都「说真话」的设施本身**。落槌拍卖行（gavel-auction）的测试设施集中在 `support` 包，共 15 个类：本章展开其中 11 个（内嵌实例 / 裸 RESP 客户端 / 坐标解析 / 容器接线 / 基类契约 / 纯 JUnit 扩展 / 强制内嵌 / 守卫注解 / 守卫求值 / 类级闸门 / external 守卫），另外 4 个各司其职——键台账 `TestKeyLedger` 与清场 `TestKeyCleanup` 在第四章、退出钩子 `ExternalResidualCleanup` 在第七章、RTT 探针 `RttProbe` 在第八章。以下 support 源码均为**注释级脱敏副本**：内部迭代编号已中性化（「迭代NN」），代码逐字未动；日志首行内部标识去除、工作区路径以 `<WORKSPACE>` 占位，后文不再重复说明。

### 3.1 设施总览：两条接入路径 + 一份坐标契约

测试要连真实 Redis，但**不是每个测试都需要 Spring 容器**。设施按两条路径组织：

```text
路径A（Spring 容器测试，95 个具体子类）
  extends AbstractEmbeddedRedisTest（基类四注解）
    └── EmbeddedRedisContextInitializer（容器 refresh 前回调）
          ├── default 轮: JVM 级共享内嵌单例（volatile+双检+shutdown 钩子）
          │     坐标 → TestPropertyValues（Environment 最高优先级）+ 系统属性
          └── external 轮: 不起内嵌、不碰 Environment
                云坐标 → 只写系统属性（db15），yml/env 自然生效

路径B（纯 JUnit 测试，协议级/工具级/元测试）
  @ExtendWith(EmbeddedRedisExtension.class)（双模式路由）
    ├── default 轮: 本类专属内嵌实例（随机端口，类间隔离）
    └── external 轮: 不起内嵌，发布云坐标系统属性
  @ExtendWith(PinnedEmbeddedRedisExtension.class)（强制内嵌，覆写路由恒 false）

容器外工具（版本守卫/键清理/退出钩子）
  统一经 RedisCoordinates 取址：系统属性 → 环境变量 → 本地缺省
```

两条路径殊途同归：**容器内客户端（Lettuce/Redisson 自动装配）与容器外工具（守卫/清理）必须拿到同一份坐标**，否则「版本探内嵌、业务写云端」，守卫结论与实测对象分家。H2 侧没有这么多机关：`schema.sql`/`data.sql` 建表灌数、MySQL 兼容模式、`DB_CLOSE_DELAY=-1` 让内存库跨连接存活——但「共享」正是第四章跨类污染的根源，此处先按下不表。

为什么路径A用**共享单例**而路径B用**类专属实例**？路径A的 Spring 上下文本身被缓存复用（相同配置的测试类共享同一个容器），内嵌实例跟着共享才能摊薄进程起停成本——Windows 上进程创建昂贵，端口反复占用还易闪断；路径B没有上下文缓存，每类起一个专属实例反而最干净：类间零共享、零串扰，AfterAll 停实例即彻底还原。共享实例意味着**键空间共享**，所以路径A配套铁律：测试键一律 `RedisKeyConstants.TEST_PREFIX`（`gavel:test:`）+ runId 命名空间，**禁止 FLUSHDB**（第四章展开）。

### 3.2 内嵌实例生命周期：三防御 + 裸 RESP 听诊器

`EmbeddedRedisServer` 把 embedded-redis 1.4.4 包成 `AutoCloseable` 工具。API 已解包 jar 核实（非凭记忆）：codemonstur 分支入口是 `RedisServer.newRedisServer()` 返回 `RedisServerBuilder`，可执行文件接口叫 `ExecutableProvider`（旧 kstyrc 分支的 `RedisExecProvider` 不存在）。三个关键防御全部来自真实踩坑：

1. **随机空闲端口**：`ServerSocket(0)` 让 OS 分配后立即释放，多类/多模块并行不撞端口。「释放→被抢」存在极小竞态窗口，测试场景可接受——真撞上时 start 失败并暴露端口号，重跑即可。
2. **bind 127.0.0.1**：只绑回环。绑 `0.0.0.0` 会触发 Windows 防火墙「允许访问网络」对话框，无人值守的 CI 上直接卡死。
3. **就绪等待**：`start()` 返回不等于可服务。每 100ms 用裸 Socket 发 PING，直到 PONG 或 20s 超时，杜绝「连接拒绝」型闪断失败；超时异常带上端口号，直接定位是哪个实例没起来。

另有 `maxmemory 128mb` 防测试机内存被吃满、`onShutdownForceStop(true)` 在优雅 SHUTDOWN 失败时强杀子进程（Windows 偶发进程残留占端口）、`synchronized` 幂等 start/stop。整文件如下：

```java
package com.example.gavel.support;

import redis.embedded.RedisServer;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;

/**
 * 【文章 27-16】内嵌 Redis 服务器工具：测试期在 JVM 旁拉起真实 redis-server 进程。
 *
 * <p>业务作用：让全部 Redis 测试免安装、免 Docker、免外网——
 * embedded-redis 1.4.4 的 jar 内置各平台二进制（Windows amd64 为
 * redis-server 5.0.14.1），解压到临时目录后以子进程方式启动。
 * 测试跑的是真实服务端而非模拟桩，命令语义/过期/持久化行为与生产一致。
 *
 * <p>真实 API 说明（已解包 jar 核实，非凭记忆）：codemonstur 分支的入口是
 * {@code RedisServer.newRedisServer()} 返回 {@code redis.embedded.core.RedisServerBuilder}，
 * 支持 port/bind/setting/executableProvider/onShutdownForceStop；
 * 可执行文件接口叫 ExecutableProvider（旧 kstyrc 分支的 RedisExecProvider 不存在）。
 *
 * <p>三个关键防御：
 * <ol>
 *   <li>随机空闲端口：ServerSocket(0) 让 OS 分配，多测试类/多模块并行不撞端口；</li>
 *   <li>bind 127.0.0.1：只绑回环，Windows 防火墙不会弹"允许访问网络"对话框
 *       （绑 0.0.0.0 会弹，无人值守的 CI 上直接卡死）；</li>
 *   <li>就绪等待：start() 返回不等于可服务，用裸 Socket PING 轮询到 PONG
 *       才放行，杜绝"连接拒绝"型闪断失败。</li>
 * </ol>
 */
public final class EmbeddedRedisServer implements AutoCloseable {

    /** 回环地址：与 bind 配置一致，测试连接一律用它 */
    public static final String HOST = "127.0.0.1";

    private final RedisServer server;
    private final int port;
    private boolean started;

    /**
     * 【文章 27-16】默认构造：随机空闲端口。绝大多数测试用这个。
     */
    public EmbeddedRedisServer() throws IOException {
        this(findFreePort());
    }

    /**
     * 【文章 27-16】指定端口构造：需要固定坐标复现问题时使用。
     * setting 以"键 值"整串传入（builder 原样拼进命令行）；
     * maxmemory 128mb 给内嵌实例限内存，防止测试机被吃满；
     * onShutdownForceStop(true)：优雅 SHUTDOWN 失败时强杀子进程，
     * 避免 Windows 上偶发的进程残留占用端口。
     */
    public EmbeddedRedisServer(int port) throws IOException {
        this.port = port;
        this.server = RedisServer.newRedisServer()
                .port(port)
                .bind(HOST)
                .setting("maxmemory 128mb")
                .onShutdownForceStop(true)
                .build();
    }

    /**
     * 【文章 27-16】启动并等待就绪。synchronized 防重复 start；
     * 就绪判定是裸协议 PING→PONG（不依赖任何客户端库的握手逻辑）。
     */
    public synchronized void start() throws IOException {
        if (started) {
            return;
        }
        server.start();
        awaitReady(Duration.ofSeconds(20));
        started = true;
    }

    /**
     * 【文章 27-16】停止子进程。stop 内部走 SHUTDOWN，失败时
     * onShutdownForceStop 兜底强杀；幂等——未启动或已停止时直接返回。
     */
    public synchronized void stop() {
        if (!started) {
            return;
        }
        try {
            server.stop();
        } catch (IOException e) {
            throw new IllegalStateException("内嵌 Redis 停止失败", e);
        } finally {
            started = false;
        }
    }

    /** 【文章 27-16】实际监听端口：注入 spring.data.redis.port 用 */
    public int getPort() {
        return port;
    }

    /** 【文章 27-16】AutoCloseable 适配：try-with-resources 场景自动 stop */
    @Override
    public void close() {
        stop();
    }

    /**
     * 【文章 27-16】探测空闲端口：ServerSocket(0) 由 OS 分配后立即释放。
     * 存在极小的"释放→被抢"竞态窗口，测试场景可接受；真撞上时
     * start 会失败并暴露端口号，重跑即可。
     */
    public static int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
    }

    /**
     * 【文章 27-16】就绪轮询：每 100ms 试一次 PING，直到 PONG 或超时。
     * 连接失败/读失败都视为"还没就绪"继续等；超时抛异常并带上端口号，
     * 让失败信息可直接定位是哪个实例没起来。
     */
    private void awaitReady(Duration timeout) throws IOException {
        Instant deadline = Instant.now().plus(timeout);
        IOException last = null;
        while (Instant.now().isBefore(deadline)) {
            try (RespClient client = new RespClient(HOST, port, null, 0)) {
                if ("PONG".equals(client.ping())) {
                    return;
                }
            } catch (IOException e) {
                last = e;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("等待内嵌 Redis 就绪时被中断", e);
            }
        }
        throw new IOException("内嵌 Redis 在 " + timeout.toSeconds()
                + "s 内未就绪（端口 " + port + "）", last);
    }
}
```

就绪探测用的 `RespClient` 是设施的「听诊器」：**裸 Socket 直连，不依赖任何客户端库**。为什么不用 Lettuce/Jedis？守卫与清理发生在 Spring 容器之外（甚至容器启动之前），裸协议零依赖、行为完全可控，还能逐字节展示 RESP 报文。实现要点：连接超时 2s（守卫场景快速失败）、读超时 5s（防半开连接永久阻塞）；password 空白跳过 AUTH、database 为 0 跳过 SELECT；请求统一「数组 of 批量字符串」，**`$` 后是 UTF-8 字节数不是字符数**（中文键名必踩的点）；回复按首字节分派（`+`简单串/`-`错误/`:`整数/`$`批量串/`*`数组），错误回复直接抛 IOException——测试工具场景下命令失败就该立刻暴露，而不是把错误串当正常值往下传。整文件：

```java
package com.example.gavel.support;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 【文章 27-16】最小 RESP 协议客户端：裸 Socket 直连 Redis，不依赖任何客户端库。
 *
 * <p>业务作用：测试基础设施的"听诊器"——就绪探测（PING）、版本守卫（INFO server）、
 * 键清理（SCAN/UNLINK）都走它。为什么不用 Lettuce/Jedis：
 * 守卫与清理发生在 Spring 容器之外（甚至容器启动之前），裸协议零依赖、
 * 行为完全可控，还能在文章里逐字节展示 RESP 报文，一举两得。
 *
 * <p>语法机制：RESP2 请求统一为"数组 of 批量字符串"：
 * {@code *<参数个数>\r\n$<字节长>\r\n<参数>\r\n...}；
 * 回复按首字节分派：+简单串 / -错误 / :整数 / $批量串 / *数组。
 * 实现 AutoCloseable 以配合 try-with-resources 保证 Socket 必被关闭。
 */
public final class RespClient implements AutoCloseable {

    private final Socket socket;
    private final BufferedOutputStream out;
    private final BufferedInputStream in;

    /**
     * 【文章 27-16】建连 + 可选 AUTH/SELECT。
     * 连接超时 2s（守卫场景快速失败），读超时 5s（防半开连接永久阻塞）。
     * password 为空则跳过 AUTH；database 为 0 则跳过 SELECT（默认库）。
     */
    public RespClient(String host, int port, String password, int database) throws IOException {
        socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), 2000);
        socket.setSoTimeout(5000);
        out = new BufferedOutputStream(socket.getOutputStream());
        in = new BufferedInputStream(socket.getInputStream());
        if (password != null && !password.isBlank()) {
            command("AUTH", password);
        }
        if (database != 0) {
            command("SELECT", String.valueOf(database));
        }
    }

    /**
     * 【文章 27-16】发送任意命令并读回回复。
     * 参数按 UTF-8 字节长度计长（$ 后是字节数不是字符数，中文键名必踩的点）。
     * 返回类型随回复而变：String（+/$）、Long（:）、List&lt;Object&gt;（*）。
     */
    public Object command(String... args) throws IOException {
        StringBuilder request = new StringBuilder("*").append(args.length).append("\r\n");
        for (String arg : args) {
            byte[] bytes = arg.getBytes(StandardCharsets.UTF_8);
            request.append('$').append(bytes.length).append("\r\n").append(arg).append("\r\n");
        }
        out.write(request.toString().getBytes(StandardCharsets.UTF_8));
        out.flush();
        return readReply();
    }

    /** 【文章 27-16】就绪探测便捷方法：成功返回 "PONG" */
    public String ping() throws IOException {
        return (String) command("PING");
    }

    /** 【文章 27-16】取 INFO server 段原文：版本守卫从中解析 redis_version */
    public String infoServer() throws IOException {
        return (String) command("INFO", "server");
    }

    /**
     * 【文章 27-16】按首字节分派解析回复。
     * 错误回复（- 开头）直接抛 IOException——测试工具场景下
     * 命令失败就该立刻暴露，而不是把错误串当正常值往下传。
     */
    private Object readReply() throws IOException {
        int type = in.read();
        if (type == -1) {
            throw new IOException("连接被服务端关闭");
        }
        return switch (type) {
            case '+' -> readLine();
            case '-' -> throw new IOException("Redis 错误回复: " + readLine());
            case ':' -> Long.parseLong(readLine());
            case '$' -> {
                int length = Integer.parseInt(readLine());
                if (length == -1) {
                    yield null; // 空批量串（键不存在等）
                }
                byte[] payload = in.readNBytes(length);
                in.readNBytes(2); // 尾部 \r\n
                yield new String(payload, StandardCharsets.UTF_8);
            }
            case '*' -> {
                int count = Integer.parseInt(readLine());
                List<Object> items = new ArrayList<>(Math.max(count, 0));
                for (int i = 0; i < count; i++) {
                    items.add(readReply());
                }
                yield items;
            }
            default -> throw new IOException("未知回复类型: " + (char) type);
        };
    }

    /** 【文章 27-16】读一行（到 \r\n 为止）：RESP 的行协议基础 */
    private String readLine() throws IOException {
        StringBuilder line = new StringBuilder();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\r') {
                in.read(); // 消费 '\n'
                return line.toString();
            }
            line.append((char) b);
        }
        throw new IOException("读行时连接被截断");
    }

    /** 【文章 27-16】关闭 Socket：try-with-resources 自动调用，杜绝句柄泄漏 */
    @Override
    public void close() throws IOException {
        socket.close();
    }
}
```

### 3.3 坐标解析单一入口：RedisCoordinates

容器外工具拿不到 `@ConfigurationProperties` 绑定结果，必须自行解析坐标。解析顺序固定：**系统属性（内嵌设施写入）→ 环境变量（external 实测注入）→ 本地缺省**（localhost/6379/空口令/db0）。顺序即优先级，保证内嵌场景与云端场景互不串线。

两个容易忽略的语义细节：① `password()` 对「属性存在」原样返回属性值——**含空串**；只有「属性不存在」才回退 `REDIS_PASSWORD` 环境变量。这一字之差是 3.5 节口令隔离的命门。② 本类原为包级私有，迭代26 开放为 public：各模块测试的 `@AfterAll` 清理点需要跨包取同一坐标，旧写法硬编码 `EmbeddedRedisServer.HOST` + null 密码 + db0，external 模式下会**连错实例/错库**——清理落空，残留污染下一轮。开放后清理点统一经本工具取址：默认模式行为不变，external 模式自动跟随云坐标 + db15。整文件：

```java
package com.example.gavel.support;

/**
 * 【文章 27-16】Redis 坐标解析：容器外工具（守卫/清理）的统一取址入口。
 *
 * <p>业务作用：版本守卫与键清理运行在 Spring 容器之外，拿不到
 * @ConfigurationProperties 绑定结果，必须自行解析坐标。
 * 解析顺序固定：系统属性（内嵌设施写入）→ 环境变量（external 实测注入）
 * → 本地缺省。顺序即优先级，保证内嵌场景与云端场景互不串线。
 *
 * <p>语法机制：final 类 + 私有构造的纯静态工具；所有方法无副作用，
 * 可被任意测试设施重复调用。
 *
 * <p>可见性（迭代26 开放）：原为包级私有，但各模块测试的 @AfterAll
 * 清理点需要跨包取同一坐标——旧写法硬编码 EmbeddedRedisServer.HOST +
 * null 密码 + db0，external 模式下会连错实例/错库（清理落空，残留污染
 * 下一轮）。开放为 public 后清理点统一经本工具取址：默认模式解析结果
 * 与内嵌坐标一致（行为不变），external 模式自动跟随云坐标 + db15。
 */
public final class RedisCoordinates {

    /** 【文章 27-16】工具类禁实例化 */
    private RedisCoordinates() {
    }

    /** 【文章 27-16】主机：系统属性 → REDIS_HOST → localhost */
    public static String host() {
        String fromProperty = System.getProperty("spring.data.redis.host");
        if (fromProperty != null && !fromProperty.isBlank()) {
            return fromProperty;
        }
        String fromEnv = System.getenv("REDIS_HOST");
        return fromEnv != null && !fromEnv.isBlank() ? fromEnv : "localhost";
    }

    /** 【文章 27-16】端口：系统属性 → REDIS_PORT → 6379 */
    public static int port() {
        String fromProperty = System.getProperty("spring.data.redis.port");
        if (fromProperty != null && !fromProperty.isBlank()) {
            return Integer.parseInt(fromProperty.trim());
        }
        String fromEnv = System.getenv("REDIS_PORT");
        return fromEnv != null && !fromEnv.isBlank() ? Integer.parseInt(fromEnv.trim()) : 6379;
    }

    /** 【文章 27-16】密码：系统属性 → REDIS_PASSWORD → 空（内嵌无密码） */
    public static String password() {
        String fromProperty = System.getProperty("spring.data.redis.password");
        if (fromProperty != null) {
            return fromProperty;
        }
        String fromEnv = System.getenv("REDIS_PASSWORD");
        return fromEnv != null ? fromEnv : "";
    }

    /** 【文章 27-16】库号：系统属性 → REDIS_DATABASE → 0（external 由 initializer 写入 15） */
    public static int database() {
        String fromProperty = System.getProperty("spring.data.redis.database");
        if (fromProperty != null && !fromProperty.isBlank()) {
            return Integer.parseInt(fromProperty.trim());
        }
        String fromEnv = System.getenv("REDIS_DATABASE");
        return fromEnv != null && !fromEnv.isBlank() ? Integer.parseInt(fromEnv.trim()) : 0;
    }
}
```

### 3.4 Spring 容器路径：动态接线 + 基类契约

`EmbeddedRedisContextInitializer` 是 `ApplicationContextInitializer`：在容器 **refresh 之前**回调，此时 Bean 尚未实例化，`TestPropertyValues.applyTo` 把坐标以**最高优先级**插入 Environment——RedisProperties/Redisson 自动装配绑定到的就是内嵌坐标。同时写系统属性，让容器外的守卫/清理拿到同一坐标。机制要点：

- **JVM 级共享单例**：`volatile` + `synchronized` 双检懒启动，只起一次；首次启动即挂 JVM shutdown 钩子（线程名 `embedded-redis-shutdown`），测试异常退出也不残留 redis-server 子进程。
- **external 判定双通道**：系统属性/环境变量（`mvn -Dspring.profiles.active=external`）**或** Environment 已激活 profile（`@ActiveProfiles` 场景，回调时 ConfigData 已处理完，`acceptsProfiles` 可读到）——任一命中即云端路由。
- **default 分支**：database 显式置 0（防 external 的 db15 残留串进来）；**绝不向 Environment 注入空字符串 password**——Redisson 自动装配只判 null 不判空串，`password=""` 会触发 AUTH 空密码，无密码服务端直接回 `ERR Client sent AUTH, but no password is set`（实测踩坑）。不设置该属性即保持 null，两端客户端自然跳过 AUTH。
- **external 分支**：不起内嵌、不碰 Environment，让 `application-external.yml` 的环境变量占位与 `database: 15` 自然生效；只把同一云坐标同步写系统属性（并同步 `spring.profiles.active=external` 标记，供容器外设施识别）。密码未设时**清除属性而非写空串**——external 模式下环境变量正是云口令来源，回退到它恰好正确。

注意「空串」在两条路径上的语义相反：Environment 注入**禁空串**（Redisson 只判 null），而 3.5 节 Pinned 内嵌设施**必须写空串系统属性**（压住环境变量回退，只服务容器外对空串跳过 AUTH 的工具）。两处纪律各自成立，混用即事故。整文件：

```java
package com.example.gavel.support;

import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Profiles;

import java.io.IOException;
import java.io.UncheckedIOException;

/**
 * 【文章 27-16】Spring 测试接入器：把内嵌 Redis 的动态坐标注入测试容器。
 *
 * <p>业务作用：@SpringBootTest 子类不需要各自写 @DynamicPropertySource——
 * 继承 AbstractEmbeddedRedisTest（或 @ContextConfiguration 引用本类）即一行接入。
 * 内嵌实例是 JVM 级共享单例：多个测试类复用同一 Spring 上下文与同一 Redis，
 * 避免每个类都起停进程（Windows 上进程创建昂贵，且端口反复占用易闪断）。
 *
 * <p>语法机制：ApplicationContextInitializer 在容器 refresh 之前回调，
 * 此时 Bean 尚未实例化，TestPropertyValues.applyTo 把属性以最高优先级
 * 插入 Environment——RedisProperties/Redisson 自动装配绑定到的就是内嵌坐标。
 * 同时写入 System property：版本守卫（ExecutionCondition）运行在
 * Spring 容器之外，只能从系统属性/环境变量拿坐标，两处必须一致。
 *
 * <p>隔离纪律：共享实例意味着键空间共享——各测试必须用唯一键名
 * （建议 RedisKeyConstants.TEST_PREFIX + 类名/UUID），禁止 FLUSHDB。
 *
 * <p>external 路由（迭代26 修复断链）：旧实现无条件注入内嵌坐标，
 * 即使激活 external profile，云坐标也被最高优先级覆盖——云端实测
 * 永远到不了云。现在按模式分流：默认 profile 走内嵌（行为不变）；
 * external 模式不启动内嵌、不注入 TestPropertyValues，让
 * application-external.yml 的 REDIS_HOST/PORT/PASSWORD（环境变量）
 * 与 database=15 生效，并把同一云坐标同步写系统属性——容器外的
 * 版本守卫/清理工具与容器内客户端必须拿到同一坐标，否则版本探内嵌、
 * 业务写云端，守卫结论与实测对象分家（断链的第二种形态）。
 */
public class EmbeddedRedisContextInitializer
        implements ApplicationContextInitializer<ConfigurableApplicationContext> {

    /** JVM 级共享单例：volatile + synchronized 双检，懒启动、只启动一次 */
    private static volatile EmbeddedRedisServer shared;

    /**
     * 【文章 27-16】取共享实例：首次调用时启动并挂 JVM  shutdown 钩子兜底停止。
     * 钩子保证即使测试异常退出，redis-server 子进程也不残留。
     */
    public static synchronized EmbeddedRedisServer sharedServer() {
        if (shared == null) {
            try {
                EmbeddedRedisServer server = new EmbeddedRedisServer();
                server.start();
                Runtime.getRuntime().addShutdownHook(new Thread(server::stop, "embedded-redis-shutdown"));
                shared = server;
            } catch (IOException e) {
                throw new UncheckedIOException("内嵌 Redis 启动失败", e);
            }
        }
        return shared;
    }

    /**
     * 【文章 27-16】容器 refresh 前按模式注入坐标。
     * 默认 profile：内嵌坐标 + database 显式置 0（内嵌实例用默认库，
     * 防止 external 的 db15 残留串进来）。
     * 注意：绝不向 Environment 注入空字符串 password——Redisson 自动装配只判 null 不判空串，
     * password="" 会触发 AUTH 空密码，无密码服务端直接回
     * "ERR Client sent AUTH, but no password is set"（实测踩坑）。
     * 不设置该属性即保持 null，两端客户端都会自然跳过 AUTH。
     * 这条纪律针对的是 Environment 注入（Redisson/Lettuce 绑定）；
     * Pinned 内嵌设施写的"空串系统属性"是另一回事——它只服务容器外的
     * RespClient/清理工具（对空串跳过 AUTH），用于压住环境变量回退，
     * 见 EmbeddedRedisExtension.startEmbedded 的口令隔离注释。
     */
    @Override
    public void initialize(ConfigurableApplicationContext applicationContext) {
        // external 判定双通道：系统属性/环境变量（mvn -Dspring.profiles.active=external）
        // 或 Environment 已激活的 profile（@ActiveProfiles 场景，initializer 回调时
        // ConfigData 已处理完，acceptsProfiles 可读到）——两通道任一命中即云端路由
        boolean external = ExternalRedisGuard.isExternalMode()
                || applicationContext.getEnvironment().acceptsProfiles(Profiles.of("external"));
        if (external) {
            initializeExternal();
            return;
        }
        EmbeddedRedisServer server = sharedServer();
        String host = EmbeddedRedisServer.HOST;
        String port = String.valueOf(server.getPort());
        // 系统属性：供容器外的版本守卫/清理工具读取同一坐标
        System.setProperty("spring.data.redis.host", host);
        System.setProperty("spring.data.redis.port", port);
        // Environment 属性源：供容器内 RedisProperties/Redisson 自动装配绑定
        TestPropertyValues.of(
                "spring.data.redis.host=" + host,
                "spring.data.redis.port=" + port,
                "spring.data.redis.database=0"
        ).applyTo(applicationContext);
    }

    /**
     * 【文章 27-16】external 分支：只发布云坐标系统属性，不碰 Environment。
     * 坐标解析复用 RedisCoordinates（环境变量 → 缺省 localhost:16379，
     * 与 application-external.yml 的兜底值一致）；库号固定 15（与 yml 的
     * database: 15 同源约定，实测数据独占 15 号库与业务库物理隔离）。
     * 密码未设时清除系统属性而非写空串——不让上一轮测试的属性残留干扰本轮判定。
     * 解析细节（迭代28 更正）：RedisCoordinates.password() 对"属性存在（含空串）"
     * 原样返回属性值，只有"属性不存在"才回退 REDIS_PASSWORD 环境变量。
     * 本分支清属性是安全的：external 模式下环境变量正是云口令来源，
     * 回退到它恰好正确；而 Pinned 内嵌设施必须反过来"写空串属性"压住
     * 环境变量回退（内嵌无口令，绝不能拿云口令去 AUTH），
     * 见 EmbeddedRedisExtension.startEmbedded。
     */
    private void initializeExternal() {
        // 同步 profile 标记：@ActiveProfiles 场景下容器外设施（守卫/扩展）也能识别 external
        System.setProperty("spring.profiles.active", "external");
        System.setProperty("spring.data.redis.host", RedisCoordinates.host());
        System.setProperty("spring.data.redis.port", String.valueOf(RedisCoordinates.port()));
        System.setProperty("spring.data.redis.database", "15");
        String password = RedisCoordinates.password();
        if (password.isBlank()) {
            System.clearProperty("spring.data.redis.password");
        } else {
            System.setProperty("spring.data.redis.password", password);
        }
    }
}
```

接入方式收敛为一处：模块测试直接 `extends AbstractEmbeddedRedisTest`，不再自写 `@SpringBootTest`。基类是**纯契约**——无字段无方法，只有四个注解：`@SpringBootTest`（默认 webEnvironment=MOCK，需要真实 HTTP 的子类自行叠加 RANDOM_PORT 覆盖，注解就近优先）、`@ContextConfiguration(initializers=...)`（接线）、`@ExtendWith(ExternalProfileCondition.class)`（类级闸门，3.7 节）、`@TestPropertySource(properties="spring.data.redis.timeout=30s")`（统一超时预算）。未来换内嵌实现只改 support 包，模块测试零改动。

**timeout=30s 这一行是云第6轮 3 个 error 换来的**，值得单独讲透：云无条件复跑（无任何 env override）时 HammerFallServiceTest 三例 `QueryTimeoutException` 5s——yml 默认命令超时只有 5s，而 WAN 链路 PING 实测 med113/max552/跨度447ms 尖峰，叠加首个 Spring 上下文类 Redisson 建 24 连接与 Lettuce 共用单条 ssh2 隧道的**队头阻塞**（建连风暴挤占 forwardOut 通道，小 payload SET 也能超 5s）。第2–5轮被 env 注入的 30s 掩盖，去掉 env 即暴露：**超时预算必须固化进测试自身，而非依赖运行环境**。修复收敛到基类一处而非逐类打补丁：

- `@TestPropertySource` 是 `@Inherited`，沿继承树覆盖 **95 个具体 Spring 测试子类**（源码普查：`extends AbstractEmbeddedRedisTest` 99 处命中 / 95 个具体类 / 0 抽象类；「96 个子类」口径 = 95 具体 + 1 抽象基类自身，同一事实两种计法）。新增测试类继承即自动获得同款预算，杜绝「只修被点名类、下次尖峰命中另一未加固类」。
- inlined 属性优先级最高（>环境变量>yml），同时传导两条客户端：Lettuce 经 RedisConfig 属性绑定、Redisson 经 starter 自动装配读 `spring.data.redis.timeout`——poller 线程的 `RedisResponseTimeoutException 5000ms` 一并消除。
- 30s 只是上限：本地内嵌命令亚毫秒级，行为零变化；**不改 yml、不动生产超时语义**。全测试树 `@TestPropertySource` 仅基类 1 处命中（迭代33 移除了 BigKey/ScanCleanup 的重复注解，单一来源防漂移）。
- **普查边界**：纯 JUnit 手动建 `LettuceConnectionFactory` 的类（LuaScriptCacheDemoTest/LuaFunctionsDemoTest）不走 Spring 属性绑定，须显式 `commandTimeout(Duration.ofSeconds(30))` 同款固化（防隐式默认 60s 随库版本漂移）；Pinned 强制内嵌类不走 WAN，且裸构造工厂默认 60s 本就高于预算，无需加固。

完整修复链（第6轮失败→普查→第7轮无条件全绿）见第五章。基类整文件：

```java
package com.example.gavel.support;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * 【文章 27-16】Spring 集成测试基类：一行接入内嵌 Redis 的公共契约。
 *
 * <p>用法：模块的 @SpringBootTest 测试直接 {@code extends AbstractEmbeddedRedisTest}，
 * 不要再自写 @SpringBootTest——注解经 Spring 的注解查找机制沿父类继承，
 * 容器配置（initializers）同样继承。子类只管注入 Bean 写断言。
 *
 * <p>语法机制：@ContextConfiguration(initializers=...) 指定的初始化器
 * 在容器 refresh 前执行，把内嵌 Redis 坐标注入 Environment；
 * @SpringBootTest 默认 webEnvironment=MOCK（不起真实端口），
 * 需要真实 HTTP 的子类可自行叠加 @SpringBootTest(webEnvironment=RANDOM_PORT)
 * 覆盖（注解就近优先）。
 *
 * <p>为什么提供基类而不是让每个测试自写 initializer 引用：
 * 五个模块几十个测试类，接入方式必须收敛为一处——未来换内嵌实现
 * （如升级 Redis 7 二进制）只改 support 包，模块测试零改动。
 *
 * <p>external 可达性闸门（迭代26 接线）：@ExtendWith 注册的
 * ExternalProfileCondition 沿继承树对全部子类生效——默认 profile
 * 恒放行（内嵌跑零变化）；external 模式云不可达时整类 skipped
 * 且容器不加载（评估时机早于 SpringExtension，避免容器启动期
 * 连接异常把“体面跳过”变成整类 error）。
 *
 * <p>★timeout=30s 统一超时预算（迭代33 全测试类普查，云第6轮 3E 根因）：
 * 云无条件复跑（无 env override）时 HammerFallServiceTest 三例
 * QueryTimeoutException 5s——yml 默认命令超时只有 5s，而 WAN 链路
 * PING 实测 med113/max552/跨度447ms 尖峰，叠加首个 Spring 上下文类
 * Redisson 建 24 连接与 Lettuce 共用单条 ssh2 隧道的队头阻塞
 * （建连风暴挤占 forwardOut 通道，小 payload SET 也能超 5s）。
 * 第2-5轮被 env 注入 30s 掩盖，去 env 即暴露：超时预算必须固化进
 * 测试自身而非依赖运行环境。收敛到基类一处：@TestPropertySource 是
 * @Inherited，沿继承树对全部 Spring 测试子类生效（含 HammerFall/
 * DealStream/各 controller/service/demo），新增测试类继承即自动获得
 * 同款预算，杜绝「只修被点名类、下次尖峰命中另一未加固类」的遗漏。
 * inlined 属性优先级最高（&gt;环境变量&gt;yml），同时传导两条客户端：
 * Lettuce 经 RedisConfig 属性绑定、Redisson 经 starter 自动装配读
 * spring.data.redis.timeout（RedissonConfig 注释实证）——poller 线程
 * 的 RedisResponseTimeoutException 5000ms 一并消除。30s 只是上限：
 * 本地内嵌命令亚毫秒级，行为零变化；不改 yml、不动生产超时语义。
 * 普查边界：纯 JUnit 手动建 LettuceConnectionFactory 的类
 * （LuaScriptCacheDemoTest/LuaFunctionsDemoTest）不走 Spring 属性绑定，
 * 须显式 commandTimeout(30s) 同款固化；Pinned 强制内嵌类不走 WAN，
 * 且裸构造工厂默认 60s 命令超时本就高于预算，无需加固。
 */
@SpringBootTest
@ContextConfiguration(initializers = EmbeddedRedisContextInitializer.class)
@ExtendWith(ExternalProfileCondition.class)
@TestPropertySource(properties = "spring.data.redis.timeout=30s")
public abstract class AbstractEmbeddedRedisTest {
    // 纯契约基类：无字段无方法。职责只有"声明测试容器形态"，
    // 公共工具（清理/守卫）按需静态调用，不塞进继承树
}
```

### 3.5 纯 JUnit 路径：双模式路由 + 强制内嵌

`EmbeddedRedisExtension` 实现 `BeforeAllCallback`/`AfterAllCallback`：BeforeAll 按模式发布坐标，AfterAll 停实例（内嵌分支才有）并**恢复系统属性原值**。三个机制要点：

- **Store 按测试类作用域**：实例与旧属性值存进 `ExtensionContext.Store` 而非扩展类字段——JUnit 扩展实例的复用策略随注册方式变化，Store 是官方保证「每个测试类一份」的存取点。Store 不接受 null，原属性不存在时不存，restore 时按 null 处理（clear）。
- **恢复而不是清空**：若本类之前已有别的设施设置过坐标，不能越权抹掉。
- **路由钩子 `routeExternal()`**：默认返回 `ExternalRedisGuard.isExternalMode()`，protected 供子类覆写——模板方法模式，起停/保存/恢复骨架全部复用，子类只改「走哪条路」这一个决策点。

`startEmbedded` 里有一处**口令隔离**（迭代28 云侧实测修复）：必须写「空串属性」而非 `clearProperty`。`RedisCoordinates.password()` 的解析顺序是属性（非 null 即原样返回，含空串）→环境变量→空。external 全量跑时环境变量里是云口令，`clearProperty` 只清掉属性层，解析会回退到环境变量拿云口令——而本类起的是**无口令内嵌实例**，RespClient/TestKeyCleanup/版本探针拿云口令发 AUTH，服务端回 `ERR Client sent AUTH, but no password is set`（VersionGuardTest、EmbeddedRedisStartupTest、CacheSwitch 拦截器演示等四类实测报错）。写空串把属性层钉死：`password()` 回空串，消费方对空串一律跳过 AUTH。default 轮环境变量本就未设，空串与旧行为完全等价。启动失败包装为 `UncheckedIOException` 直接让测试类报错——基础设施起不来时静默跳过会掩盖环境问题。整文件：

```java
package com.example.gavel.support;

import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.io.IOException;
import java.io.UncheckedIOException;

/**
 * 【文章 27-16】纯 JUnit 扩展：不起 Spring 容器也能用真实 Redis。
 *
 * <p>业务作用：协议级/工具级测试（如版本守卫、RESP 客户端）只需要一个
 * 真实 Redis，不需要整个应用上下文——Spring 容器启动秒级开销能省则省。
 * 用法：测试类上 {@code @ExtendWith(EmbeddedRedisExtension.class)}。
 *
 * <p>双模式路由（迭代26 修复断链）：
 * <ul>
 *   <li>默认 profile：起本类专属内嵌实例（随机端口），类间完全隔离；</li>
 *   <li>external 模式：不起内嵌，改发布云坐标（REDIS_HOST/PORT/PASSWORD
 *       环境变量 + db15）——旧实现无条件起内嵌并覆盖系统属性，把
 *       initializer 发布的云坐标顶掉，M6 等纯 JUnit 测试在 external 下
 *       仍连内嵌 5.0，版本守卫永远跳过（断链的第三种形态）。</li>
 * </ul>
 * 断言绑定内嵌特性的测试（版本必须 5.0 线/验证进程起停/硬编码 HOST）
 * 改用 {@link PinnedEmbeddedRedisExtension} 强制内嵌，不受模式影响。
 *
 * <p>生命周期：BeforeAll 发布坐标（内嵌或云），AfterAll 停实例（若有）
 * 并恢复系统属性原值，避免污染同 JVM 里后续测试类。坐标写入系统属性，
 * 让运行在容器外的版本守卫/清理工具拿到同一坐标。
 *
 * <p>语法机制：实例与旧属性值存进 ExtensionContext.Store（按测试类作用域），
 * 而不是扩展类字段——JUnit 扩展实例的复用策略随注册方式变化，
 * Store 是官方保证"每个测试类一份"的存取点。
 */
public class EmbeddedRedisExtension implements BeforeAllCallback, AfterAllCallback {

    private static final ExtensionContext.Namespace NAMESPACE =
            ExtensionContext.Namespace.create(EmbeddedRedisExtension.class);
    private static final String SERVER_KEY = "server";
    private static final String OLD_HOST_KEY = "oldHost";
    private static final String OLD_PORT_KEY = "oldPort";
    private static final String OLD_PASSWORD_KEY = "oldPassword";
    private static final String OLD_DATABASE_KEY = "oldDatabase";

    /**
     * 【文章 27-16】类级前置：按模式发布坐标。
     * external 分支只发布云坐标（与 initializer 的 external 分支同源：
     * RedisCoordinates 解析环境变量，库号固定 15）；默认分支起专属内嵌。
     */
    @Override
    public void beforeAll(ExtensionContext context) {
        ExtensionContext.Store store = context.getStore(NAMESPACE);
        saveOldCoordinates(store);
        if (routeExternal()) {
            publishExternalCoordinates();
        } else {
            startEmbedded(store);
        }
    }

    /**
     * 【文章 27-16】类级后置：停实例（内嵌分支才有）、恢复系统属性原值。
     * 恢复而不是清空：若本类之前已有别的设施设置过坐标，不能越权抹掉。
     */
    @Override
    public void afterAll(ExtensionContext context) {
        ExtensionContext.Store store = context.getStore(NAMESPACE);
        EmbeddedRedisServer server = store.get(SERVER_KEY, EmbeddedRedisServer.class);
        if (server != null) {
            server.stop();
        }
        restore(store, OLD_HOST_KEY, "spring.data.redis.host");
        restore(store, OLD_PORT_KEY, "spring.data.redis.port");
        restore(store, OLD_PASSWORD_KEY, "spring.data.redis.password");
        restore(store, OLD_DATABASE_KEY, "spring.data.redis.database");
    }

    /**
     * 【文章 27-16】路由钩子：true=external 云坐标，false=专属内嵌。
     * protected 供 PinnedEmbeddedRedisExtension 覆写恒 false——
     * 模板方法模式：起停/保存/恢复的骨架不变，子类只改路由决策。
     */
    protected boolean routeExternal() {
        return ExternalRedisGuard.isExternalMode();
    }

    /**
     * 【文章 27-16】默认分支：起本类专属内嵌实例并发布完整四属性。
     * database 显式置 0、密码显式置空串：external 全量跑时 initializer 可能已写入
     * db15/云密码，本类期间若不清掉，TestKeyCleanup 会向内嵌实例 SELECT 15
     * ——写入落 db0、清理扫 db15，清理落空断言失败（库号必须跟随实例）。
     * 启动失败包装为 UncheckedIOException 直接让测试类报错——
     * 基础设施起不来时静默跳过会掩盖环境问题。
     */
    protected void startEmbedded(ExtensionContext.Store store) {
        try {
            EmbeddedRedisServer server = new EmbeddedRedisServer();
            server.start();
            store.put(SERVER_KEY, server);
            System.setProperty("spring.data.redis.host", EmbeddedRedisServer.HOST);
            System.setProperty("spring.data.redis.port", String.valueOf(server.getPort()));
            System.setProperty("spring.data.redis.database", "0");
            // ★口令隔离（迭代28 云侧实测修复）：必须写"空串属性"而非 clearProperty。
            // RedisCoordinates.password() 的解析顺序：系统属性（非 null 即原样返回，
            // 含空串）→ REDIS_PASSWORD 环境变量 → 空。external 全量跑时环境变量里
            // 是云口令，clearProperty 只清掉属性层，解析会回退到环境变量拿云口令
            // ——而本类起的是无口令内嵌实例，RespClient/TestKeyCleanup/版本探针
            // 拿云口令发 AUTH，服务端回 "ERR Client sent AUTH, but no password is set"
            // （VersionGuardTest/EmbeddedRedisStartupTest/CacheSwitch 拦截器演示四类实测报错）。
            // 写空串把属性层钉死：password() 回空串，消费方对空串一律跳过 AUTH，
            // 内嵌实例保持无口令。external 分支的 publishExternalCoordinates 不受影响
            // （云口令照写属性）；afterAll 恢复原值，零残留。默认 profile 下环境变量
            // 本就未设，空串与旧行为（解析回空）完全等价。
            System.setProperty("spring.data.redis.password", "");
        } catch (IOException e) {
            throw new UncheckedIOException("内嵌 Redis 启动失败", e);
        }
    }

    /**
     * 【文章 27-16】external 分支：发布云坐标四属性（host/port/password/database）。
     * 密码未设时清除属性而非写空串——与 initializer 的 external 分支同款纪律，
     * RespClient/RedisCoordinates 对空串跳过 AUTH，清掉杜绝残留干扰。
     */
    protected void publishExternalCoordinates() {
        System.setProperty("spring.data.redis.host", RedisCoordinates.host());
        System.setProperty("spring.data.redis.port", String.valueOf(RedisCoordinates.port()));
        System.setProperty("spring.data.redis.database", "15");
        String password = RedisCoordinates.password();
        if (password.isBlank()) {
            System.clearProperty("spring.data.redis.password");
        } else {
            System.setProperty("spring.data.redis.password", password);
        }
    }

    /**
     * 【文章 27-16】保存四个坐标属性的原值。
     * Store 不接受 null 值：原属性不存在时不存，restore 时按 null 处理（clear）。
     */
    private void saveOldCoordinates(ExtensionContext.Store store) {
        saveIfPresent(store, OLD_HOST_KEY, "spring.data.redis.host");
        saveIfPresent(store, OLD_PORT_KEY, "spring.data.redis.port");
        saveIfPresent(store, OLD_PASSWORD_KEY, "spring.data.redis.password");
        saveIfPresent(store, OLD_DATABASE_KEY, "spring.data.redis.database");
    }

    /** 【文章 27-16】属性存在才入 Store（null 不能存，restore 对缺失键回 clear） */
    private void saveIfPresent(ExtensionContext.Store store, String storeKey, String property) {
        String old = System.getProperty(property);
        if (old != null) {
            store.put(storeKey, old);
        }
    }

    /** 【文章 27-16】恢复单个系统属性：原值为 null 则 clear，否则写回 */
    private void restore(ExtensionContext.Store store, String oldKey, String property) {
        String old = store.get(oldKey, String.class);
        if (old == null) {
            System.clearProperty(property);
        } else {
            System.setProperty(property, old);
        }
    }
}
```

**这套双模式路由是修出来的，不是设计出来的。** 云侧采证前的源码审计发现 external 放行机制断链（四事实，均已源码核实）：① Initializer 无条件启动共享内嵌并注入坐标，TestPropertyValues 最高优先级压过 `application-external.yml`，无任何 profile 检查；② `ExternalRedisGuard.assumeExternalRedisAvailable()` 全工程零调用方；③ 全工程无 `@ActiveProfiles`、无 `*IT` 文件、pom 无 profiles——`-Dspring.profiles.active=external` 无法把任何测试路由到云；④ M6 LuaFunctionsDemoTest 双闸门指向类专属内嵌实例，即使 external 生效也必 skip。此外纯 JUnit 扩展无条件起内嵌并覆盖系统属性，把 Initializer 发布的云坐标顶掉——纯 JUnit 测试在 external 下仍连内嵌 5.0，版本守卫永远跳过；守卫探内嵌、业务写云端则坐标分家。迭代26 一次性修复：Initializer 条件化坐标、扩展双模式路由、类级闸门接线、M6 闸门改造（修复链详见第五章）。**教训：「支持 external」不能只靠一份 yml——坐标链路上每一环（容器内注入、容器外属性、纯 JUnit 设施、闸门求值）都必须感知模式，漏一环即断链。**

有三类测试的断言**绑定内嵌实例的固有特性**，不能随 external 路由到云：VersionGuardTest 断言「实际版本是 5.0 线、7.4 守卫必跳过」（云 8.2 上这些断言反而全错）；EmbeddedRedisStartupTest 验证内嵌进程起停与清理契约本身；CacheSwitchNativeInterceptorDemoTest 硬编码 `EmbeddedRedisServer.HOST` 装配连接工厂。它们测的是「内嵌设施与守卫机制本身」，路由到云属于**语义错误**。`PinnedEmbeddedRedisExtension` 为此而生——继承扩展只覆写路由钩子恒 false，零重复代码：

```java
package com.example.gavel.support;

/**
 * 【文章 27-16】强制内嵌扩展：无论什么 profile 都起本类专属内嵌实例。
 *
 * <p>业务作用：有三类测试的断言<b>绑定内嵌实例的固有特性</b>，不能随
 * external 路由到云——VersionGuardTest 断言"实际版本是 5.0 线、7.4 守卫
 * 必跳过"（云 8.2 上这些断言反而全错）；EmbeddedRedisStartupTest 验证
 * 内嵌进程起停与清理契约本身；CacheSwitchNativeInterceptorDemoTest
 * 硬编码 EmbeddedRedisServer.HOST 装配连接工厂。它们测的是"内嵌设施
 * 与守卫机制本身"，目标实例就是内嵌，路由到云属于语义错误。
 *
 * <p>语法机制：继承 EmbeddedRedisExtension 只覆写路由钩子恒 false——
 * 模板方法模式：起停实例、保存/恢复系统属性的骨架全部复用父类，
 * 子类仅改"走哪条路"这一个决策点，零重复代码。
 */
public class PinnedEmbeddedRedisExtension extends EmbeddedRedisExtension {

    /** 【文章 27-16】恒内嵌：忽略 external 模式，断言绑定内嵌特性的测试专用 */
    @Override
    protected boolean routeExternal() {
        return false;
    }
}
```

### 3.6 版本守卫：注解声明 + 执行条件求值

守卫的声明侧极简：`@RequiresRedisVersion("7.4")`，可标类（整类守卫）或方法（单测试守卫）。两个设计决策：① `@ExtendWith(RedisVersionCondition.class)` 把执行条件**直接绑进注解**——使用方不需要再手动注册扩展；② value 用 **String 而非 double**：版本号是「段序列」（7.4.1），浮点会丢段，且 double 解析有 `7.10 < 7.9` 的陷阱。整文件：

```java
package com.example.gavel.support;

import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 【文章 27-16】版本守卫注解：声明"本测试至少需要 Redis x.y"。
 *
 * <p>业务作用：内嵌实例是 5.0.14，云端是 7.x——用到新命令的测试
 * （如 7.4 的哈希字段级过期 HEXPIRE、6.2 的 GETDEL）在低版本上必然报错。
 * 与其让测试红掉误导排查，不如声明最低版本：低于要求自动 skip 并给出原因，
 * 高于要求正常执行。同一套测试在两个环境都"说真话"。
 *
 * <p>语法机制：@ExtendWith(RedisVersionCondition.class) 把执行条件
 * 直接绑进注解——使用方只写 @RequiresRedisVersion("7.4")，
 * 不需要再手动注册扩展。可标在类（整类守卫）或方法（单测试守卫）上。
 * value 用字符串而非 double：版本号是"段序列"（7.4.1），浮点会丢段。
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@ExtendWith(RedisVersionCondition.class)
public @interface RequiresRedisVersion {

    /** 最低 Redis 版本，如 "7.4"、"6.2"；按点分段逐段数值比较 */
    String value();
}
```

求值侧 `RedisVersionCondition` 实现 JUnit 5 的 `ExecutionCondition`，四步：找注解（未声明默认放行——守卫是可选声明不是全局强制）→ 探版本（裸 RESP `INFO server`，正则提取 `redis_version`）→ 比较 → 放行/跳过。三个关键语义：

- **JVM 级版本缓存**：按 `host:port` 做 `ConcurrentHashMap.computeIfAbsent` 原子填充，同一实例只探一次，几十个测试类不会反复发 INFO。`computeIfAbsent` 的映射函数不允许抛受检异常，IOException 包装为 UncheckedIOException 上抛，由闸门统一转为 disabled。
- **连不上也 skip 而非报错**：守卫语义是「环境不满足就不跑」，目标不可达属于环境不满足；原因里带上坐标与异常信息供排查。跳过不是失败——报告里呈现为 skipped，读者能分清「没跑」与「跑挂了」。
- **逐段数值比较，缺段补 0**：不能用字符串 compareTo——字典序下 `"10.0" < "9.9"`。`compareVersions("6.2","6.2.0")==0`、`("7.4.1","7.4")>0`、`("10.0","9.9")>0` 这些边界由元测试逐一钉死。

整文件：

```java
package com.example.gavel.support;

import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 【文章 27-16】版本守卫执行条件：连上目标 Redis 取真实版本，低于要求即 skip。
 *
 * <p>业务作用：@RequiresRedisVersion("7.4") 的测试在 5.0.14 内嵌实例上
 * 自动跳过并写明原因（"需要 ≥7.4，实际 5.0.14"），在云端 7.x 上正常执行。
 * 跳过不是失败——报告里呈现为 skipped，读者能分清"没跑"与"跑挂了"。
 *
 * <p>语法机制：ExecutionCondition 是 JUnit5 的容器/测试级闸门，
 * evaluateExecutionCondition 返回 disabled 即跳过。版本经 INFO server
 * 的 redis_version 行解析；结果按 host:port 做 JVM 级缓存
 * （ConcurrentHashMap.computeIfAbsent 原子填充），同一实例只探测一次，
 * 几十个测试类不会反复发 INFO。
 *
 * <p>连不上也 skip（而非报错）：守卫语义是"环境不满足就不跑"，
 * 目标不可达属于环境不满足；原因里带上坐标与异常信息供排查。
 */
public class RedisVersionCondition implements ExecutionCondition {

    /** JVM 级版本缓存：key=host:port，value=redis_version 原文（如 5.0.14） */
    private static final Map<String, String> VERSION_CACHE = new ConcurrentHashMap<>();

    /** 从 INFO server 输出中提取版本号：redis_version:7.4.1 */
    private static final Pattern VERSION_PATTERN =
            Pattern.compile("redis_version:([0-9]+(?:\\.[0-9]+)*)");

    /**
     * 【文章 27-16】闸门主逻辑：找注解 → 探版本 → 比较 → 放行/跳过。
     * 未声明注解的元素默认放行（守卫是可选声明，不是全局强制）。
     */
    @Override
    public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
        RequiresRedisVersion requirement = context.getElement()
                .map(element -> element.getAnnotation(RequiresRedisVersion.class))
                .orElse(null);
        if (requirement == null) {
            return ConditionEvaluationResult.enabled("未声明 @RequiresRedisVersion，默认放行");
        }
        String required = requirement.value();
        String host = RedisCoordinates.host();
        int port = RedisCoordinates.port();
        String actual;
        try {
            actual = VERSION_CACHE.computeIfAbsent(host + ":" + port,
                    key -> fetchVersion(host, port));
        } catch (RuntimeException e) {
            return ConditionEvaluationResult.disabled(
                    "无法探测 Redis 版本（" + host + ":" + port + "）：" + e.getMessage() + "，跳过");
        }
        if (compareVersions(actual, required) >= 0) {
            return ConditionEvaluationResult.enabled(
                    "Redis " + actual + " 满足最低要求 " + required);
        }
        return ConditionEvaluationResult.disabled(
                "需要 Redis >= " + required + "，实际 " + actual
                        + "（" + host + ":" + port + "），跳过");
    }

    /**
     * 【文章 27-16】真实探测：INFO server → 正则提取 redis_version。
     * computeIfAbsent 的映射函数不允许抛受检异常，IOException 包装为
     * UncheckedIOException 上抛，由闸门统一转为 disabled。
     */
    private static String fetchVersion(String host, int port) {
        try (RespClient client = new RespClient(host, port, RedisCoordinates.password(), 0)) {
            String info = client.infoServer();
            Matcher matcher = VERSION_PATTERN.matcher(info);
            if (matcher.find()) {
                return matcher.group(1);
            }
            throw new IOException("INFO server 输出中未找到 redis_version");
        } catch (IOException e) {
            throw new UncheckedIOException("连接 " + host + ":" + port + " 失败: " + e.getMessage(), e);
        }
    }

    /**
     * 【文章 27-16】版本号比较：按点分段逐段数值比较，缺段补 0。
     * 返回正数=a 更新，0=相等，负数=a 更旧。
     * 不能用字符串 compareTo："10.0" 会排在 "9.0" 前面（字典序陷阱）。
     */
    public static int compareVersions(String a, String b) {
        String[] left = a.split("\\.");
        String[] right = b.split("\\.");
        int length = Math.max(left.length, right.length);
        for (int i = 0; i < length; i++) {
            int l = i < left.length ? Integer.parseInt(left[i]) : 0;
            int r = i < right.length ? Integer.parseInt(right[i]) : 0;
            if (l != r) {
                return Integer.compare(l, r);
            }
        }
        return 0;
    }
}
```

**守卫逻辑本身也是被测对象**。VersionGuardTest（元测试，【复杂】标注：跨版本语义绑定+元测试）不依赖 JUnit 引擎真的跳过测试，而是用 Mockito 伪造 `ExtensionContext`，反射取两个**私有静态靶方法**（`requires74`/`requires50`，带注解但仅供守卫求值、不被 JUnit 执行）喂给 `RedisVersionCondition` 直接求值：要求 7.4 而实际 5.0.14.1 必 disabled，且断言精确到原因文案同时含「7.4」与「5.0」；要求 5.0 必 enabled；比较算法直调静态方法覆盖上述边界；再用 RespClient 裸 INFO 实证内嵌二进制确为 5.0 线。mock 的只是 JUnit 上下文接口（纯数据载体），**版本探测仍走真实 INFO**——核心判定链路未被桩掉。本类用 Pinned 强制内嵌：断言只在 5.0 线上成立，Pinned 路由覆写是正确性前提而非可选优化。

**类级与方法级的求值时机不同**：类级条件在本类 BeforeAll（含扩展发布坐标）**之前**评估，方法级在之后。Redis60DemoTest 历史上用类级守卫，因求值时坐标尚未发布而误探坐标、整类误 skip，后改为两处方法级守卫（源码 javadoc 明言此纪律）；现全工程唯一类级守卫是 LuaFunctionsDemoTest（`@RequiresRedisVersion("7.0")` 覆盖 2 个方法），它另在 `@BeforeAll` 对**真实目标实例**再探一次版本并 `Assumptions.assumeTrue` 兜底——双保险。历史上这道兜底指向类专属内嵌实例，external 下永不放行（断链事实④）；迭代26 路由修复后兜底探测跟随路由坐标，云 8.2 上两道闸门均放行真跑（第八章矩阵）。

### 3.7 类级可达性闸门：早于容器加载

版本守卫管「版本够吗」，还有一问：「external 目标**可达吗**？」为什么不能只在 `@BeforeAll` 里做可达性假设——**SpringExtension 的 beforeAll 回调先于用户 @BeforeAll 执行**，测试容器那时已在加载：Spring Session 启动即发 CONFIG SET（ConfigureNotifyKeyspaceEventsAction），云不可达会在容器 refresh 阶段抛连接异常，整类报 **error 而非 skipped**，恰好违背「不可达要体面跳过」的守卫语义。`ExecutionCondition` 的评估时机**早于一切 BeforeAll 回调（包括 SpringExtension）**，在这里 disabled 就能把容器加载整个拦下——这是本闸门必须存在的根本原因。整文件：

```java
package com.example.gavel.support;

import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * 【文章 27-16】external 可达性类级闸门：云不可达时整类跳过，容器根本不加载。
 *
 * <p>业务作用：为什么不能只在 @BeforeAll 里做可达性假设——SpringExtension
 * 的 beforeAll 回调先于用户 @BeforeAll 执行，测试容器那时已在加载：
 * Spring Session 启动即发 CONFIG SET（ConfigureNotifyKeyspaceEventsAction），
 * 云不可达会在容器 refresh 阶段抛连接异常，整类报 error 而非 skipped，
 * 恰好违背"不可达要体面跳过"的守卫语义。ExecutionCondition 的评估时机
 * 早于一切 BeforeAll 回调（包括 SpringExtension），在这里 disabled
 * 就能把容器加载整个拦下——这是本闸门必须存在的根本原因。
 *
 * <p>分工（三道闸门各司其职）：
 * <ol>
 *   <li>本闸门管"external 目标可达吗"——不可达整类 skipped；</li>
 *   <li>@RequiresRedisVersion 管"版本够吗"——读实际云版本决定守卫放行；</li>
 *   <li>默认（非 external）模式本闸门恒放行，内嵌跑行为零变化。</li>
 * </ol>
 *
 * <p>语法机制：经 AbstractEmbeddedRedisTest 基类 @ExtendWith 注册，
 * JUnit 沿继承树发现扩展——子类零改动自动获得闸门。可达性结论由
 * ExternalRedisGuard JVM 级缓存，全量跑只探一次 2s。
 */
public class ExternalProfileCondition implements ExecutionCondition {

    /**
     * 【文章 27-16】闸门主逻辑：非 external 放行；external 不可达 disabled
     * （原因带坐标供排查）；可达放行并输出版本横幅（证据按实际版本标注）。
     */
    @Override
    public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
        if (!ExternalRedisGuard.isExternalMode()) {
            return ConditionEvaluationResult.enabled("默认 profile：内嵌 Redis，external 闸门不干预");
        }
        if (!ExternalRedisGuard.externalReachable()) {
            return ConditionEvaluationResult.disabled(
                    "external 目标 Redis " + ExternalRedisGuard.redisHost() + ":"
                            + ExternalRedisGuard.redisPort()
                            + " 未配置或 2s 内不可达，整类跳过（容器不加载）");
        }
        ExternalRedisGuard.announceVersionOnce(
                ExternalRedisGuard.redisHost(), ExternalRedisGuard.redisPort());
        return ConditionEvaluationResult.enabled(
                "external 目标可达，放行（版本守卫按实际云版本另行评估）");
    }
}
```

三道闸门各司其职：本闸门管可达性（不可达整类 skipped、容器不加载）；`@RequiresRedisVersion` 管版本能力（读实际云版本决定放行）；默认（非 external）模式本闸门恒放行，内嵌跑行为零变化。闸门经基类 `@ExtendWith` 注册，JUnit 沿继承树发现扩展——子类零改动自动获得。

可达性结论由 `ExternalRedisGuard` 提供，它有三个入口按场景选：① Spring 基类经类级闸门自动接线；② 纯 JUnit 测试类 `@BeforeAll` 首行调 `assumeExternalRedisAvailable()`（非 external 零操作；external 未设 REDIS_HOST 或 2s 内连不上则 `Assumptions.assumeTrue` 抛 TestAbortedException，JUnit 记为 skipped）；③ 设施内部用 `isExternalMode()`/`externalReachable()` 做路由分支。实现细节处处是纪律：

- `isExternalMode()`：系统属性 `spring.profiles.active` → 环境变量 `SPRING_PROFILES_ACTIVE`，**按逗号分词精确匹配** external——而非 contains，避免 `external-foo` 这类 profile 名误命中。
- 可达性 JVM 级缓存（volatile + synchronized 双检）：首个测试类探一次 2s，后续类直接复用，全量 external 跑不会每类都干等超时。
- `canConnect` 裸 Socket 只验 TCP 可达、**不发命令**：守卫职责到「能连上」为止，认证/命令问题留给后续设施暴露。
- `announceVersionOnce`：可达时探一次 INFO server，把实际 `redis_version` 与平台（os 行）输出到测试日志，`AtomicBoolean` CAS 保证整个 JVM 只输出一次——**云侧证据链必须能回答「到底连的哪个版本」**，一行定版不随测试类刷屏；探测失败不拦测试（版本标注是证据增强，不是放行条件）。
- `redisHost()` 只读环境变量 REDIS_HOST（云坐标唯一来源）；端口缺省 16379（与 external yml 兜底一致），非法值同样回缺省。

整文件：

```java
package com.example.gavel.support;

import org.junit.jupiter.api.Assumptions;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 【文章 27-16】external 实测守卫：云端 Redis 不可达时整类跳过而非红掉。
 *
 * <p>业务作用：external profile 的测试依赖真实云端实例（REDIS_HOST 等
 * 环境变量注入）。本地没配环境变量、或云端实例暂不可达时，
 * 这些测试应当"体面跳过"（Assumptions 失败 = skipped），
 * 而不是连接超时红一片——红掉会掩盖真正的代码问题。
 *
 * <p>用法（三个入口，按场景选）：
 * <ol>
 *   <li>Spring 测试基类经 ExternalProfileCondition 自动接线（类级闸门，
 *       先于容器加载评估——不可达时容器根本不启动）；</li>
 *   <li>纯 JUnit 测试类 @BeforeAll 首行调用
 *       {@code assumeExternalRedisAvailable()}——非 external 模式零操作，
 *       external 不可达则整类 skipped；</li>
 *   <li>设施内部用 {@code isExternalMode()} / {@code externalReachable()}
 *       做路由分支（initializer/扩展据此决定注入内嵌还是云坐标）。</li>
 * </ol>
 *
 * <p>语法机制：Assumptions.assumeTrue 不满足时抛 TestAbortedException，
 * JUnit 将其记为 skipped；2s 连接超时快速失败，不让 CI 干等。
 * 注意与版本守卫的分工：本守卫管"可达性"，@RequiresRedisVersion 管"版本能力"。
 *
 * <p>版本标注（实测证据纪律）：external 可达时探一次 INFO server，
 * 把实际 redis_version 与平台（os 行）输出到测试日志——云侧跑的证据链
 * 必须能回答"到底连的哪个版本"，本地内嵌与云端的守卫结果按版本区分标注。
 */
public final class ExternalRedisGuard {

    /** 从 INFO server 输出提取版本号：redis_version:8.2.13 */
    private static final Pattern VERSION_PATTERN =
            Pattern.compile("redis_version:([0-9]+(?:\\.[0-9]+)*)");

    /** 从 INFO server 输出提取平台行：os:Linux 6.8.0 x86_64（平台差异如实标注） */
    private static final Pattern OS_PATTERN = Pattern.compile("(?m)^os:(.*)$");

    /** 可达性 JVM 级缓存：几十个测试类共享一次探测结论，不反复连 2s */
    private static volatile Boolean reachableCache;

    /** 版本横幅只输出一次：证据日志里一行定版，不随测试类刷屏 */
    private static final AtomicBoolean VERSION_PRINTED = new AtomicBoolean();

    /** 【文章 27-16】工具类禁实例化 */
    private ExternalRedisGuard() {
    }

    /**
     * 【文章 27-16】是否 external 模式：系统属性 spring.profiles.active
     * （mvn -Dspring.profiles.active=external 或 initializer 同步写入）
     * → 环境变量 SPRING_PROFILES_ACTIVE，按逗号分词精确匹配 external。
     * 分词而非 contains：避免 "external-foo" 这类 profile 名误命中。
     */
    public static boolean isExternalMode() {
        return hasExternalProfile(System.getProperty("spring.profiles.active"))
                || hasExternalProfile(System.getenv("SPRING_PROFILES_ACTIVE"));
    }

    /** 【文章 27-16】逗号分隔的 profile 列表里是否含 external（ trim 后精确比对） */
    private static boolean hasExternalProfile(String profiles) {
        if (profiles == null || profiles.isBlank()) {
            return false;
        }
        for (String profile : profiles.split(",")) {
            if ("external".equals(profile.trim())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 【文章 27-16】可达性假设（external 感知版）：非 external 模式直接返回
     * （默认内嵌跑零影响）；external 模式下未设 REDIS_HOST 或 2s 内连不上
     * 都跳过，原因写明坐标，报告里可追溯。可达则输出实际版本横幅。
     */
    public static void assumeExternalRedisAvailable() {
        if (!isExternalMode()) {
            return;
        }
        String host = redisHost();
        Assumptions.assumeTrue(host != null && !host.isBlank(),
                "未设置 REDIS_HOST 环境变量，跳过 external 实测");
        int port = redisPort();
        Assumptions.assumeTrue(canConnect(host, port, 2000),
                "Redis " + host + ":" + port + " 在 2s 内不可达，跳过 external 实测");
        announceVersionOnce(host, port);
    }

    /**
     * 【文章 27-16】可达性探测（供类级闸门用，不抛异常只回布尔）：
     * 结论 JVM 级缓存——首个测试类探一次，后续类直接复用，
     * 全量 external 跑不会每类都等 2s 超时。
     */
    public static boolean externalReachable() {
        Boolean cached = reachableCache;
        if (cached != null) {
            return cached;
        }
        synchronized (ExternalRedisGuard.class) {
            if (reachableCache == null) {
                String host = redisHost();
                reachableCache = host != null && !host.isBlank()
                        && canConnect(host, redisPort(), 2000);
            }
            return reachableCache;
        }
    }

    /**
     * 【文章 27-16】版本标注横幅：INFO server 取 redis_version + os，
     * 整个 JVM 只输出一次（AtomicBoolean CAS 抢占）。探测失败不拦测试
     * ——版本标注是证据增强，守卫职责到"能连上"为止，认证/命令问题
     * 留给后续设施暴露。
     */
    public static void announceVersionOnce(String host, int port) {
        if (!VERSION_PRINTED.compareAndSet(false, true)) {
            return;
        }
        try (RespClient client = new RespClient(host, port, RedisCoordinates.password(), 0)) {
            String info = client.infoServer();
            Matcher version = VERSION_PATTERN.matcher(info);
            Matcher os = OS_PATTERN.matcher(info);
            System.out.println("[external] 云 Redis 实测版本 redis_version="
                    + (version.find() ? version.group(1) : "未知")
                    + " @ " + host + ":" + port
                    + "（平台 " + (os.find() ? os.group(1).trim() : "未知") + "）");
        } catch (IOException e) {
            System.out.println("[external] 版本标注探测失败（" + host + ":" + port + "）："
                    + e.getMessage() + "——不影响守卫放行，版本以 INFO 实测为准");
        }
    }

    /** 【文章 27-16】external 目标主机：REDIS_HOST 环境变量（云坐标唯一来源） */
    public static String redisHost() {
        return System.getenv("REDIS_HOST");
    }

    /** 【文章 27-16】external 目标端口：REDIS_PORT → 缺省 16379（与 external.yml 兜底一致） */
    public static int redisPort() {
        return parsePort(System.getenv("REDIS_PORT"));
    }

    /**
     * 【文章 27-16】裸 Socket 探活：只验证 TCP 可达，不发命令——
     * 守卫职责到"能连上"为止，认证/版本问题留给后续设施暴露。
     */
    public static boolean canConnect(String host, int port, int timeoutMillis) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), timeoutMillis);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** 【文章 27-16】端口解析：缺省 16379（external 模板的约定端口），非法值同样回缺省 */
    private static int parsePort(String raw) {
        if (raw == null || raw.isBlank()) {
            return 16379;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return 16379;
        }
    }
}
```

### 3.8 37 skip 对账：历史快照 + run5 权威逐字

本地 default 轮的 37 个 skip 全部来自上述守卫。对账分两层：**历史快照**与**权威计数**。先看守卫清单快照（43 行记录 = 41 行测试文件 + 2 行 support 源码 javadoc 提及；其中 Redis60DemoTest「class line=31」行为历史痕迹——该类守卫现已改为两处方法级，快照保留的是改造前形态；**对账一律以下方 run5 SKIP DETAIL 37 条为权威**）：

```text
java\com\example\gavel\VersionGuardTest.java	7.4	method	requires74	line=41
java\com\example\gavel\VersionGuardTest.java	5.0	method	requires50	line=46
java\com\example\gavel\bid\BidServiceTest.java	6.2	method	?	line=56
java\com\example\gavel\bid\BidServiceTest.java	6.2	method	nativeZaddGtEquivalentToLuaRoute	line=518
java\com\example\gavel\controller\VenueControllerTest.java	6.2	method	nearbySearchMatchesBaselineSemantics	line=146
java\com\example\gavel\demo\lua\LuaFunctionsDemoTest.java	7.0	method	?	line=33
java\com\example\gavel\demo\lua\LuaFunctionsDemoTest.java	7.0	class	LuaFunctionsDemoTest	line=43
java\com\example\gavel\demo\structure\Redis60DemoTest.java	6.0	class	Redis60DemoTest	line=31
java\com\example\gavel\demo\structure\Redis60DemoTest.java	6.0	method	setKeepTtlPreservesRemainingTtlWhilePlainSetClearsIt	line=66
java\com\example\gavel\demo\structure\Redis60DemoTest.java	6.0	method	scanByTypeFiltersServerSideAcrossFullCursorLoop	line=93
java\com\example\gavel\demo\structure\Redis62DemoTest.java	6.2	method	getDelReadsAndDeletesAtomically	line=59
java\com\example\gavel\demo\structure\Redis62DemoTest.java	6.2	method	getExPersistReadsValueAndRemovesTtl	line=76
java\com\example\gavel\demo\structure\Redis62DemoTest.java	6.2	method	copyRespectsReplaceFlagAndCarriesTtl	line=93
java\com\example\gavel\demo\structure\Redis62DemoTest.java	6.2	method	smismemberReturnsPerMemberFlagsInOrder	line=121
java\com\example\gavel\demo\structure\Redis62DemoTest.java	6.2	method	zaddGtOnlyRaisesAndLtOnlyLowers	line=138
java\com\example\gavel\demo\structure\Redis62DemoTest.java	6.2	method	zdiffAndZunionComputeServerSide	line=167
java\com\example\gavel\demo\structure\Redis70DemoTest.java	7.0	method	sintercardCountsIntersectionWithLimitShortCircuit	line=62
java\com\example\gavel\demo\structure\Redis70DemoTest.java	7.0	method	lmpopPicksFirstNonEmptyQueueInDeclaredOrder	line=82
java\com\example\gavel\demo\structure\Redis70DemoTest.java	7.0	method	zmpopMinPopsLowestScoresAcrossQueues	line=107
java\com\example\gavel\demo\structure\Redis70DemoTest.java	7.0	method	expireTimeReturnsAbsoluteEpochSeconds	line=131
java\com\example\gavel\demo\structure\Redis70DemoTest.java	7.0	method	functionLoadCallDeleteLifecycle	line=156
java\com\example\gavel\demo\structure\Redis74DemoTest.java	7.4	method	fieldTtlLifecycleSetQueryPersist	line=61
java\com\example\gavel\demo\structure\Redis74DemoTest.java	7.4	method	smallHashEncodingSwitchesToListpackexWithFieldTtl	line=97
java\com\example\gavel\demo\structure\Redis80DemoTest.java	8.0	method	hsetexWritesValueAndFieldTtlInOneCommand	line=54
java\com\example\gavel\demo\structure\Redis80DemoTest.java	8.0	method	hgetexRenewSlidesTtlAndPersistTurnsPermanent	line=78
java\com\example\gavel\demo\structure\Redis80DemoTest.java	8.0	method	hgetdelReadsOnceAndDeletesFieldAtomically	line=106
java\com\example\gavel\demo\structure\Redis82DemoTest.java	8.2	method	xackdelConfirmsAndDeletesWhenLastReference	line=56
java\com\example\gavel\demo\structure\Redis82DemoTest.java	8.2	method	xackdelAndXdelExRespectOtherGroupReferences	line=90
java\com\example\gavel\demo\structure\RMapCacheDemoTest.java	7.4	method	nativeTtlLifecyclePutQueryAndClearExpire	line=135
java\com\example\gavel\demo\structure\ShardedPubSubDemoTest.java	7.0	method	spublishWithoutSubscribersReturnsZero	line=67
java\com\example\gavel\demo\structure\ShardedPubSubDemoTest.java	7.0	method	nativeSpublishReachesRedissonSubscriberAndViceVersa	line=85
java\com\example\gavel\demo\structure\VectorSetDemoTest.java	8.0	method	vaddVembVdimensionRoundTripWithQuantizationTolerance	line=62
java\com\example\gavel\demo\structure\VectorSetDemoTest.java	8.0	method	vsimRanksByCosineSimilarityAndVremRemoves	line=94
java\com\example\gavel\messaging\DealStreamServiceTest.java	6.2	method	autoclaimRecoversCrashedMessagesInOneCommand	line=170
java\com\example\gavel\messaging\DealStreamServiceTest.java	8.2	method	ackDelAndXdelReturnPerIdStatusCodes	line=192
java\com\example\gavel\messaging\ReliableListQueueTest.java	6.2	method	lmoveLifecycleKeepsTaskAlwaysInSomeSegment	line=109
java\com\example\gavel\messaging\ReliableListQueueTest.java	6.2	method	blmoveBlocksOnEmptyAndWakesOnData	line=147
java\com\example\gavel\messaging\ReliableListQueueTest.java	6.2	method	emptyQueueOperationsAreNormalBranches	line=167
java\com\example\gavel\scenario\TagServiceTest.java	6.2	method	batchMembershipPreservesRequestOrder	line=157
java\com\example\gavel\scenario\TagServiceTest.java	7.0	method	intercardCountsBothTagAndWatchlist	line=176
java\com\example\gavel\scenario\VenueServiceTest.java	6.2	method	nearbyViaSearchMatchesBaselineSemantics	line=119
java\com\example\gavel\support\RedisVersionCondition.java	7.4	method	?	line=17
java\com\example\gavel\support\RequiresRedisVersion.java	7.4	method	?	line=19
```

源码全量扫描的精确对账（与 run5 逐条吻合）：**43 处 `@RequiresRedisVersion` 出现 − 5 处 javadoc 提及 − 2 个私有静态靶方法（VersionGuardTest 的 requires74/requires50，反射靶不被 JUnit 执行）= 36 个真实守卫注解 = 35 方法级 + 1 类级（LuaFunctionsDemoTest，覆盖 2 个测试方法）→ 35 + 2 = 37 skip**。

按「特性适用版本」分布（执行版本均为本地内嵌 5.0.14.1，故全部 SKIP；云 8.2.13 上全部放行真跑）：

| 门槛（特性适用版本） | skip 数 | 代表命令/语义（自哪个版本起可用） |
|---|---|---|
| ≥ 6.0 | 2 | SET KEEPTTL、SCAN TYPE（6.0） |
| ≥ 6.2 | 14 | GETDEL/GETEX/COPY/SMISMEMBER/ZADD GT·LT/ZDIFF·ZUNION/XAUTOCLAIM/LMOVE·BLMOVE/GEOSEARCH（6.2）；含 M2 原生 ZADD GT 与 Lua 路线成对护栏 ×1 |
| ≥ 7.0 | 10 | SINTERCARD LIMIT/LMPOP/ZMPOP/EXPIRETIME/FUNCTION 族/SPUBLISH（7.0）；含 M6 Functions ×2 |
| ≥ 7.4 | 3 | HEXPIRE 字段级 TTL 生命周期、listpackex 编码切换、RMapCache 原生 TTL（7.4） |
| ≥ 8.0 | 5 | HSETEX/HGETEX/HGETDEL 命令族、VectorSet VADD/VEMB/VSIM/VREM（8.0，注意不是 7.4） |
| ≥ 8.2 | 3 | XACKDEL/XDELEX 与 per-id 状态码（8.2） |
| **合计** | **37** | 2+14+10+3+5+3=37 ✓ |

按承载类分布（16 个类）：BidServiceTest 1、VenueControllerTest 1、LuaFunctionsDemoTest 2（类级）、Redis60DemoTest 2、Redis62DemoTest 6、Redis70DemoTest 5、Redis74DemoTest 2、Redis80DemoTest 3、Redis82DemoTest 2、RMapCacheDemoTest 1、ShardedPubSubDemoTest 2、VectorSetDemoTest 2、DealStreamServiceTest 2（6.2+8.2 各一）、ReliableListQueueTest 3、TagServiceTest 2（6.2+7.0 各一）、VenueServiceTest 1——合计 37 ✓。模块归属 M2×1 + M3×34 + M6×2 = 37（第一章矩阵已给出，第八章云放行矩阵第三处独立复核）。

下面是本地 run5 的权威汇总：115 个测试类逐类计数、TOTAL 行、**37 条 SKIP DETAIL 逐字**（原因统一格式「需要 Redis >= X，实际 5.0.14.1（127.0.0.1:59427），跳过」——59427 是该轮共享内嵌实例的随机端口）、JaCoCo 本地值与门禁判定：

```text
com.example.gavel.auction.HammerFallServiceTest tests=10 failures=0 errors=0 skipped=0 green=10
com.example.gavel.auth.SocialLoginServiceTest tests=7 failures=0 errors=0 skipped=0 green=7
com.example.gavel.auth.TokenAuthServiceTest tests=5 failures=0 errors=0 skipped=0 green=5
com.example.gavel.bid.AtomicStockServiceTest tests=5 failures=0 errors=0 skipped=0 green=5
com.example.gavel.bid.AuctionStartLatchServiceTest tests=5 failures=0 errors=0 skipped=0 green=5
com.example.gavel.bid.BidReceiptTest tests=3 failures=0 errors=0 skipped=0 green=3
com.example.gavel.bid.BidServiceTest tests=14 failures=0 errors=0 skipped=1 green=13
com.example.gavel.bid.PaddleSemaphoreServiceTest tests=5 failures=0 errors=0 skipped=0 green=5
com.example.gavel.cache.CategoryServiceTest tests=4 failures=0 errors=0 skipped=0 green=4
com.example.gavel.cache.HotLotServiceTest tests=6 failures=0 errors=0 skipped=0 green=6
com.example.gavel.cache.LotCacheServiceTest tests=5 failures=0 errors=0 skipped=0 green=5
com.example.gavel.cache.LotConsistencyServiceTest tests=5 failures=0 errors=0 skipped=0 green=5
com.example.gavel.cache.RandomTtlAntiAvalancheTest tests=3 failures=0 errors=0 skipped=0 green=3
com.example.gavel.cache.WarmupServiceTest tests=4 failures=0 errors=0 skipped=0 green=4
com.example.gavel.CommonInfrastructureTest tests=7 failures=0 errors=0 skipped=0 green=7
com.example.gavel.controller.BidControllerRateLimitIntegrationTest tests=1 failures=0 errors=0 skipped=0 green=1
com.example.gavel.controller.BidControllerTest tests=7 failures=0 errors=0 skipped=0 green=7
com.example.gavel.controller.CategoryControllerTest tests=5 failures=0 errors=0 skipped=0 green=5
com.example.gavel.controller.CheckinControllerTest tests=2 failures=0 errors=0 skipped=0 green=2
com.example.gavel.controller.HammerControllerTest tests=5 failures=0 errors=0 skipped=0 green=5
com.example.gavel.controller.LotControllerTest tests=4 failures=0 errors=0 skipped=0 green=4
com.example.gavel.controller.RankControllerTest tests=4 failures=0 errors=0 skipped=0 green=4
com.example.gavel.controller.RankViewContractTest tests=3 failures=0 errors=0 skipped=0 green=3
com.example.gavel.controller.SessionControllerTest tests=2 failures=0 errors=0 skipped=0 green=2
com.example.gavel.controller.SettlementControllerTest tests=8 failures=0 errors=0 skipped=0 green=8
com.example.gavel.controller.UvControllerTest tests=3 failures=0 errors=0 skipped=0 green=3
com.example.gavel.controller.VenueControllerTest tests=3 failures=0 errors=0 skipped=1 green=2
com.example.gavel.controller.WatchlistControllerTest tests=3 failures=0 errors=0 skipped=0 green=3
com.example.gavel.demo.auth.JdkSerializerKeyDemoTest tests=4 failures=0 errors=0 skipped=0 green=4
com.example.gavel.demo.auth.TokenCheckOnlyDemoTest tests=5 failures=0 errors=0 skipped=0 green=5
com.example.gavel.demo.auth.TokenNoLogoutDemoTest tests=3 failures=0 errors=0 skipped=0 green=3
com.example.gavel.demo.cache.BigKeyDemoTest tests=3 failures=0 errors=0 skipped=0 green=3
com.example.gavel.demo.cache.CacheSwitchNativeInterceptorDemoTest tests=2 failures=0 errors=0 skipped=0 green=2
com.example.gavel.demo.cache.KeysBlockingDemoTest tests=4 failures=0 errors=0 skipped=0 green=4
com.example.gavel.demo.cache.RebuildEvolutionDemoTest tests=4 failures=0 errors=0 skipped=0 green=4
com.example.gavel.demo.cache.ScanIteratorDemoTest tests=3 failures=0 errors=0 skipped=0 green=3
com.example.gavel.demo.lock.LeaseTooShortDemoTest tests=2 failures=0 errors=0 skipped=0 green=2
com.example.gavel.demo.lock.SetThenExpireDemoTest tests=3 failures=0 errors=0 skipped=0 green=3
com.example.gavel.demo.lock.SpinNoBackoffDemoTest tests=2 failures=0 errors=0 skipped=0 green=2
com.example.gavel.demo.lock.TokenCheckOnlyDemoTest tests=2 failures=0 errors=0 skipped=0 green=2
com.example.gavel.demo.lua.LuaAtomicityDemoTest tests=4 failures=0 errors=0 skipped=0 green=4
com.example.gavel.demo.lua.LuaClusterNotesDemoTest tests=3 failures=0 errors=0 skipped=0 green=3
com.example.gavel.demo.lua.LuaControlFlowDemoTest tests=6 failures=0 errors=0 skipped=0 green=6
com.example.gavel.demo.lua.LuaDebugDemoTest tests=4 failures=0 errors=0 skipped=0 green=4
com.example.gavel.demo.lua.LuaFunctionDemoTest tests=6 failures=0 errors=0 skipped=0 green=6
com.example.gavel.demo.lua.LuaFunctionsDemoTest tests=2 failures=0 errors=0 skipped=2 green=0
com.example.gavel.demo.lua.LuaPcallDemoTest tests=4 failures=0 errors=0 skipped=0 green=4
com.example.gavel.demo.lua.LuaReturnConversionDemoTest tests=20 failures=0 errors=0 skipped=0 green=20
com.example.gavel.demo.lua.LuaSandboxDemoTest tests=6 failures=0 errors=0 skipped=0 green=6
com.example.gavel.demo.lua.LuaScriptCacheDemoTest tests=1 failures=0 errors=0 skipped=0 green=1
com.example.gavel.demo.lua.LuaSpringSerializerTrapDemoTest tests=5 failures=0 errors=0 skipped=0 green=5
com.example.gavel.demo.lua.LuaStringDemoTest tests=7 failures=0 errors=0 skipped=0 green=7
com.example.gavel.demo.lua.LuaSyntaxDemoTest tests=8 failures=0 errors=0 skipped=0 green=8
com.example.gavel.demo.lua.LuaTableDemoTest tests=6 failures=0 errors=0 skipped=0 green=6
com.example.gavel.demo.lua.RedisCallVsPcallDemoTest tests=4 failures=0 errors=0 skipped=0 green=4
com.example.gavel.demo.rate.DbCasStockDemoTest tests=4 failures=0 errors=0 skipped=0 green=4
com.example.gavel.demo.rate.FixedWindowBurstDemoTest tests=1 failures=0 errors=0 skipped=0 green=1
com.example.gavel.demo.structure.BrpopTimeoutDemoTest tests=2 failures=0 errors=0 skipped=0 green=2
com.example.gavel.demo.structure.Redis60DemoTest tests=2 failures=0 errors=0 skipped=2 green=0
com.example.gavel.demo.structure.Redis62DemoTest tests=6 failures=0 errors=0 skipped=6 green=0
com.example.gavel.demo.structure.Redis70DemoTest tests=5 failures=0 errors=0 skipped=5 green=0
com.example.gavel.demo.structure.Redis74DemoTest tests=2 failures=0 errors=0 skipped=2 green=0
com.example.gavel.demo.structure.Redis80DemoTest tests=3 failures=0 errors=0 skipped=3 green=0
com.example.gavel.demo.structure.Redis82DemoTest tests=2 failures=0 errors=0 skipped=2 green=0
com.example.gavel.demo.structure.RMapCacheDemoTest tests=3 failures=0 errors=0 skipped=1 green=2
com.example.gavel.demo.structure.ShardedPubSubDemoTest tests=2 failures=0 errors=0 skipped=2 green=0
com.example.gavel.demo.structure.SnowflakeDemoTest tests=7 failures=0 errors=0 skipped=0 green=7
com.example.gavel.demo.structure.VectorSetDemoTest tests=2 failures=0 errors=0 skipped=2 green=0
com.example.gavel.demo.transaction.RuntimeErrorDemoTest tests=2 failures=0 errors=0 skipped=0 green=2
com.example.gavel.demo.transaction.SyntaxErrorDemoTest tests=2 failures=0 errors=0 skipped=0 green=2
com.example.gavel.demo.transaction.WatchCasDemoTest tests=4 failures=0 errors=0 skipped=0 green=4
com.example.gavel.EmbeddedRedisStartupTest tests=2 failures=0 errors=0 skipped=0 green=2
com.example.gavel.EntityJacksonRoundTripTest tests=2 failures=0 errors=0 skipped=0 green=2
com.example.gavel.H2SchemaSmokeTest tests=2 failures=0 errors=0 skipped=0 green=2
com.example.gavel.interceptor.TokenInterceptorTest tests=8 failures=0 errors=0 skipped=0 green=8
com.example.gavel.lock.IdempotentTokenServiceTest tests=6 failures=0 errors=0 skipped=0 green=6
com.example.gavel.lock.ReadWriteLockCacheServiceTest tests=6 failures=0 errors=0 skipped=0 green=6
com.example.gavel.lock.RedissonLockServiceTest tests=7 failures=0 errors=0 skipped=0 green=7
com.example.gavel.lock.SimpleRedisLockTest tests=8 failures=0 errors=0 skipped=0 green=8
com.example.gavel.messaging.BidBroadcastListenerTest tests=3 failures=0 errors=0 skipped=0 green=3
com.example.gavel.messaging.DealStreamServiceTest tests=4 failures=0 errors=0 skipped=2 green=2
com.example.gavel.messaging.DelayQueueServiceTest tests=5 failures=0 errors=0 skipped=0 green=5
com.example.gavel.messaging.DelayTaskDispatcherTest tests=5 failures=0 errors=0 skipped=0 green=5
com.example.gavel.messaging.PipelineBatchServiceTest tests=3 failures=0 errors=0 skipped=0 green=3
com.example.gavel.messaging.RedissonDelayQueueServiceTest tests=3 failures=0 errors=0 skipped=0 green=3
com.example.gavel.messaging.ReliableListQueueTest tests=5 failures=0 errors=0 skipped=3 green=2
com.example.gavel.ratelimit.FixedWindowRateLimiterTest tests=4 failures=0 errors=0 skipped=0 green=4
com.example.gavel.ratelimit.RateLimitAspectTest tests=7 failures=0 errors=0 skipped=0 green=7
com.example.gavel.ratelimit.RedissonRateLimiterTest tests=6 failures=0 errors=0 skipped=0 green=6
com.example.gavel.ratelimit.SlidingWindowRateLimiterTest tests=4 failures=0 errors=0 skipped=0 green=4
com.example.gavel.ratelimit.TokenBucketRateLimiterTest tests=5 failures=0 errors=0 skipped=0 green=5
com.example.gavel.RedisScriptsTest tests=4 failures=0 errors=0 skipped=0 green=4
com.example.gavel.RedissonLockSmokeTest tests=2 failures=0 errors=0 skipped=0 green=2
com.example.gavel.RedisTemplateJacksonRoundTripTest tests=1 failures=0 errors=0 skipped=0 green=1
com.example.gavel.repository.AuctionSessionRepositoryTest tests=3 failures=0 errors=0 skipped=0 green=3
com.example.gavel.repository.BidRecordRepositoryTest tests=4 failures=0 errors=0 skipped=0 green=4
com.example.gavel.repository.DealOrderRepositoryTest tests=5 failures=0 errors=0 skipped=0 green=5
com.example.gavel.repository.LotCategoryRepositoryTest tests=3 failures=0 errors=0 skipped=0 green=3
com.example.gavel.repository.LotRepositoryTest tests=5 failures=0 errors=0 skipped=0 green=5
com.example.gavel.repository.UserRepositoryTest tests=4 failures=0 errors=0 skipped=0 green=4
com.example.gavel.repository.VenueRepositoryTest tests=3 failures=0 errors=0 skipped=0 green=3
com.example.gavel.scenario.CheckinServiceTest tests=4 failures=0 errors=0 skipped=0 green=4
com.example.gavel.scenario.IdServiceTest tests=4 failures=0 errors=0 skipped=0 green=4
com.example.gavel.scenario.RankServiceTest tests=4 failures=0 errors=0 skipped=0 green=4
com.example.gavel.scenario.SessionIndexServiceTest tests=4 failures=0 errors=0 skipped=0 green=4
com.example.gavel.scenario.TagServiceTest tests=6 failures=0 errors=0 skipped=2 green=4
com.example.gavel.scenario.UvServiceTest tests=3 failures=0 errors=0 skipped=0 green=3
com.example.gavel.scenario.VenueServiceTest tests=4 failures=0 errors=0 skipped=1 green=3
com.example.gavel.scenario.WatchlistServiceTest tests=5 failures=0 errors=0 skipped=0 green=5
com.example.gavel.session.SessionUserServiceTest tests=7 failures=0 errors=0 skipped=0 green=7
com.example.gavel.settlement.SettlementServiceTest tests=16 failures=0 errors=0 skipped=0 green=16
com.example.gavel.util.RedisCacheSwitchOffTest tests=4 failures=0 errors=0 skipped=0 green=4
com.example.gavel.util.RedisCacheUtilTest tests=4 failures=0 errors=0 skipped=0 green=4
com.example.gavel.util.ScanCleanupUtilTest tests=4 failures=0 errors=0 skipped=0 green=4
com.example.gavel.VersionGuardTest tests=4 failures=0 errors=0 skipped=0 green=4

TOTAL tests=512 failures=0 errors=0 skipped=37 green=475 (classes=115)

--- SKIP DETAIL ---
SKIP com.example.gavel.bid.BidServiceTest.nativeZaddGtEquivalentToLuaRoute reason=需要 Redis >= 6.2，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.controller.VenueControllerTest.nearbySearchMatchesBaselineSemantics reason=需要 Redis >= 6.2，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.demo.lua.LuaFunctionsDemoTest.replaceListDeleteFlush reason=需要 Redis >= 7.0，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.demo.lua.LuaFunctionsDemoTest.loadFcallAndReadOnly reason=需要 Redis >= 7.0，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.demo.structure.Redis60DemoTest.setKeepTtlPreservesRemainingTtlWhilePlainSetClearsIt reason=需要 Redis >= 6.0，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.demo.structure.Redis60DemoTest.scanByTypeFiltersServerSideAcrossFullCursorLoop reason=需要 Redis >= 6.0，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.demo.structure.Redis62DemoTest.zdiffAndZunionComputeServerSide reason=需要 Redis >= 6.2，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.demo.structure.Redis62DemoTest.getDelReadsAndDeletesAtomically reason=需要 Redis >= 6.2，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.demo.structure.Redis62DemoTest.zaddGtOnlyRaisesAndLtOnlyLowers reason=需要 Redis >= 6.2，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.demo.structure.Redis62DemoTest.getExPersistReadsValueAndRemovesTtl reason=需要 Redis >= 6.2，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.demo.structure.Redis62DemoTest.smismemberReturnsPerMemberFlagsInOrder reason=需要 Redis >= 6.2，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.demo.structure.Redis62DemoTest.copyRespectsReplaceFlagAndCarriesTtl reason=需要 Redis >= 6.2，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.demo.structure.Redis70DemoTest.functionLoadCallDeleteLifecycle reason=需要 Redis >= 7.0，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.demo.structure.Redis70DemoTest.zmpopMinPopsLowestScoresAcrossQueues reason=需要 Redis >= 7.0，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.demo.structure.Redis70DemoTest.lmpopPicksFirstNonEmptyQueueInDeclaredOrder reason=需要 Redis >= 7.0，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.demo.structure.Redis70DemoTest.sintercardCountsIntersectionWithLimitShortCircuit reason=需要 Redis >= 7.0，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.demo.structure.Redis70DemoTest.expireTimeReturnsAbsoluteEpochSeconds reason=需要 Redis >= 7.0，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.demo.structure.Redis74DemoTest.fieldTtlLifecycleSetQueryPersist reason=需要 Redis >= 7.4，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.demo.structure.Redis74DemoTest.smallHashEncodingSwitchesToListpackexWithFieldTtl reason=需要 Redis >= 7.4，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.demo.structure.Redis80DemoTest.hsetexWritesValueAndFieldTtlInOneCommand reason=需要 Redis >= 8.0，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.demo.structure.Redis80DemoTest.hgetdelReadsOnceAndDeletesFieldAtomically reason=需要 Redis >= 8.0，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.demo.structure.Redis80DemoTest.hgetexRenewSlidesTtlAndPersistTurnsPermanent reason=需要 Redis >= 8.0，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.demo.structure.Redis82DemoTest.xackdelAndXdelExRespectOtherGroupReferences reason=需要 Redis >= 8.2，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.demo.structure.Redis82DemoTest.xackdelConfirmsAndDeletesWhenLastReference reason=需要 Redis >= 8.2，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.demo.structure.RMapCacheDemoTest.nativeTtlLifecyclePutQueryAndClearExpire reason=需要 Redis >= 7.4，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.demo.structure.ShardedPubSubDemoTest.nativeSpublishReachesRedissonSubscriberAndViceVersa reason=需要 Redis >= 7.0，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.demo.structure.ShardedPubSubDemoTest.spublishWithoutSubscribersReturnsZero reason=需要 Redis >= 7.0，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.demo.structure.VectorSetDemoTest.vsimRanksByCosineSimilarityAndVremRemoves reason=需要 Redis >= 8.0，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.demo.structure.VectorSetDemoTest.vaddVembVdimensionRoundTripWithQuantizationTolerance reason=需要 Redis >= 8.0，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.messaging.DealStreamServiceTest.ackDelAndXdelReturnPerIdStatusCodes reason=需要 Redis >= 8.2，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.messaging.DealStreamServiceTest.autoclaimRecoversCrashedMessagesInOneCommand reason=需要 Redis >= 6.2，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.messaging.ReliableListQueueTest.emptyQueueOperationsAreNormalBranches reason=需要 Redis >= 6.2，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.messaging.ReliableListQueueTest.lmoveLifecycleKeepsTaskAlwaysInSomeSegment reason=需要 Redis >= 6.2，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.messaging.ReliableListQueueTest.blmoveBlocksOnEmptyAndWakesOnData reason=需要 Redis >= 6.2，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.scenario.TagServiceTest.batchMembershipPreservesRequestOrder reason=需要 Redis >= 6.2，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.scenario.TagServiceTest.intercardCountsBothTagAndWatchlist reason=需要 Redis >= 7.0，实际 5.0.14.1（127.0.0.1:59427），跳过
SKIP com.example.gavel.scenario.VenueServiceTest.nearbyViaSearchMatchesBaselineSemantics reason=需要 Redis >= 6.2，实际 5.0.14.1（127.0.0.1:59427），跳过

--- JACOCO (gate: BUNDLE LINE COVEREDRATIO >= 0.80, excludes GavelAuctionApplication) ---
LINE covered=2754 missed=616 ratio=0.8172
INSTRUCTION covered=11697 missed=3956 ratio=0.7473
BRANCH covered=538 missed=379 ratio=0.5867
JACOCO-LINE-GATE=PASS (>=0.80)
```

读这份汇总抓四点：① `TOTAL tests=512 failures=0 errors=0 skipped=37 green=475 (classes=115)`——475+37=512，skip 与绿泾渭分明；② 37 条 SKIP 的原因全部是**版本不满足**，无一条「无法探测版本」，说明守卫求值时坐标链健康；③ JaCoCo `LINE covered=2754 missed=616 ratio=0.8172`，门禁 `BUNDLE LINE ≥ 0.80` PASS（排除启动类 GavelAuctionApplication）——**这是本地口径**，云口径 0.940184 在第七/八章，两者绝不混用；④ 云侧守卫矩阵的口径是 **17 承载类 / 69 tests**：16 个 skip 承载类的全部 65 个 test + VersionGuardTest 自身 4 个 test（元测试类无 skip）= 69，与本地 37 skip 是同一套守卫的两种版本结局。

最后诚实标注一个**推断而非实测**的数字：embedded-redis 的 Linux amd64 二进制是 6.2.6-v5（第二章探针已钉死 jar 结构），若 Linux CI 跑 default 轮，内嵌版本升到 6.2.x，则 ≥6.0 与 ≥6.2 的 16 个守卫放行，**预期 skip = 37 − 16 = 21**。但「结构钉死 ≠ runtime 钉死」——6.2.6-v5 是构建号，运行时自报版本须 Linux 实证后方可作数，本文写作时该推断**未经 Linux runtime 验证**，只作预期参考。这正是「执行版本 vs 特性适用版本」双标注的价值：换平台只换执行版本，守卫门槛不动，skip 数随实际版本自动重算。

## 四、测试隔离实战：共享 H2 污染、键台账与限流 flaky

第三章的设施让测试「连得上、判得准」，本章解决「**互不踩**」。共享是性能设计，隔离是正确性纪律——两者必须同时成立。本章四个战场全部来自真实修复链（run2/run3 的失败原文逐字在下），不是假想敌。

### 4.1 三份共享资源与隔离工具箱

这套测试里有三份**跨测试类共享**的资源，每一份都是潜在污染源：

1. **H2 命名内存库**：`jdbc:h2:mem:gavel;DB_CLOSE_DELAY=-1`——命名库 + 延迟关闭意味着**最后一个连接断开后库仍存活**，整个 JVM 期间只有一份。
2. **Redis 键空间**：default 轮是 JVM 级共享内嵌单例（第三章），external 轮是云 db15——所有类写同一个键空间。
3. **Spring 上下文缓存**：相同配置的测试类复用同一个容器 → 连带复用容器里的单例 Bean、`@TestInstance(PER_CLASS)` 的实例字段与 mock。**schema.sql/data.sql 只在上下文首次创建时执行一次**，后续类不会重跑——残留行永久存活。

对应的隔离工具箱（本章逐一展开，退出钩子整文件在第七章）：

| 污染形态 | 隔离手段 | 清场时机 |
|---|---|---|
| H2 残留行破坏种子计数断言 | 主键登记 + `@AfterAll` 按逻辑 FK 序定向 DELETE | 类结束 |
| 测试自造键残留 | `TestKeyCleanup`：runId 前缀 SCAN + UNLINK | 类结束 |
| 真实业务键残留（前缀扫不到） | `TestKeyLedger`：写入前登记 + 精确 UNLINK | 类结束 |
| 派生 id 模回绕跨类撞键 | 类间独占基址段 + `AtomicLong` 递增（去模） | 派生时即唯一 |
| PER_CLASS 共享 mock 调用记录串扰 | `@AfterEach clearInvocations` | 每方法结束 |
| JVM 内不可删的键（poller 竞态/布隆同生命周期/hash-tag 逃逸） | `ExternalResidualCleanup` 退出钩子 | JVM 退出 |

三条全局铁律先立住：**绝不 FLUSHDB/FLUSHALL**（会清掉别人的数据与冻结种子）、**绝不 KEYS \***（O(N) 全量阻塞服务端，危险命令治理见 27 篇）、**清理失败必须让测试红掉**（静默吞掉会把污染留给下一轮，是更隐蔽的故障）。

### 4.2 H2 跨类污染：expected 2 but was 8

run2 的失败是这套共享机制的第一次实弹演习。HammerFallServiceTest（事务落槌）为验证「DB 订单 + Redis 成交事件 + 延时任务」三产出，**新插了 6 个场次、8 个拍品**及出价/订单行；它的 `@AfterAll` 只清了 Redis 键，**没清 DB 行**。后续 WarmupServiceTest 复用同一上下文与同一 H2，按冻结种子基线断言 `warmupAll()` 返回 `sessions()==2`——实际读到 **8**（2 种子 + 6 残留）。两个方法同根因失败，surefire 原文逐字：

```text
-------------------------------------------------------------------------------
Test set: com.example.gavel.cache.WarmupServiceTest
-------------------------------------------------------------------------------
Tests run: 4, Failures: 2, Errors: 0, Skipped: 0, Time elapsed: 0.377 s <<< FAILURE! -- in com.example.gavel.cache.WarmupServiceTest
com.example.gavel.cache.WarmupServiceTest.warmupAllPopulatesFiveKeyFamilies -- Time elapsed: 0.077 s <<< FAILURE!
org.opentest4j.AssertionFailedError: 

expected: 2
 but was: 8
	at com.example.gavel.cache.WarmupServiceTest.warmupAllPopulatesFiveKeyFamilies(WarmupServiceTest.java:94)
	at java.base/java.lang.reflect.Method.invoke(Method.java:580)
	at java.base/java.util.ArrayList.forEach(ArrayList.java:1596)
	at java.base/java.util.ArrayList.forEach(ArrayList.java:1596)

com.example.gavel.cache.WarmupServiceTest.warmupIsIdempotentOnRepeat -- Time elapsed: 0.127 s <<< FAILURE!
org.opentest4j.AssertionFailedError: 

expected: 2
 but was: 8
	at com.example.gavel.cache.WarmupServiceTest.warmupIsIdempotentOnRepeat(WarmupServiceTest.java:143)
	at java.base/java.lang.reflect.Method.invoke(Method.java:580)
	at java.base/java.util.ArrayList.forEach(ArrayList.java:1596)
	at java.base/java.util.ArrayList.forEach(ArrayList.java:1596)
```

修复不是「让 Warmup 别数行数」，而是**让 HammerFall 自己清场**（污染者负责纪律）：

- **主键登记**：实例字段 `createdSessionIds`/`createdLotIds` 两个列表，插一行登记一个主键。`@TestInstance(PER_CLASS)` 生命周期让非静态 `@AfterAll` 能访问实例登记列表（PER_METHOD 下 `@AfterAll` 必须静态，拿不到实例字段）。
- **按逻辑 FK 序定向 DELETE**：`bid_record`、`deal_order` 都引用 `lot_id`，先按登记 lotId 删两张子表 → 再删 `lot` → 最后删 `auction_session`。schema 虽未建物理外键，**按依赖序删是绝不碰种子的纪律**——种子 2 场次/8 拍品分毫不动。用 `JdbcTemplate` 而非仓储：仓储接口冻结、没有删除方法，**不为测试改生产签名**。
- **JUnit 保证测试失败也执行 `@AfterAll`**——清场不依赖测试绿。
- 同款纪律推广到 DelayTaskDispatcherTest：它插的 CLOSED/PAID 终态订单不清就永久残留，破坏后续类「0 订单」种子基线；`deal_order` 无子表依赖，单表按登记主键 DELETE 即完整。

为什么不用 `@DirtiesContext` 或每类独立库？前者把上下文标记为脏、后续类全部重建容器——秒级开销乘以几十个类，且摧毁上下文缓存复用这套共享设计的前提；后者要每类重跑 schema/data，同样昂贵。**共享 + 登记 + 定向清场**是 O(登记行数) 的最小代价方案。配套细节还有两条实测抓出的坑：出价 userId 各测试专属（991/992/993/994），订单数断言按 `findByUserId` 定向查不碰他测试数据；号段键预置 nanoTime 大基数——各测试独立从 1 起会发同一个 GV1 订单号，共享库 `order_no` UNIQUE 必撞。

### 4.3 Redis 键空间：单一来源 + 双工具分工

键隔离的前提是**键名可全局审计**。全平台键前缀/通道名集中在 `RedisKeyConstants` 一次给全，严禁各代码手写字符串前缀——散落手写必然拼写漂移（`gavel:lot:detail` 与 `gavel:lot:details` 并存），缓存互不命中、清理脚本漏键。命名规范：全小写 + 冒号分层 + 前缀常量以冒号结尾（使用时直接拼业务 id）；冒号分层不是语法要求而是社区约定——redis-cli 与多数 GUI 按冒号折叠树形目录，`SCAN MATCH gavel:lot:*` 也能按层精确清理。测试隔离专用常量只有一个：`TEST_PREFIX = "gavel:test:"`。整文件：

```java
package com.example.gavel.common;

/**
 * 【文章 27-16】Redis 键名单一来源：全平台所有键前缀/通道名在此一次给全。
 *
 * <p>业务作用：五个模块（缓存/锁与并发对象/数据结构与消息/认证与结算/运维）
 * 都引用本类常量拼键，严禁在各自代码里手写字符串前缀——散落的手写前缀
 * 必然出现拼写漂移（gavel:lot:detail 与 gavel:lot:details 并存），
 * 缓存互不命中、清理脚本漏键，排查成本极高。单一来源让键空间可全局审计。
 *
 * <p>命名规范：全小写 + 冒号分层 + 前缀常量以冒号结尾（使用时直接拼业务 id，
 * 如 LOT_DETAIL + lotId）；无尾冒号的常量是"完整键名/通道名/组名"，直接使用。
 * 冒号分层不是语法要求而是社区约定：redis-cli 与多数 GUI 按冒号折叠树形目录，
 * SCAN MATCH gavel:lot:* 也能按层精确清理。
 *
 * <p>语法机制：final 类 + 私有构造 + public static final String——
 * 常量类不可实例化不可继承；String 常量在编译期内联到使用方，零运行期开销。
 */
public final class RedisKeyConstants {

    /** 【文章 27-16】工具类禁实例化：私有构造堵死 new，所有成员皆静态常量 */
    private RedisKeyConstants() {
    }

    // ---------- M1 缓存一致性 ----------

    /** 拍品详情缓存：LOT_DETAIL + lotId → 拍品 JSON（Cache-Aside 主战场） */
    public static final String LOT_DETAIL = "gavel:lot:detail:";

    /** 分类树缓存：LOT_CATEGORY + categoryId → 分类 JSON */
    public static final String LOT_CATEGORY = "gavel:lot:category:";

    /** 场次索引（LIST）：SESSION_INDEX + sessionId → 该场次拍品 id 的 List */
    public static final String SESSION_INDEX = "gavel:session:index:";

    /** 热点拍品逻辑过期缓存：HOT_LOT + lotId → 带逻辑过期时间的包装 JSON */
    public static final String HOT_LOT = "gavel:hot:lot:";

    /** 拍品布隆过滤器（Redisson RBloomFilter）：拦截不存在的 lotId 防穿透 */
    public static final String BLOOM_LOT = "gavel:bloom:lot";

    // ---------- M2 锁 / 限流 / 幂等 / 并发对象 ----------

    /** 分布式锁：LOCK + 业务名:业务id（如 LOCK + "lot:" + lotId 落槌互斥） */
    public static final String LOCK = "gavel:lock:";

    /** 限流器：RATE + 维度:标识（如 RATE + "bid:" + userId 出价频率） */
    public static final String RATE = "gavel:rate:";

    /** 幂等占位：IDEMPOTENT + 请求唯一号，SETNX 成功才放行 */
    public static final String IDEMPOTENT = "gavel:idempotent:";

    /** 出价去重：BID_DEDUP + lotId:userId:amount → 24h 内重复出价拦截 */
    public static final String BID_DEDUP = "gavel:bid:dedup:";

    /** 号牌信号量：SEMAPHORE_PADDLE + sessionId → 场次号牌余量 */
    public static final String SEMAPHORE_PADDLE = "gavel:semaphore:paddle:";

    /** 开拍倒计时门闩：LATCH_START + sessionId → 统一开拍信号 */
    public static final String LATCH_START = "gavel:latch:start:";

    /** 发号器（INCR）：ID_SEGMENT + 业务名（如 "order"）→ 原子自增发全局订单号 */
    public static final String ID_SEGMENT = "gavel:id:segment:";

    // ---------- M3 数据结构场景 / 消息 / 延时队列 ----------

    /** 出价排行榜（ZSET）：BID_RANK + lotId → member=userId, score=金额 */
    public static final String BID_RANK = "gavel:bid:rank:";

    /** 出价历史（LIST）：BID_HISTORY + lotId → 时间序出价流水 */
    public static final String BID_HISTORY = "gavel:bid:history:";

    /** 关注清单（HASH）：WATCHLIST + userId → Hash，field=lotId（关注的拍品） */
    public static final String WATCHLIST = "gavel:watchlist:";

    /** 签到（BITMAP）：CHECKIN + userId:yyyyMM → 当月每日签到位图 */
    public static final String CHECKIN = "gavel:checkin:";

    /** UV 统计（HyperLogLog）：UV + yyyyMMdd → 当日独立访客基数 */
    public static final String UV = "gavel:uv:";

    /** 附近预展场馆（GEO）：VENUE_GEO → member=venueId, 经纬度 */
    public static final String VENUE_GEO = "gavel:venue:geo:";

    /** 随机码映射（方向冻结：lotId→码，绝非码→lotId 反查）：
     *  键 = RANDOM_CODE + lotId，值 = randomCode（防遍历的拍品短码）。
     *  M1 预热写入：优先用 DB lot.random_code 现值；DB 为 null 才生成
     *  UUID 去横线，并 updateRandomCode 回写 DB 保持两边一致；
     *  M2 出价校验：GET 本键后 equals 请求码（键不存在降级跳过校验）；
     *  任何详情接口绝不返回该码——短码只作 URL 标识与出价凭证，
     *  不进响应体避免二次泄露（契约冻结值） */
    public static final String RANDOM_CODE = "gavel:lot:randomcode:";

    /** 延时队列（ZSET）：DELAY_QUEUE + "order"/"session" → member=JSON 载荷, score=执行时刻；
     *  轮询到期成员触发订单超时关闭/场次落槌等 */
    public static final String DELAY_QUEUE = "gavel:delay:";

    /** 成交事件 Stream：成交流水主通道 */
    public static final String STREAM_DEAL = "gavel:stream:deal:";

    /** Stream 消费组名（完整名，无尾冒号）：XGROUP CREATE 时使用 */
    public static final String STREAM_GROUP = "gavel-group";

    /** 出价 Pub/Sub 通道（完整名）：实时推送当前最高价 */
    public static final String PUBSUB_BID = "gavel:pubsub:bid";

    // ---------- M4 认证会话 / 结算 ----------

    /** 登录令牌：TOKEN + token → 用户上下文 JSON */
    public static final String TOKEN = "gavel:token:";

    /** 下单防重令牌：ORDER_TOKEN + userId → UUID（一次性消耗：提交订单时
     *  以 UUID 为 ARGV 执行 COMPARE_AND_DEL_SCRIPT，校验即消费） */
    public static final String ORDER_TOKEN = "gavel:order:token:";

    /** Spring Session 命名空间（完整名）：与 yml 的 spring.session.redis.namespace 一致 */
    public static final String SESSION_NAMESPACE = "gavel:session";

    // ---------- 测试隔离 ----------

    /** 测试键前缀：external 实测一律 TEST_PREFIX + runId + ":*"，SCAN/DEL 定向清理 */
    public static final String TEST_PREFIX = "gavel:test:";
}
```

清理工具按**键的出身**分两件，分工不可混：

- **`TestKeyCleanup`（测试自造键）**：每类持一个实例，`runId` 用 UUID 随机生成（多人/多次运行互不踩踏），键名一律 `keyPrefix()` = `TEST_PREFIX + runId + ":"` 开头。`@AfterAll` 调 `cleanup()`：`SCAN MATCH gavel:test:<runId>:* COUNT 500` 游标分批（O(1) 渐进遍历不阻塞服务端）→ 每批 UNLINK 异步释放（比 DEL 同步释放大对象更平滑）→ 游标回 "0" 即完成。坐标经 `RedisCoordinates` 解析，external 自动跟随云坐标 + db15；也可 `cleanup(15)` 显式钉库号。**测试里所有自造键必须以 keyPrefix() 开头，否则 cleanup 扫不到——残留即事故。**
- **`TestKeyLedger`（真实业务键）**：域服务测试（出价/幂等/号牌/门闩）必须走**真实业务键**（`BID_DEDUP+lotId`、`IDEMPOTENT+requestId`、`SEMAPHORE_PADDLE+sessionId`……），这些键不带测试前缀，前缀 SCAN 扫不到。评审裁定的定向清理纪律三步：① 测试用唯一业务 id（≥900000 或 nanoTime 派生），避开种子数据 1–8；② 每类维护「本类会写入哪些键」的登记清单，**写入前 register**（登记必须覆盖可能写入的全部键，含失败路径残留如毒值键）；③ `@AfterAll` 对登记清单精确 UNLINK。登记是 O(1) 内存操作，清理是 O(登记数) 批删。

两者的关键差异在**库号语义**：Ledger 的 `unlink` 走注入的 `StringRedisTemplate`，与测试写入同一连接工厂——内嵌落 db0、external 落 db15，清理天然与写入同库；Cleanup 走裸 `RespClient`，须显式传库号（第三章坐标契约的消费方）。Ledger 另有两个顺手性质：UNLINK 对不存在的键返回 0 不报错（登记了但降级路径没建的键无需剔除，清理幂等）；`LinkedHashSet` 去重保序（同键重复登记只删一次，清理日志可预测）。整文件两件：

```java
package com.example.gavel.support;

import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 【文章 27-16】测试键登记清单：业务前缀键的定向清理助手（供各模块测试复用）。
 *
 * <p>═══ 为什么需要它（与 TestKeyCleanup 的分工） ═══
 * TestKeyCleanup 按 "gavel:test:&lt;runId&gt;:*" 前缀 SCAN 清理——只适用于
 * 测试自造前缀键。但域服务测试（出价/幂等/号牌/门闩）必须走<b>真实业务键</b>
 * （BID_DEDUP+lotId、IDEMPOTENT+requestId、SEMAPHORE_PADDLE+sessionId……），
 * 这些键不带测试前缀，SCAN 前缀模式扫不到。 评审裁定的定向清理纪律：
 * <ol>
 *   <li>测试用唯一业务 id（≥900000 或 nanoTime 派生），避开种子数据 1-8；</li>
 *   <li>每个测试类维护"本类会写入哪些键"的登记清单，写入前 register；</li>
 *   <li>@AfterAll 对登记清单精确 UNLINK——绝不 FLUSHDB/FLUSHALL（会清掉
 *       别人的数据），绝不 KEYS *（O(N) 全量阻塞服务端）。</li>
 * </ol>
 * 本类就是第 2、3 步的载体：登记是 O(1) 内存操作，清理是 O(登记数) 的
 * UNLINK 批删（异步释放内存，比 DEL 同步释放大对象更平滑）。
 *
 * <p>═══ 机制说明（复用者必读） ═══
 * <ul>
 *   <li><b>库号跟随写连接</b>：unlink 走注入的 StringRedisTemplate，
 *       与测试写入用同一连接工厂——内嵌场景落 db0、external 场景落 db15，
 *       清理天然与写入同库，不会删错库（TestKeyCleanup 的 RespClient
 *       则需要显式传库号，这是两者的关键差异）；</li>
 *   <li><b>UNLINK 对不存在的键返回 0 不报错</b>：登记了但实际没写入的键
 *       （如降级路径不建键）无需剔除，清理幂等安全；</li>
 *   <li><b>LinkedHashSet 去重保序</b>：同一键重复登记只删一次，
 *       保序让清理日志可预测；本助手只在测试线程登记（@AfterAll 清理），
 *       无并发写入场景，不需要并发集合；</li>
 *   <li><b>用法</b>：构造注入 StringRedisTemplate 后 new 本助手，
 *       测试方法里 ledger.register(键)，@AfterAll 调 unlinkRegistered()。
 *       登记必须覆盖"可能写入"的全部键（含失败路径残留，如毒值键）。</li>
 * </ul>
 *
 * <p>语法机制：final 类不可继承；构造器注入模板（与主代码同款纪律）；
 * unlink(Collection) 是 RedisTemplate 对 UNLINK 命令的封装，返回删除数。
 */
public final class TestKeyLedger {

    /** 写入与清理共用的字符串模板：库号/坐标跟随连接工厂，两端一致 */
    private final StringRedisTemplate stringRedisTemplate;

    /** 登记清单：本测试类可能写入的全部业务键（去重保序） */
    private final Set<String> keys = new LinkedHashSet<>();

    /** 【文章 27-16】构造器注入：模板由测试类从 Spring 容器取得后传入 */
    public TestKeyLedger(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /** 【文章 27-16】登记一个键：写入前调用，@AfterAll 据此精确清理 */
    public void register(String key) {
        keys.add(key);
    }

    /** 【文章 27-16】批量登记：一次给齐本测试的全部潜在键 */
    public void registerAll(Collection<String> moreKeys) {
        keys.addAll(moreKeys);
    }

    /**
     * 【文章 27-16】精确清场：UNLINK 登记清单内全部键，返回实际删除数。
     * 空清单直接返回 0（不发命令）；清理后清单保留——重复调用幂等。
     */
    public long unlinkRegistered() {
        if (keys.isEmpty()) {
            return 0;
        }
        Long deleted = stringRedisTemplate.unlink(keys);
        return deleted == null ? 0 : deleted;
    }
}
```

```java
package com.example.gavel.support;

import com.example.gavel.common.RedisKeyConstants;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 【文章 27-16】测试键定向清理：只删自己 runId 的键，绝不越界。
 *
 * <p>业务作用：共享 Redis（内嵌单例/云端 db15）上跑测试，残留键会污染
 * 后续断言（如排行榜多出上一轮成员）。每个测试类持有一个本工具实例，
 * 键名一律 keyPrefix() + 业务名，@AfterAll 调 cleanup() 定向清场。
 *
 * <p>清理算法（生产纪律同款）：
 * <ol>
 *   <li>SCAN MATCH gavel:test:&lt;runId&gt;:* COUNT 500 游标分批——
 *       O(1) 渐进遍历，不阻塞服务端；严禁 KEYS *（O(N) 全量阻塞）；</li>
 *   <li>每批 UNLINK 异步释放内存——比 DEL 同步释放大对象更平滑；</li>
 *   <li>游标回到 "0" 即遍历完成。严禁 FLUSHDB/FLUSHALL：会清掉别人的数据。</li>
 * </ol>
 *
 * <p>语法机制：runId 用 UUID 随机生成，天然保证多人/多次运行互不踩踏；
 * SCAN 回复是二元数组 [游标, 键数组]，用 RespClient 的 List 回复直接解构。
 */
public final class TestKeyCleanup {

    /** 本次运行唯一标识：拼进键名与 MATCH 模式，实现"只清自己" */
    private final String runId = UUID.randomUUID().toString();

    /** 【文章 27-16】取 runId：需要把标识写进日志/断言消息时使用 */
    public String getRunId() {
        return runId;
    }

    /**
     * 【文章 27-16】本实例的键前缀：TEST_PREFIX + runId + ":"。
     * 测试里所有键都必须以它开头，否则 cleanup 扫不到（残留即事故）。
     */
    public String keyPrefix() {
        return RedisKeyConstants.TEST_PREFIX + runId + ":";
    }

    /**
     * 【文章 27-16】按解析坐标清理（内嵌场景默认入口）。
     * 坐标来自 RedisCoordinates：系统属性 → 环境变量 → 缺省。
     */
    public long cleanup() {
        return cleanup(RedisCoordinates.host(), RedisCoordinates.port(),
                RedisCoordinates.password(), RedisCoordinates.database());
    }

    /**
     * 【文章 27-16】指定库号清理：external 实测固定 db15 时用 cleanup(15)。
     * 返回实际删除的键数，测试可断言"清理彻底"（再扫一遍应为 0）。
     */
    public long cleanup(int database) {
        return cleanup(RedisCoordinates.host(), RedisCoordinates.port(),
                RedisCoordinates.password(), database);
    }

    /**
     * 【文章 27-16】全坐标清理主逻辑：SCAN 游标循环 + UNLINK 批删。
     * IOException 包装上抛——清理失败必须让测试红掉，
     * 静默吞掉会把污染留给下一轮，属于更隐蔽的故障。
     */
    public long cleanup(String host, int port, String password, int database) {
        String pattern = keyPrefix() + "*";
        long deleted = 0;
        try (RespClient client = new RespClient(host, port, password, database)) {
            String cursor = "0";
            do {
                // SCAN 回复：[新游标, 本批键数组]；COUNT 500 是每批工作量提示
                List<?> reply = (List<?>) client.command(
                        "SCAN", cursor, "MATCH", pattern, "COUNT", "500");
                cursor = (String) reply.get(0);
                List<?> keys = (List<?>) reply.get(1);
                if (!keys.isEmpty()) {
                    List<String> args = new ArrayList<>();
                    args.add("UNLINK");
                    for (Object key : keys) {
                        args.add((String) key);
                    }
                    deleted += (Long) client.command(args.toArray(new String[0]));
                }
            } while (!"0".equals(cursor));
            return deleted;
        } catch (IOException e) {
            throw new UncheckedIOException("测试键清理失败（" + host + ":" + port
                    + " db" + database + "，模式 " + pattern + "）", e);
        }
    }
}
```

### 4.4 限流键模回绕 flaky：run3 根因链与独占基址段

run3 暴露了一个更阴险的形态：**时序依赖型 flaky**——run2 通过、run3 报错、run4 同代码复跑又绿。失败的是 RateLimitAspectTest.overQuotaThrows4290ShortCircuitsAndStillCounts：配额 limit=3 内的第 3 次 `proxy.strict(lotId)` 本应放行，却抛 `BusinessException: 出价过于频繁`（4290），经真实 CGLIB 代理链 `Target$$SpringCGLIB$$0.strict` 织入抛出。根因链四步，证据闭合：

1. **非唯一 lotId 派生**：`freshLotId() = 900_000L + System.nanoTime() % 1_000_000L`。模 1e6 纳秒 = **每 1ms 回绕一次**，不同调用可产生相同 lotId——类头注释声称「nanoTime 派生唯一」不成立。
2. **跨类共享同一键**：BidControllerRateLimitIntegrationTest 用**完全相同**的派生式 + 同一 `RATE+"lot-entry:"+lotId` 键，51 次探针把计数推到 51（远超其配额 50）；BidServiceTest 的 idBase 同派生（键段 `RATE+"bid:"` 不同）。切面键由生产代码 `RateLimitAspect` 构造，**测试无法改键格式，只能靠 lotId 唯一性隔离**。
3. **10s TTL + 无每方法清场**：strict 配额 windowSeconds=10，计数键存活 10s；RateLimitAspectTest 仅 `@AfterAll` 类级兜底，无 `@BeforeEach/@AfterEach` 每方法清场。任两类/两方法的 lotId 在 10s 窗口内碰撞 → 计数跨类累加 → 配额内调用被误拒。
4. **时序依赖**：碰撞取决于 nanoTime 具体值（模 1e6 同余）。run2 未撞、run3 撞、run4 未撞；H2 清场修复改变了 `@AfterAll` 时序、可能微移 nanoTime 而暴露碰撞，但**根因是测试隔离假设错误，非修复本身**。

flaky 定性靠**隔离单跑**实证：定向 `mvn test -Dtest=RateLimitAspectTest`（无其他类污染）7/7 绿。隔离绿 + 全量 run3 红 + 全量 run4 绿 → 确证跨类污染/顺序依赖型 flaky，非确定性 within-class bug。surefire 段逐字（该轮内嵌实例随机端口 49312，Redisson 24 连接初始化横幅可见）：

```text
[INFO] --- surefire:3.5.6:test (default-test) @ gavel-auction ---
[INFO] Using auto detected provider org.apache.maven.surefire.junitplatform.JUnitPlatformProvider
[INFO] 
[INFO] -------------------------------------------------------
[INFO]  T E S T S
[INFO] -------------------------------------------------------
[INFO] Running com.example.gavel.ratelimit.RateLimitAspectTest
03:23:31.535 [main] INFO org.springframework.test.context.support.AnnotationConfigContextLoaderUtils -- Could not detect default configuration classes for test class [com.example.gavel.support.AbstractEmbeddedRedisTest]: AbstractEmbeddedRedisTest does not declare any static, non-private, non-final, nested classes annotated with @Configuration.
03:23:32.141 [main] INFO org.springframework.boot.test.context.SpringBootTestContextBootstrapper -- Found @SpringBootConfiguration com.example.gavel.GavelAuctionApplication for test class com.example.gavel.ratelimit.RateLimitAspectTest

  .   ____          _            __ _ _
 /\\ / ___'_ __ _ _(_)_ __  __ _ \ \ \ \
( ( )\___ | '_ | '_| | '_ \/ _` | \ \ \ \
 \\/  ___)| |_)| | | | | || (_| |  ) ) ) )
  '  |____| .__|_| |_|_| |_\__, | / / / /
 =========|_|==============|___/=/_/_/_/

 :: Spring Boot ::               (v3.5.16)

2026-12-14T03:23:35.092+08:00  INFO 16324 --- [gavel-auction] [           main] c.e.gavel.ratelimit.RateLimitAspectTest  : Starting RateLimitAspectTest using Java <SERVER_IP> with PID 16324 (started by <USER> in <WORKSPACE>)
2026-12-14T03:23:35.096+08:00  INFO 16324 --- [gavel-auction] [           main] c.e.gavel.ratelimit.RateLimitAspectTest  : No active profile set, falling back to 1 default profile: "default"
2026-12-14T03:23:38.920+08:00  INFO 16324 --- [gavel-auction] [           main] .s.d.r.c.RepositoryConfigurationDelegate : Multiple Spring Data modules found, entering strict repository configuration mode
2026-12-14T03:23:38.929+08:00  INFO 16324 --- [gavel-auction] [           main] .s.d.r.c.RepositoryConfigurationDelegate : Bootstrapping Spring Data Redis repositories in DEFAULT mode.
2026-12-14T03:23:39.064+08:00  INFO 16324 --- [gavel-auction] [           main] .s.d.r.c.RepositoryConfigurationDelegate : Finished Spring Data repository scanning in 78 ms. Found 0 Redis repository interfaces.
2026-12-14T03:23:41.859+08:00  INFO 16324 --- [gavel-auction] [           main] com.zaxxer.hikari.HikariDataSource       : HikariPool-1 - Starting...
2026-12-14T03:23:42.662+08:00  INFO 16324 --- [gavel-auction] [           main] com.zaxxer.hikari.pool.HikariPool        : HikariPool-1 - Added connection conn0: url=jdbc:h2:mem:gavel user=SA
2026-12-14T03:23:42.666+08:00  INFO 16324 --- [gavel-auction] [           main] com.zaxxer.hikari.HikariDataSource       : HikariPool-1 - Start completed.
2026-12-14T03:23:44.446+08:00  INFO 16324 --- [gavel-auction] [           main] org.redisson.Version                     : Redisson 3.52.0
2026-12-14T03:23:45.089+08:00  INFO 16324 --- [gavel-auction] [isson-netty-4-4] o.redisson.connection.ConnectionsHolder  : 1 connections initialized for 127.0.0.1/127.0.0.1:49312
2026-12-14T03:23:45.185+08:00  INFO 16324 --- [gavel-auction] [isson-netty-4-3] o.redisson.connection.ConnectionsHolder  : 24 connections initialized for 127.0.0.1/127.0.0.1:49312
2026-12-14T03:23:46.022+08:00 ERROR 16324 --- [gavel-auction] [           main] org.redisson.Redisson                    : RDelayedQueue object is deprecated due to github issues #3020, #2998, #1057. Use RReliableQueue object instead.
2026-12-14T03:23:49.916+08:00  INFO 16324 --- [gavel-auction] [           main] o.s.b.a.e.web.EndpointLinksResolver      : Exposing 2 endpoints beneath base path '/actuator'
2026-12-14T03:23:50.303+08:00  INFO 16324 --- [gavel-auction] [           main] c.e.gavel.ratelimit.RateLimitAspectTest  : Started RateLimitAspectTest in 17.464 seconds (process running for 21.783)
[INFO] Tests run: 7, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 22.62 s -- in com.example.gavel.ratelimit.RateLimitAspectTest
[INFO] 
[INFO] Results:
[INFO] 
[INFO] Tests run: 7, Failures: 0, Errors: 0, Skipped: 0
[INFO] 
[INFO] ------------------------------------------------------------------------
[INFO] BUILD SUCCESS
[INFO] ------------------------------------------------------------------------
[INFO] Total time:  47.494 s
[INFO] Finished at: 2026-12-14T03:23:54+08:00
[INFO] ------------------------------------------------------------------------
```

修复采**根因方案**（迭代25）：消除模碰撞，四类各占**互不重叠的基址段** + 类内静态 `AtomicLong.incrementAndGet()` 递增（去模）——RateLimitAspectTest `LOT_ID_BASE=1_100_000_000L`、BidControllerRateLimitIntegrationTest `1_200_000_000L`、BidServiceTest idBase `1_300_000_000L`、BidControllerTest `1_400_000_000L`。唯一 lotId 即唯一键，跨类天然隔离，**不再依赖时序运气**。备选方案（每方法前定向清场 RATE 键）治标仍需 lotId 不撞；**放宽断言或增大配额掩盖碰撞被明确否决**——违反冻结契约语义。生产 RateLimitAspect/FixedWindowRateLimiter 逻辑零 bug（隔离绿 + run4 全量绿佐证），修复面仅测试侧。

确证不靠「跑一遍绿了」，而靠**3 轮独立 JVM 四类共跑**（刻意复现跨类场景，每轮全新进程排除残留侥幸）：每轮 29 tests（14+1+7+7）/0F/0E/1skip——那 1 个 skip 是 BidServiceTest 的 ≥6.2 守卫（本地执行版本 5.0.14.1，特性适用 ≥6.2，第三章机制），三轮 error/failure-marker-count=0、EXITCODE=0：

```text
=== Targeted 4-class multi-round re-run (run5): RateLimitAspectTest,BidControllerRateLimitIntegrationTest,BidServiceTest,BidControllerTest ===
=== flaky hardening: exclusive base segments 1.1/1.2/1.3/1.4 e9 + AtomicLong increment (no modulo). 3 fresh-JVM rounds, all 4 classes co-run to reproduce cross-class scenario. ===
--- ROUND 1 ---
[WARNING] Tests run: 14, Failures: 0, Errors: 0, Skipped: 1, Time elapsed: 33.07 s -- in com.example.gavel.bid.BidServiceTest
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.170 s -- in com.example.gavel.controller.BidControllerRateLimitIntegrationTest
[INFO] Tests run: 7, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.748 s -- in com.example.gavel.controller.BidControllerTest
[INFO] Tests run: 7, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 1.349 s -- in com.example.gavel.ratelimit.RateLimitAspectTest
[INFO] Tests run: 29, Failures: 0, Errors: 0, Skipped: 1
[INFO] BUILD SUCCESS
ROUND1 error/failure-marker-count=0
--- ROUND 2 ---
[WARNING] Tests run: 14, Failures: 0, Errors: 0, Skipped: 1, Time elapsed: 20.92 s -- in com.example.gavel.bid.BidServiceTest
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.248 s -- in com.example.gavel.controller.BidControllerRateLimitIntegrationTest
[INFO] Tests run: 7, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.744 s -- in com.example.gavel.controller.BidControllerTest
[INFO] Tests run: 7, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 1.365 s -- in com.example.gavel.ratelimit.RateLimitAspectTest
[INFO] Tests run: 29, Failures: 0, Errors: 0, Skipped: 1
[INFO] BUILD SUCCESS
ROUND2 error/failure-marker-count=0
--- ROUND 3 ---
[WARNING] Tests run: 14, Failures: 0, Errors: 0, Skipped: 1, Time elapsed: 26.21 s -- in com.example.gavel.bid.BidServiceTest
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.227 s -- in com.example.gavel.controller.BidControllerRateLimitIntegrationTest
[INFO] Tests run: 7, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.856 s -- in com.example.gavel.controller.BidControllerTest
[INFO] Tests run: 7, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 1.394 s -- in com.example.gavel.ratelimit.RateLimitAspectTest
[INFO] Tests run: 29, Failures: 0, Errors: 0, Skipped: 1
[INFO] BUILD SUCCESS
ROUND3 error/failure-marker-count=0
--- EXITCODES ---
ROUND1 EXITCODE=0
ROUND2 EXITCODE=0
ROUND3 EXITCODE=0
```

### 4.5 PER_CLASS 共享 mock：调用记录也是状态

隔离不只关乎数据库与 Redis——**mock 的调用历史同样是跨方法共享状态**。DelayTaskDispatcherTest 用 `@TestInstance(PER_CLASS)`（构造器只跑一次，非静态 `@AfterAll` 可访问实例登记列表），代价是 Mockito mock 的 `hammerFall` 跨测试方法共享：sessionEnd 测试调了 `hammerFall(42/43)`，这些调用记录会**串进 poison 测试的 `verify(never())` 视野**——无效 sessionId 门禁测试断言「绝不触发落槌」，却看到别的方法留下的调用记录而假红（实测抓出）。

修复一行纪律：`@AfterEach clearInvocations(hammerFall)`。`clearInvocations` **只清调用历史、不动 stubbing**（`thenThrow` 等打桩保留），等效恢复默认 PER_METHOD「每测新 mock」的语义。选 PER_CLASS 而非 PER_METHOD 是权衡：清场要访问实例字段，共享实例省去每方法重建；但共享的每一样东西（mock、登记列表、单例标志）都要有显式重置纪律——**没有免费的共享**。

### 4.6 退出钩子：JVM 内不可删的键，退出时定向清

`@AfterAll` 清场有一个盲区：**有些键在 JVM 存活期间根本不能删**。云 db15 复跑后实测残留 142 键，其中两类不带 `gavel:test:<runId>:` 前缀，TestKeyCleanup 扫不到，成为跨轮 churn 源。迭代30 新增 `ExternalResidualCleanup` 退出钩子（整文件与云侧残留直证在第七章），四个键族各有「不可删」的理由：

- **`redisson_unlock_latch:*`（实测 129 个）**：容器内 DelayQueueService 的 `@Scheduled(fixedDelay=1000)` poller 每秒 `tryLock(0,10s)`，Redisson 每次加锁都建解锁通知 latch 键。后台任务与 JVM 同生命周期，**任何 `@AfterAll` 时点删它都会与下一秒的 poller 竞态**——只能在退出时清。短命键本有 TTL 会自然过期，退出清理是把「自然过期窗口内的残留」也归零，复跑起点恒干净。
- **`gavel:bloom:lot` 与 `{gavel:bloom:lot}:config`**：共享单例 LotCacheService 的 `bloomReady` 标志与位图必须**同生命周期**——JVM 内删位图，后续类不会重新 tryInit，contains 全假误拒真实拍品。所以 JVM 内刻意不删，退出时所有测试已完毕、无活跃持有者，钩子定向清。
- **`{gavel:test:<runId>:rr:*}:permits/:value`（迭代33，实测 ×10 持久残留）**：RRateLimiter 许可计数键，**双重逃逸**——① Redisson 给限流器名加 `{}` hash-tag 包裹（集群槽位路由用），实际键首字符是 `{`，runId 前缀 SCAN 扫不到；② **无 TTL**：Redisson Lua 源码实证，仅当 keepAliveTime>0 或配置 Hash 自身有 TTL 时才给 permits/value 键 pexpire，测试用 trySetRate 不设 keepAliveTime，两键永不过期。设施级 `registerPattern("{gavel:test:*:rr:*")` 按模式定向清——`{` 在 Redis glob 里是普通字符，模式字面匹配键首花括号；设施级登记覆盖任何测试类建的 rr 键，防未来新增限流测试遗漏。
- **`redisson__execute_task_once_latch:*`（迭代33 可选）**：一次性任务瞬态门闩，实测约 6 分钟内自消；登记是保险丝。**对比：`gavel:delay:poll:lock` 刻意不登记**——生产语义键，tryLock 显式 10s lease 自消，且持锁中删锁键有 IllegalMonitorStateException 风险（解锁时锁已不在），退出时点 poller 可能仍在最后一轮。

机制骨架：`EXIT_KEYS`（精确键名）+ `EXIT_PATTERNS`（SCAN 模式）两个幂等 Set，static 块设施加载即登记三个模式（不依赖测试类显式调用）；`HOOK_REGISTERED` AtomicBoolean CAS 保证钩子只注册一次；**仅 external 模式注册**——本地内嵌 Redis 随进程销毁，键空间天然归零，无需清理。退出清理走裸 RespClient 独立 socket（不依赖可能正在关闭的 Spring 连接工厂），先 UNLINK 精确键、再逐模式 SCAN COUNT 500 + UNLINK 批删（与 TestKeyCleanup 同款渐进纪律）；**清理失败静默记 stderr，不改变 JVM 退出码**——退出阶段的清理异常不应干扰测试结果。为什么退出时删是安全的：shutdown hook 与 Spring context close 并发无序，但退出时点已无测试在跑；latch 键只是解锁通知辅助结构，tryLock(0) 非阻塞无等待者，pub/sub 唤醒走频道不依赖 latch 键存在——即使 poller 最后一轮仍在跑也无害。

本章六件工具合起来就是一句话：**共享资源上的每个写入者，都要对自己的残留负责；负不了责的（poller/单例/逃逸键），交给退出时点兜底。** 修复链的完整时序（run1→run5→云七轮）见第五章。

## 五、多轮修复链实录：从 407 个 error 到双端全绿

本章按时间顺序复盘从本地第一次 `mvn verify` 到云端无条件全绿的完整修复链。它的核心方法论是 **fail-fast**：每一轮只暴露一层根因，修掉一层才看得见下一层——这不是「越修越坏」，而是洋葱式剥皮的正常形态。所有计数均取自 surefire/build 日志逐字，两处计数口径修正（480→512、513=512+1）如实标注，不粉饰。先看全景：

| 阶段 | 轮次 | 计数(tests/F/E/skip) | 构建 | 暴露的根因层 |
|---|---|---|---|---|
| 本地 | run1 | 480/0/407/2 | FAILURE | bean 名冲突（全容器崩溃） |
| 本地 | run2 | 512/2/0/37 | FAILURE | 共享 H2 跨类污染 |
| 本地 | run3 | 512/0/1/37 | FAILURE | 限流键模回绕 flaky |
| 本地 | run4 | 512/0/0/37 | SUCCESS | 绿（flaky 未硬化，时序运气） |
| 本地 | run5 | 512/0/0/37 | SUCCESS | 硬化后绿（本地权威基线） |
| 云 | 首跑 | 513/19/6/0 | FAILURE | 25 失败五分类（守卫首次真跑） |
| 云 | 迭代28后第1–5轮 | 513/2/3/0 → 512/0/0/0 | FAILURE→SUCCESS | WAN 延迟测量学脆弱（带三前提） |
| 云 | 第6轮(无条件) | 512/0/3/0 | FAILURE | 超时预算普查缺口（HammerFall 5s） |
| 云 | 第7轮(无条件) | 512/0/0/0 | SUCCESS | 全绿（最新权威） |

### 5.1 run1：407 个 error，一个根因

第一次全量 `mvn verify` 的结果触目惊心：**480 tests、0 failures、407 errors、2 skipped、71 绿**，BUILD FAILURE，Total time 53.536 s。但 407 个 error 不是 407 个 bug——读堆栈要一路找到**第一个 `Caused by`**：`ParameterResolutionException`（构造器参数解析失败）→ `IllegalStateException: Failed to load ApplicationContext` → `BeanDefinitionStoreException` → **`ConflictingBeanDefinitionException`**。根因区与汇总行逐字：

```text
=== EXCERPT of gavel-auction/target/pipeline-verify.log (run1, 2026-12-14 02:39) ===
--- root cause region (lines 140-200) ---
L140: 	at org.apache.maven.surefire.junitplatform.JUnitPlatformProvider.execute(JUnitPlatformProvider.java:203) ~[surefire-junit-platform-3.5.6.jar:3.5.6]
L141: 	at org.apache.maven.surefire.junitplatform.JUnitPlatformProvider.invokeAllTests(JUnitPlatformProvider.java:168) ~[surefire-junit-platform-3.5.6.jar:3.5.6]
L142: 	at org.apache.maven.surefire.junitplatform.JUnitPlatformProvider.invoke(JUnitPlatformProvider.java:136) ~[surefire-junit-platform-3.5.6.jar:3.5.6]
L143: 	at org.apache.maven.surefire.booter.ForkedBooter.runSuitesInProcess(ForkedBooter.java:385) ~[surefire-booter-3.5.6.jar:3.5.6]
L144: 	at org.apache.maven.surefire.booter.ForkedBooter.execute(ForkedBooter.java:162) ~[surefire-booter-3.5.6.jar:3.5.6]
L145: 	at org.apache.maven.surefire.booter.ForkedBooter.run(ForkedBooter.java:507) ~[surefire-booter-3.5.6.jar:3.5.6]
L146: 	at org.apache.maven.surefire.booter.ForkedBooter.main(ForkedBooter.java:495) ~[surefire-booter-3.5.6.jar:3.5.6]
L147: Caused by: org.springframework.context.annotation.ConflictingBeanDefinitionException: Annotation-specified bean name 'tokenCheckOnlyDemo' for bean class [com.example.gavel.demo.lock.TokenCheckOnlyDemo] conflicts with existing, non-compatible bean definition of same name and class [com.example.gavel.demo.auth.TokenCheckOnlyDemo]
L148: 	at org.springframework.context.annotation.ClassPathBeanDefinitionScanner.checkCandidate(ClassPathBeanDefinitionScanner.java:361) ~[spring-context-6.2.19.jar:6.2.19]
L149: 	at org.springframework.context.annotation.ClassPathBeanDefinitionScanner.doScan(ClassPathBeanDefinitionScanner.java:288) ~[spring-context-6.2.19.jar:6.2.19]
L150: 	at org.springframework.context.annotation.ComponentScanAnnotationParser.parse(ComponentScanAnnotationParser.java:128) ~[spring-context-6.2.19.jar:6.2.19]
L151: 	at org.springframework.context.annotation.ConfigurationClassParser.doProcessConfigurationClass(ConfigurationClassParser.java:348) ~[spring-context-6.2.19.jar:6.2.19]
L152: 	at org.springframework.context.annotation.ConfigurationClassParser.processConfigurationClass(ConfigurationClassParser.java:283) ~[spring-context-6.2.19.jar:6.2.19]
L153: 	at org.springframework.context.annotation.ConfigurationClassParser.parse(ConfigurationClassParser.java:204) ~[spring-context-6.2.19.jar:6.2.19]
L154: 	at org.springframework.context.annotation.ConfigurationClassParser.parse(ConfigurationClassParser.java:172) ~[spring-context-6.2.19.jar:6.2.19]
L155: 	... 85 common frames omitted
L156: 
L157: [ERROR] Tests run: 10, Failures: 0, Errors: 10, Skipped: 0, Time elapsed: 5.011 s <<< FAILURE! -- in com.example.gavel.auction.HammerFallServiceTest
L158: [ERROR] com.example.gavel.auction.HammerFallServiceTest.repeatedSessionEndIsIdempotent -- Time elapsed: 0.040 s <<< ERROR!
L159: org.junit.jupiter.api.extension.ParameterResolutionException: Failed to resolve parameter [com.example.gavel.repository.LotRepository lots] in constructor [com.example.gavel.auction.HammerFallServiceTest(com.example.gavel.repository.LotRepository,com.example.gavel.repository.BidRecordRepository,com.example.gavel.repository.DealOrderRepository,com.example.gavel.repository.AuctionSessionRepository,org.springframework.data.redis.core.StringRedisTemplate,org.redisson.api.RedissonClient)]: Failed to load ApplicationContext for [WebMergedContextConfiguration@64e657b0 testClass = com.example.gavel.auction.HammerFallServiceTest, locations = [], classes = [com.example.gavel.GavelAuctionApplication], contextInitializerClasses = [com.example.gavel.support.EmbeddedRedisContextInitializer], activeProfiles = [], propertySourceDescriptors = [], propertySourceProperties = ["org.springframework.boot.test.context.SpringBootTestContextBootstrapper=true"], contextCustomizers = [org.springframework.boot.test.context.filter.ExcludeFilterContextCustomizer@68d651f2, org.springframework.boot.test.json.DuplicateJsonObjectContextCustomizerFactory$DuplicateJsonObjectContextCustomizer@6ed16657, org.springframework.boot.test.mock.mockito.MockitoContextCustomizer@0, org.springframework.boot.test.web.client.TestRestTemplateContextCustomizer@858d8b4, org.springframework.boot.test.web.reactor.netty.DisableReactorResourceFactoryGlobalResourcesContextCustomizerFactory$DisableReactorResourceFactoryGlobalResourcesContextCustomizerCustomizer@673919a7, org.springframework.boot.test.autoconfigure.OnFailureConditionReportContextCustomizerFactory$OnFailureConditionReportContextCustomizer@20cece0b, org.springframework.boot.test.autoconfigure.actuate.observability.ObservabilityContextCustomizerFactory$DisableObservabilityContextCustomizer@1f, org.springframework.boot.test.autoconfigure.properties.PropertyMappingContextCustomizer@0, org.springframework.boot.test.autoconfigure.web.servlet.WebDriverContextCustomizer@8851ce1, org.springframework.test.context.support.DynamicPropertiesContextCustomizer@0, org.springframework.boot.test.context.SpringBootTestAnnotation@2961a900], resourceBasePath = "src/main/webapp", contextLoader = org.springframework.boot.test.context.SpringBootContextLoader, parent = null]
L160: 	at java.base/java.util.Optional.orElseGet(Optional.java:364)
L161: 	at java.base/java.util.ArrayList.forEach(ArrayList.java:1596)
L162: 	at java.base/java.util.ArrayList.forEach(ArrayList.java:1596)
L163: Caused by: java.lang.IllegalStateException: Failed to load ApplicationContext for [WebMergedContextConfiguration@64e657b0 testClass = com.example.gavel.auction.HammerFallServiceTest, locations = [], classes = [com.example.gavel.GavelAuctionApplication], contextInitializerClasses = [com.example.gavel.support.EmbeddedRedisContextInitializer], activeProfiles = [], propertySourceDescriptors = [], propertySourceProperties = ["org.springframework.boot.test.context.SpringBootTestContextBootstrapper=true"], contextCustomizers = [org.springframework.boot.test.context.filter.ExcludeFilterContextCustomizer@68d651f2, org.springframework.boot.test.json.DuplicateJsonObjectContextCustomizerFactory$DuplicateJsonObjectContextCustomizer@6ed16657, org.springframework.boot.test.mock.mockito.MockitoContextCustomizer@0, org.springframework.boot.test.web.client.TestRestTemplateContextCustomizer@858d8b4, org.springframework.boot.test.web.reactor.netty.DisableReactorResourceFactoryGlobalResourcesContextCustomizerFactory$DisableReactorResourceFactoryGlobalResourcesContextCustomizerCustomizer@673919a7, org.springframework.boot.test.autoconfigure.OnFailureConditionReportContextCustomizerFactory$OnFailureConditionReportContextCustomizer@20cece0b, org.springframework.boot.test.autoconfigure.actuate.observability.ObservabilityContextCustomizerFactory$DisableObservabilityContextCustomizer@1f, org.springframework.boot.test.autoconfigure.properties.PropertyMappingContextCustomizer@0, org.springframework.boot.test.autoconfigure.web.servlet.WebDriverContextCustomizer@8851ce1, org.springframework.test.context.support.DynamicPropertiesContextCustomizer@0, org.springframework.boot.test.context.SpringBootTestAnnotation@2961a900], resourceBasePath = "src/main/webapp", contextLoader = org.springframework.boot.test.context.SpringBootContextLoader, parent = null]
L164: 	at org.springframework.test.context.cache.DefaultCacheAwareContextLoaderDelegate.loadContext(DefaultCacheAwareContextLoaderDelegate.java:180)
L165: 	at org.springframework.test.context.support.DefaultTestContext.getApplicationContext(DefaultTestContext.java:130)
L166: 	at org.springframework.test.context.junit.jupiter.SpringExtension.getApplicationContext(SpringExtension.java:351)
L167: 	at org.springframework.test.context.junit.jupiter.SpringExtension.resolveParameter(SpringExtension.java:337)
L168: 	... 3 more
L169: Caused by: org.springframework.beans.factory.BeanDefinitionStoreException: Failed to parse configuration class [com.example.gavel.GavelAuctionApplication]
L170: 	at org.springframework.context.annotation.ConfigurationClassParser.parse(ConfigurationClassParser.java:194)
L171: 	at org.springframework.context.annotation.ConfigurationClassPostProcessor.processConfigBeanDefinitions(ConfigurationClassPostProcessor.java:418)
L172: 	at org.springframework.context.annotation.ConfigurationClassPostProcessor.postProcessBeanDefinitionRegistry(ConfigurationClassPostProcessor.java:290)
L173: 	at org.springframework.context.support.PostProcessorRegistrationDelegate.invokeBeanDefinitionRegistryPostProcessors(PostProcessorRegistrationDelegate.java:349)
L174: 	at org.springframework.context.support.PostProcessorRegistrationDelegate.invokeBeanFactoryPostProcessors(PostProcessorRegistrationDelegate.java:118)
L175: 	at org.springframework.context.support.AbstractApplicationContext.invokeBeanFactoryPostProcessors(AbstractApplicationContext.java:792)
L176: 	at org.springframework.context.support.AbstractApplicationContext.refresh(AbstractApplicationContext.java:610)
L177: 	at org.springframework.boot.SpringApplication.refresh(SpringApplication.java:752)
L178: 	at org.springframework.boot.SpringApplication.refreshContext(SpringApplication.java:439)
L179: 	at org.springframework.boot.SpringApplication.run(SpringApplication.java:318)
L180: 	at org.springframework.boot.test.context.SpringBootContextLoader.lambda$loadContext$3(SpringBootContextLoader.java:151)
L181: 	at org.springframework.util.function.ThrowingSupplier.get(ThrowingSupplier.java:58)
L182: 	at org.springframework.util.function.ThrowingSupplier.get(ThrowingSupplier.java:46)
L183: 	at org.springframework.boot.SpringApplication.withHook(SpringApplication.java:1461)
L184: 	at org.springframework.boot.test.context.SpringBootContextLoader$ContextLoaderHook.run(SpringBootContextLoader.java:590)
L185: 	at org.springframework.boot.test.context.SpringBootContextLoader.loadContext(SpringBootContextLoader.java:151)
L186: 	at org.springframework.boot.test.context.SpringBootContextLoader.loadContext(SpringBootContextLoader.java:110)
L187: 	at org.springframework.test.context.cache.DefaultCacheAwareContextLoaderDelegate.loadContextInternal(DefaultCacheAwareContextLoaderDelegate.java:225)
L188: 	at org.springframework.test.context.cache.DefaultCacheAwareContextLoaderDelegate.loadContext(DefaultCacheAwareContextLoaderDelegate.java:152)
L189: 	... 6 more
L190: Caused by: org.springframework.context.annotation.ConflictingBeanDefinitionException: Annotation-specified bean name 'tokenCheckOnlyDemo' for bean class [com.example.gavel.demo.lock.TokenCheckOnlyDemo] conflicts with existing, non-compatible bean definition of same name and class [com.example.gavel.demo.auth.TokenCheckOnlyDemo]
L191: 	at org.springframework.context.annotation.ClassPathBeanDefinitionScanner.checkCandidate(ClassPathBeanDefinitionScanner.java:361)
L192: 	at org.springframework.context.annotation.ClassPathBeanDefinitionScanner.doScan(ClassPathBeanDefinitionScanner.java:288)
L193: 	at org.springframework.context.annotation.ComponentScanAnnotationParser.parse(ComponentScanAnnotationParser.java:128)
L194: 	at org.springframework.context.annotation.ConfigurationClassParser.doProcessConfigurationClass(ConfigurationClassParser.java:348)
L195: 	at org.springframework.context.annotation.ConfigurationClassParser.processConfigurationClass(ConfigurationClassParser.java:283)
L196: 	at org.springframework.context.annotation.ConfigurationClassParser.parse(ConfigurationClassParser.java:204)
L197: 	at org.springframework.context.annotation.ConfigurationClassParser.parse(ConfigurationClassParser.java:172)
L198: 	... 24 more
L199: 
L200: [ERROR] com.example.gavel.auction.HammerFallServiceTest.hammerFallSessionGuards -- Time elapsed: 0.002 s <<< ERROR!
--- summary lines ---
L147: Caused by: org.springframework.context.annotation.ConflictingBeanDefinitionException: Annotation-specified bean name 'tokenCheckOnlyDemo' for bean class [com.example.gavel.demo.lock.TokenCheckOnlyDemo] conflicts with existing, non-compatible bean definition of same name and class [com.example.gavel.demo.auth.TokenCheckOnlyDemo]
L190: Caused by: org.springframework.context.annotation.ConflictingBeanDefinitionException: Annotation-specified bean name 'tokenCheckOnlyDemo' for bean class [com.example.gavel.demo.lock.TokenCheckOnlyDemo] conflicts with existing, non-compatible bean definition of same name and class [com.example.gavel.demo.auth.TokenCheckOnlyDemo]
L1139: Caused by: org.springframework.context.annotation.ConflictingBeanDefinitionException: Annotation-specified bean name 'tokenCheckOnlyDemo' for bean class [com.example.gavel.demo.lock.TokenCheckOnlyDemo] conflicts with existing, non-compatible bean definition of same name and class [com.example.gavel.demo.auth.TokenCheckOnlyDemo]
L1182: Caused by: org.springframework.context.annotation.ConflictingBeanDefinitionException: Annotation-specified bean name 'tokenCheckOnlyDemo' for bean class [com.example.gavel.demo.lock.TokenCheckOnlyDemo] conflicts with existing, non-compatible bean definition of same name and class [com.example.gavel.demo.auth.TokenCheckOnlyDemo]
L5934: Caused by: org.springframework.context.annotation.ConflictingBeanDefinitionException: Annotation-specified bean name 'tokenCheckOnlyDemo' for bean class [com.example.gavel.demo.lock.TokenCheckOnlyDemo] conflicts with existing, non-compatible bean definition of same name and class [com.example.gavel.demo.auth.TokenCheckOnlyDemo]
L5977: Caused by: org.springframework.context.annotation.ConflictingBeanDefinitionException: Annotation-specified bean name 'tokenCheckOnlyDemo' for bean class [com.example.gavel.demo.lock.TokenCheckOnlyDemo] conflicts with existing, non-compatible bean definition of same name and class [com.example.gavel.demo.auth.TokenCheckOnlyDemo]
L6541: [ERROR] Tests run: 480, Failures: 0, Errors: 407, Skipped: 2
L6544: [INFO] BUILD FAILURE
L6546: [INFO] Total time:  53.536 s
L6547: [INFO] Finished at: 2026-12-14T02:39:34+08:00
```

机制：`@Component` 默认 bean 名 = 类简名首字母小写。`demo.lock.TokenCheckOnlyDemo`（M2 锁演示）与 `demo.auth.TokenCheckOnlyDemo`（M4 认证演示）**不同包、同简名** → 默认 bean 名都是 `tokenCheckOnlyDemo` → `ClassPathBeanDefinitionScanner.checkCandidate` 判定「同名但类不同」为 non-compatible → 拒绝注册 → **整个 Spring 容器加载失败**。所有 `@SpringBootTest` 全装配测试类在构造器注入阶段集体崩溃，这就是 407 个 error 的来源。

为什么只剩 2 skip、71 绿？这恰好印证第一章的分层：**2 个 skip 正是 M6 的两个纯 JUnit 方法**（类级 ≥7.0 守卫在 5.0.14.1 上正常求值跳过，纯 JUnit 不经 Spring 容器，容器崩溃波及不到它）；**71 绿全是不加载全容器的纯 JUnit 与切片测试**（VersionGuardTest 4、EmbeddedRedisStartupTest 2、LuaScriptCacheDemoTest 1、repository 28、HammerControllerTest 5、RankViewContractTest 3 等）。其余 35 个守卫所在的容器类，方法执行与计数都被容器崩溃抑制了。

修复（迭代19）：两处显式 bean 名 `lockTokenCheckOnlyDemo` / `authTokenCheckOnlyDemo`。修复面不是拍脑袋——对 **102 个 stereotype 类全量扫描**确认仅这 1 对重名，修复收敛到两行注解，生产逻辑零改。

**计数口径诚实修正**：480 不是全量方法数。容器级 error 抑制了部分测试方法的计数；bean 修复后 run2 上下文正常加载，全方法显现为 **512（+32）**。而 37 skip 的预测精确命中（run1 因容器崩溃只显现 2 个）。**计数变了先查口径，再怀疑测试增减**——这是修复链里第一条纪律。

### 5.2 run2：容器起来后，隔离缺陷浮出水面

bean 修复后复跑：**512/2F/0E/37skip**，BUILD FAILURE。失败的是 WarmupServiceTest 两个方法，`expected: 2 but was: 8`。失败区与汇总逐字：

```text
=== EXCERPT gavel-auction/target/pipeline-verify.log (run2, 2026-12-14 03:08, post bean-fix) ===
--- failure region (lines 125-150) ---
L125: 2026-12-14T03:07:07.777+08:00  INFO 1352 --- [gavel-auction] [           main] .b.t.c.SpringBootTestContextBootstrapper : Found @SpringBootConfiguration com.example.gavel.GavelAuctionApplication for test class com.example.gavel.cache.RandomTtlAntiAvalancheTest
L126: [INFO] Tests run: 3, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.206 s -- in com.example.gavel.cache.RandomTtlAntiAvalancheTest
L127: [INFO] Running com.example.gavel.cache.WarmupServiceTest
L128: 2026-12-14T03:07:07.983+08:00  INFO 1352 --- [gavel-auction] [           main] t.c.s.AnnotationConfigContextLoaderUtils : Could not detect default configuration classes for test class [com.example.gavel.support.AbstractEmbeddedRedisTest]: AbstractEmbeddedRedisTest does not declare any static, non-private, non-final, nested classes annotated with @Configuration.
L129: 2026-12-14T03:07:07.986+08:00  INFO 1352 --- [gavel-auction] [           main] .b.t.c.SpringBootTestContextBootstrapper : Found @SpringBootConfiguration com.example.gavel.GavelAuctionApplication for test class com.example.gavel.cache.WarmupServiceTest
L130: 2026-12-14T03:07:08.020+08:00  INFO 1352 --- [gavel-auction] [           main] com.example.gavel.cache.WarmupService    : 预热锁被其他实例持有，本实例跳过
L131: [ERROR] Tests run: 4, Failures: 2, Errors: 0, Skipped: 0, Time elapsed: 0.377 s <<< FAILURE! -- in com.example.gavel.cache.WarmupServiceTest
L132: [ERROR] com.example.gavel.cache.WarmupServiceTest.warmupAllPopulatesFiveKeyFamilies -- Time elapsed: 0.077 s <<< FAILURE!
L133: org.opentest4j.AssertionFailedError: 
L134: 
L135: expected: 2
L136:  but was: 8
L137: 	at com.example.gavel.cache.WarmupServiceTest.warmupAllPopulatesFiveKeyFamilies(WarmupServiceTest.java:94)
L138: 	at java.base/java.lang.reflect.Method.invoke(Method.java:580)
L139: 	at java.base/java.util.ArrayList.forEach(ArrayList.java:1596)
L140: 	at java.base/java.util.ArrayList.forEach(ArrayList.java:1596)
L141: 
L142: [ERROR] com.example.gavel.cache.WarmupServiceTest.warmupIsIdempotentOnRepeat -- Time elapsed: 0.127 s <<< FAILURE!
L143: org.opentest4j.AssertionFailedError: 
L144: 
L145: expected: 2
L146:  but was: 8
L147: 	at com.example.gavel.cache.WarmupServiceTest.warmupIsIdempotentOnRepeat(WarmupServiceTest.java:143)
L148: 	at java.base/java.lang.reflect.Method.invoke(Method.java:580)
L149: 	at java.base/java.util.ArrayList.forEach(ArrayList.java:1596)
L150: 	at java.base/java.util.ArrayList.forEach(ArrayList.java:1596)
--- summary / root-cause marker lines ---
L58: 2026-12-14T03:06:49.535+08:00  INFO 1352 --- [gavel-auction] [           main] c.e.gavel.auction.HammerFallServiceTest  : Started HammerFallServiceTest in 17.044 seconds (process running for 22.009)
L135: expected: 2
L136:  but was: 8
L145: expected: 2
L146:  but was: 8
L1242: expected: 2
L1243:  but was: 8
L1245: expected: 2
L1246:  but was: 8
L1248: [ERROR] Tests run: 512, Failures: 2, Errors: 0, Skipped: 37
L1251: [INFO] BUILD FAILURE
L1256: [ERROR] Failed to execute goal org.apache.maven.plugins:maven-surefire-plugin:3.5.6:test (default-test) on project gavel-auction: There are test failures.
```

根因一句话：HammerFallServiceTest 为验证三产出新插了 6 个场次、8 个拍品，`@AfterAll` 只清 Redis 键不清 DB 行；后续 WarmupServiceTest 复用同一共享 H2，按冻结种子基线断言 `sessions()==2` 读到 8（2 种子 + 6 残留）。**机制与修复（主键登记 + 按逻辑 FK 序定向 DELETE）已在 4.2 完整展开，此处不重复。**

关键认知：**这个缺陷 run1 就存在，只是被 407 个容器 error 掩盖，从未执行到该断言**。修好 bean 冲突才第一次跑到它——「修一个坏一个」是错觉，真相是「修一层露一层」。另注：失败堆栈里的行号（`:94`/`:143`）是当时源码行号，后续注释增补后已漂移，定位以方法名为准。DB 清场修复（污染者自己清场）后进入 run3。

### 5.3 run3：一个时隐时现的 error——flaky 定性与裁定

run3：**512/0F/1E/37skip**，FAILURE。Warmup 已修绿，新暴露 RateLimitAspectTest.overQuotaThrows4290ShortCircuitsAndStillCounts 抛 `BusinessException: 出价过于频繁`（4290）。surefire 块逐字：

```text
com.example.gavel.ratelimit.RateLimitAspectTest.overQuotaThrows4290ShortCircuitsAndStillCounts
  -- Time elapsed: 0.017 s <<< ERROR!
com.example.gavel.common.BusinessException: 出价过于频繁，请稍后再试
  at com.example.gavel.ratelimit.RateLimitAspect.aroundRateLimited(RateLimitAspect.java:114)
  at ...RateLimitAspectTest$Target$$SpringCGLIB$$0.strict(<generated>)
  at ...RateLimitAspectTest.overQuotaThrows4290ShortCircuitsAndStillCounts(RateLimitAspectTest.java:150)
```

三轮计数对照（同一份代码，仅时序不同）：

| 项 | run2(DB修复前) | run3(DB修复后首跑) | run4(同代码复跑) |
|---|---|---|---|
| Failures | 2(Warmup) | 0 | 0 |
| Errors | 0 | **1(RateLimit)** | **0** |
| 绿 | 473 | 474 | **475** |
| 构建 | FAILURE | FAILURE | **SUCCESS** |

flaky 定性靠三部曲实证：① **隔离单跑** `mvn test -Dtest=RateLimitAspectTest` 7/7 绿（4.4 已注入逐字日志）② 全量 run3 红 ③ 同代码全量 run4 绿 → 确证**跨类污染/顺序依赖型 flaky**，非 within-class 确定性 bug。根因链（`nanoTime % 1e6` 每 1ms 回绕 + 跨类同键 + 10s TTL 无每方法清场）已在 4.4 展开。

修复裁定三选项：**A 根因修复**（全局唯一 lotId，推荐）；**B 兜底**（每方法前定向清场 RATE 键，治标仍需 lotId 不撞）；**放宽断言/增大配额掩盖碰撞被明确否决**（违反冻结契约语义）。生产限流逻辑零 bug（隔离绿 + run4 全量绿佐证），修复面仅测试侧。

**run4 绿 ≠ 已修复**：碰撞取决于 nanoTime 具体值，run4 只是没撞上。硬化（迭代25）让四类各占互不重叠基址段（1.1/1.2/1.3/1.4e9）+ 类内 `AtomicLong.incrementAndGet()` 去模；确证不靠「跑一遍绿」，而靠 **3 轮独立 JVM 四类共跑 29/0/0/1 ×3**（4.4 已注入逐字）。这才进入 run5。

### 5.4 run4/run5：本地权威基线

run4（DB 清场 + 同代码复跑）与 run5（flaky 硬化后）的全量绿 + 门禁过逐字：

```text
=== EXCERPT gavel-auction/target/pipeline-verify.log (run4, 2026-12-14 03:27, post Coding test-isolation fix) ===
L1218: [INFO] Tests run: 512, Failures: 0, Errors: 0, Skipped: 37
L1237: [INFO] --- jacoco:0.8.13:check (coverage-gate) @ gavel-auction ---
L1240: [INFO] All coverage checks have been met.
L1242: [INFO] BUILD SUCCESS
L1244: [INFO] Total time:  01:46 min
L1245: [INFO] Finished at: 2026-12-14T03:27:01+08:00
```

```text
=== EXCERPT gavel-auction/target/pipeline-verify.log (run5, 2026-12-14 03:56, post flaky hardening) ===
L1227: [INFO] Tests run: 512, Failures: 0, Errors: 0, Skipped: 37
L1245: [INFO] --- jacoco:0.8.13:check (coverage-gate) @ gavel-auction ---
L1248: [INFO] All coverage checks have been met.
L1250: [INFO] BUILD SUCCESS
L1252: [INFO] Total time:  01:54 min
L1253: [INFO] Finished at: 2026-12-14T03:56:54+08:00
```

两轮均 **512/0/0/37、475 绿**，JaCoCo `check(coverage-gate)` 均「All coverage checks have been met.」。run4 Total 01:46 min（03:27:01），run5 Total 01:54 min（03:56:54）。run5 是**本地权威基线**：JaCoCo LINE covered 2754 / missed 616 / ratio **0.8172** 与 run4 逐位相同，fat jar 字节一致（61,509,192 B）→ **佐证生产零改**（修复纯测试隔离，产物内容未动）。

37 skip 的含义（第三章对账）：本地内嵌 Windows 5.0.14.1，≥6.0 的特性守卫从未实跑。**本地绿有两个盲区**：① 37 个守卫从未真跑 ② 内嵌亚毫秒 RTT 无法暴露 WAN 延迟问题。云首跑正是这两块盲区的试金石。

### 5.5 云首跑：25 失败，守卫首次真跑

external 轮经 SSH 隧道（127.0.0.1:16379 → 云 6379）、db15、云 Redis 8.2.13。结果：**513/19F/6E/0skip**，BUILD FAILURE，Total 06:35 min（04:53:09），绿 488。版本横幅、失败矩阵与构建结果逐字（脱敏摘录，无真实 IP/口令）：

```text
# Cloud external full verify on Redis 8.2.13 (sanitized excerpt). 2026-12-14.
# Source: logs/cloud-external-verify.log (3058 lines). Local tunnel 127.0.0.1:16379 -> cloud 6379. No real IP/user/pass.

=== VERSION BANNER (external route confirmed) ===
[external] 云 Redis 实测版本 redis_version=8.2.13 @ 127.0.0.1:16379（平台 Linux 6.8.0-147-generic x86_64）

=== SUREFIRE RESULTS SECTION (failures compact) ===
[INFO] Results:
[INFO] 
[ERROR] Failures: 
[ERROR]   VersionGuardTest.guardAllowsWhenRequirementSatisfied:80 
Expecting value to be false but was true
[ERROR]   VersionGuardTest.guardSkipsWhenRequirementExceedsActualVersion:68 
Expecting actual:
  "无法探测 Redis 版本（127.0.0.1:62267）：连接 127.0.0.1:62267 失败: Redis 错误回复: ERR Client sent AUTH, but no password is set，跳过"
to contain:
  "7.4" 
[ERROR]   BidServiceTest.concurrentBidsSerializeWithoutLostUpdate:466 [最终价必须等于最高出价（无丢失更新）] 
expected: 2800.00
 but was: 2600.00
[ERROR]   BidControllerRateLimitIntegrationTest.entryGateWovenInContainerAndShortCircuitsBeforeIdentity:131 [默认 windowSeconds=10 必须落盘为≈10s TTL（只首设，随时间递减）] 
Expecting actual:
  6119L
to be between:
  [8000L, 10000L]

[ERROR]   CategoryControllerTest.renameThenListSeesNewName:102 JSON path "$.code" expected:<200> but was:<500>
[ERROR]   VenueControllerTest.nearbySearchMatchesBaselineSemantics:156 JSON path "$.data.length()" expected:<4> but was:<0>
[ERROR]   BigKeyDemoTest.unlinkIsNoSlowerThanDelForBigHash:112 [UNLINK 只摘链 O(1)，不得慢于含同步释放的 DEL] 
Expecting actual:
  77919100L
to be less than or equal to:
  76158300L 
[ERROR]   SpinNoBackoffDemoTest.spinStormOrdersOfMagnitudeAboveBackoff:74 [无退避自旋 100ms 内尝试次数必须是风暴级（>20，本机实测 34）] 
Expecting actual:
  2L
to be greater than:
  20L

[ERROR]   LuaSandboxDemoTest.dangerousLibrariesAreAbsent:48 
expected: "nil|nil|nil"
 but was: "nil|table|nil"
[ERROR]   LuaSandboxDemoTest.globalWriteIsRejected:40 
Expecting actual:
  "false|user_script:2: Attempt to modify a readonly table"
to contain:
  "Script attempted to create global variable 'counter'" 
[ERROR]   LuaSandboxDemoTest.randomIntIsDeterministicAndInRange:67 
expected: 45L
 but was: 36L
[ERROR]   LuaSandboxDemoTest.randomSequenceIsDeterministic:57 
expected: "0.584090,0.159369,0.383716"
 but was: "0.318693,0.886428,0.015583"
[ERROR]   FixedWindowBurstDemoTest.fixedWindowAllowsDoubleBurstWhileSlidingStaysCapped:60 [固定窗口临界漏洞：跨窗 0.6s 放行总数必须是 10（2 倍限额实证）] 
expected: 10
 but was: 9
[ERROR]   Redis60DemoTest.scanByTypeFiltersServerSideAcrossFullCursorLoop:113 
expected: "hash"
 but was: "none"
[ERROR]   Redis82DemoTest.xackdelAndXdelExRespectOtherGroupReferences:102 
expected: 2L
 but was: 1L
[ERROR]   ShardedPubSubDemoTest.nativeSpublishReachesRedissonSubscriberAndViceVersa:99 [订阅生效后原生 SPUBLISH 载荷必达] 
expected: "{"lotId":7,"userId":2,"amount":9000.00,"at":1}"
 but was: null
[ERROR]   SimpleRedisLockTest.lockWithBackoffRestoresInterruptFlag:237 [睡眠被中断必须返回 null（快速失败）] 
expected: null
 but was: "not-finished"
[ERROR]   TokenBucketRateLimiterTest.burstUpToCapacityThenRefillsOverTime:57 [满桶用尽后必须拒绝（突发上限=容量）] 
Expecting value to be false but was true
[ERROR]   VenueServiceTest.nearbyViaSearchMatchesBaselineSemantics:128 
Expected size: 4 but was: 0 in:
[]
[ERROR] Errors: 
[ERROR]   EmbeddedRedisStartupTest.cleanupRemovesOnlyOwnRunIdKeys:58 ? UncheckedIO 测试键清理失败（127.0.0.1:62165 db0，模式 gavel:test:4c797847-4dce-4a70-8f69-1355f34631a8:*）
[ERROR]   CategoryServiceTest.renameEvictsAllEntriesAndNextReadSeesNewName:164 ? RedisSystem Error in execution
[ERROR] com.example.gavel.demo.cache.CacheSwitchNativeInterceptorDemoTest.<beforeAll>
[ERROR]   Run 1: CacheSwitchNativeInterceptorDemoTest.shutdown:207 ? UncheckedIO 测试键清理失败（127.0.0.1:62101 db0，模式 gavel:test:40ef2100-41de-4cd8-8269-1a409d013d8e:*）
[INFO]   Run 2: PASS
[INFO]   Run 3: PASS
[INFO] 
[ERROR]   LuaFunctionsDemoTest.loadFcallAndReadOnly:108 ? RedisSystem Unknown redis exception
[ERROR]   VectorSetDemoTest.vsimRanksByCosineSimilarityAndVremRemoves:116 ? RedisSystem Error in execution
[ERROR]   ScanCleanupUtilTest.cleanupHandlesMoreKeysThanOneBatch:97 ? QueryTimeout Redis command timed out
[INFO] 
[ERROR] Tests run: 513, Failures: 19, Errors: 6, Skipped: 0
[INFO] 
[INFO] ------------------------------------------------------------------------

=== BUILD RESULT ===
[INFO] BUILD FAILURE
[INFO] Total time:  06:35 min
[INFO] Finished at: 2026-12-14T04:53:09+08:00
[ERROR] Failed to execute goal org.apache.maven.plugins:maven-surefire-plugin:3.5.6:test (default-test) on project gavel-auction: There are test failures.
```

**513 = 512 + 1 口径**：类级 `@AfterAll`/`<beforeAll>` 清理 ERROR 会额外计 1 个 test（BigKey 4 vs 3）；无错误时正常总数恒 512。这与 run1 的 480→512 是同一类口径问题——**计数异常先查 surefire 计数规则**。

**守卫放行 ≠ 测试通过**：37 个守卫在 8.2.13 上全放行、0 skip（满足所有 ≥ 要求），但 **7 个守卫承载测试首跑败**。本地 37 是 SKIP（从未实跑），云首跑才第一次真执行——放行只代表「允许跑」，不代表「跑得绿」。这是本地绿无法预测云侧的第一记警钟。

25 失败（19F+6E）按根因分五类：

| 类 | 数量 | 根因 | 摘录中可见的代表证据 |
|---|---|---|---|
| A 云禁 KEYS | 2 | `@CacheEvict(allEntries)` 默认 `BatchStrategy.keys()`，云 `rename-command KEYS ""` 禁用 | CategoryController 500 / CategoryService ERROR |
| B 口令未隔离 | 4 | 全局云口令被发给自起无口令内嵌 → AUTH 错 | `ERR Client sent AUTH, but no password is set` |
| C1 Lua 跨版本语义 | 4 | Redis 5 vs 8.2 的 PRNG 序列/readonly-table 报错文案/危险库可用性差异 | LuaSandbox expected 45 was 36、随机序列不符 |
| C2 守卫首跑缺陷 | 6 | 首次真跑暴露客户端适配缺陷：Lettuce TypeHints 落 ByteArrayOutput 与 FCALL 整数回复不匹配等 | LuaFunctions Unknown redis exception |
| D 云延迟 | 9 | WAN RTT≈110ms vs 本地亚毫秒：TTL 窗口/自旋/微基准/令牌桶/pubsub/批量 SET 5s 超时 | TTL expected [8000,10000] was 6119；自旋 expected >20 was 2 |

fail-fast 纪律：Verify **零改源码**，如实暴露 25 失败、不标 completed、不宣称全绿。确定性缺陷（A/B/C1/C2 共 16 个）归修复，D 类延迟 9 个归裁定。云危险命令治理（KEYS/FLUSH rename）见 27 篇，此处不展开。

### 5.6 迭代28：五类修复与五轮带前提对照

迭代28 五类修复 20 项（首跑 25 失败 → 20 项已修，上轮 7 个守卫败全转绿）：

- **A**：CacheConfig 改 `RedisCacheWriter.nonLockingRedisCacheWriter(cf, BatchStrategies.scan(100))`——复数类工厂 + 显式批大小，SCAN 替代 KEYS。
- **B**：EmbeddedRedisExtension `System.setProperty("spring.data.redis.password", "")` **空串钉死**内嵌口令层——`clearProperty` 会回退 env 拿到云口令（空串双语义见第三章）。
- **C1**：LuaSandboxDemo `math.randomseed(42)` + 危险能力探测 + 测试改性质断言（不钉死跨版本 PRNG 具体序列）。
- **C2**：LuaFunctions/VenueService GEOSEARCH **三参显式 Output**（IntegerOutput/ValueOutput/ArrayOutput/StatusOutput，避开 Lettuce TypeHints 落 ByteArrayOutput 陷阱）；Redis82/DealStream 显式 **ACKED**（纠默认 KEEPREF 语义）；VectorSet **hasKey 归一**（8.2 VDIM 空键报错）；Redis60 **isIn(hash,none)**（SCAN 弱一致）；ShardedPubSub **StringCodec**（Redisson 默认 Kryo5 不匹配）。
- **D**：8 项——BidService 只容忍 4002/4093 合法快速失败；TTL 窗口/BigKey 三轮 min/Spin RTT 自适应预算/FixedWindow isBetween/SimpleRedisLock 精确栈帧中断/TokenBucket 两阶段/ScanCleanupUtil `timeout=30s` + executePipelined 播种。

修复后五轮全量对照（真实计数，逐字取自报告）：

| 轮 | 时间(CST) | timeout | tests/F/E/skip | BUILD | 耗时 | 失败项 |
|---|---|---|---|---|---|---|
| 1 | 05:58:21→06:08:01 | 默认 5s | 513/2F/3E/0 | FAILURE | 580s | BigKey 3E(+类级1E)/Rebuild 2F；37 守卫全绿 |
| 2 | 06:19:41→06:28:19 | env 30s | 512/2F/0E/0 | FAILURE | 517s | FixedWindow 1F + Redis60 1F |
| 3 | 06:30:19→06:39:03 | env 30s | 512/2F/0E/0 | FAILURE | 524s | 同 2 项复现 |
| 4 窗外 | 07:06:05→07:14:59 | env 30s | 512/1F/0E/0 | FAILURE | 535s | 仅 BigKey:127 性能断言 |
| 5 窗外 | 07:20:59→07:29:47 | env 30s+failure.ignore | 512/0F/0E/0 | SUCCESS | 527s | 无；JaCoCo 门禁 PASS |

**三前提诚实标注**：env `SPRING_DATA_REDIS_TIMEOUT=30s`、错峰窗（避开 06:15–07:05 风险窗）、`-Dmaven.test.failure.ignore=true` 均为**运行时 CLI/env 覆盖，零改 src/pom/yml**（源码零改审计 286 文件/0 修改）。第5轮绿依赖三前提 → **「默认配置 + 任意时段的稳定云绿」尚未达成**，不能以本轮宣称无条件云绿。

根因不靠猜，靠**六次定向鉴别**：① 双类合跑 8/4F/3E ② Rebuild 单跑 4/0/0/0 绿 → 合跑败是 BigKey 24MB 穿单 SSH 隧道**队头阻塞连锁** ③ BigKey 单跑(5s) 3/0F/1E 仅 unlink 超 5s（4MB/键×6 确定性）④ Redis60 单跑(静键空间) 2/0/0/0 绿 → 守卫#4 依赖键空间 churn ⑤ FixedWindow 单跑(窗内) 恒 actual=8 ⑥ BigKey 单跑(窗外,30s) 3/0/0/0 绿 → `:127` 定性 flaky。**窗外 RTT 诊断排除定时器窗混淆**：第4轮窗外 min101/med107/max120 ≈ 窗内 103/110/118 → RTT 劣化是 WAN 稳定基线，非云定时器窗所致；云 Redis 持续全健康（loading/aof_rewrite/delayed_fsync/blocked/evicted 全 0）。

三项残留**改判**（原「2 项真实缺陷」结论被窗外证据证伪，诚实更正）——条件性 flaky + 客观测试设计脆弱性，均非生产功能缺陷：

1. **守卫#4 scanByType**：带 TYPE 与不带 TYPE 的**双独立 SCAN 游标不自洽** → 键空间 churn 下漂移漏桶；窗内确定性、跨窗条件性 flaky。
2. **FixedWindow**：`isBetween(9,10)` 下界只吸收 1 个漂移，RTT≈110ms 下 burstA 4 迭代≈880ms 超 300ms 边界余量 → 需吸收 2 个 → 总数 8；窗内 3/3 同值、窗外转绿。
3. **BigKey:127 测量学根因**：`minUnlink=132.276ms > minDel 75.399+10=85.399ms`（超阈 46.877ms，无 QueryTimeout）。客户端 nanoTime 测「命令往返+服务端执行」，DEL/UNLINK 真实差是微秒–毫秒级；minDel 竟低于 PING RTT 基线 101ms → **往返噪声跨度 57ms = 10ms 固定容差的 5.7 倍**；固定先 DEL 后 UNLINK + 每轮 8MB 上行积压 + lazyfree 线程在 2vCPU 争用 → **系统性顺序偏差**，三轮 min 只滤正向尖峰无法消除。

第5轮 JaCoCo 云值首次真出 **0.940184**（带前提）：failure.ignore 使 build 越过 test 抵达 verify → report+check 真执行。第1–4轮 build 止于 test、仅 prepare-agent，**无云值，未臆造**。零失败独立核验：第5轮全日志 grep failure/error/skip marker **0 命中** → failure.ignore 未掩盖任何失败。附带暴露隔离缺口：latch 129/bloom 2 不带 runId 前缀，TestKeyCleanup 扫不到 → 跨轮 churn 源（第四章退出钩子的伏笔）。

### 5.7 迭代30：测量学加固与第6轮无条件复跑

第6轮把三前提**全去除**：默认 yml timeout=5s 原值未改、无 env timeout override（`ANY_TIMEOUT_ENV_NAMES=` 空）、无 failure.ignore（`FAILURE_IGNORE_FLAG=ABSENT`）、无错峰 gate（`OFFPEAK_GATE=NONE`，就绪即起跑）。迭代30 八文件加固**全在 src/test/java**（288 文件/8 修改，src/main/pom/yml/schema 零改）：

| 文件 | 加固内容 |
|---|---|
| RttProbe(新建52行) | PING×5 → 毫秒截断排序 → 取第3值为中位基线、第5减第1为噪声跨度；本地内嵌亚毫秒截断为 0 → [0,0] → 公式退化为固定 floor，**默认 profile 断言强度不变** |
| BigKeyDemoTest | `@TestPropertySource(timeout=30s)` 固化去 env 前提；`toleranceNanos=max(10ms,(2×跨度+中位)×1e6)` RTT 动态容差 |
| FixedWindowBurstDemoTest | rttHi=中位+跨度+30，逐 r∈[0,rttHi] 仿真两路线取 min/max 包络，±1 吸收边界抖动，max(5,lower−1) 保底；仅当模型预测分离才断言严格小于 |
| Redis60DemoTest | **单游标 SCAN with TYPE 自洽续传**（同一序列），弱一致补充允许 none、绝不允许其他类型 → 消除双游标漂移 |
| ExternalResidualCleanup(新建123行) | 退出钩子（机制见第四章，整文件见第七章） |
| RebuildEvolutionDemoTest | endGate `budgetMillis=max(10s,5s+THREADS×12×rttMillis)` RTT 自适应（云 RTT110→≈15.6s；本地→10s floor）；demo 内部 tryLock 等待窗属冻结契约未改 |
| LotCacheServiceTest/WarmupServiceTest | `registerKey(BLOOM_LOT)` + `registerKey("{...}:config")` 登记退出清理 |

第6轮权威计数：**512/0F/3E/0skip，BUILD FAILURE**，Total 09:18 min（561s，08:11:39→08:21:00）。三项跨轮 flaky 在**默认配置下**全部根治转绿（BigKey 3/0/0/0 66.68s、Rebuild 4/0/0/0 10.73s、FixedWindow 1/0/0/0 5.014s、Redis60 2/0/0/0 2.856s、VersionGuard 4/0/0/0）；37 守卫无条件 37/37 全绿，17 承载类/69 tests 全 0F/0E/0skip。

**唯一失败类 HammerFallServiceTest**（10/0F/3E，49.15s，首个测试类）：3× `QueryTimeoutException` ← `Command timed out after 5 second(s)`——dealtLotCreatesOrderStreamEventAndDelayTask:256（XRANGE）、missingLotThrows404:334→serviceFor:142（SET）、noBidLotPassesWithoutOrderOrEvents:289→serviceFor:142（SET）。根因是**超时预算普查缺口**：迭代30 只给 BigKey 加了 timeout=30s，HammerFall 未覆盖，沿用 yml 默认 5s；WAN RTT 中位 113/max 552（跨度 447ms），5s 预算在队头阻塞下不够。

**JaCoCo 无条件口径未评估（诚实标注，不臆造）**：全日志仅 `prepare-agent`，无 report/check/COVEREDRATIO。机理：report+check 绑定 verify phase，无 failure.ignore → 3 Errors → build 止于 test → verify 从未到达。**0.940184 属第5轮带前提口径，与第6轮「存在失败 + 无 failure.ignore」结构性互斥**，不可作第6轮云值引用。裁定 FAIL，剩余唯一阻塞 = 测试侧超时普查缺口 + rr:* 清理缺口，两项均测试侧，生产/yml/冻结契约无需改动。

### 5.8 迭代33：超时预算普查与第7轮无条件全绿

迭代33 七文件**全在 src/test/java**（288 文件/7 修改，`NON_TEST_HITS=0`，src/main/pom/yml/schema 零改）：

1. **基类 AbstractEmbeddedRedisTest 的 `@TestPropertySource(timeout=30s)`**——`@Inherited` 覆盖 **95 个具体 Spring 测试子类**（含 HammerFall；96 = 95 具体 + 1 抽象基类）。**设施级固化，非逐类打补丁**；全测试树该注解仅 1 处命中，单一来源防漂移。
2. **LuaScriptCache/LuaFunctions 两个纯 JUnit 类显式 `commandTimeout(30s)`**——不经 Spring 容器，基类注解继承不到，须在 Redisson Config 上显式声明。
3. **移除 BigKey/ScanCleanup 重复注解**——基类已单一来源，逐类注解删除防漂移。
4. **`ExternalResidualCleanup.registerPattern("{gavel:test:*:rr:*")`**——rr 限流键族 {} hash-tag 逃逸 + 无 TTL 双重根因（第四章），设施级登记覆盖任何测试类。
5. **RedissonRateLimiterTest `@AfterAll` 幂等登记**。

**口径本质区别（关键）**：第7轮的 30s 来自**测试侧基类源码注解**（被测代码一部分，随 mvn 正常加载）；第2–5轮的 30s 是 **Verify 侧 OS env 运行时覆盖**（外部干预）。前者是「测试自己的预算声明」，后者是「跑测者临时放宽环境」，两者不可混为一谈。

第7轮权威计数：**`Tests run: 512, Failures: 0, Errors: 0, Skipped: 0` → BUILD SUCCESS**，Total 09:17 min（560s，09:03:41→09:13:00）。四硬约束全达成（yml 5s 原值未改 / `ANY_TIMEOUT_ENV_NAMES=` 空 / `FAILURE_IGNORE_FLAG=ABSENT` / `OFFPEAK_GATE=NONE`）。零失败独立核验：failure/error/skip marker 全日志 **0 命中** → 无 failure.ignore 下为**真零失败**。HammerFall 10/0/0/0（36.62s，第6轮 49.15s，−25.5%）——3E 根因已除。

37 守卫无条件 **37/37 全绿、0 skip**，17 类/69 tests，四重对账（守卫数 37 / tests 69 / 版本分布 6.0×2+6.2×14+7.0×10+7.4×3+8.0×5+8.2×3=37 / 命令级覆盖判定分布 A13+B12+C12=37）。**与本地 run5 的 37 SKIP 本质不同**：本地内嵌 5.0.14.1 从未实跑，云 8.2.13 为 0 skip 全实跑全绿。

**JaCoCo 首次无条件真评估**：零失败 + 无 failure.ignore → build 抵达 verify → report+check 真执行 → 「All coverage checks have been met.」LINE **0.940184**（missed 202 / covered 3175 / total 3377，155 classes）≥0.80 PASS；INSTRUCTION 0.952145 / BRANCH 0.751904 / METHOD 0.965714。**与第5轮带前提口径逐位相同 → 反证第5轮 failure.ignore 未掩盖任何失败**。云值高于本地 0.8172——云侧 37 守卫真跑、本地全 skip（两口径不得混用，第八章展开）。

**本轮 WAN 更劣仍全绿**：PING_RTT min100/med108/max1041，跨度 941ms（第6轮 113/552/447 → max +88.6%、跨度 +110.5%）仍 512 全绿 → 30s 预算固化具抗压裕度，**非恰好赶上干净时段**。两项缺口闭合：A 超时普查（设施级固化）、B rr:*×10 真持久残留（跑后 db15 无任何 rr 键）。迭代30 三项测量学加固在更劣 WAN 下再次全绿（BigKey 3/0/0/0 77.92s、Rebuild 4/0/0/0、FixedWindow 1/0/0/0、Redis60 2/0/0/0）。`UNLINKED_TOTAL=0`。latch 键 TTL 活体直证（补第6轮「推断」缺口）：6 键 PTTL 122389–127118ms（≈120–127s）单调衰减至 999–4150ms，expired_keys 3680→4136（+456）、evicted=0 → 瞬态 TTL-bearing 实测确证，非持久残留（与 rr 的 PTTL=−1 鲜明对照）。

**两项非阻塞保留如实披露（须随结论）**：

1. **「退出瞬时 db15=0」字面未达**——退出瞬时实测 1 个瞬态 latch 键（TTL≈120s），三次复核自然归零、零手工干预；瞬态性质已由 PTTL 直证，非持久残留。
2. **「风险窗内无条件稳定」本时段未直接验证**——第7轮未设 gate，09:03 起跑自然落在 06:15–07:05 风险窗之外（自然时段，非刻意错峰），不得宣称窗内无条件稳定已确证。

隧道事件不计入第7轮计数：TTL 直证首次尝试因隧道 `ECONNRESET` 致定向 DelayQueueServiceTest 6E（全为 `RedisConnectionException: Unable to connect to 127.0.0.1:16379`，无一业务断言失败）；隧道重建后同一类同口径重试 5/0/0/0 SUCCESS（32.38s）→ 反证非代码回归。权威全量跑在隧道健康期已完成。本地口径不变与互证：run5 仍 512/0/0/37（475 绿）+ 0.8172；迭代33 本地默认 512/0/0/37 绿与云侧 512/0/0/0skip 相互印证。**本地盲区提醒**：内嵌亚毫秒 RTT 使 RttProbe 返回 [0,0]、公式退化为固定 floor，故**本地绿不能预测云侧 WAN 超时风险**（第6轮 HammerFall 即此盲区实例；迭代33 基类固化后该盲区已结构性消除）。

### 5.9 fail-fast 根因复盘：九条认知

1. **407 个 error ≠ 407 个 bug**——找第一个 `Caused by`，一个 bean 名冲突能崩溃整个容器。
2. **计数变了先查口径**——480→512 是容器级 error 抑制方法计数（+32），513=512+1 是类级清理 ERROR 额外计 1，都不是测试增减。
3. **修一层露一层**——run2 的 H2 缺陷 run1 就存在，被 407 error 掩盖；「越修越坏」是错觉。
4. **绿 ≠ 已修复**——run4 绿是时序运气；flaky 定性靠隔离单跑 + 多轮独立 JVM 共跑，不靠「跑一遍绿」。
5. **守卫放行 ≠ 测试通过**——本地 37 SKIP 从未实跑，云首跑 7 个守卫测试败；放行只代表「允许跑」。
6. **本地绿不能预测云 WAN**——亚毫秒 RTT 掩盖延迟敏感缺陷；RttProbe 本地退化 [0,0]，测量学加固必须云上验证。
7. **带前提绿与无条件绿是两种口径**——env 覆盖/错峰/failure.ignore 须诚实标注；JaCoCo「存在失败 + 无 failure.ignore」与「真评估」结构性互斥。
8. **修复裁定三选项**——根因修复优先、兜底治标标注、掩盖契约语义（放宽断言/增大配额）明确否决。
9. **保留必须随结论**——两项非阻塞保留（瞬态 latch/窗外未直接验证）如实披露，不粉饰为「完美全绿」。

这条链的每一轮计数、根因、修复与保留都逐字留档。第六章讲「一次只测一个版本」背后的版本一致性纪律，第七章展开云侧隧道/隔离/卫生细节，第八章回答「这些测试到底有没有效」。

## 六、测试版本一致性：一次只测一个版本

第二章给出了全量版本矩阵与「执行版本 vs 特性适用版本」双标注。本章讲矩阵背后的**纪律**：为什么每一轮跑测只能面对一个 Redis 版本、版本到底在哪里被指定、协议层的一致性如何钉死，以及「裁判本身也要被校准」。这套纪律是第五章修复链能逐轮横向对照的前提。

### 6.1 每轮只面对一个执行版本

**default 轮**：所有 Spring 测试类经 Initializer 动态接线到**同一个 JVM 级内嵌单例**（第三章），版本一律 5.0.14.1；纯 JUnit 类经 EmbeddedRedisExtension/Pinned 也落到内嵌。没有任何一个类连到别的版本。**external 轮**：所有类经 external 坐标连云 8.2.13（唯 Pinned 强制内嵌的守卫元测试例外，见 6.4）。

为什么必须单一版本？三条硬理由：

1. **守卫 skip 数确定**：37 skip 的对账（第三章）依赖「所有守卫面对同一执行版本」。若各类连不同版本，skip 数会随类顺序漂移，37 不再是稳定基线。
2. **计数可横向对照**：run1→run5、云首跑→第7轮的逐轮计数比较，前提是同版本口径。版本混入会让 512/37 失去锚点，修复链无法判定「修好了还是换了环境」。
3. **受控变量唯一**：第二章已立——受控变量是 Redis 版本与部署形态，不是「本地 vs 云」本身。一轮之内版本恒定，才能把失败归因到代码/隔离/测量学，而非版本噪声。

「一次只测一个版本」**不等于「永远只测一个版本」**：每轮单版本（受控），跑 default + external 两轮覆盖矩阵（完整）。37 个守卫正是两轮之间的桥——本地 SKIP（诚实未跑）、云放行真跑，合起来才是版本矩阵的全覆盖。

### 6.2 用户指定版本的两个位置

「版本在哪指定」要分两处，对应双标注的两列：

- **执行版本（这次跑在哪个版本上）**：不由测试代码手写，而由环境决定。default 轮取决于 embedded-redis 的**二进制矩阵按 OS 选择**（Windows amd64 → 5.0.14.1，Linux amd64 → 6.2.x，第二章探针实证），Initializer 把容器 host/port 动态接到该实例；external 轮取决于**云服务器实际版本**（8.2.13），经 `REDIS_HOST/PORT/DATABASE/PASSWORD` 环境变量 + `SPRING_PROFILES_ACTIVE=external` 注入。
- **特性适用版本（某命令/语义从哪个版本起才有）**：由每个测试方法/类上的 `@RequiresRedisVersion("7.4")` 注解**显式声明门槛**。这才是「用户指定版本」的位置——它绑的是特性语义，不是执行环境。

守卫 = 比较这两者（`RedisVersionCondition` 分段数值比较，第三章）。执行版本 ≥ 门槛则放行真跑，低于则 SKIP 并写明原因。精确边界（HSETEX 族适用 8.0.0 而非 7.4、Lua print 移除 7.0、只读脚本禁 PFCOUNT/PUBLISH/SPUBLISH 7.0.1）已在第二章钉死，此处不重复——记错边界就会设错门槛，导致「该跳没跳」或「该放没放」。

### 6.3 协议层一致性：显式 RESP2 不让协商引入变量

版本一致性不只关乎服务器版本，还关乎**协议**。Lettuce 6.6 库默认会先试 RESP3 握手（`tryHandshakeResp3`）、失败再回退——这是库的自动行为，会随对端版本引入协商不确定性：5.0.14.1 无 HELLO 必回退，8.2.13 有 HELLO 可能走 RESP3，两轮协议口径就不一致了。

工程的处置是**显式钉死 RESP2**：`RedisConfig` 的协议定制器**不发 HELLO**，对 5.0.14.1 与 8.2.13 一律走 RESP2。协议层成为受控常量，不随版本/库默认漂移，语义差异才能干净归因到版本本身而非协议。定向 RESP2 回归 7/7 绿实证这条指令生效（LuaScriptCacheDemoTest 1 + EmbeddedRedisStartupTest 2 + VersionGuardTest 4，全是纯 JUnit/非全装配类，专验协议/守卫/启动基线），逐字：

```text
[INFO] Scanning for projects...
[INFO] 
[INFO] ------------------< com.example.gavel:gavel-auction >-------------------
[INFO] Building gavel-auction 1.0.0
[INFO]   from pom.xml
[INFO] --------------------------------[ jar ]---------------------------------
[INFO] 
[INFO] --- dependency:3.8.1:properties (expose-dependency-paths) @ gavel-auction ---
[INFO] 
[INFO] --- jacoco:0.8.13:prepare-agent (prepare-agent) @ gavel-auction ---
[INFO] argLine set to -javaagent:C:\\Users\\<USER>\\.m2\\repository\\org\\jacoco\\org.jacoco.agent\\0.8.13\\org.jacoco.agent-0.8.13-runtime.jar=destfile=<WORKSPACE>\\target\\jacoco.exec,excludes=com/example/gavel/GavelAuctionApplication.class
[INFO] 
[INFO] --- resources:3.3.1:resources (default-resources) @ gavel-auction ---
[INFO] Copying 3 resources from src\main\resources to target\classes
[INFO] Copying 3 resources from src\main\resources to target\classes
[INFO] 
[INFO] --- compiler:3.14.1:compile (default-compile) @ gavel-auction ---
[INFO] Recompiling the module because of changed source code.
[INFO] Compiling 143 source files with javac [debug parameters release 21] to target\classes
[INFO] /<WORKSPACE>/src/main/java/com/example/gavel/bid/PaddleSemaphoreService.java: 某些输入文件使用或覆盖了已过时的 API。
[INFO] /<WORKSPACE>/src/main/java/com/example/gavel/bid/PaddleSemaphoreService.java: 有关详细信息, 请使用 -Xlint:deprecation 重新编译。
[INFO] /<WORKSPACE>/src/main/java/com/example/gavel/messaging/DealStreamService.java: <WORKSPACE>\src\main\java\com\example\gavel\messaging\DealStreamService.java使用了未经检查或不安全的操作。
[INFO] /<WORKSPACE>/src/main/java/com/example/gavel/messaging/DealStreamService.java: 有关详细信息, 请使用 -Xlint:unchecked 重新编译。
[INFO] 
[INFO] --- resources:3.3.1:testResources (default-testResources) @ gavel-auction ---
[INFO] skip non existing resourceDirectory <WORKSPACE>\src\test\resources
[INFO] 
[INFO] --- compiler:3.14.1:testCompile (default-testCompile) @ gavel-auction ---
[INFO] Recompiling the module because of changed dependency.
[INFO] Compiling 126 source files with javac [debug parameters release 21] to target\test-classes
[INFO] /<WORKSPACE>/src/test/java/com/example/gavel/auction/HammerFallServiceTest.java: <WORKSPACE>\src\test\java\com\example\gavel\auction\HammerFallServiceTest.java使用或覆盖了已过时的 API。
[INFO] /<WORKSPACE>/src/test/java/com/example/gavel/auction/HammerFallServiceTest.java: 有关详细信息, 请使用 -Xlint:deprecation 重新编译。
[INFO] /<WORKSPACE>/src/test/java/com/example/gavel/demo/cache/CacheSwitchNativeInterceptorDemoTest.java: <WORKSPACE>\src\test\java\com\example\gavel\demo\cache\CacheSwitchNativeInterceptorDemoTest.java使用了未经检查或不安全的操作。
[INFO] /<WORKSPACE>/src/test/java/com/example/gavel/demo/cache/CacheSwitchNativeInterceptorDemoTest.java: 有关详细信息, 请使用 -Xlint:unchecked 重新编译。
[INFO] 
[INFO] --- surefire:3.5.6:test (default-test) @ gavel-auction ---
[INFO] Using auto detected provider org.apache.maven.surefire.junitplatform.JUnitPlatformProvider
[INFO] 
[INFO] -------------------------------------------------------
[INFO]  T E S T S
[INFO] -------------------------------------------------------
[INFO] Running com.example.gavel.demo.lua.LuaScriptCacheDemoTest
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 5.069 s -- in com.example.gavel.demo.lua.LuaScriptCacheDemoTest
[INFO] Running com.example.gavel.EmbeddedRedisStartupTest
[INFO] Tests run: 2, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.660 s -- in com.example.gavel.EmbeddedRedisStartupTest
[INFO] Running com.example.gavel.VersionGuardTest
[INFO] Tests run: 4, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 2.132 s -- in com.example.gavel.VersionGuardTest
[INFO] 
[INFO] Results:
[INFO] 
[INFO] Tests run: 7, Failures: 0, Errors: 0, Skipped: 0
[INFO] 
[INFO] ------------------------------------------------------------------------
[INFO] BUILD SUCCESS
[INFO] ------------------------------------------------------------------------
[INFO] Total time:  30.832 s
[INFO] Finished at: 2026-12-14T02:50:04+08:00
[INFO] ------------------------------------------------------------------------
```

这 7 个测试不依赖完整 Spring 容器，恰好覆盖「协议握手 + 内嵌启动 + 版本守卫」三个一致性基座。其中 VersionGuardTest 4 个是守卫元测试——下一节展开。

### 6.4 守卫元测试：版本裁判本身也要被校准

版本守卫是判定「跑/跳」的裁判，裁判自己也得被测。VersionGuardTest（`@ExtendWith(PinnedEmbeddedRedisExtension.class)` 强制内嵌，4 个测试）钉死四件事：

- **guardSkipsWhenRequirementExceedsActualVersion**：mock 一个 ExtensionContext 直接求值条件，断言 skip 原因含「7.4」与「5.0」——门槛高于执行版本必跳，且原因写明两个版本。
- **guardAllowsWhenRequirementSatisfied**：门槛满足必放行。
- **versionComparisonIsNumericPerSegment**：5.0.14 < 7.4、7.4.1 > 7.4、**10.0 > 9.9**、6.2 == 6.2.0——最后一条专钉字典序陷阱（字符串 compareTo 会把 "10.0" 排在 "9.0" 前）。
- **embeddedBinaryIsRedis50**：INFO server 含 `redis_version:5.0`，坐实内嵌二进制版本。

**Pinned 的意义**：即便在 external 模式下也强制内嵌，让元测试永远面对确定的 5.0.14.1。否则 external 下元测试面对 8.2.13，「门槛 7.4 应跳过」的断言就会失败——裁判的校准环境本身必须恒定。守卫求值机制与 Pinned 模板见第三章。

### 6.5 跨版本语义：同一套代码，断言要版本鲁棒

同一套测试代码跑两个执行版本，断言就不能钉死版本特定行为。典型是 Lua PRNG：Redis 5 与 8.2 的 `math.random` 序列不同，钉死具体序列必在一个版本上红。迭代28 的处置是 `math.randomseed(42)` + **性质断言**（断言「确定性/范围/序列可复现」的性质，而非跨版本不一致的具体值，第五章 C1）。

这就是版本一致性的最后一环：**执行版本每轮恒定（受控）、特性门槛显式声明（双标注）、协议钉死 RESP2（不漂移）、裁判自身被校准（元测试）、断言版本鲁棒（性质而非具体值）**。五者合起来，同一套代码才能在 5.0.14.1 与 8.2.13 上各自给出可信、可对照的结论。第七章进入云侧实测的工程细节。

## 七、云实测：SSH 隧道、db15 隔离与云安全卫生

第二章给了拓扑（external 轮经隧道连云 8.2.13），第五章给了云侧七轮修复链。本章展开云侧的**工程细节**：隧道怎么建、为什么 db15 + 前缀隔离、云安全卫生为何禁 FLUSH 与 FUNCTION FLUSH、退出钩子整文件，以及跑后残留直证与两项保留的如实披露。安全组与 SSH 隧道的通用原理见 31 篇，危险命令治理见 27 篇，本章只讲本工程怎么用。

### 7.1 SSH 隧道：MFA 与本机回环转发

云 Redis **绑定回环、不暴露公网**，安全组只放行 SSH。测试要连它，靠一条 **Node ssh2 隧道**（MFA：publickey + password 双因子）把本机 `127.0.0.1:16379` 转发到云的 `6379`（云侧回环绑定）。测试连 `127.0.0.1:16379` 就像连本地实例，实际命令穿隧道落到云 8.2.13。坐标经环境变量注入：`REDIS_HOST=127.0.0.1`、`REDIS_PORT=16379`、`REDIS_DATABASE=15`、`REDIS_PASSWORD=<REDIS_DEMO_PASS>`（占位，仅演示；真实口令仅运行时读取、绝不落盘）、`SPRING_PROFILES_ACTIVE=external`。

**云延迟时序**是这条链路的固有特征：WAN 单隧道 RTT 中位≈100–110ms（本地内嵌亚毫秒），大 payload 穿单隧道会**队头阻塞**（第五章 BigKey 24MB 连锁 Rebuild 即此）。这正是 D 类延迟失败与迭代30 测量学加固的根源；RttProbe 探针整文件与动态容差公式见第八章。

隧道本身的健壮性也被实测检验：第7轮隧道有**两个 PID**——13640 承载权威全量跑（09:18–09:19 间被对端 `ECONNRESET` 自然断开），3952 重建后承载 TTL 直证与卫生闭环（09:25:49 由 `-Kill` 主动停止）。隧道断开导致的定向重试 6E 全是连接异常、无一业务断言失败，重建后同类同口径 5/0/0/0 绿——**隧道事件不计入第7轮权威计数**（第五章已述）。

### 7.2 external 配置：db15 + 前缀隔离纪律

external profile 的配置整文件如下——连接坐标全部环境变量注入、缺省值仅兜底，**真实地址/密码不落地到仓库**；文件头把隔离与清理纪律写成必须遵守的注释：

```yaml
# ============================================================
# 【文章 27-16】external profile：云端真实 Redis 实测专用。
# 激活方式：--spring.profiles.active=external（或测试里 @ActiveProfiles）。
#
# 隔离与清理纪律（必须遵守）：
# 1) database=15：实测数据独占 15 号库，与业务库物理隔离；
# 2) 所有实测键一律 RedisKeyConstants.TEST_PREFIX + runId + ":*"，
#    runId 每次运行随机生成，多人/多次实测互不踩踏；
# 3) 收尾用 TestKeyCleanup：SCAN MATCH ... COUNT 500 分批 → UNLINK，
#    只删自己 runId 的键；
# 4) 严禁 FLUSHDB/FLUSHALL（会清掉别人的数据）、严禁 KEYS *
#    （O(N) 阻塞主线程，生产大库上是事故级操作）。
# ============================================================
spring:
  data:
    redis:
      # 连接坐标全部环境变量注入，缺省值仅兜底；真实地址/密码不落地到仓库
      host: ${REDIS_HOST:localhost}
      port: ${REDIS_PORT:16379}
      password: ${REDIS_PASSWORD:}
      database: 15
```

四条纪律逐条落地：① `database=15` 实测数据独占 15 号库，与业务 db0 **物理隔离**；② 所有实测键一律 `RedisKeyConstants.TEST_PREFIX + runId + ":*"`，runId 每次运行随机生成，多人/多次实测互不踩踏；③ 收尾用 TestKeyCleanup `SCAN MATCH ... COUNT 500` 分批 → UNLINK，**只删自己 runId 的键**；④ 严禁 FLUSHDB/FLUSHALL（会清掉别人的数据与冻结种子）、严禁 KEYS \*（O(N) 阻塞主线程，生产大库上是事故级操作）。

坐标解析走 `RedisCoordinates`（第三章）：external 自动跟随云坐标 + 密码 + db15。TestKeyCleanup、TestKeyLedger、ExternalResidualCleanup 三个清理工具都是这套坐标契约的消费方——写入落 db15，清理也落 db15，天然同库。

### 7.3 云安全卫生：为什么 FLUSH 与 FUNCTION FLUSH 都禁

云侧 `FLUSHDB`/`FLUSHALL` 已被 `rename-command` 禁用（危险命令治理见 27 篇）。**即便没禁也不许用**——它会清掉别人的数据与冻结种子，违反隔离纪律。清理一律走 SCAN + UNLINK 定向删自己的键。

一个更隐蔽的陷阱：**`FUNCTION FLUSH` 是服务器级、不是 per-db**。它会清掉整个服务器所有库的函数库，哪怕你只想清 db15 的测试函数。所以 M6 Lua 库的清理改用**唯一库名 + 定向 DELETE**：测试函数库名带 runId（`gavel_test_<runId>` 形态），收尾 `FUNCTION DELETE <库名>` 精确删自己的库，绝不 FUNCTION FLUSH。第7轮 `FUNCTION_DELETE_gavel_lib="OK"` → `FUNCTION LIST=0`，db0 不受波及。

全程仅 **SCAN + UNLINK + FUNCTION DELETE** 三种操作，无 FLUSHDB/FLUSHALL/KEYS/FUNCTION FLUSH。第7轮 `UNLINKED_TOTAL=0`——**零手工清键**即达 db15=0（对比第6轮须手工清 10 个 rr 键，`UNLINKED_TOTAL=10`）。这个差别正是退出钩子 + rr 模式登记生效的直接证据。

### 7.4 退出钩子整文件：JVM 内不可删的键，退出时定向清

第四章已展开四个键族「JVM 内不可删」的理由（poller 竞态 / 布隆同生命周期 / rr hash-tag 逃逸 / once_latch 瞬态）。这里给出 `ExternalResidualCleanup` 整文件（注释级脱敏副本，内部编号已中性化为「迭代/评审」，代码逐字）：

```java
package com.example.gavel.support;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 【迭代30】external 跨轮残留退出清理：JVM 内不可删的键，退出时定向清。
 *
 * <p>═══ 隔离缺口根因（证据报告 §8.7 实测） ═══
 * 云 db15 复跑后残留 142 键，其中两类不带 gavel:test:&lt;runId&gt;: 前缀，
 * TestKeyCleanup 的前缀 SCAN 扫不到，成为跨轮 churn 源：
 * <ul>
 *   <li><b>redisson_unlock_latch:*</b>（实测 129 个）：容器内 DelayQueueService
 *       的 @Scheduled(fixedDelay=1000) pollScheduled 每秒 tryLock(0,10s)，
 *       Redisson 每次加锁都建解锁通知 latch 键（生产前缀 gavel:delay:poll:lock
 *       派生）。后台任务与 JVM 同生命周期，任何 @AfterAll 时点删它都会与
 *       下一秒的 poller 竞态——只能在退出时清。短命键本有 TTL 会自然过期，
 *       退出清理是把「自然过期窗口内的残留」也归零，复跑起点恒干净。</li>
 *   <li><b>gavel:bloom:lot 与 {gavel:bloom:lot}:config</b>：共享单例
 *       LotCacheService 的 bloomReady 标志与位图必须同生命周期——JVM 内
 *       删位图后续类不会重新 tryInit，contains 全假误拒真实拍品（纪律见
 *       LotCacheServiceTest 类注释）。所以 JVM 内刻意不删，跨轮残留由
 *       本钩子在进程退出时定向清：彼时所有测试已完毕，无活跃持有者。</li>
 *   <li><b>{gavel:test:&lt;runId&gt;:rr:*}:permits/:value</b>（迭代33，实测×10
 *       持久残留）：RRateLimiter 的许可计数键。双重逃逸：①Redisson 给
 *       限流器名加 {} hash-tag 包裹（集群槽位路由用），实际键首字符是
 *       '{'，TestKeyCleanup 的 gavel:test:&lt;runId&gt;:* 前缀 SCAN 扫不到；
 *       ②无 TTL——Redisson Lua 源码实证：仅当 keepAliveTime&gt;0 或配置
 *       Hash 自身有 TTL 时才给 permits/value 键 pexpire，测试用
 *       trySetRate 不设 keepAliveTime，两键永不过期。故纳入退出钩子
 *       按模式定向清，db15 无需手工 UNLINK 即归零。</li>
 *   <li><b>redisson__execute_task_once_latch:*</b>（迭代33 可选低优先）：
 *       Redisson 一次性任务的瞬态门闩，实测约 6 分钟内自消；登记是
 *       保险丝——把自然过期窗口内的残留也归零，复跑起点恒干净。
 *       对比：gavel:delay:poll:lock 不登记——生产语义键，tryLock 显式
 *       10s lease 自消，且持锁中删锁键有 IllegalMonitorStateException
 *       风险（解锁时锁已不在），退出时点 poller 可能仍在最后一轮。</li>
 * </ul>
 *
 * <p>═══ 为什么退出时删是安全的 ═══
 * shutdown hook 与 Spring context close 并发无序，但退出时点已无测试在跑：
 * latch 键只是 Redisson 解锁通知的辅助结构，tryLock(0) 非阻塞无等待者，
 * pub/sub 唤醒走频道不依赖 latch 键存在——即使 poller 最后一轮仍在跑也无害；
 * bloom 位图在退出时已无读方。清理走 RespClient 裸 RESP（独立 socket），
 * 不依赖可能正在关闭的 Spring 连接工厂。
 *
 * <p>═══ 作用域纪律 ═══
 * 仅 external 模式注册钩子（isExternalMode 判定）：本地内嵌 Redis 随进程
 * 销毁，键空间天然归零，无需清理。登记是幂等 Set 操作，多个测试类重复
 * 登记同一键只清一次；钩子 CAS 只注册一次。清理失败静默记 stderr——
 * 退出阶段的清理异常不应改变 JVM 退出码、干扰测试结果。
 */
public final class ExternalResidualCleanup {

    /** 精确键名登记（去重保序）：bloom 位图/config 等完整键名 */
    private static final Set<String> EXIT_KEYS = new LinkedHashSet<>();

    /** SCAN MATCH 模式登记：latch/rr 限流键族等带随机后缀或 hash-tag 包裹的键族 */
    private static final Set<String> EXIT_PATTERNS = new LinkedHashSet<>();

    /** 钩子只注册一次：CAS 抢占，防多测试类重复 addShutdownHook */
    private static final AtomicBoolean HOOK_REGISTERED = new AtomicBoolean();

    static {
        // 默认登记 latch 键族：后台 poller 的 churn 源与具体测试类无关，
        // 设施加载即登记，不依赖任何测试类显式调用
        registerPattern("redisson_unlock_latch:*");
        // 【迭代33】rr 限流键族：{} hash-tag 包裹逃逸 runId 前缀 SCAN，
        // 且无 TTL 永不过期（根因详见类注释）。设施级登记覆盖任何
        // 测试类建的 rr 键，防未来新增限流测试遗漏登记；
        // '{' 在 Redis glob 里是普通字符，模式字面匹配键首花括号
        registerPattern("{gavel:test:*:rr:*");
        // 【迭代33 可选】一次性任务瞬态门闩：本会自消，登记只为把
        // 自然过期窗口内的残留也归零（UNLINK 不存在键返回 0，幂等无害）
        registerPattern("redisson__execute_task_once_latch:*");
    }

    /** 【迭代30】工具类禁实例化 */
    private ExternalResidualCleanup() {
    }

    /** 【迭代30】登记一个精确键名：JVM 退出时 UNLINK（幂等，重复登记只清一次） */
    public static void registerKey(String key) {
        EXIT_KEYS.add(key);
        ensureHook();
    }

    /** 【迭代30】登记一个 SCAN MATCH 模式：JVM 退出时渐进扫描 + UNLINK 批删 */
    public static void registerPattern(String pattern) {
        EXIT_PATTERNS.add(pattern);
        ensureHook();
    }

    /** 仅 external 模式注册退出钩子；本地内嵌随进程销毁，零操作 */
    private static void ensureHook() {
        if (!ExternalRedisGuard.isExternalMode()) {
            return;
        }
        if (HOOK_REGISTERED.compareAndSet(false, true)) {
            Runtime.getRuntime().addShutdownHook(
                    new Thread(ExternalResidualCleanup::cleanupAtExit, "external-residual-cleanup"));
        }
    }

    /**
     * 退出清理主逻辑：先 UNLINK 精确键，再逐模式 SCAN COUNT 500 + UNLINK
     * 批删（与 TestKeyCleanup 同款渐进纪律，严禁 KEYS/FLUSH）。坐标经
     * RedisCoordinates 解析——external 自动跟随云坐标 + 密码 + db15。
     */
    private static void cleanupAtExit() {
        try (RespClient client = new RespClient(RedisCoordinates.host(), RedisCoordinates.port(),
                RedisCoordinates.password(), RedisCoordinates.database())) {
            if (!EXIT_KEYS.isEmpty()) {
                List<String> args = new ArrayList<>();
                args.add("UNLINK");
                args.addAll(EXIT_KEYS);
                client.command(args.toArray(new String[0]));
            }
            for (String pattern : EXIT_PATTERNS) {
                String cursor = "0";
                do {
                    List<?> reply = (List<?>) client.command(
                            "SCAN", cursor, "MATCH", pattern, "COUNT", "500");
                    cursor = (String) reply.get(0);
                    List<?> keys = (List<?>) reply.get(1);
                    if (!keys.isEmpty()) {
                        List<String> args = new ArrayList<>();
                        args.add("UNLINK");
                        for (Object key : keys) {
                            args.add((String) key);
                        }
                        client.command(args.toArray(new String[0]));
                    }
                } while (!"0".equals(cursor));
            }
        } catch (Exception e) {
            // 退出阶段清理失败不干扰 JVM 退出：残留键多有 TTL 会自然过期，
            // 下一轮 TestKeyCleanup/本钩子仍会再清，静默记日志即可
            System.err.println("[external] 退出残留清理失败（不改变退出码）：" + e.getMessage());
        }
    }
}
```

机制骨架（第四章已详解，此处只点关键）：`EXIT_KEYS`（精确键名）+ `EXIT_PATTERNS`（SCAN 模式）两个 `LinkedHashSet` 幂等登记；static 块设施加载即登记三个模式（`redisson_unlock_latch:*` / `{gavel:test:*:rr:*` / `redisson__execute_task_once_latch:*`），不依赖测试类显式调用；`HOOK_REGISTERED` AtomicBoolean CAS 保证钩子只注册一次；**仅 external 模式注册**（本地内嵌随进程销毁、键空间天然归零）；`cleanupAtExit` 走裸 RespClient 独立 socket（不依赖可能正在关闭的 Spring 连接工厂），先 UNLINK 精确键、再逐模式 SCAN COUNT 500 + UNLINK 批删；**清理失败静默记 stderr、不改变 JVM 退出码**。其中 `{gavel:test:*:rr:*` 模式是迭代33 补的——rr 限流键族 `{}` hash-tag 逃逸 + 无 TTL 双重根因（第四章），设施级登记覆盖任何测试类建的 rr 键。

### 7.5 跑后残留直证与两项保留

第7轮跑后 db15 **不是字面 0，而是 1 个瞬态 latch 键**。这不是污染，是 hook 与 poller 竞态下的自然过期窗口残留。下面这份直证逐字给出：跑后即时快照、第5/6/7轮键族对照、latch 键活体 PTTL 观测、卫生六步、云侧与本地残留终审、隧道两 PID 事件：

```text
=== CLOUD V7 RESIDUE PROOF (sanitized excerpt) ===

================================================================================
【8】跑后 db15：**rr:*×10 缺口已闭合**；退出瞬时 1 键为 TTL 瞬态（非持久残留）
================================================================================
--- 跑后即时快照（logs/cloud-v7-post.log 原文，09:13:02，hook 退出后 ~1s）---
DB15_SIZE_AFTER_RUN=**1**
DB15_SCANNED_KEYS=1
DB15_KEY_PREFIXES={"redisson_unlock_latch:{gavel":1}
DB15_SAMPLE=["redisson_unlock_latch:{gavel:delay:poll:lock}:a492f43f48fa49adbda15c5f3e060c54"]
CONNECTED_CLIENTS_AFTER=1

--- 与第6轮对照（缺口 B 闭合确证）---
| 键族 | 第5轮 | 第6轮跑后 | 第7轮跑后 | 判定 |
|---|---|---|---|---|
| db15 总键数 | 142 | 12 | **1** | ↓99.3%（vs 第5轮） |
| redisson_unlock_latch:* | 129 | 0 | 1（瞬态） | 钩子生效 |
| gavel:bloom:* | 2 | 0 | **0** | ✅ |
| {gavel:test:<runId>:rr:*} | 10 | **10（真持久）** | **0** | ✅ **缺口 B 已闭合** |
| redisson__execute_task_once_latch:* | — | 1（瞬态） | **0** | ✅ |
→ **#33 的 registerPattern("{gavel:test:*:rr:*") 确证生效**：
  第6轮唯一真持久缺口（rr permits/value ×10，无 TTL，6 分钟后仍在）本轮**跑后即为 0**。
  `{}` hash-tag 逃逸根因已修（Redisson 给限流器名加花括号做集群槽位路由，
  实际键首字符是 '{'，gavel:test:<runId>:* 前缀 SCAN 扫不到；'{' 在 Redis glob
  里是普通字符，模式字面匹配键首花括号）。

--- 诚实标注：「退出即归零」在**退出瞬时**未字面达成（1 键），但**无需手工 UNLINK 自然归零** ---
时间线（**全程零 UNLINK / 零 FLUSH / 零 KEYS**）：
  09:13:00  build 结束（BUILD SUCCESS）
  09:13:02  POSTCHECK → db15=**1**（1 个 unlock_latch）
  09:14:41  POSTCHECK 复核 → db15=**1**（同键）
  09:17:35  TTL 探针 T0 → db15=**0**，SCAN_ROUNDS=1 SCANNED_KEYS=**0**
            （logs/cloud-v7-ttl-t0.log；**期间未执行任何 CLEANUP**——
              logs/ 下无 cloud-cleanup-v7.log，最后一次清理是第6轮 08:27:02）
  09:21:27  隧道重建后 T1 复核 → db15=**0**（logs/cloud-v7-ttl-t1.log）
  09:25:07  T2 复核 → db15=**0**（logs/cloud-v7-ttl-t2.log）
  09:25:17  CLEANUP 步 → **UNLINKED_TOTAL=0**（logs/cloud-cleanup-v7.log）
            ← **决定性证据：db15 归零完全不需要手工 UNLINK**
→ 结论：**rr:* 由钩子清（跑后即 0）；余 1 个 latch 键自带 TTL 自然过期**。
  「退出即归零」的**实质要求（无需手工 UNLINK）达成**；
  **字面「退出瞬时=0」未达成**（hook 与 poller 竞态，见【9】），如实标注不美化。

================================================================================
【9】latch 键 TTL **直证**（补第6轮「未采逐键 TTL、标注为推断」缺口）
================================================================================
第6轮 §12.4 曾把 once_latch / poll:lock 的消失标注为「**推断** TTL 到期（未采直证）」。
本轮补做**活体 PTTL 观测**，把推断升级为**直证**。

--- 方法（只读，无写入）---
tmp/latch-watch-v7.js：SELECT 15 → 每 2s SCAN MATCH redisson_unlock_latch:* COUNT 1000
  → 逐键 PTTL，记录首见/末见 PTTL 与采样数；同时定向跑一个含 @Scheduled poller 的
  Spring 测试类以产生 latch 键。**全程只读**（SCAN/PTTL/DBSIZE/INFO），无 UNLINK。
 补充探测口径与第7轮全量**完全一致**（无 env timeout override / 无 failure.ignore /
 无 gate），见 logs/cloud-v7-ttlprobe-env.log。

--- 直证结果（logs/cloud-v7-latch-watch.log 原文节选）---
NEW key=redisson_unlock_latch:{gavel:delay:poll:lock}:7019b62fe10eba8a0ac2eded0cc3014d atSec=42.7 PTTL_MS=**122389** VERDICT=TRANSIENT_TTL_BEARING
NEW key=redisson_unlock_latch:{gavel:delay:poll:lock}:548fe58b492576efc6d271e66164058e atSec=42.7 PTTL_MS=**126629** VERDICT=TRANSIENT_TTL_BEARING
NEW key=redisson_unlock_latch:{gavel:delay:poll:lock}:c0e300b2adb90e5629c438b4eb6d9a2e atSec=45.1 PTTL_MS=**127118** VERDICT=TRANSIENT_TTL_BEARING
NEW key=redisson_unlock_latch:{gavel:delay:poll:lock}:3f2d5d1e697fce0efef024852af6f181 atSec=45.1 PTTL_MS=**122479** VERDICT=TRANSIENT_TTL_BEARING
NEW key=redisson_unlock_latch:{gavel:test:59ffe876-77ec-4852-98df-ec346536ef9a:scheduled:poll:lock}:4979ed27a1bf9222320fcb08348c816c atSec=45.1 PTTL_MS=**125352** VERDICT=TRANSIENT_TTL_BEARING
NEW key=redisson_unlock_latch:{gavel:delay:poll:lock}:01d4412aca805fc17bc4a42878b188fe atSec=47.6 PTTL_MS=**124515** VERDICT=TRANSIENT_TTL_BEARING
--- SUMMARY（PTTL 单调衰减，168s 观测窗）---
SEEN …7019b62f… firstAtSec=42.7 firstPTTL_MS=122389 lastAtSec=162.6 lastPTTL_MS=**2310** samples=43
SEEN …548fe58b… firstAtSec=42.7 firstPTTL_MS=126629 lastAtSec=168.2 lastPTTL_MS=**999**  samples=45
SEEN …c0e300b2… firstAtSec=45.1 firstPTTL_MS=127118 lastAtSec=168.2 lastPTTL_MS=**4013** samples=44
SEEN …3f2d5d1e… firstAtSec=45.1 firstPTTL_MS=122479 lastAtSec=165.4 lastPTTL_MS=**2040** samples=43
SEEN …4979ed27… firstAtSec=45.1 firstPTTL_MS=125352 lastAtSec=168.2 lastPTTL_MS=**2237** samples=44
SEEN …01d4412a… firstAtSec=47.6 firstPTTL_MS=124515 lastAtSec=168.2 lastPTTL_MS=**4150** samples=43
DISTINCT_LATCH_KEYS_SEEN=6
DB15_DBSIZE_FINAL=2（观测窗结束时仍在衰减）
EXPIRED_KEYS_TOTAL=**4136**（PRECHECK 3680 → **+456 自然过期**；evicted_keys=0 排除驱逐）
→ 09:25:07 T2 复核 db15=**0**（自然归零，零 UNLINK）

**直证结论**：`redisson_unlock_latch:*` 键**自带 TTL ≈ 120–127 秒**（Redisson 解锁通知
latch 的存活期），PTTL 单调递减至 0 后由 Redis **主动过期**回收。
→ 第7轮跑后那 1 个 latch 键**必为瞬态**，**非持久残留**；
→ 第6轮 §12.4 的「推断 TTL 到期」**现升级为直证**（同族键、同机制）。
→ 与 rr:* 形成**鲜明对照**：rr permits/value **PTTL=-1（无 TTL）**故第6轮 6 分钟后仍在，
  属真持久缺口；latch **PTTL>0** 故自消。这正是 #33 只须补 rr 模式的原因。

--- 附带发现（测试侧・低优先・非阻塞）：hook 与 poller 存在竞态 ---
本次定向观测中，6 个 latch 键在 JVM 退出（atSec≈48）后**仍存活至 168s**，
说明 `external-residual-cleanup` shutdown hook 的 SCAN/UNLINK **早于** poller
最后一轮 tryLock 建键（Spring context-close hook 与本 hook 的执行顺序不确定，
@Scheduled(fixedDelay=1000) pollScheduled 每秒 tryLock(0,10s) 会新建解锁通知 latch）。
→ 与第7轮全量跑后残留 1 键**同一机理**（第6轮残留 12 键中亦含此族）。
**影响评估：无持久污染**（latch 自带 ~120s TTL，最迟 2 分钟内自然归零，已直证）。
**可选加固（交 Coding 裁定，Verify 零改）**：hook 内对 latch 族做「SCAN→UNLINK→
短延时复扫」二次收敛，或把 hook 注册为 Spring context-close 之后的有序阶段。
**不阻塞本轮全绿结论**。

================================================================================
【11】卫生终态与任意时段稳定性
================================================================================
--- 卫生六步（logs/cloud-cleanup-v7.log 原文，09:25:16→09:25:20）---
=== STEP POSTCHECK 09:25:16 ===
DB15_SIZE_AFTER_RUN=0 ✓｜DB15_SCANNED_KEYS=0 ✓｜DB15_KEY_PREFIXES={} ✓｜DB15_SAMPLE=[] ✓
CONNECTED_CLIENTS_AFTER=1 ✓
=== STEP CLEANUP 09:25:17 ===
SCAN_ROUNDS=1｜**UNLINKED_TOTAL=0** ✓｜DB15_SIZE_AFTER_CLEANUP=0 ✓
=== STEP FUNC 09:25:17 ===
FUNCTION_LIST_COUNT=1（gavel_lib：gavel_get[no-writes] / gavel_add）｜DB0_SIZE_AFTER=0 ✓
=== STEP FUNCDEL 09:25:18 ===
FUNCTION_BEFORE_COUNT=1｜**FUNCTION_DELETE_gavel_lib="OK"**｜FUNCTION_LIST_COUNT_AFTER=**0** ✓
=== STEP FUNC 09:25:19 ===
FUNCTION_LIST_COUNT=**0** ✓｜FUNCTION_LIST_RAW=**[]** ✓｜DB0_SIZE_AFTER=**0** ✓
=== STEP POSTCHECK 09:25:19 ===
DB15_SIZE_AFTER_RUN=**0** ✓｜DB15_SCANNED_KEYS=**0** ✓｜DB15_KEY_PREFIXES=**{}** ✓
DB15_SAMPLE=**[]** ✓｜CONNECTED_CLIENTS_AFTER=**1** ✓
=== DONE 09:25:20 ===
→ **db15=0 / FUNCTION LIST=0 / db0=0 / clients 回到基线 1**，用户第4项要求达成。
→ 全程仅 **SCAN + UNLINK + FUNCTION DELETE**；**无 FLUSHDB/FLUSHALL/KEYS/FUNCTION FLUSH**。
→ **UNLINKED_TOTAL=0** 是本轮与第6轮（UNLINKED_TOTAL=10）的**关键差别**：
  第6轮须手工清 10 个 rr 键，本轮**零手工清键**即达 db15=0。

--- 任意时段稳定性（诚实标注，不夸大）---
本轮**未设 gate**，09:03:41 起跑，落在历史风险窗 **06:15–07:05 之外**（自然时段，
 非刻意错峰）。**「窗内无条件稳定」本时段仍无法直接验证**——须用户指定
 窗内时段再跑一轮方可直证，Verify 不自行安排错峰、不臆断窗内结果。
**可确证的时段无关性（强证据）**：
 ① 本轮 WAN **max 尖峰 1041ms / 跨度 941ms**，较第6轮（552/447）**劣化一倍以上**，
   仍 512 全绿 → 30s 预算固化对链路劣化有充足裕度，**不再依赖「干净时段」**。
 ② #30 三项测量学加固（动态容差/单游标/endGate）在更劣 WAN 下**再次全绿**（【7】）。
 ③ 第6轮唯一失败根因（HammerFall 5s 固定预算）已由 #33 **设施级固化**消除，
   覆盖 95 个具体 Spring 测试子类（含 HammerFall），**非逐类打补丁** →
   同类 flaky 的**结构性根因已除**，而非本轮偶然通过。
**结论措辞建议**：可写「**无条件默认配置下云侧 512 全绿，且在 WAN 显著劣化
 （max 1041ms/跨度 941ms）下仍全绿**」；**不可写「任意时段（含风险窗内）已验证稳定」**。

--- ① 云侧残留终审（关隧道前，logs/cloud-final-audit-v7.log，09:25:40→09:25:42）---
CLOUD-FINAL-RESIDUE-AUDIT-V7 at=2026-12-14T09:25:40.5786679+08:00
DB15_SIZE_AFTER_RUN=**0** ✓｜DB15_SCANNED_KEYS=**0** ✓｜DB15_KEY_PREFIXES=**{}** ✓
DB15_SAMPLE=**[]** ✓｜CONNECTED_CLIENTS_AFTER=**1** ✓
FUNCTION_LIST_COUNT=**0** ✓｜FUNCTION_LIST_RAW=**[]** ✓｜DB0_SIZE_AFTER=**0** ✓
--- END at=2026-12-14T09:25:42.3350225+08:00
→ **云侧残留 = 0**（db15 / db0 / FUNCTION 库全空，连接数回基线 1）。

--- ② 关隧道 + 本地残留终审（tmp/teardown-audit-v7.ps1 -Kill → logs/teardown-v7.log，09:25:49）---
TEARDOWN-AUDIT-V7 at=2026-12-14T09:25:49.1839135+08:00
TUNNEL_PID_FROM_FILE=**3952**｜**TUNNEL_STOPPED=3952** ✓
**NO-LISTENER-16379** ✓
PROC node=**0** ✓｜PROC redis-server=**0** ✓｜PROC ssh=**0** ✓｜PROC mvn=**0** ✓
PROC java=1 PIDS=17904（既有无关进程，非本轮产物，沿用前轮基线不动）
**LEFTOVER_WRAPPER_PROCS=0** ✓（正则已覆盖 run-unconditional / run-ttl-evidence /
  latch-watch / redis-probe / redis-ttl / tunnel-ssh2 / cloud-cleanup；并排除脚本自身 PID）
**EMBEDDED_TEMP_DIRS=0** ✓（gavel-auction 与 %TEMP% 下 redis|gavel|embedded 目录均 0）
--- END SNAPSHOT ---
 注：第7轮隧道**两个 PID**——13640（09:03:12 起，承载权威全量跑，09:18–09:19 间
   被对端 ECONNRESET 自然断开，已消失）；3952（09:21:05 重建，承载 TTL 直证与卫生
   闭环，09:25:49 由 -Kill 主动停止）。**两者均已终止，16379 无监听**。
```

读这份直证抓四个结论：

1. **rr:\*×10 缺口已闭合**：第6轮唯一真持久缺口（rr permits/value ×10，无 TTL，6 分钟后仍在）本轮**跑后即为 0**——迭代33 的 `registerPattern("{gavel:test:*:rr:*")` 确证生效。`{}` hash-tag 逃逸根因已修（`{` 在 Redis glob 里是普通字符，模式字面匹配键首花括号）。
2. **latch 键 TTL 活体直证**（补第6轮「推断」缺口）：6 个键 PTTL 122389–127118ms（≈120–127s）单调衰减至 999–4150ms，`expired_keys` 3680→4136（+456 自然过期）、`evicted_keys=0`（排除驱逐）→ **瞬态 TTL-bearing 实测确证，非持久残留**。与 rr 的 `PTTL=-1`（无 TTL）形成鲜明对照——这正是迭代33 只须补 rr 模式、latch 靠自然过期的原因。
3. **hook 与 poller 竞态**（附带发现，测试侧、低优先、非阻塞）：6 个 latch 键在 JVM 退出后仍存活至 168s，说明 shutdown hook 的 SCAN/UNLINK **早于** poller 最后一轮 tryLock 建键（Spring context-close hook 与本 hook 执行顺序不确定，`@Scheduled(fixedDelay=1000)` 每秒新建解锁通知 latch）。**无持久污染**（latch 自带 ~120s TTL，最迟 2 分钟自然归零，已直证）。可选加固：hook 内对 latch 族做「SCAN→UNLINK→短延时复扫」二次收敛，或注册为 context-close 之后的有序阶段。**不阻塞全绿结论**。
4. **卫生终态全空**：db15=0 / SCANNED=0 / PREFIXES={} / SAMPLE=[] / FUNCTION LIST=0（RAW=[]）/ db0=0 / clients 回基线 1。关隧道后本地终审：TUNNEL_STOPPED=3952 / NO-LISTENER-16379 / node=0 / redis-server=0 / ssh=0 / mvn=0 / java=1（既有无关进程，非本轮产物）/ LEFTOVER_WRAPPER_PROCS=0 / EMBEDDED_TEMP_DIRS=0。

**两项非阻塞保留如实披露（须随结论，不美化）**：

- **①「退出瞬时 db15=0」字面未达**——退出瞬时实测 1 个瞬态 latch 键。但时间线证明它**无需手工 UNLINK 自然归零**：09:13:02 POSTCHECK db15=1 → 09:14:41 复核仍 1（同键）→ 09:17:35 TTL 探针 T0 db15=0（期间未执行任何 CLEANUP）→ 09:21:27 T1 复核 0 → 09:25:07 T2 复核 0 → 09:25:17 CLEANUP 步 `UNLINKED_TOTAL=0`。**决定性证据：db15 归零完全不需要手工 UNLINK**。实质要求（无需手工清键）达成，字面「退出瞬时=0」未达成，如实标注。
- **②「风险窗内无条件稳定」本时段未直接验证**——第7轮未设 gate，09:03:41 起跑自然落在历史风险窗 06:15–07:05 **之外**（自然时段，非刻意错峰）。可确证的时段无关性强证据有三：本轮 WAN max 尖峰 1041ms / 跨度 941ms 较第6轮（552/447）劣化一倍以上仍 512 全绿；迭代30 三项测量学加固在更劣 WAN 下再次全绿；第6轮唯一失败根因（HammerFall 5s 固定预算）已由迭代33 **设施级固化**消除（覆盖 95 个具体子类，非逐类打补丁）。但**「窗内无条件稳定」须用户指定窗内时段再跑一轮方可直证**，不得宣称已确证。结论措辞：可写「无条件默认配置下云侧 512 全绿，且在 WAN 显著劣化下仍全绿」，不可写「任意时段（含风险窗内）已验证稳定」。

云实测的工程纪律合起来就是：**隧道不暴露公网 + db15 前缀隔离 + 危险命令全禁 + 退出钩子兜底 + 残留直证 + 保留如实**。第八章回答最后一个问题——这些测试到底有没有效、本地跑算不算数。

## 八、★正确性保障与本地运行有效性：六层兜底证据链

第五章走完了从 407 个 error 到双端全绿的修复链，第七章给出了云侧工程纪律。本章回答最后两个问题——**代码正确性到底怎么证明？测试在本地跑算不算数？**对话放在最前，然后把六层兜底证据链逐层摆开，每层都有逐字锚点。

### 8.1 对话：正确性怎么证明、本地跑算不算数

> **问**：测试这么多，怎么证明代码真的正确，而不是「测试写成了能过的样子」？
> **答**：单看一句「全绿」确实不够。本工程的正确性是一条**六层兜底证据链**：① 真实测试全绿（本地 512/0/0/37 + 云无条件 512/0/0/0）；② JaCoCo 覆盖率门禁（LINE ≥ 0.80，拦住「没测到的代码」）；③ 真启动冒烟（fat jar `java -jar` 四探针打主链路）；④ 动态接线核验（W1–W8 钉死「容器真接到内嵌实例、拦截器真织入、监听器真注册」）；⑤ 缺陷闭环（每个缺陷根因→修复→复跑确证→跨轮对照）；⑥ 交付前 CodeReview 合并终审（业务逻辑零改动 + 改后复跑保绿）。断言钉的是**契约**不是实现细节，覆盖率拦「没测」，冒烟拦「装配破」，接线拦「假成功」，闭环拦「修了没验」，终审拦「改了不该改的」——六层各拦一种「看起来对」。
>
> **问**：项目、JVM、测试进程都在本地 Windows 上跑，这影响测试有效性吗？云上才是「真实环境」吧？
> **答**：不影响。**测试本就是 JVM 加载同一份生产代码运行**——单元、集成、冒烟皆然，本地运行是测试的标准形态，不是妥协。真正受控的变量是 **Redis 版本与部署形态**（default 轮内嵌 5.0.14.1 / external 轮云 8.2.13），不是「本地 vs 云」本身：两轮共用同一套测试代码、同一份生产代码、同一个本地 H2。而且不存在「只在本地」的证据——同一套测试在 external 轮经 SSH 隧道对真实云 Redis 实测过，37 个守卫全放行真跑。本地环境的 quirks（GBK 编码、health 503）已逐一识别并处理，不污染结果（8.7 展开）。
>
> **问**：那本地全绿，云上是不是也一定全绿？
> **答**：**不是，这正是本地盲区**。云首跑 25 个失败（第五章），大头是 WAN 延迟——本地内嵌亚毫秒往返，RTT 探针测得 [0,0]，所有自适应公式退化为固定 floor，本地绿**不能预测**云 WAN 超时行为。所以「本地运行有效」与「云实测不可省」不矛盾：有效性来自同一份代码 + 受控变量，完备性来自两轮覆盖矩阵（8.7 如实披露）。

### 8.2 六层兜底总览

| 层 | 拦什么 | 证据锚点 |
|---|---|---|
| ① 真实测试全绿 | 功能语义错误 | 本地 run5 512/0/0/37；云第7轮无条件 512/0/0/0（8.3 逐字） |
| ② JaCoCo 覆盖率门禁 | 没测到的代码 | BUNDLE LINE ≥ 0.80；本地 0.8172 / 云 0.940184 双口径（8.3） |
| ③ 真启动冒烟 | 打包/装配/契约破坏 | fat jar 四探针 login→detail→bid→rank（8.4 逐字） |
| ④ 动态接线核验 | 假成功：没接线/没织入/没注册 | W1–W8 全 PASS + RESIDUAL=0（8.5 逐字） |
| ⑤ 缺陷闭环 | 修了没验 | run1→云第7轮全链（8.6，详链见第五章） |
| ⑥ CodeReview 终审 | 改了不该改的 | 生产零改三重机械佐证（8.6） |

六层不是并列的装饰，而是**递进收窄**：测试全绿只证明「断言过了」，覆盖率证明「断言真的跑过大部分代码」，冒烟证明「打包后的产物真的能启动」，接线证明「运行时的坐标与契约是事实」，闭环证明「每个红都被真正消除」，终审证明「消除的过程没有夹带」。

### 8.3 层①②：真实测试全绿 + JaCoCo 双口径

本地权威基线（run5，第五章）：**115 类 / 512 tests / 475 绿 / 0 failure / 0 error / 37 skipped**，JaCoCo LINE covered 2754 / missed 616 = **0.8172** ≥ 0.80 门禁 PASS。云权威基线（第7轮，无条件口径）：**512 / 0 / 0 / 0**，37 守卫全放行真跑，JaCoCo LINE **0.940184**。下面逐字节选给出四部分：四硬约束自证、权威计数与零失败独立核验、JaCoCo 双源诚实标注、37 守卫云矩阵对账（脱敏节选：工作区路径占位、口令占位、内部日志文件名保留）：

```text
=== CLOUD V7 UNCONDITIONAL RUN PROOF (sanitized excerpt) ===

================================================================================
【1】无条件口径四项硬约束自证（logs/cloud-v7-envproof.log 原文，09:03:34）
================================================================================
V7-ENV-PROOF at=2026-12-14T09:03:34.9908049+08:00
SPRING_DATA_REDIS_TIMEOUT_PRESENT=False
JAVA_TOOL_OPTIONS_PRESENT=False
ANY_TIMEOUT_ENV_NAMES=
MAVEN_OPTS=-Dfile.encoding=UTF-8
REDIS_HOST=127.0.0.1 REDIS_PORT=16379 REDIS_DATABASE=15
REDIS_PASSWORD_SET=True LEN=6 VALUE=<REDIS_DEMO_PASS>
SPRING_PROFILES_ACTIVE=external
JAVA_HOME=D:\software\jdk21
MVN_ARGS=-B -ntp verify -Dspring.profiles.active=external
FAILURE_IGNORE_FLAG=ABSENT
OFFPEAK_GATE=NONE (immediate start, any wall-clock time)

→ 四项硬约束**全部达成**：
  ① 默认配置：src/main/resources/*.yml 与 pom.xml **零改**（见【12】源码审计）；
     timeout 沿用 yml 原值 5s，30s 预算来自 **测试侧基类注解**（非运行时覆盖）。
  ② 无 env timeout override：显式 Remove-Item 三个 timeout 相关 env，
     ANY_TIMEOUT_ENV_NAMES= 空。
  ③ 无 failure.ignore：FAILURE_IGNORE_FLAG=ABSENT，MVN_ARGS 中无该 flag。
  ④ 无错峰 gate：OFFPEAK_GATE=NONE，09:03:41 就绪即起跑。
  env 仅连接坐标（HOST/PORT/DATABASE/PASSWORD/PROFILES_ACTIVE）+ JDK21/UTF-8。

================================================================================
【3】权威计数与 BUILD（logs/cloud-external-verify-v7.log，1351 行）
================================================================================
--- 版本横幅（L32，逐字原文）---
[external] 云 Redis 实测版本 redis_version=8.2.13 @ 127.0.0.1:16379（平台 Linux 6.8.0-147-generic x86_64）

--- 聚合（L1322–1324）---
[INFO] Results:
[INFO] Tests run: 512, Failures: 0, Errors: 0, Skipped: 0

--- 抵达 verify 阶段（L1333–1345）---
[INFO] --- failsafe:3.5.6:integration-test (default) @ gavel-auction ---
[INFO] --- failsafe:3.5.6:verify (default) @ gavel-auction ---
[INFO] No tests to run.
[INFO] --- jacoco:0.8.13:report (report) @ gavel-auction ---
[INFO] Loading execution data file <WORKSPACE>\target\jacoco.exec
[INFO] Analyzed bundle 'gavel-auction' with 155 classes
[INFO] --- jacoco:0.8.13:check (coverage-gate) @ gavel-auction ---
[INFO] Loading execution data file <WORKSPACE>\target\jacoco.exec
[INFO] Analyzed bundle 'gavel-auction' with 155 classes
[INFO] All coverage checks have been met.

--- BUILD（L1347–1350）---
[INFO] BUILD SUCCESS
[INFO] Total time:  09:17 min
[INFO] Finished at: 2026-12-14T09:13:00+08:00

--- 零失败独立核验（全日志正则扫描）---
 pattern = '<<< FAILURE|<<< ERROR|Failures: [1-9]|Errors: [1-9]|Skipped: [1-9]'
 MATCH_COUNT = **0**
 → 无 failure.ignore 前提下「零失败」为**真零失败**，非被掩盖。
 → 与第6轮对照：第6轮 3 Errors 全在 HammerFallServiceTest；本轮该类全绿（见【5】）。

--- 时间线（logs/cloud-v7-exitcode.txt 原文）---
V7-START=2026-12-14T09:03:35.1920524+08:00
FULL-START=2026-12-14T09:03:41.0304449+08:00
FULL-END=2026-12-14T09:13:01.0296388+08:00
DURATION-SEC=560
PROC_EXITCODE=
V7-DONE=2026-12-14T09:13:02.7868832+08:00
 注：PROC_EXITCODE 为空属 Start-Process 已知 quirk（第4–6轮同样），
     **以日志 BUILD SUCCESS 为权威**，不臆造退出码。
     DURATION-SEC=560 为脚本墙钟；Maven 自报 Total time 09:17 min（557s）。

================================================================================
【4】JaCoCo 云值：**首次无条件真评估**（LINE=0.940184 ≥ 0.80 → 门禁 PASS）
================================================================================
**这是无条件口径下 JaCoCo 首次真正被评估**（第1–4轮止于 test、第6轮止于 test，
  均仅 prepare-agent；第5轮虽真出 0.940184 但依赖 env30s + 窗外 + failure.ignore）。
  本轮四前提全去除且 0 失败 → build 自然抵达 verify → report + check 均执行。

--- 源1：target/site/jacoco/jacoco.csv（13052 bytes，per-class 聚合，155 类）---
CLASSES=155
LINE        missed=202  covered=3175  total=3377  COVEREDRATIO=**0.940184**
INSTRUCTION coveredratio=0.952145
BRANCH      coveredratio=0.751904
METHOD      missed=36   covered=1014  ratio=0.965714

--- 源2：target/site/jacoco/index.html <tfoot>（per-source-file 去重）---
Total | 753 of 15,735 (95%) | 228 of 919 (75%) | Cxty 257/1,512
      | Lines missed 202 / **3,375** | Methods 36/1,050 | Classes 0/155
footer: Created with **JaCoCo 0.8.13.202504020838**

--- 双源差异诚实标注 ---
CSV total=3377 vs HTML Lines=3,375（**差 2 行**）：CSV 按 class 聚合、HTML 按
source file 去重，同一行被多个内部类/lambda 共享时计数口径不同。
**两源均 ≥ 0.80**（3175/3377=0.940184；3173/3375=0.940148），门禁结论一致。
门禁实际判定以 CSV 口径（jacoco:check 读 exec + class 文件）为准 = **0.940184**。

--- 与第5轮（带前提口径）对照 ---
第5轮 LINE=0.940184（202/3175/3377，155 classes）
第7轮 LINE=0.940184（202/3175/3377，155 classes）
→ **逐位相同**。同一套测试真跑、同一份生产代码（零改），覆盖率理应一致；
  这也反证第5轮 failure.ignore **未掩盖任何失败**（否则覆盖率会因少跑而不同）。
**但口径必须区分**：第5轮值带三前提，第7轮值为**无条件口径**，文章引用以第7轮为准。
本地 run5 LINE=0.8172（37 守卫 SKIP 未实跑）→ 云值更高，因云 8.2.13 守卫真跑。

================================================================================
【6】37 守卫云矩阵：无条件口径 **37/37 全绿（0 skip）**
================================================================================
编号沿用 cloud-evidence-gap-list.md §三（A13/B12/C12=37）。
**全量 Skipped=0** → 37 守卫全部放行且真实执行（本地内嵌 5.0.14.1 下这 37 为 SKIP）。
守卫承载 **17 类 / 69 tests**，逐类第7轮实测（logs/cloud-v7-results.txt，129 行）：

| 承载类 | tests | F | E | skip | 耗时 | 承载守卫# |
|---|---|---|---|---|---|---|
| BidServiceTest | 14 | 0 | 0 | 0 | 21.48 s | #1 |
| VenueControllerTest | 3 | 0 | 0 | 0 | 3.793 s | #2 |
| LuaFunctionsDemoTest | 2 | 0 | 0 | 0 | 2.435 s | #36,#37 |
| Redis60DemoTest | 2 | 0 | 0 | 0 | 2.276 s | #3,#4 |
| Redis62DemoTest | 6 | 0 | 0 | 0 | 4.107 s | #5–#10 |
| Redis70DemoTest | 5 | 0 | 0 | 0 | 2.962 s | #11–#15 |
| Redis74DemoTest | 2 | 0 | 0 | 0 | 2.372 s | #16,#17 |
| Redis80DemoTest | 3 | 0 | 0 | 0 | 2.243 s | #18–#20 |
| Redis82DemoTest | 2 | 0 | 0 | 0 | 2.568 s | #21,#22 |
| RMapCacheDemoTest | 3 | 0 | 0 | 0 | 6.585 s | #23 |
| ShardedPubSubDemoTest | 2 | 0 | 0 | 0 | 1.142 s | #24,#25 |
| VectorSetDemoTest | 2 | 0 | 0 | 0 | 2.154 s | #26,#27 |
| DealStreamServiceTest | 4 | 0 | 0 | 0 | 4.765 s | #28,#29 |
| ReliableListQueueTest | 5 | 0 | 0 | 0 | 6.145 s | #30–#32 |
| TagServiceTest | 6 | 0 | 0 | 0 | 5.310 s | #33,#34 |
| VenueServiceTest | 4 | 0 | 0 | 0 | 4.236 s | #35 |
| VersionGuardTest（守卫设施） | 4 | 0 | 0 | 0 | 1.235 s | —（设施非守卫） |

守卫数对账：1+1+2+2+6+5+2+3+2+1+2+2+2+3+2+1 = **37 ✓**
tests 对账：14+3+2+2+6+5+2+3+2+3+2+2+4+5+6+4+4 = **69 ✓**
版本分布：6.0×2（#3,#4）｜6.2×14（#1,#2,#5–#10,#28,#30–#33,#35）｜
          7.0×10（#11–#15,#24,#25,#34,#36,#37）｜7.4×3（#16,#17,#23）｜
          8.0×5（#18–#20,#26,#27）｜8.2×3（#21,#22,#29）= **37 ✓**
判定分布：A=13｜B=12｜C=12 = **37 ✓**（§三 line 74 原对账，本轮全部真跑绿）
模块归属：M2×1｜M3×34｜M6×2 = **37 ✓**

**跨轮稳定性**：#4 Redis60DemoTest.scanByType（第2/3轮曾败）本轮 2/0/0/0；
#25 ShardedPubSub（首跑曾败）2/0/0/0；#36 LuaFunctions（首跑曾 ERROR）2/0/0/0。
→ 37 守卫在**无条件口径**下连续第6、第7轮两次独立确证 37/37 全绿。
```

读这份证据抓五个要点：

1. **四硬约束是「无条件」的前提**：src/pom/yml 零改（timeout 沿用 yml 原值 5s，30s 预算来自**测试侧基类注解**而非外部 env 覆盖——第五章的口径区别）、无 timeout env（ANY_TIMEOUT_ENV_NAMES 空）、无 failure.ignore（ABSENT）、无错峰 gate（NONE，就绪即起跑）。env 仅剩连接坐标 + JDK21/UTF-8。
2. **零失败是「真零」**：全日志正则扫描 `<<< FAILURE|<<< ERROR|Failures: [1-9]|Errors: [1-9]|Skipped: [1-9]` 命中 0——无 failure.ignore 前提下，「零失败」不可能被掩盖。PROC_EXITCODE 为空属 Start-Process 已知 quirk，**以日志 BUILD SUCCESS 为权威**，不臆造退出码。Failsafe 段「No tests to run」也不是异常——本工程测试全部以 \*Test 命名由 Surefire 承载，Failsafe 走流程抵达 verify 汇总（机制见第二章与 23 篇）。
3. **JaCoCo 双口径不得混用**：0.8172 是本地 37 守卫 SKIP 未实跑的值，0.940184 是云守卫真跑的值——差异来自**覆盖面**（云多跑了 37 个守卫测试所覆盖的代码），不是代码质量变化。这是无条件口径下 JaCoCo **首次真评估**：第1–4轮与第6轮止于 test 阶段（仅 prepare-agent 插桩，report/check 绑定在 verify 未执行），第5轮虽出 0.940184 但带三前提。第7轮零失败 → build 自然抵达 verify → report + check 均真执行。
4. **双源差异诚实标注**：CSV total 3377 行 vs HTML tfoot 3375 行差 2——CSV 按 class 聚合、HTML 按 source file 去重，同一行被多个内部类/lambda 共享时计数口径不同。两源均 ≥ 0.80，门禁实际以 CSV 口径（jacoco:check 读 exec + class 文件）= 0.940184。**第5轮与第7轮逐位相同**（202/3175/3377，155 classes）——同一套测试真跑、同一份生产代码零改，覆盖率理应一致；这也反证第5轮 failure.ignore 未掩盖任何失败（否则覆盖率会因少跑而不同）。但口径必须区分：引用以第7轮无条件值为权威。
5. **37 守卫云矩阵多重对账**：17 类 / 69 tests，守卫数 37 ✓、tests 数 69 ✓、版本分布 6.0×2 + 6.2×14 + 7.0×10 + 7.4×3 + 8.0×5 + 8.2×3 = 37 ✓、判定分布 A13 + B12 + C12 = 37 ✓，模块归属 M2×1 + M3×34 + M6×2 = 37 ✓ 亦吻合。跨轮稳定性：#4 scanByType（第2/3轮曾败）、#25 ShardedPubSub（首跑曾败）、#36 LuaFunctions（首跑曾 ERROR）本轮全绿——37 守卫在无条件口径下**连续第6、第7轮两次独立确证**。记住第五章的认知：**守卫放行 ≠ 测试通过**，放行只是「版本门槛满足、真跑了」，真跑全绿才是结论。

### 8.4 层③：真启动冒烟——fat jar 四探针

`mvn verify` 的测试跑在 Surefire fork JVM + Spring 测试上下文里，**不等于「打包后的产物真的能启动」**。Boot repackage 的 fat jar、真实 main 方法启动、真实 HTTP 端口监听——这条装配链的完整性只有 `java -jar` 真启动才验得到，这就是冒烟层的不可替代性（第一章三层金字塔）。

冒烟不是裸跑，而是嵌在**三步流水线**里：verify（编译+测试+门禁+打包）→ smoke（提取内嵌 redis-server、启动 jar、四探针）→ cleanup（停应用、停 Redis、删临时目录）。任何一步失败流水线即中止——第五章 run2 的教训在这里成为纪律：**verify 失败时 fat jar 是陈旧的，冒烟绝不能用陈旧 jar 冒充**，流水线正确停在 surefire。三步控制台逐字（run5）：

```text
[1/3] mvn verify (compile, unit tests, integration tests, coverage gate, package)
  verify PASSED, fat jar present
[2/3] smoke: extract embedded redis-server, start jar, probe core APIs
  embedded redis UP on 127.0.0.1:59697
  app serving HTTP (health code=503); aggregate not UP - proceeding to API probes
        (known Windows embedded-redis quirk: RedisReactiveHealthIndicator cannot parse INFO -> redis component DOWN; app itself is functional)
  [1/4] login 200, token acquired
  [2/4] lot detail 200, id/title/randomCode OK, currentPrice=8000.00
  [3/4] bid 200, amount=9000.00 accepted
  [4/4] rank 200, bidder_a present
SMOKE RESULT: all 4 API checks passed
[3/3] cleanup: stop app, stop redis, remove temp
  app process stopped
  redis process stopped
  temp dir removed
PIPELINE PASSED
```

四探针打主链路 login→detail→bid→rank，HTTP body 逐字（run5，fat jar 61,509,192 字节，内嵌 redis-server 随机端口 59697）：

```text
[GET /actuator/health] HTTP=503 BODY={"status":"DOWN"}
[POST /api/auth/login] HTTP=200 BODY={"code":200,"message":"ok","data":{"token":"35435dc8-4493-486d-892d-2ad911e0c9a2","userId":1,"nickname":"竞买人甲"}}
[GET /api/lots/1] HTTP=200 BODY={"code":200,"message":"ok","data":{"id":1,"sessionId":1,"categoryId":1,"title":"青釉缠枝莲纹瓶","description":"仿宋青釉，釉色温润，缠枝莲纹刻花，高 28 厘米","startPrice":8000.00,"currentPrice":8000.00,"status":"ON_VIEW","randomCode":null,"createdAt":"2026-12-14T03:57:06.147734","updatedAt":"2026-12-14T03:57:06.147734"}}
[POST /api/lots/1/bids] HTTP=200 BODY={"code":200,"message":"ok","data":{"bidId":1,"lotId":1,"userId":1,"amount":9000.00,"at":1797191833597}}
[GET /api/lots/1/rank] HTTP=200 BODY={"code":200,"message":"ok","data":[{"userId":1,"username":"bidder_a","amount":9000.0,"rank":1}]}
```

读点：① login 返回 token（UUID 演示值）与昵称「竞买人甲」（虚构演示人物）；② detail **无 token 也放行**（拦截器白名单），`randomCode:null`（冻结契约：详情响应不暴露随机码），currentPrice 8000.00；③ bid 金额 9000.00 = currentPrice + 1000（探针按固定加价出价）；④ rank bidder_a 在榜、amount 9000.0 干净小数（BigDecimal 无浮点尾巴，第一章横切契约），与出价金额逐位一致。

**health 503 是已知 Windows 环境 quirk，不是代码 bug**：流水线控制台明确标注——Windows 内嵌 redis-server 的 INFO 输出里 `executable` 字段是带反斜杠的 Windows 路径，健康指示器（RedisReactiveHealthIndicator）按 Properties 格式解析 INFO 文本时，反斜杠序列触发非法转义（`Malformed \uxxxx`），redis 健康分量被判 DOWN，聚合健康返回 503。但**应用本身完全可服务**——四探针全 200 全过就是铁证。识别口径：看业务探针是否活体，不看聚合健康单一指标；根因是 Windows 路径反斜杠这一环境特征，不是被测代码缺陷。

### 8.5 层④：动态接线 W1–W8——防「假成功」

测试全绿还有一种隐蔽的失败模式：**假绿**——容器没接到内嵌实例（连了别的 Redis）、拦截器没织入真实代理链、Pub/Sub 监听器没注册、延时队列有残留。断言自身发现不了这些，因为它们可能在错误的坐标上「恰好也过」。W1–W8 动态接线核验用 **HTTP 活体探针 + Redis 侧直查**把接线事实逐条钉死。逐字（run4 冒烟轮，内嵌端口 49757 / 应用端口 49760，均为随机——坐标由 Initializer 动态接线，第三章）：

```text
REDIS-UP port=49757
APP-START pid=9644 port=49760
[GET /actuator/health] HTTP=503 BODY={"status":"DOWN"}
READY healthHTTP=503 (503=known Windows embedded-redis INFO quirk, not a failure)
[POST /api/auth/login] HTTP=200 BODY={"code":200,"message":"ok","data":{"token":"a829d0e1-b270-4a48-b303-813951121c31","userId":1,"nickname":"竞买人甲"}}
PASS W1a login HTTP200+code200+token
PASS W1b Result shell exactly {code,message,data} got=[code,message,data]
[GET /api/lots/1] HTTP=200 BODY={"code":200,"message":"ok","data":{"id":1,"sessionId":1,"categoryId":1,"title":"青釉缠枝莲纹瓶","description":"仿宋青釉，釉色温润，缠枝莲纹刻花，高 28 厘米","startPrice":8000.00,"currentPrice":8000.00,"status":"ON_VIEW","randomCode":null,"createdAt":"2026-12-14T03:28:56.820054","updatedAt":"2026-12-14T03:28:56.820054"}}
PASS W2a no-token detail HTTP200+code200+id=1 (interceptor passes detail)
PASS W2b detail randomCode null or absent
PASS W2c currentPrice present =8000.00
PASS W2d detail Result shell 3 fields got=[code,message,data]
[GET /api/lots/1/rank] HTTP=200 BODY={"code":200,"message":"ok","data":[]}
PASS W3 no-token rank HTTP200+code200 (interceptor passes rank)
[POST /api/lots/1/bids] HTTP=200 BODY={"code":401,"message":"未登录或令牌缺失","data":null}
PASS W4a no-token bid HTTP status is 200 (platform contract: HTTP always 200)
PASS W4b no-token bid Result.code=401 got=401
PASS W4c 401 response data=null
[POST /api/lots/1/bids] HTTP=200 BODY={"code":200,"message":"ok","data":{"bidId":1,"lotId":1,"userId":1,"amount":9000.00,"at":1797190144491}}
PASS W5 token bid HTTP200+code200 amount=9000.00 (currentPrice+1000)
[GET /api/lots/1/rank] HTTP=200 BODY={"code":200,"message":"ok","data":[{"userId":1,"username":"bidder_a","amount":9000.0,"rank":1}]}
PASS W6a rank HTTP200+non-empty data
PASS W6b every rank element exactly {userId,username,amount,rank}
PASS W6c bidder_a present in rank
PASS W6d amount clean decimal (<=2dp, no FP tail) and equals bid amount
PASS W6e rank Result shell 3 fields got=[code,message,data]
W7raw ZCARD order=:0 ZCARD session=:0 LLEN redisson=:0
PASS W7 DELAY_QUEUE empty during smoke (order/session/redisson all 0)
W8raw PUBSUB CHANNELS=*4 | $57 | redisson_delay_queue_channel:{gavel:delay:order:redisson} | $18 | __keyevent@0__:del | $22 | __keyevent@0__:expired | $16 | gavel:pubsub:bid
PASS W8a channel gavel:pubsub:bid has live subscriber
CLEANUP: stop app, shutdown redis, remove temp
CLEANUP app-exited=True temp-removed=True residual-redis-server=0 java-processes-total=1 (pre-existing java not ours; our app pid tracked above)
RESIDUAL=0
```

八组核验读点（对应第一章 1.3 横切契约）：

| 组 | 钉死的事实 |
|---|---|
| W1a/W1b | 登录 HTTP 200 + code 200 + token；Result 壳**恰好** {code,message,data} 三字段，不多不少 |
| W2a–W2d | 无 token 详情放行（拦截器白名单）；randomCode 为 null 或缺失；currentPrice 在场；详情 Result 壳三字段 |
| W3 | 无 token 排行放行 |
| W4a–W4c | 无 token 出价 **HTTP 恒 200**（平台契约）+ Result.code=401 + data=null——业务错误走 code 不走 HTTP 状态码 |
| W5 | 带 token 出价成功，amount = currentPrice + 1000 |
| W6a–W6e | 排行非空；每元素**恰好** {userId,username,amount,rank} 四字段；bidder_a 在榜；amount ≤2 位小数无浮点尾巴且等于出价金额；排行 Result 壳三字段 |
| W7 | 三条延时队列（order/session/Redisson）ZCARD/LLEN 冒烟期全 0——冒烟不触发延时任务，队列应为空，非空即残留或错接 |
| W8a | PUBSUB CHANNELS 直查四通道：`gavel:pubsub:bid` **有活订阅者**（监听器真注册）、`__keyevent@0__:del`/`__keyevent@0__:expired`（键空间通知真开启）、Redisson 延时队列通道在场 |

结尾 `RESIDUAL=0`：应用已退出、临时目录已删、残留 redis-server=0（java-processes-total=1 为既有无关进程，非本轮产物——诚实计数口径）。W 组与冒烟四探针的分工：**四探针打主链路活体，W 组钉横切契约与接线事实**，合起来才是「打包后的产物不仅能跑，而且跑得对」。

### 8.6 层⑤⑥：缺陷闭环 + CodeReview 终审

**缺陷闭环**的纪律：每个缺陷必须走完「根因定位 → 最小修复 → 复跑确证 → 跨轮对照」四步，缺一步不算闭环。全链详录见第五章，这里只提模式：

- run1 bean 名冲突 407 error → 根因 = 两个 demo 类同简单名默认 bean 名相撞 → 迭代19 显式 bean 名 → run2 冲突消除（但露出下一层 H2 污染——**修一层露一层**，正是 fail-fast 的价值）。
- run2 共享 H2 跨类污染 2 fail → 根因 = DB_CLOSE_DELAY=-1 + 上下文缓存复用 → @AfterAll 按 FK 序定向 DELETE 登记主键 → run3 污染消除（露出限流 flaky）。
- run3 限流键模回绕 flaky 1 error → 根因 = 键空间模派生 id 跨类相撞 → 类间独占基址段 + AtomicLong → run4 全绿 → **run5 独立复跑确证**（run4 绿 ≠ 已修复，第五章认知）+ 四类限流测试三轮独立 JVM 复跑复核。
- 云首跑 25 失败五分类 → 迭代28 五类修复 → 迭代30 测量学加固 → 迭代33 超时普查（设施级覆盖 95 个具体子类）→ 第7轮无条件 512/0/0/0。

**CodeReview 合并终审**：交付前对全部修复 diff 做合并终审，确认改动只落在测试侧/注释/配置占位，**业务逻辑零改动**；配置与注释补全只加注释不改逻辑，**改后复跑测试保绿**作为验收。「生产零改」不是口头保证，有三重机械佐证：

1. **fat jar 逐字节一致**：run4 与 run5 的打包产物同为 61,509,192 字节、内容一致——生产代码与配置在字节层面未动。
2. **覆盖率逐位一致**：本地 run4/run5 LINE 同为 covered 2754 / missed 616（0.8172）；云第5/第7轮同为 202/3175/3377（0.940184）——同一份代码同一套测试的覆盖率指纹一致。
3. **源码审计**：第5轮三前提期间 286 文件 0 修改；迭代33 288 文件 7 修改全部测试侧（NON_TEST_HITS=0）。

### 8.7 本地运行有效性：标准形态、受控变量与 quirks

把对话第二问展开成三条论证 + 一条诚实披露。

**论证一：本地跑是测试的标准形态**。单元/集成/冒烟测试本就是 JVM 加载同一份生产字节码运行——Surefire fork JVM 跑的是与生产相同的类，Spring 容器装配的是相同的 Bean，内嵌 redis-server 是真进程不是 mock。「本地」不是测试有效性的折扣词；换一台机器跑 CI，也只是「另一个本地」。

**论证二：受控变量是 Redis 版本，不是「本地」**。两轮共用同一套测试代码、同一份生产代码、同一个本地 H2（MySQL 兼容模式是设计内替身，不是环境缺陷），唯一切换的是 Redis 坐标与 profile（第二章拓扑）。所以失败归因是干净的：本地轮红 → 代码/隔离/测量学问题；云轮红而本地绿 → 版本语义或 WAN 延迟问题（第五章五分类正是这样归因的）。**不存在「只在本地」的证据**——external 轮就是同一套测试对真实云 Redis 8.2.13 的实测。

**论证三：本地 quirks 已逐一识别并处理，不污染结果**：

| Quirk | 处置 | 锚点 |
|---|---|---|
| Windows 默认 GBK → 中文断言消息/日志乱码 | pom argLine 三个 encoding 参数（file/stdout/stderr）统一 UTF-8 + MAVEN_OPTS | 第二章 pom 逐字 |
| 内嵌健康聚合 503 | 识别为 Windows INFO 反斜杠转义 quirk，非代码 bug；业务探针证明可服务 | 8.4 |
| 共享 H2 跨类污染 / 限流键相撞 | @AfterAll 定向 DELETE + 独占基址段，设施级修复 | 第四章 |
| 云 WAN 延迟击穿固定容差断言 | TTL/阻塞类断言改测量窗口 + 重试，时序预算 RTT 自适应（迭代28/30） | 第五章 / 下文 |

**诚实披露：本地盲区确实存在**。测量学加固的 RTT 探针整文件如下（注释级脱敏副本，内部编号已中性化为「迭代」，代码逐字）：

```java
package com.example.gavel.support;

import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisTemplate;

import java.util.Arrays;

/**
 * 【迭代30】RTT 探针：时序类断言的网络预算测量学基础。
 *
 * <p>═══ 为什么需要它（测量学根因） ═══
 * 客户端 System.nanoTime 测到的是「命令往返 + 服务端执行」，WAN 云实测
 * RTT≈101-110ms 且噪声跨度可达 57ms（证据报告 §8.6）。固定毫秒容差/固定
 * 计数下界在这种链路上必然假红：BigKey 的 10ms 容差只有噪声跨度的 1/5.7，
 * FixedWindow 的 300ms 关窗余量撑不下 burstA 4 迭代 × 2 次往返 ≈ 880ms。
 * 修法不是无脑放宽容差，而是<b>先实测当前链路的 RTT 基线与噪声跨度，
 * 再按测量学公式推算断言预算</b>——断言随环境自适应，性质不随环境漂移。
 *
 * <p>═══ 测量方法 ═══
 * PING 连发 5 次（最轻命令，服务端执行耗时可忽略，往返≈纯网络 RTT），
 * 毫秒截断后排序：中位数 samples[2] 作基线（抗单点尖峰），
 * 极差 samples[4]-samples[0] 作噪声跨度（容差必须≥它才不被抖动击穿）。
 *
 * <p>═══ 本地行为不变 ═══
 * 内嵌 Redis 亚毫秒往返截断为 0 → [0,0]，所有自适应公式退化为各自的
 * 固定 floor（10ms 容差 / 10s 期限 / 原始计数区间），默认 profile 断言
 * 强度与加固前完全一致。签名取 RedisTemplate&lt;?,?&gt;：StringRedisTemplate
 * 与 RedisTemplate&lt;String,Object&gt; 两种注入形态都能直接传入。
 */
public final class RttProbe {

    /** 【迭代30】工具类禁实例化 */
    private RttProbe() {
    }

    /**
     * 【迭代30】探测当前链路 RTT：返回 [中位数毫秒, 噪声跨度毫秒]。
     * PING 经 RedisCallback 走与业务命令相同的连接与序列化通道，
     * 测得的往返即业务命令的真实网络预算（含连接池取还连接开销）。
     */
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
}
```

测量方法：PING 连发 5 次（最轻命令，服务端执行耗时可忽略，往返 ≈ 纯网络 RTT），经 RedisCallback 走**与业务命令相同的连接与序列化通道**（含连接池取还开销）；毫秒截断后排序，取第 3 值为中位基线（抗单点尖峰）、第 5 减第 1 为噪声跨度（容差必须 ≥ 它才不被抖动击穿）。三个自适应公式汇总（机制详录见第五章迭代30）：

| 消费方 | 公式 | 效果 |
|---|---|---|
| BigKey UNLINK/DEL 对照 | toleranceNanos = max(10_000_000, (2×rtt[1] + rtt[0]) × 1_000_000) | 云 WAN 噪声跨度可达 57ms，固定 10ms 容差只有其 1/5.7 必假红；自适应后容差 ≥ 噪声跨度 |
| Rebuild 结束闸门 | budgetMillis = max(10_000, 5_000 + THREADS×12×rttMillis) | 云 RTT 110ms → 预算 ≈15.6s；本地 → 10s floor |
| FixedWindow burst 包络 | rttHi = 中位 + 跨度 + 30，逐 r∈[0,rttHi] 仿真两路线取 min/max 包络 | ±1 吸收抖动、max(5,lower−1) 保底；仅模型预测分离才断言严格小于 |

**本地行为**：内嵌亚毫秒往返截断为 0 → 探针返回 **[0,0]** → 所有公式退化为各自的固定 floor（10ms 容差 / 10s 期限 / 原始计数区间），default profile 断言强度与加固前**完全一致**。这是设计的优雅处：加固不弱化本地断言，只给云断言一个测量学依据。但反面就是盲区——**本地 [0,0] 永远暴露不了 WAN 时序问题，本地绿不能预测云 WAN 超时**（云首跑 25 失败即铁证）。所以本章的结论必须说全：本地运行有效（同一份代码 + 受控变量 + quirks 已处理），但**有效 ≠ 完备**——版本语义与 WAN 时序的完备性必须由云 external 轮实测补齐，两轮缺一不可。两项非阻塞保留（退出瞬时瞬态 latch 键、风险窗内未直接验证）已在第七章如实披露，不随「全绿」结论被美化掉。

第九章收束全文：质量门禁与反模式速查、自检清单，以及 84 个【复杂】测试标注汇总。

## 九、质量门禁、反模式速查与自检清单

前八章把设施、隔离、修复链、版本纪律、云实测与正确性证据链逐一摆开。本章收束四件事：质量门禁到底拦什么、反模式速查（全部是本项目**实踩或实否决**过的，不是假想敌）、交付前自检清单，以及 84 个【复杂】测试标注的汇总。

### 9.1 质量门禁：一条 mvn verify 拦下什么

门禁链是串联的：**编译 → Surefire（\*Test）→ Failsafe（\*IT，失败不立刻中断、走完清理再到 verify 汇总）→ JaCoCo report → JaCoCo check → package**。任何一环失败构建即失败——第五章 run1/run2 实证了这条 fail-fast 链的价值：bean 冲突与 H2 污染都在第一现场被拦下，而不是带病打包。Surefire-Failsafe 的通用机制见 23 篇，本工程 pom 逐字见第二章，这里只钉门禁规则的四个要点：

1. **覆盖率规则**：BUNDLE 级 LINE COVEREDRATIO ≥ `${coverage.line.minimum}`（默认 **0.80**）。排除启动类 `GavelAuctionApplication`——它只有 main 方法，装配职责已被集成测试覆盖，不计入统计是「避免无意义的数字游戏」（pom 注释原话纪律）。
2. **阈值属性化，门禁自身可被验证**：命令行 `-Dcoverage.line.minimum=0.99` 可临时抬高阈值，用来验证「门禁真的会拦下不达标的构建」——与守卫元测试（第六章）同一思想：**裁判也要被测**。
3. **门禁与测试全绿结构性绑定**：report/check 绑定在 verify 阶段，测试失败 build 止于 test，门禁根本不会被评估（第五章第6轮的结构性互斥教训）。所以「门禁 PASS」永远以「测试真全绿」为前提，failure.ignore 制造的假绿会被覆盖率指纹戳穿（第八章逐位相同反证）。
4. **双口径门禁值不得混用**：本地 0.8172（37 守卫 SKIP）与云 0.940184（守卫真跑，无条件口径首次真评估）——差异来自覆盖面，不是质量变化（第八章）。

`mvn verify` 之外还有两道独立门禁：**冒烟流水线三步**（verify→smoke→cleanup，PIPELINE PASSED 才算过，陈旧 jar 冒充被 fail-fast 拦下）与 **W1–W8 动态接线核验**（全 PASS + RESIDUAL=0，第八章逐字）。而所有门禁结论的可信前提是**无条件四硬约束**：源码零改、无 env timeout 覆盖、无 failure.ignore、无错峰 gate（第五/八章自证）。

### 9.2 反模式速查表

每一行都在本文有实踩原文或实否决记录，锚点可回查：

| # | 反模式 | 危害 | 正解 | 锚点 |
|---|---|---|---|---|
| 1 | FLUSHDB/FLUSHALL/KEYS \* 清场 | 清掉别人数据与冻结种子；KEYS O(N) 阻塞主线程 | runId 前缀 SCAN COUNT 500 + UNLINK 定向清 | 四/七章 |
| 2 | FUNCTION FLUSH 清测试函数库 | 服务器级非 per-db，清掉所有库的函数 | 唯一库名（带 runId）+ FUNCTION DELETE | 七章 |
| 3 | @DirtiesContext / 每类独立库躲污染 | 重建容器秒级开销×几十个类，摧毁共享设计前提 | @AfterAll 按 FK 序定向 DELETE 登记主键 | 四章 |
| 4 | 模派生 id 造测试键（nanoTime % 1e6） | 每 1ms 回绕，跨类撞键时序型 flaky | 类间独占基址段 + AtomicLong 去模 | 四章 |
| 5 | PER_CLASS mock 不清调用历史 | verify(never()) 看到别的方法的记录而假红 | @AfterEach clearInvocations（清历史保留打桩） | 四章 |
| 6 | 放宽断言/增大配额掩盖碰撞 | 违反冻结契约语义，把缺陷藏进假绿 | 根因修隔离，生产逻辑零改 | 四/五章 |
| 7 | 固定毫秒容差钉 WAN 时序 | 噪声跨度 57ms 击穿 10ms 容差，必然假红 | RttProbe 实测基线+跨度，预算自适应 | 五/八章 |
| 8 | 类级版本守卫在坐标发布前求值 | 误探坐标整类误 skip（Redis60 历史缺陷） | 方法级守卫；类级仅双保险场景 | 三章 |
| 9 | @BeforeAll 里做可达性假设 | SpringExtension 回调先于用户代码，容器已在加载，不可达报 error 而非 skip | ExecutionCondition 类级闸门早于容器 | 三章 |
| 10 | 字符串字典序比较版本 | "10.0" < "9.9" | 逐段数值比较缺段补 0 + 元测试钉边界 | 三/六章 |
| 11 | 钉死跨版本具体值（Lua PRNG 序列） | 5.0 与 8.2 序列不同，必在一个版本红 | randomseed 固定 + 性质断言 | 五/六章 |
| 12 | 一轮绿 = 已修复 | 残留侥幸/时序依赖未排除 | 独立复跑 + 多轮独立 JVM 跨轮对照 | 四/五章 |
| 13 | 守卫放行 = 测试通过 | 放行只是「版本够、真跑了」 | 真跑全绿才是结论 | 五/八章 |
| 14 | failure.ignore / env 覆盖制造绿 | 掩盖失败，结论不可信 | 无条件四硬约束 + 零失败独立核验 | 五/八章 |
| 15 | 陈旧 fat jar 冒充冒烟 | verify 失败 jar 未更新，冒烟假过 | 流水线 fail-fast 停在 surefire | 五/八章 |
| 16 | health 503 误判代码 bug | Windows INFO 反斜杠转义 quirk 背锅 | 业务探针活体口径，四探针全过即铁证 | 八章 |
| 17 | 本地绿外推云 WAN | RTT [0,0] 盲区，本地测不出云时序 | 云 external 轮实测补齐完备性 | 八章 |
| 18 | 清理模式漏 hash-tag 键 | `{` 键首逃逸 runId 前缀 SCAN，无 TTL 永久残留 | 字面 `{` 模式 + 设施级 registerPattern | 四/七章 |
| 19 | 测试期清场失败静默吞掉 | 污染留给下一轮，更隐蔽的故障 | 清场失败必须让测试红；退出期钩子例外（静默 stderr 不改退出码） | 四/七章 |

### 9.3 交付前自检清单

- [ ] 每轮单一执行版本，双端计数对账稳定（本地 512/0/0/37、云无条件 512/0/0/0）
- [ ] 37 skip 逐条对账：版本分布 6.0×2 / 6.2×14 / 7.0×10 / 7.4×3 / 8.0×5 / 8.2×3，SKIP 原因写明门槛与实际版本
- [ ] 守卫元测试绿（Pinned 校准环境恒定），字典序/缺段/边界逐一钉死
- [ ] 隔离三件套就位：H2 登记主键 @AfterAll DELETE / TestKeyLedger 业务键台账 / 独占基址段
- [ ] 清理只用 SCAN + UNLINK + FUNCTION DELETE，无 FLUSH/KEYS/FUNCTION FLUSH
- [ ] external 退出钩子设施级登记，跑后残留直证（瞬态 TTL 键自然归零也算达成，如实标注）
- [ ] JaCoCo 门禁 PASS，本地/云双口径分开引用不混用
- [ ] 无条件四硬约束自证留档（零改审计 / env 名单 / flag 缺席 / gate 缺席）
- [ ] 冒烟流水线 PIPELINE PASSED + W1–W8 全 PASS + RESIDUAL=0
- [ ] 每个缺陷闭环四步齐全：根因定位 → 最小修复 → 复跑确证 → 跨轮对照
- [ ] CodeReview 终审：业务逻辑零改动，改后复跑保绿（fat jar/覆盖率指纹佐证）
- [ ] 诚实披露随结论：保留项、本地盲区、口径差异、笔误修正全部写明，不美化

### 9.4 ★84 个【复杂】测试标注汇总

这套测试的每个类 javadoc 都带两级标记：**类头一行职责**（「【文章 NN-NN】【复杂】XxxService 镜像测试：测什么+怎么测」）与**复杂度索引段**（「【复杂】复杂点：①…②…③…」逐条列明难在哪）。标记还携带交叉篇章节号（如【文章 27-16】【文章 29-3】），指明该测试类是哪篇文章哪一节的实证——本文的 M1–M6 矩阵与下表汇总与源码标记**同一口径**。格式示意（模板，非摘录自具体文件）：

```java
/**
 * 【文章 NN-NN】【复杂】XxxService 镜像测试：一句话职责（测什么 + 怎么测）。
 *
 * <p>【复杂】复杂点：①并发窗口编排细节；②测量学断言设计；③隔离纪律……
 */
```

总量对账：**130 个 java 文件 = 115 个测试类 + 15 个 support 设施类**；115 个测试类 = **84 个【复杂】+ 31 个简单**；SIMPLE=46 含 15 个 support。复杂点归为八类：

| 类别 | 含义 | 代表 |
|---|---|---|
| 并发 | CyclicBarrier/CountDownLatch 对齐齐发、多线程竞态窗口 | AtomicStock 20 线程超卖窗口、Rebuild startGate 齐发 |
| 测量学 | RTT 自适应、统计学断言、误差带、测量窗口 | RandomTtl 100 键 TTL 离散、UvService 误差带、BigKey 容差 |
| 跨版本 | 守卫门槛、性质断言、版本语义边界 | Redis60–82 守卫、LuaSandbox 性质断言、SessionUser 3.5.7 语义 |
| 隔离 | 独占基址段、类专属实例、最小装配防串扰 | RateLimitAspect id 段、LuaScriptCache 专属实例、CacheSwitchNative |
| 异步 | 编排、订阅竞态、延时投递、崩溃模拟 | HotLot 异步重建、BidBroadcastListener 订阅竞态、DealStream PEL |
| 事务 | WATCH CAS、DB CAS、事务落槌三产出 | WatchCas 冲突注入、DbCasStock 影响行数裁决、HammerFall |
| Lua | 原子性边界、类型映射、沙箱、脚本缓存、Functions | LuaAtomicity 四象限、LuaReturnConversion 三层转换 |
| TypeHints | codec/@class 指纹、序列化陷阱 | EntityJackson 往返、JdkSerializerKey 魔数、LuaSpringSerializerTrap |

按模块（包）逐类汇总，84 个一个不落：

| 模块 | 数 | 【复杂】类 | 主要复杂点 |
|---|---|---|---|
| auction | 1 | HammerFallServiceTest | 事务落槌三产出原子事实 + 异步编排 |
| auth | 2 | SocialLoginServiceTest、TokenAuthServiceTest | 授权码一次性消费时序安全 + TTL 测量学容忍窗口 |
| bid | 4 | AtomicStockServiceTest、AuctionStartLatchServiceTest、BidServiceTest、PaddleSemaphoreServiceTest | 20 线程超卖窗口 / 8 线程锁串行化 / 抢最后号牌 + 跨线程 Pub/Sub 唤醒 |
| cache | 6 | CategoryServiceTest、HotLotServiceTest、LotCacheServiceTest、LotConsistencyServiceTest、RandomTtlAntiAvalancheTest、WarmupServiceTest | 行为级命中证明 / 异步重建 / 布隆同生命周期 / 延迟双删 / 100 键统计学断言 / 锁互斥 |
| controller | 7 | BidControllerRateLimitIntegrationTest、BidControllerTest、RankViewContractTest、SettlementControllerTest、UvControllerTest、VenueControllerTest、WatchlistControllerTest | 真实容器 CGLIB 织入 / id 段唯一化 / BigDecimal 精度 / HLL 概率语义 / 守卫时序 / 离线合并 |
| demo/auth | 3 | JdkSerializerKeyDemoTest、TokenCheckOnlyDemoTest、TokenNoLogoutDemoTest | codec 陷阱 + 对照实验单一变量纪律 |
| demo/cache | 3 | BigKeyDemoTest、CacheSwitchNativeInterceptorDemoTest、RebuildEvolutionDemoTest | RTT 自适应容差 / 最小装配防串扰 / CountDownLatch 齐发闸 |
| demo/lock | 4 | LeaseTooShortDemoTest、SetThenExpireDemoTest、SpinNoBackoffDemoTest、TokenCheckOnlyDemoTest | 双线程事故时间线 / 崩溃终态等效模拟 / RTT 自适应预算 / Lua 原子消费对照 |
| demo/lua | 8 | LuaAtomicityDemoTest、LuaClusterNotesDemoTest、LuaFunctionsDemoTest、LuaReturnConversionDemoTest、LuaSandboxDemoTest、LuaScriptCacheDemoTest、LuaSpringSerializerTrapDemoTest、RedisCallVsPcallDemoTest | 四象限失败形态 / 集群同槽 / 守卫双保险 / 三层类型映射 / 性质断言 / 类专属实例 / 序列化陷阱 / call-pcall 边界 |
| demo/rate | 2 | DbCasStockDemoTest、FixedWindowBurstDemoTest | CyclicBarrier 20 线程齐发 + DB CAS 裁决 / RTT 包络逐迭代仿真 |
| demo/structure | 8 | BrpopTimeoutDemoTest、Redis60DemoTest、Redis70DemoTest、Redis82DemoTest、RMapCacheDemoTest、ShardedPubSubDemoTest、SnowflakeDemoTest、VectorSetDemoTest | 队头阻塞连接模型 / SCAN TYPE 自洽 / FUNCTION 全局对象 / 崩溃消费者等效 / 清场特殊性 / 订阅竞态 / 假时钟确定性 / Q8 量化误差 |
| demo/transaction | 3 | RuntimeErrorDemoTest、SyntaxErrorDemoTest、WatchCasDemoTest | Lua 原子性语义边界 / 编译期-运行期失败形态 / 确定性冲突注入 |
| interceptor | 1 | TokenInterceptorTest | ThreadLocal 清理时序（MOCK 环境请求线程复用） |
| lock | 4 | IdempotentTokenServiceTest、ReadWriteLockCacheServiceTest、RedissonLockServiceTest、SimpleRedisLockTest | 并发交票竞态 / 双重检查防击穿 / 看门狗 TTL 测量窗口 / Lua 比较并删除时间线 |
| messaging | 7 | BidBroadcastListenerTest、DealStreamServiceTest、DelayQueueServiceTest、DelayTaskDispatcherTest、PipelineBatchServiceTest、RedissonDelayQueueServiceTest、ReliableListQueueTest | 订阅建立竞态 / 崩溃模拟 / 固定时钟确定性 / 状态门禁毒消息 / 不断言 Pipeline 更快的测量学决策 / 三方异步协作 / BRPOP 真阻塞测量 |
| ratelimit | 5 | FixedWindowRateLimiterTest、RateLimitAspectTest、RedissonRateLimiterTest、SlidingWindowRateLimiterTest、TokenBucketRateLimiterTest | Lua 原子计数 / CGLIB-Objenesis 代理字段陷阱 / hash-tag 逃逸+无 TTL 双根因 / 8 线程并发原子性 / 云 RTT 间隙补牌误放行 |
| scenario | 5 | IdServiceTest、TagServiceTest、UvServiceTest、VenueServiceTest、WatchlistServiceTest | 号段预取零往返测量 / 方法级守卫时序 / 概率误差带 / 52 位量化容差 / 离线合并生命周期 |
| session | 1 | SessionUserServiceTest | 跨版本语义修复（3.5.7 影子本体销毁语义） |
| settlement | 1 | SettlementServiceTest | supplyAsync 三源并行编排 + 支付幂等闭环 |
| util | 3 | RedisCacheSwitchOffTest、RedisCacheUtilTest、ScanCleanupUtilTest | AOP 短路语义逐条钉死 / 滑动 TTL 时序测量 / 云延迟硬化 SCAN+UNLINK |
| 根目录 | 6 | EmbeddedRedisStartupTest、EntityJacksonRoundTripTest、RedisScriptsTest、RedissonLockSmokeTest、RedisTemplateJacksonRoundTripTest、VersionGuardTest | 元测试（测设施本身）/ TypeHints @class 指纹 / 共享 Lua 契约 / 跨线程互斥冒烟 |
| **合计** | **84** | 1+2+4+6+7+3+3+4+8+2+8+3+1+4+7+5+5+1+1+3+6 = 84 ✓ | 八类复杂点全覆盖 |

两条口径说明：① Redis62DemoTest / Redis74DemoTest / Redis80DemoTest **未标【复杂】**——单命令守卫语义、断言直白，归简单类；复杂标记是 javadoc 复杂度索引，不是运行时注解，**零运行期开销**。② 31 个简单测试类 + 15 个 support 设施类 = 46 个 SIMPLE，与 84 复杂合计 130，和源码扫描逐一对账。

### 9.5 系列分工与全文收束

本文在系列中的位置：**23 篇**讲通用测试金字塔、JUnit 5/Mockito/切片、Surefire-Failsafe 机制；**27 篇**讲 Redis 服务器侧配置与危险命令治理（本文的测试工程是它的验证侧对应篇，ch15/ch18 互引）；**29 篇**讲 Lua 专题（本文 M6 与 demo/lua 八类是其测试侧实证）；**30 篇**讲环境文件与占位符纪律；**31 篇**讲安全组与 SSH 隧道原理（本文第七章只讲工程用法）；**33/34 篇**按编号互引。本文独占的领地是**测试工程本身**：版本守卫与双标注、隔离纪律、多轮修复链方法论、云实测卫生、正确性证据链。

全文收束成四句话：**受控变量是 Redis 版本与部署形态，不是「本地 vs 云」**——本地跑是标准形态，有效性来自同一份代码，完备性来自两轮覆盖矩阵。**共享是性能设计，隔离是正确性纪律**——每个写入者对自己的残留负责，负不了责的交给退出时点兜底。**修复不是让红变绿，而是让绿可信**——根因定位、最小修复、独立复跑、跨轮对照，四步缺一不算闭环。**诚实是证据链的一部分**——双口径不混用、放行不等于通过、盲区与保留随结论披露。测试工程的终点不是一句「全绿」，而是：每一个绿都可信、每一个红都有根因、每一个 skip 都有原因、每一项保留都被如实写明。
