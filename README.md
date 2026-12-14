# gavel-auction：落槌拍卖行（虚构）


> 配套文章：articles/27（Redis 全解）/28（精简版）/29（Lua 专题）/30（生产环境配置）/31（云网络安全）/
> 32（Redis 测试工程）/33（测试与生产隔离）/34（flaky 根因与加固）；配套文档见文末「配套文档」节。
> https://blog.csdn.net/m0_46695127/category_13231639.html
> 本工程为完全虚构的在线竞拍场景，与任何真实业务、真实机构、真实平台无关。
> 演示密码 123456 仅演示用，生产必须强随机。

「落槌拍卖行」在线竞拍平台：拍品（lot）分场次（auction_session）预展与竞价，
竞买人出价（bid_record）、成交生成订单（deal_order），辅以关注清单、签到、
UV 统计、附近预展场馆检索。Redis 在其中承担缓存、分布式锁、数据结构、
消息、会话与异步编排的全部职责。

## 技术基线

| 项 | 版本/取值 | 说明 |
| --- | --- | --- |
| JDK | 21 | 本机侧装 D:\software\jdk21，构建前会话级切换（见快速开始） |
| Spring Boot | 3.5.16 | parent 统一仲裁数百依赖版本 |
| Maven | 3.9.9 | 阿里云镜像 |
| Lettuce | 6.6.0.RELEASE | 模板/Session 客户端，固定 RESP2 协议 |
| Redisson | 3.52.0 | starter 自动装配，捆 redisson-spring-data-35 匹配 Boot 3.5 |
| spring-data-redis | 3.5.13 | BOM 仲裁 |
| embedded-redis | 1.4.4 | 测试期真实 redis-server（Windows 内置 5.0.14.1），已排除传递 jedis |
| H2 / MySQL | runtime | 开发测试走 H2 MySQL 兼容模式，生产模板走 MySQL |
| JaCoCo | 0.8.13 | 行覆盖率门禁 0.80（coverage.line.minimum 可调） |

## 目录树

```
auction-lab/
├── pom.xml                          # 构建与质量关卡入口（JaCoCo 门禁 0.80）
├── README.md
├── Dockerfile                       # 多阶段构建（M5 交付）
├── pipeline.ps1                     # 本地流水线：构建→测试→门禁→冒烟
├── .github/workflows/ci.yml         # CI 工作流（M5 交付）
├── deploy/                          # 生产模板：systemd/env 示例/Nginx/Redis 主从哨兵集群 conf/ACL/巡检脚本
├── docs/                            # 两份配套详解（见「配套文档」节）
│   ├── 数据库表结构与关系详解.md
│   └── 业务功能详解.md
└── src/
    ├── main/
    │   ├── java/com/example/gavel/
    │   │   ├── GavelAuctionApplication.java   # 启动类（保持干净）
    │   │   ├── config/                        # Redis/Redisson/异步/调度/会话 基础设施
    │   │   ├── common/                        # Result/异常/键常量/TTL/Lua 脚本公共契约
    │   │   ├── controller/                    # Web 入口（12 控制器）
    │   │   ├── auction/                       # 落槌事务（HammerFallService）
    │   │   ├── auth/                          # 令牌认证与社会化登录
    │   │   ├── bid/                           # 出价/号牌/开拍门闩/库存
    │   │   ├── cache/                         # 预热/详情/分类/热点/一致性
    │   │   ├── lock/                          # 手写锁/Redisson 锁/幂等令牌/读写锁
    │   │   ├── messaging/                     # 延时双路线/分派器/Stream/PubSub/可靠队列
    │   │   ├── ratelimit/                     # 四种限流器+注解切面
    │   │   ├── repository/                    # 七仓储（JdbcTemplate 手写 SQL）
    │   │   ├── scenario/                      # 签到/UV/GEO/关注/排行/号段等场景
    │   │   ├── session/                       # Spring Session 会话轨
    │   │   ├── settlement/                    # 结算页编排+令牌支付
    │   │   ├── entity/ interceptor/ util/     # 实体/令牌拦截器/缓存工具
    │   │   └── demo/                          # 演示层 45 类：auth/cache/lock/lua/rate/structure/transaction
    │   └── resources/
    │       ├── application.yml                # 默认：H2 + 本地 Redis
    │       ├── application-external.yml       # 云端 Redis 实测（db15 隔离）
    │       ├── application-prod.yml           # 生产模板（全 env 占位）
    │       ├── schema.sql / data.sql          # 七表三索引（幂等重建）+ 种子（BCrypt 真实哈希）
    │       └── scripts/lua/                   # 服务端 Lua 脚本资源
    └── test/java/com/example/gavel/
        ├── support/                           # 全模块共用测试设施（契约见下）
        └── 各包 *Test.java                     # 115 测试类 512 例（矩阵见下）
```

部署脚本/Dockerfile/CI 已随 M5 交付（deploy/、Dockerfile、.github/workflows/ci.yml、pipeline.ps1）。

## 快速开始

默认 java 是 JDK8，每次构建前必须会话级切换（PowerShell 5.1 用 `;` 分隔，不支持 `&&`）：

```powershell
$env:JAVA_HOME='D:\software\jdk21'
$env:Path="$env:JAVA_HOME\bin;$env:Path"
$env:MAVEN_OPTS='-Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8'
```

然后：

```powershell
mvn test        # 单元测试（*Test）：内嵌 Redis 自动起停，无需安装任何中间件
mvn verify      # 追加集成测试（*IT）+ JaCoCo 覆盖率门禁 + fat jar 打包
```

云端 Redis 实测（external profile，db15 隔离）：

```powershell
$env:REDIS_HOST='<云端地址>'; $env:REDIS_PORT='16379'; $env:REDIS_PASSWORD='<口令>'
mvn test "-Dspring.profiles.active=external"
```

external 纪律：测试键一律 `gavel:test:<runId>:` 前缀，清理走 SCAN+UNLINK 定向删除；
严禁 FLUSHDB/FLUSHALL/KEYS *。`ExternalRedisGuard` 会在目标不可连（2s 超时）时自动跳过。

## 共享测试设施契约（模块接入指南）

| 设施 | 用法 |
| --- | --- |
| `AbstractEmbeddedRedisTest` | Spring 集成测试直接继承，一行获得完整容器 + 内嵌 Redis |
| `EmbeddedRedisExtension` | 纯 JUnit 场景 `@ExtendWith`，BeforeAll/AfterAll 自启停 |
| `@RequiresRedisVersion("7.4")` | 版本守卫：低于要求自动 skip 并给原因（内嵌 5.0.14.1 上会跳过 7.x 特性测试） |
| `TestKeyCleanup` | 每类一个实例，键名 `keyPrefix()+业务名`，`@AfterAll` 调 `cleanup()` |
| `ExternalRedisGuard` | external 测试前置 `assumeExternalRedisAvailable()` |
| `RedisKeyConstants` / `TtlConstants` | 键前缀与 TTL 单一来源，禁止散落硬编码 |
| `Result` / `BusinessException` | 统一响应外壳与业务异常，`GlobalExceptionHandler` 自动翻译 |
| `gavelAsyncExecutor` | `@Qualifier("gavelAsyncExecutor")` 注入线程池，供 CompletableFuture 编排 |

注意：Spring 测试构造器注入必须显式 `@Autowired`（默认不自动装配，漏标报
No ParameterResolver registered）。

## 测试矩阵（本地内嵌 Redis 5.0.14.1 实测，surefire 逐包汇总）

| 包/模块 | 测试类 | Tests | Failures | Errors | Skipped |
| --- | --- | --- | --- | --- | --- |
| 根包冒烟（common/config/entity 基础设施） | 8 | 24 | 0 | 0 | 0 |
| auction 落槌 | 1 | 10 | 0 | 0 | 0 |
| auth 认证 | 2 | 12 | 0 | 0 | 0 |
| bid 出价 | 5 | 32 | 0 | 0 | 1 |
| cache 缓存 | 6 | 27 | 0 | 0 | 0 |
| controller Web 入口 | 13 | 50 | 0 | 0 | 1 |
| interceptor 拦截器 | 1 | 8 | 0 | 0 | 0 |
| lock 锁 | 4 | 27 | 0 | 0 | 0 |
| messaging 消息 | 7 | 28 | 0 | 0 | 5 |
| ratelimit 限流 | 5 | 26 | 0 | 0 | 0 |
| repository 仓储 | 7 | 27 | 0 | 0 | 0 |
| scenario 场景 | 8 | 34 | 0 | 0 | 3 |
| session 会话 | 1 | 7 | 0 | 0 | 0 |
| settlement 结算 | 1 | 16 | 0 | 0 | 0 |
| util 工具 | 3 | 12 | 0 | 0 | 0 |
| demo.auth 演示 | 3 | 12 | 0 | 0 | 0 |
| demo.cache 演示 | 5 | 16 | 0 | 0 | 0 |
| demo.lock 演示 | 4 | 9 | 0 | 0 | 0 |
| demo.lua 演示（M6 Lua 专题 15 类） | 15 | 86 | 0 | 0 | 2 |
| demo.rate 演示 | 2 | 5 | 0 | 0 | 0 |
| demo.structure 演示（版本族 6.0→8.2） | 11 | 36 | 0 | 0 | 25 |
| demo.transaction 演示 | 3 | 8 | 0 | 0 | 0 |
| **合计** | **115** | **512** | **0** | **0** | **37** |

37 个 skip 全部来自 `@RequiresRedisVersion` 版本守卫（内嵌 5.0.14.1 低于特性要求自动跳过，非失败）：

| 守卫要求版本 | 跳过数 |
| --- | --- |
| 6.0 | 2 |
| 6.2 | 14 |
| 7.0 | 10 |
| 7.4 | 3 |
| 8.0 | 5 |
| 8.2 | 3 |
| 合计 | 37 |

双端对照（同一套 512 例）：

| 环境 | Redis 版本 | Tests | Failures | Errors | Skipped | JaCoCo LINE |
| --- | --- | --- | --- | --- | --- | --- |
| 本地（内嵌，默认 profile） | 5.0.14.1 | 512 | 0 | 0 | 37 | 0.8172 |
| 云端（external，db15 隔离，无条件全量） | 8.2.13 | 512 | 0 | 0 | 0 | 0.940184 |

云端 8.2.13 满足全部守卫要求，37 个 skip 全部转为实跑通过；云端七轮复跑与加固记录见 articles/34。

## 核验统计（最终核验后回填）

- 行覆盖率：本地 LINE 0.8172 / 云端 LINE 0.940184（门禁 ≥ 0.80，两端均过；JaCoCo 0.8.13）
- external 实测：云 Redis 8.2.13，SSH 隧道 + db15 隔离，无条件全量 512/0/0/0；
  测试键 `gavel:test:<runId>:` 前缀，清理 SCAN+UNLINK 定向删除，收尾 DBSIZE=0
- 文章核验：articles/27～34 八篇 verify 脚本全部 fail=0（代码逐字一致/完整性/禁词）
- 文档核验：docs/ 两份详解 DOC-FAIL=0（禁词/隐私/演示标注扫描零命中）
- 禁词/隐私扫描：零命中（措辞修复后复扫确认，覆盖 src/、docs/、articles/27～34；文章 27 四嵌入块与源逐字复验 fail=0。工程自身目录名属文件系统事实引用，按既定口径不计入昵称禁词）

## 配套文档

- [数据库表结构与关系详解](docs/数据库表结构与关系详解.md)：七表三索引逐列讲解、表间关系、
  设计契约与实现落点对照、种子数据行数契约、H2/MySQL 两端兼容与生产迁移。
- [业务功能详解](docs/业务功能详解.md)：十七个业务独立成章（目标/流程/规则/表字段/Redis 用法/入口类），
  文末附业务码、键名、源码对应三张速查表。

## 注意事项

1. **PowerShell 5.1**：不支持 `&&`，用 `;` 分隔；`-D` 参数整体加引号，
   如 `mvn test "-Dspring.profiles.active=external"`，否则参数被截断。
2. **UTF-8**：所有源文件 UTF-8 无 BOM；构建必须带 MAVEN_OPTS 三编码参数，
   Windows 默认 GBK 会导致中文断言消息与日志乱码。
3. **内嵌 Redis 回环绑定**：embedded-redis 固定 bind 127.0.0.1，
   避免 Windows 防火墙弹窗；随机空闲端口，多轮运行互不冲突。
4. **RESP2 固定**：Windows 内置 redis-server 5.0.14.1 无 HELLO 命令，
   Lettuce 6.6 默认 RESP3 握手会失败，RedisConfig 已显式固定 RESP2。
5. **H2 共享内存库**：`mem:gavel;DB_CLOSE_DELAY=-1` 跨测试上下文共享，
   schema.sql 以 DROP IF EXISTS 幂等重建，改表结构须同步行数契约测试。
