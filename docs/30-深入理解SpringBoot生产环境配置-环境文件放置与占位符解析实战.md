# 深入理解SpringBoot生产环境配置——环境文件放置与占位符解析实战

> 本文为原创内容。文中示例采用虚构的「落槌拍卖行」在线竞拍场景（模块名 gavel-auction，
> 包名 com.example.gavel），与任何真实业务、真实机构、真实平台无关。
> 技术基线：JDK 21 + Spring Boot 3.5.16 + Maven 3.9.9 + H2（MySQL 兼容模式）
> + Lettuce/Redisson 双客户端 + 内嵌 redis-server 5.0.14.1（测试与本地演示用）。
>
> **诚实声明（先读这个再读正文）**：本文的写作机器是 Windows，没有安装 systemd、
> 真实 MySQL 与生产版 Redis。因此——
> 1. 第五章的「完整链路正反例」用**演示值 + H2 内存库 + 内嵌 Redis** 真跑：
>    演示的是「环境文件 → 进程环境 → Spring 占位符解析 → 客户端拿坐标建连接」
>    这条**解析机制链路**，不是真实生产连接。每一处替代都会明确标注。
> 2. systemd 单元（gavel.service）与发布脚本（deploy.sh）属于**生产部署模板**：
>    本机无法真跑 systemd，文中对它们做逐行静态审查，并用 PowerShell 探针
>    **复现 EnvironmentFile 的关键语义**（KEY=VALUE 字面解析、缺文件前置失败、
>    值污染后果），复现与真跑的区别会明确标注。
> 3. 云端侧数字（512 个测试 0 失败 0 错误 0 跳过、JaCoCo 行覆盖率 0.940184、
>    Redis 8.2.13 实测）引自已在云侧完成的无条件全绿实测记录，摘录逐字给出。
> 4. 演示密码 123456 仅演示用，生产必须强随机密码（openssl rand -base64 24）。
>    文中所有真实值一律以 CHANGE_ME/<你的数据库地址>/<你的口令> 等占位符出现。
>
> **与相邻文章的分工**：第 21 篇讲部署形态（内嵌 Tomcat、可执行 jar、Nginx 反向代理），
> 第 23 篇讲质量关卡与发布流水线（测试金字塔、覆盖率门禁、原子切换与回滚），
> 第 27 篇第 18 章讲 **Redis 服务器侧**的生产配置（redis-production.conf、持久化、
> 内存淘汰、ACL）。本文是这条链的**应用侧**一环：生产环境文件怎么放置、怎么配置，
> 才能让 application-prod.yml 里的 ${VAR} 占位符在启动时拿到真实值。
> 四篇合起来才是完整的「从代码到生产」图景，本文独立成篇，不依赖其他篇也能读懂。
>
> **本文讲什么**：把「生产环境文件怎么放置怎么配置让占位符获取真实值」这一个问题
> 讲到底——为什么 prod 配置里全是 ${VAR} 而不是真实值？Spring Boot 按什么顺序
> 找这些变量的值？环境文件长什么样、放在服务器哪个目录、权限怎么设？
> systemd 怎么把文件里的 KEY=VALUE 变成 java 进程的环境变量？
> 占位符缺失时失败长什么样、怎么定位？CRLF 换行怎么把密码污染成永远认证失败？
> 每个机制都回答三个问题：为什么需要它、它解决什么问题、不用它会怎样。

## 一、为什么生产配置全是 ${VAR}：仓库不存秘密，一套产物多环境

### 1.1 一个直观的疑问

打开「落槌拍卖行」工程的生产配置文件 application-prod.yml，第一反应往往是：
这配置是不是没写完？数据库连接串是 `${DB_URL}`，密码是 `${DB_PASSWORD}`，
Redis 地址是 `${REDIS_HOST}`——没有一个是能直接用的真实值。

这不是没写完，而是**刻意设计**。生产配置模板的职责是「声明需要哪些配置项」，
而不是「携带这些配置项的值」。值在另一个地方——服务器侧的环境文件里。
下面先看这份模板的完整原文（逐字注入，与仓库文件一字不差），再解释为什么。

```yaml
# ============================================================
# 【文章 27-18】prod profile：生产配置模板（声明式，不含任何真实凭证）。
# 所有敏感项走环境变量占位：CHANGE_ME 仅提示"部署时必须注入真实值"，
# 真实值放在服务器侧的环境文件（不进仓库），本模板可安全提交。
# 激活方式：--spring.profiles.active=prod
# ============================================================
spring:
  datasource:
    # CHANGE_ME：部署时注入真实 MySQL 连接串/账号/密码（环境变量 DB_URL 等）
    url: ${DB_URL}
    username: ${DB_USERNAME}
    password: ${DB_PASSWORD}
    driver-class-name: com.mysql.cj.jdbc.Driver

  sql:
    init:
      # 生产库结构由发布流程管理，应用启动不做 DDL/种子灌入，
      # 防止重启误刷数据；never 是生产模板的既定纪律
      mode: never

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

server:
  port: 8080

management:
  endpoints:
    web:
      exposure:
        include: health,info

logging:
  level:
    com.example.gavel: INFO
```

注意三个细节：

1. **所有敏感项都是裸占位符**：`${DB_URL}`、`${DB_USERNAME}`、`${DB_PASSWORD}`、
   `${REDIS_HOST}`、`${REDIS_PORT}`、`${REDIS_PASSWORD}`——没有冒号默认值。
   这是刻意的：生产环境缺了任何一项都必须**启动即失败**，而不是带着兜底值
   悄悄连到错误的地方（第二章详解裸占位符与默认值的取舍）。
2. **非敏感项直接写死**：`database: 0`、`timeout: 5s`、连接池参数、
   `sql.init.mode: never`、日志级别——这些不随环境变化，也不含秘密，
   写死在模板里反而让「环境差异」一目了然：**只有占位符才是环境差异**。
3. **文件头注释写明激活方式**：`--spring.profiles.active=prod`。
   模板本身不会生效，必须显式激活 prod profile（第四章看 systemd 怎么激活）。

### 1.2 把真实值写进 yml 会发生什么

假设反过来做：把生产数据库密码直接写进 application-prod.yml。后果是一条
不可逆的泄密链，每一环都有真实事故先例：

| 环节 | 泄密面 | 为什么不可逆 |
| --- | --- | --- |
| 提交进代码库 | 所有能读仓库的人（同事、外包、离职未回收权限者） | git 历史永久保留，删掉最新提交里的密码，历史提交里还在 |
| 打进 jar/镜像 | 所有能拿到构建产物的人 | jar 就是 zip，`unzip -p app.jar BOOT-INF/classes/application-prod.yml` 一条命令读出密码；镜像层同理 |
| 进构建日志 | CI 系统的日志读者 | 配置绑定报错时 Spring 会把属性值打印进异常消息 |
| 进备份/分发包 | 备份介质的所有接触者 | 产物一旦分发就收不回来 |

一句话：**密码进了仓库或产物，就等于公开**。轮换密码是唯一补救，
而「改一行 yml 重新打包发布」的轮换成本高到让人拖延——拖延就是风险敞口。

### 1.3 占位符方案：配置与代码分离

把值抽出去之后，世界变成这样：

```text
仓库里（可公开）                     服务器侧（绝不入库）
┌──────────────────────────┐        ┌──────────────────────────────┐
│ application-prod.yml     │        │ /opt/gavel/config/gavel.env  │
│   url: ${DB_URL}         │ 启动时 │   DB_URL=jdbc:mysql://...    │
│   password: ${DB_PASSWORD}│◄──────│   DB_PASSWORD=<真实强随机口令>│
│ gavel.env.example        │ 注入   │   REDIS_PASSWORD=<真实口令>  │
│   （全 CHANGE_ME 模板）   │        │   权限 600，属主 gavel       │
└──────────────────────────┘        └──────────────────────────────┘
```

三个直接收益：

1. **仓库与产物零秘密**：yml 里只有占位符，模板文件里只有 CHANGE_ME。
   仓库公开、jar 分发、镜像推送都不再是泄密事件。
2. **一套产物多环境**：同一个 jar，测试机注入测试库坐标、生产机注入生产库坐标，
   不改一行代码、不重新打包。「在我机器上是好的」与「生产是另一套配置」的
   鸿沟被收敛成**一个文件的差异**。
3. **轮换密码不用发布**：改服务器上的 gavel.env，`systemctl restart gavel`
   重新注入即可（第七章）。改密码从「一次发布」降级成「一次重启」。

### 1.4 CHANGE_ME 的语义

模板文件 gavel.env.example 里的 `CHANGE_ME` 不是密码，也不是默认值，
而是一个**人肉断言**：它在说「部署时必须替换我，否则认证必然失败」。
为什么不把它做成能启动的默认值？因为「能启动但连不上」比「启动即失败」
更难排查——前者让服务进入半死不活状态，后者在发布流程里立刻被健康检查拦截。
第三章逐变量看这份模板；第五章用实测展示「不替换/不注入」的失败现场。

### 1.5 不用占位符方案会怎样（小结）

- 密码入库入镜像 → 泄密面覆盖所有仓库/产物接触者，轮换要重新发布；
- 每环境一份配置 → 构建产物环境绑定，测试过的包不是上生产的包；
- 改配置要改代码 → 配置变更走完整发布流程，紧急轮换被流程拖死。

占位符方案的本质是**把「环境差异」从代码里赶出去，收敛到服务器侧一个
受权限保护的文件里**。接下来第二章回答：Spring Boot 启动时到底怎么把
`${DB_URL}` 变成真实值——它去哪里找、按什么顺序找、找不到会怎样。

## 二、占位符解析机制：PropertySource 优先级、裸占位符与默认值

### 2.1 先纠正一个误会：${VAR} 不是 YAML 语法

YAML 本身不认识 `${DB_URL}`——对 YAML 解析器来说它就是一个普通字符串。
占位符解析是 **Spring 的行为**，发生在运行期，分两步：

1. **装载**：Spring Boot 启动时把 application.yml、application-prod.yml
   等配置文件读进 `Environment` 对象。Environment 内部是一个**有序的
   PropertySource（属性源）列表**，每个属性源是一张「键 → 值」表。
   此时 `spring.datasource.url` 的值还是字面字符串 `"${DB_URL}"`。
2. **解析**：当容器把配置绑定到 Bean 属性时（比如 DataSource 自动配置
   读取 `spring.datasource.url`），`PropertySourcesPlaceholderConfigurer`
   发现值里有 `${...}`，就拿着占位符里的键名（`DB_URL`）**从 Environment
   的属性源列表里按顺序查找**，找到第一个含这个键的属性源，用它的值替换。

关键结论：**占位符的值来自整个 Environment，而不是来自 yml 自己**。
环境变量、JVM 系统属性、命令行参数都是 Environment 里的属性源，
所以它们都能给 `${DB_URL}` 供货。这就是「环境文件注入」能生效的原理——
systemd 把 gavel.env 的 KEY=VALUE 放进 java 进程的**操作系统环境变量**，
Spring Boot 启动时把操作系统环境变量收进 Environment 的
`systemEnvironment` 属性源，占位符解析时就能查到。

### 2.2 属性源优先级：谁先被查到谁赢

与本文相关的属性源，从高到低排列（完整列表更长，这里只列会用到的五层）：

| 优先级 | 属性源 | 例子 | 谁设置 |
| --- | --- | --- | --- |
| 1（最高） | 命令行参数 | `--spring.data.redis.port=6390` | 启动命令（systemd ExecStart / 手工 java -jar） |
| 2 | JVM 系统属性 | `-Dspring.data.redis.port=6390` | java 命令的 -D 参数 |
| 3 | 操作系统环境变量 | `SPRING_DATA_REDIS_PORT=6390` | systemd EnvironmentFile / export / $env: |
| 4 | profile 专属 yml | application-prod.yml 里的 `port: ${REDIS_PORT}` | 仓库（激活 prod 时） |
| 5（最低） | 默认 yml | application.yml 里的 `port: 6379` | 仓库（始终装载） |

规则只有一句话：**同一个键，从最高优先级往下查，第一个查到的值获胜**。
低优先级源里的同名键不是「被覆盖」，而是根本不会被问到。

两个容易混淆的点：

- **profile yml 高于默认 yml**：激活 prod 后，application-prod.yml 的
  `spring.data.redis.port` 盖过 application.yml 的同名键——所以生产端口
  由 `${REDIS_PORT}` 决定，而不是默认 yml 写死的 6379。
- **环境变量高于一切 yml**：这就是为什么服务器侧注入能赢过仓库里的任何值，
  也是「一套产物多环境」的机制保障。

### 2.3 裸占位符 vs 带默认值：两种失败哲学

占位符有两种写法，对应两种截然不同的失败策略：

| 写法 | 键缺失时 | 适用场景 | 不用它的后果 |
| --- | --- | --- | --- |
| `${VAR}`（裸） | **启动即失败**（fail-fast）。具体报错形态取决于注入方式，两种实测形态见 2.6 | 生产敏感项：缺了就不该启动 | 若改成带默认值，缺注入时服务会带着错误坐标「成功启动」，故障被推迟到第一次业务请求，定位成本翻倍 |
| `${VAR:default}`（带兜底） | 用冒号后的默认值，正常启动 | 本地/测试便利项：external profile 的 `${REDIS_HOST:localhost}` | 若改成裸占位符，本地跑测试前必须先设环境变量，开发体验变差 |
| `${VAR:}`（空串兜底） | 用空字符串 | 「无密码」是合法状态的场景（external 的 `${REDIS_PASSWORD:}`） | 注意空串与 null 的区别：某些客户端对空串会发 AUTH 空密码，无密码服务端直接报错（第六章实测设施里有专门规避） |

「落槌拍卖行」的取舍：**prod 全裸、external 全兜底**。
prod 是生产模板，任何一项缺失都意味着部署不完整，必须 fail-fast；
external 是云端实测 profile，坐标由实测者临时注入，兜底值让「忘设变量」
表现为「连不上兜底坐标」而不是「起不来」，失败信息里直接暴露兜底坐标，
反而成了诊断线索（第六章 P7 实测会看到这一幕）。

### 2.4 环境变量名：relaxed binding 与两条供货通道

环境变量给 Spring 属性供货有**两条通道**，名字规则不同：

**通道 A：标准 relaxed binding（宽松绑定）**。Spring Boot 的
`SystemEnvironmentPropertySource` 会把标准属性名变换成环境变量名去查：
`spring.data.redis.port` → `SPRING_DATA_REDIS_PORT`（点换下划线、全大写、
去掉连字符）。这条通道**不需要 yml 里写占位符**——环境变量直接作为
高优先级属性源盖过 yml 里的任何写法。

**通道 B：自定义占位符**。yml 里写 `port: ${REDIS_PORT}`，占位符键名就是
`REDIS_PORT`，解析时直接查环境变量 `REDIS_PORT`（部署模板约定的变量名，
短、好记、与 gavel.env 的 KEY 一一对应）。

两条通道同时存在时谁赢？**通道 A 赢**——因为 `SPRING_DATA_REDIS_PORT`
作为环境变量属性源里的键，优先级高于 profile yml；而 `${REDIS_PORT}` 只是
yml 里的一个待解析字符串，yml 本身排在环境变量后面。下面用实测证明。

### 2.5 实测：三层优先级，同一份 jar 三种结局

探针设计（完整运行环境与诚实声明见第五章）：内嵌 redis-server 实际监听
随机空闲端口（本轮实测为 59639），构造三轮运行，每轮只改
「端口值的供货来源」，观察 Redisson 客户端**实际连到哪个端口**——
连接日志不会说谎，它比任何配置打印都权威。

**第一轮 P2：命令行 vs 两层环境变量。**故意把两个环境变量都设成错误端口
（REDIS_PORT=6390 喂 yml 占位符、SPRING_DATA_REDIS_PORT=6391 走宽松绑定），
命令行 `--spring.data.redis.port=59639` 设成正确值：

```text
RUN=p2-cmdline-priority
PURPOSE=cmdline --spring.data.redis.port beats REDIS_PORT(yml) and SPRING_DATA_REDIS_PORT(env)
EXPECT=up
ENV-INJECTED (demo values; 123456 is DEMO ONLY):
  DB_PASSWORD=123456
  DB_URL=jdbc:h2:mem:gavelprod;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE
  DB_USERNAME=sa
  JVM_OPTS=-Xms256m -Xmx512m -Dfile.encoding=UTF-8
  REDIS_HOST=127.0.0.1
  REDIS_PASSWORD=123456
  REDIS_PORT=6390
  SPRING_DATA_REDIS_PORT=6391
JAVA-ARGV: -Xms256m -Xmx512m -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -jar <APP_HOME>\target\gavel-auction-1.0.0.jar --server.port=59694 --spring.profiles.active=prod --spring.datasource.driver-class-name=org.h2.Driver --spring.data.redis.port=59639
OUTCOME=SERVING health HTTP=200
HEALTH-BODY: {"status":"UP"}
```

Redisson 实际连接日志（逐字摘自运行日志）：

```text
2026-12-14T10:08:54.462+08:00  INFO 7428 --- [gavel-auction] [isson-netty-4-4] o.redisson.connection.ConnectionsHolder  : 1 connections initialized for 127.0.0.1/127.0.0.1:59639
2026-12-14T10:08:54.576+08:00  INFO 7428 --- [gavel-auction] [isson-netty-4-3] o.redisson.connection.ConnectionsHolder  : 24 connections initialized for 127.0.0.1/127.0.0.1:59639
```

连的是命令行指定的 59639——两个错误的环境变量层都被跳过。
**命令行（第 1 层）> 环境变量（第 3 层）> profile yml（第 4 层）**，得证。

**第二轮 P3：环境变量 vs profile yml 占位符。**撤掉命令行端口参数，
REDIS_PORT 仍设错误值 6390（它喂给 yml 的 `${REDIS_PORT}`），
但把标准宽松绑定变量 SPRING_DATA_REDIS_PORT 设成 59639：

```text
RUN=p3-env-priority
PURPOSE=SPRING_DATA_REDIS_PORT (relaxed binding env) beats application-prod.yml ${REDIS_PORT}=6390
EXPECT=up
ENV-INJECTED (demo values; 123456 is DEMO ONLY):
  DB_PASSWORD=123456
  DB_URL=jdbc:h2:mem:gavelprod;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE
  DB_USERNAME=sa
  JVM_OPTS=-Xms256m -Xmx512m -Dfile.encoding=UTF-8
  REDIS_HOST=127.0.0.1
  REDIS_PASSWORD=123456
  REDIS_PORT=6390
  SPRING_DATA_REDIS_PORT=59639
JAVA-ARGV: -Xms256m -Xmx512m -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -jar <APP_HOME>\target\gavel-auction-1.0.0.jar --server.port=59742 --spring.profiles.active=prod --spring.datasource.driver-class-name=org.h2.Driver
OUTCOME=SERVING health HTTP=200
HEALTH-BODY: {"status":"UP"}
```

```text
2026-12-14T10:09:08.848+08:00  INFO 9528 --- [gavel-auction] [isson-netty-4-4] o.redisson.connection.ConnectionsHolder  : 1 connections initialized for 127.0.0.1/127.0.0.1:59639
2026-12-14T10:09:08.944+08:00  INFO 9528 --- [gavel-auction] [isson-netty-4-3] o.redisson.connection.ConnectionsHolder  : 24 connections initialized for 127.0.0.1/127.0.0.1:59639
```

连的是 SPRING_DATA_REDIS_PORT 指定的 59639——yml 里 `${REDIS_PORT}`
解析出来的 6390 根本没被问到。**环境变量（第 3 层）> profile yml（第 4 层）**，
同时证明了通道 A 压过通道 B。

**第三轮 P1：只有 REDIS_PORT 供货。**什么都不覆盖，yml 的 `${REDIS_PORT}`
从环境变量 REDIS_PORT 拿到真实端口，正常连接（第五章正例的启动日志里
可以看到同一条连接证据）。三层链条闭环：**命令行 > 环境变量 > yml 占位符**。

Linux 侧的等价操作示意（本机实测用 PowerShell 注入进程环境变量，语义相同；
下方 bash 写法是服务器上的对应动作，未在本机执行）：

```bash
# 通道 B：喂 yml 占位符（gavel.env 里就是这些 KEY）
export REDIS_PORT=6379
# 通道 A：标准宽松绑定，直接盖过 yml（优先级更高）
export SPRING_DATA_REDIS_PORT=6380
# 命令行：优先级最高，一锤定音
java -jar app.jar --spring.profiles.active=prod --spring.data.redis.port=6381
# 实际生效端口：6381（命令行）> 6380（环境变量）> 6379（yml 占位符）
```

### 2.6 解析发生在什么时候、失败长什么样

占位符解析发生在**容器 refresh 阶段的 Bean 属性绑定时**，不是打包时、
也不是类加载时。这带来两个运维上有用的性质：

1. **改环境变量必须重启进程才生效**：Environment 在启动时快照了进程环境，
   运行中的 java 进程不会感知后来 export 的变量。第七章的
   `systemctl restart` 就是「重新快照 + 重新解析」。
2. **失败信息自带定位线索，但有两种形态**。裸占位符缺失时，最先报什么错
   取决于属性以哪种方式注入 Bean：

   - **`@Value` 注入**：占位符解析器直接抛
     `IllegalArgumentException: Could not resolve placeholder 'DB_URL' in value "${DB_URL}"`——
     哪个键、在哪个配置值里，一目了然。
   - **`@ConfigurationProperties` 绑定**（Boot 自动配置多走这条，如
     RedisProperties、DataSourceProperties）：绑定器对解析不到的占位符
     **保留字面量**继续做类型转换——数值型属性先炸：
     `Failed to bind properties under 'spring.data.redis.port' to int`，
     Reason 是 `NumberFormatException: For input string: "${REDIS_PORT}"`，
     并给出 Origin（哪个文件第几行第几列）；String 型属性则把字面量
     「绑定成功」，失败推迟到使用时（连接池认不出 `"${DB_URL}"` 是 JDBC URL）。

   第五章 P4 实测最先出现的是第二种形态：Bean 依赖链里 Redis 连接工厂
   先于数据源创建，port 的 int 绑定失败率先拦截启动。所以**不要预设报错
   一定是 Could not resolve placeholder**——两种形态都是 fail-fast，
   都自带精确定位线索。顺着线索里的键名查注入链
   （gavel.env 有没有这个 KEY → EnvironmentFile 路径对不对 → 文件权限
   能不能读 → 值是不是 CHANGE_ME 没替换），四步定位（第八章速查表）。

不用 fail-fast 会怎样：假设 prod 的 `${DB_PASSWORD}` 写成 `${DB_PASSWORD:}`，
忘注入时应用「成功启动」，健康检查可能全绿（连接池懒初始化），
直到第一个登录请求才报数据库认证失败——故障从「发布拦截」劣化成「线上事故」。
这就是 prod 模板全裸占位符的原因。

## 三、环境文件模板与放置：从 CHANGE_ME 到服务器上的 600 权限真值文件

### 3.1 模板全文：gavel.env.example

仓库里入库的只有这份模板——全部敏感值是 CHANGE_ME 占位，可以安全公开。
逐字注入（与仓库文件一字不差，注释里已写明每条纪律的事故先例）：

```bash
# ============================================================
# 【文章 27-18】gavel-auction 生产环境变量模板（systemd EnvironmentFile 格式）。
#
# 作用：application-prod.yml 里所有 ${DB_URL}/${REDIS_PASSWORD} 等占位符，
#   最终都从本文件注入的真实值解析。配置与代码分离后，同一份 jar 可以
#   不改一行代码地部署到任何环境——环境差异全部收敛在这一个文件里。
# 为什么需要它：把密码写进 yml/jar 意味着密码进代码库、进镜像层、进构建日志，
#   任何拿到仓库或镜像的人都等于拿到数据库；环境变量文件只存在于服务器侧。
# 不用会怎样：prod profile 启动时占位符解析失败，直接抛
#   IllegalArgumentException: Could not resolve placeholder 'DB_URL'。
#
# 使用纪律（三条铁律，逐条都有事故先例）：
# 1. 复制为 /opt/gavel/config/gavel.env 后填真实值；真实文件权限必须 600
#    （chmod 600，只有属主可读写），属主为运行服务的 gavel 账号。
#    不设 600 的后果：同机任何低权限账号都能 cat 出数据库密码。
# 2. 真实 gavel.env 绝不提交进代码库（.gitignore 必须覆盖），
#    入库的只有本 .example 模板——模板里全部是 CHANGE_ME 占位，可安全公开。
# 3. 本文件必须 LF 换行（Linux 格式）。CRLF 的后果：systemd 把行尾 \r
#    当成值的一部分，密码变成 "CHANGE_ME\r"，认证永远失败且极难排查。
#
# 格式说明：EnvironmentFile 是简单的 KEY=VALUE 行格式，不做 shell 展开，
#   值里不要写 $OTHER_VAR 引用其他变量（不会被解析）；# 开头是注释行。
# ============================================================

# ---- MySQL 连接（prod profile 的 spring.datasource.*）----
# DB_URL：JDBC 连接串。库名 gavel 需预先建好（utf8mb4），表结构由发布流程
#   管理——prod 的 sql.init.mode=never，应用启动不会自动建表灌数据。
#   占位 <你的数据库地址>：数据库与应用同机时填 127.0.0.1，异机填内网地址。
#   useSSL=false 仅限内网可信链路；跨公网必须改 true 并配证书。
#   serverTimezone=Asia/Shanghai 避免驱动与服务器时区不一致导致时间偏移 8 小时。
DB_URL=jdbc:mysql://<你的数据库地址>:3306/gavel?useSSL=false&serverTimezone=Asia/Shanghai&characterEncoding=utf8&allowPublicKeyRetrieval=true
# DB_USERNAME：应用专用账号，只授予 gavel 库的 DML 权限（SELECT/INSERT/UPDATE/DELETE），
#   不给 DROP/GRANT——账号被攻破时损失面最小。不要用 root 连业务库。
DB_USERNAME=CHANGE_ME
# DB_PASSWORD：CHANGE_ME 仅提示"部署时必须替换"。生产必须强随机密码，
#   生成方式：openssl rand -base64 24（24 字节随机数的 base64，约 32 字符）。
#   演示密码 123456 仅演示用，生产必须强随机密码（openssl rand -base64 24）。
DB_PASSWORD=CHANGE_ME

# ---- Redis 连接（prod profile 的 spring.data.redis.*）----
# REDIS_HOST：与应用同机部署时填 127.0.0.1（redis-production.conf 的 bind
#   也只放行回环，两者配套）；异机部署填内网地址并同步调整 Redis 的 bind。
REDIS_HOST=127.0.0.1
# REDIS_PORT：与 redis-production.conf 的 port 一致，默认 6379。
REDIS_PORT=6379
# REDIS_PASSWORD：必须与 redis-production.conf 的 requirepass 完全一致，
#   否则应用启动后所有 Redis 操作报 NOAUTH/WRONGPASS。
#   演示密码 123456 仅演示用，生产必须强随机密码（openssl rand -base64 24）。
REDIS_PASSWORD=CHANGE_ME

# ---- JVM 启动参数（gavel.service 的 ExecStart 以 $JVM_OPTS 展开本变量）----
# 作用：把堆大小/元空间/编码一次性收敛到环境文件，调参不用改 unit 文件
#   （改 unit 要 daemon-reload，改 env 只需 restart）。
# -Xms512m -Xmx512m：初始堆=最大堆，避免运行期堆扩容带来的停顿抖动；
#   512m 是单实例小型服务的预算值，按机器内存与压测结果调整。
#   不设 -Xmx 的后果：JVM 按宿主机物理内存的 1/4 做默认上限，
#   多服务混部的小内存机器上会被 OOM Killer 直接杀掉。
# -XX:MaxMetaspaceSize=256m：给类元数据封顶，防止反射/动态代理类无限加载
#   吃光 native 内存（Redisson/Lettuce 都会生成动态类）。
# -Dfile.encoding=UTF-8：JDK18+ 默认已是 UTF-8，显式声明防旧参数覆盖，
#   保证中文日志/响应在任何 locale 的服务器上都不乱码。
# -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath：OOM 时自动留现场，
#   不留 dump 的后果：OOM 后进程重启，证据消失，问题永远无法复盘。
#   目录必须存在且 gavel 账号可写，否则 dump 静默失败。
JVM_OPTS=-Xms512m -Xmx512m -XX:MaxMetaspaceSize=256m -Dfile.encoding=UTF-8 -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=/opt/gavel/logs
```

### 3.2 逐变量速览：作用与不设的后果

模板注释已经很详细，这里用一张表收拢「变量 → 喂给哪个占位符 → 不填/填错的后果」：

| 变量 | 喂给 prod yml 的 | 作用 | 不填/填错的后果 |
| --- | --- | --- | --- |
| DB_URL | `${DB_URL}` → spring.datasource.url | JDBC 连接串：数据库地址/端口/库名/连接参数 | 裸占位符缺失 → 启动失败（String 型字面量绑定、建连接时炸，两种失败形态见 2.6）；地址错 → 连接超时或连到错误库 |
| DB_USERNAME | `${DB_USERNAME}` → spring.datasource.username | 应用专用数据库账号（只授 DML，不给 DROP/GRANT，不用 root） | 缺失 → 启动失败；用 root → 账号被攻破时损失面扩大到整个数据库实例 |
| DB_PASSWORD | `${DB_PASSWORD}` → spring.datasource.password | 数据库口令，必须强随机（openssl rand -base64 24） | 缺失 → 启动失败；CHANGE_ME 没替换 → 数据库认证失败；弱口令 → 被撞库 |
| REDIS_HOST | `${REDIS_HOST}` → spring.data.redis.host | Redis 地址；同机部署填 127.0.0.1，与 redis-production.conf 的 bind 配套 | 缺失 → 启动失败；填错 → Redisson 初始化连不上，启动失败 |
| REDIS_PORT | `${REDIS_PORT}` → spring.data.redis.port | Redis 端口，与服务器 port 一致（默认 6379） | 缺失 → 启动失败（int 绑定 NumberFormatException，第五章 P4 实测形态）；不一致 → 连接拒绝 |
| REDIS_PASSWORD | `${REDIS_PASSWORD}` → spring.data.redis.password | 必须与 Redis 服务器 requirepass **完全一致**（一个字符都不能差，包括看不见的 \r） | 缺失 → 启动失败；不一致 → NOAUTH/WRONGPASS（Redis 5.0 措辞为 ERR invalid password），所有 Redis 操作失败 |
| JVM_OPTS | 不进 yml——被 gavel.service 的 ExecStart 以 `$JVM_OPTS` 展开成 java 参数 | 堆/元空间/编码/OOM 留现场，一次性收敛到环境文件 | 不设 -Xmx → JVM 默认取宿主机物理内存 1/4，小内存混部机器被 OOM Killer 杀；不设 HeapDumpPath → OOM 后证据消失 |

注意 JVM_OPTS 的特殊性：它不是给 Spring 占位符供货的，而是给 **systemd
的 ExecStart 变量展开**供货的——第四章详解这个「按空白拆词」语义。

还有一处注释要按第二章 2.6 理解：模板头部「不用会怎样」写的是
`Could not resolve placeholder 'DB_URL'`——那是 `@Value` 注入的经典形态。
Boot 自动配置实际走 `@ConfigurationProperties` 绑定，缺注入时**最先**报什么错
取决于绑定路径与 Bean 创建顺序：第五章 P4 实测最先炸的是 int 型端口的
NumberFormatException，而不是 DB_URL。两种形态都是启动即失败（fail-fast），
都自带精确定位线索，结论不变，只是报错长相不同。

### 3.3 放置：复制为服务器侧真值文件，权限 600

以下命令是 **Linux 服务器侧操作**（本机无 Linux/systemd，未真跑；
与 gavel.service/deploy.sh 的路径约定逐字对应）：

```bash
# 1. 建目录（config 与 releases 平级——发布只动 releases，config 永不覆盖）
sudo install -d -o gavel -g gavel /opt/gavel/config

# 2. 从模板复制出真值文件（模板随代码仓库到达服务器，真值文件只在这里诞生）
sudo cp /path/to/repo/deploy/gavel.env.example /opt/gavel/config/gavel.env

# 3. 编辑填真实值：CHANGE_ME 全部替换；<你的数据库地址> 按实际拓扑填写
sudo -u gavel vi /opt/gavel/config/gavel.env

# 4. 权限收口：600 = 只有属主可读写；属主必须是运行服务的 gavel 账号
sudo chown gavel:gavel /opt/gavel/config/gavel.env
sudo chmod 600 /opt/gavel/config/gavel.env

# 5. 验证：ls -l 应显示 -rw------- 1 gavel gavel
ls -l /opt/gavel/config/gavel.env
```

每一步的「为什么」：

- **为什么放 /opt/gavel/config 而不是 releases 里**：发布脚本每次新建
  `releases/<时间戳>` 目录并切换符号链接（第七章），config 在版本目录之外，
  **发布永远碰不到它**——真值文件的生命周期与代码版本解耦。
- **为什么 600**：环境文件里是数据库与 Redis 的明文口令。644（同机其他
  账号可读）意味着任何低权限账号 `cat` 一下就拿到全部秘密；600 把读取面
  收敛到 gavel 账号与 root。不设的后果不是「可能泄密」，是「同机即泄密」。
- **为什么属主是 gavel**：systemd 以 User=gavel 启动进程，进程要能读这个
  文件。属主 root + 600 的话 gavel 读不了，服务启动前就失败（第八章
  「权限属主」条）。反过来属主 gavel 也保证了 gavel 账号被攻破时
  攻击者能读到的秘密本来就属于它的职责范围，没有额外提权收益。
- **为什么真值文件只在服务器侧诞生**：本地开发机、CI 构建机都不需要
  生产真值——CI 用 services 容器起临时 Redis（第 23 篇），本地用 H2+内嵌
  Redis（第六章）。真值的存在范围越小，泄密面越小。

### 3.4 .gitignore 覆盖：防「手滑入库」的第二道闸

真值文件不在仓库目录里，正常情况永远不会被提交。但事故往往来自「手滑」：
有人把服务器上的 gavel.env 拷回本地仓库目录排查问题，然后 `git add .`。
所以 .gitignore 必须兜底。仓库根 .gitignore 已有「敏感配置」专区
（覆盖 application-local.yml、deploy/prod.env、*.pem 等模式）；
针对本工程的环境文件，建议追加：

```gitignore
# 真实环境文件绝不入库（模板 .example 除外——它全是 CHANGE_ME，必须入库）
gavel.env
*.env
!*.env.example
```

三行的分工：`gavel.env` 精确挡住本工程的真值文件名；`*.env` 泛化挡住
任何环境文件变体；`!*.env.example` 反向豁免模板——**模板必须入库**，
否则新机器部署连「该填哪些变量」都不知道。

验证与补救：

```bash
# 验证某路径是否被忽略（-v 显示命中的规则行）
git check-ignore -v deploy/gavel.env
# 已经手滑入库怎么办：见第八章——先轮换密码，再清历史，顺序不能反
```

不用 .gitignore 兜底的后果：一次 `git add .` 就把明文口令写进 git 历史，
之后即使删除文件，历史提交里永远能翻出来——补救成本从「零」变成
「轮换全部口令 + 重写历史 + 强制推送协调」。

### 3.5 LF 换行纪律：CRLF 是怎么把密码变成永远认证失败的

模板注释里的第三条铁律值得单独展开，因为它是**最隐蔽**的一类故障：

- **机制**：EnvironmentFile 按行读 KEY=VALUE。Windows 编辑器保存的 CRLF
  文件每行末尾是 `\r\n`；按 `\n` 切行后，`\r` 留在值尾部——密码从
  `CHANGE_ME` 变成 `CHANGE_ME\r`。`\r` 是不可见字符，`cat` 看起来一切正常，
  `echo $REDIS_PASSWORD` 也「看起来」正常，但 Redis 服务端收到的 AUTH
  参数多了一个字节，认证永远失败。
- **检测**（Linux 侧）：`cat -A gavel.env` 会把 `\r` 显示为 `^M`——
  行尾出现 `^M$` 就是 CRLF；`file gavel.env` 输出含 "CRLF line terminators"
  也是同一结论。
- **修复**：`sed -i 's/\r$//' gavel.env` 或 `dos2unix gavel.env`。
- **预防**：仓库 .gitattributes 对 `*.env` 声明 `text eol=lf`；
  编辑器对服务器文件统一 LF；模板本身以 LF 入库（本工程模板已做
  字节级校验：CR 计数为 0）。

第五章 P5/P6 会用**字节级 hexdump + 真实 AUTH 失败日志**（Redis 5.0 措辞
ERR invalid password，Redis 6+ 为 WRONGPASS）把这个陷阱完整复现一遍：
同一个文件，密码行 CRLF 则认证失败，LF 则启动成功。

### 3.6 小结：放置纪律一张图

```text
仓库（公开）                服务器（私有）
gavel.env.example  ──cp──►  /opt/gavel/config/gavel.env
  全 CHANGE_ME                填真实值（仅服务器侧）
  LF 换行                     chown gavel:gavel + chmod 600
  必须入库                    绝不入库（.gitignore 兜底）
  .gitattributes eol=lf       cat -A 验证无 ^M
```

下一章看 systemd 怎么把这个文件变成 java 进程的环境变量——
以及 unit 文件里每个相关配置项的作用与不设的后果。

## 四、systemd 注入：EnvironmentFile 语义与 gavel.service 逐项

> 诚实标注：本机是 Windows，没有 systemd。本章对 unit 文件做**逐行静态审查**
> （文件随仓库逐字给出），EnvironmentFile 的关键语义（字面解析、缺文件前置失败、
> 值污染）在第五章用 PowerShell 探针**复现**——复现的是语义等价物，
> 不是 systemd 本身；涉及 systemd 特有行为的描述均标注「预期行为」。

### 4.1 unit 文件全文：gavel.service

安装位置 /etc/systemd/system/gavel.service，逐字注入：

```ini
# ============================================================
# 【文章 27-18】systemd 服务单元：把 java 进程交给操作系统托管。
# 作用：开机自启、崩溃自动拉起、统一日志、标准化启停命令。
# 没有它：进程挂了没人知道，机器重启服务就消失，日志散落各处，
#   启停靠手敲 nohup/kill，每次操作都是一次事故机会。
# 四问（方案级）：
#   为什么用 systemd 而不是 nohup+脚本？——systemd 是 Ubuntu 24.04 的
#     1 号进程原生监管器：进程退出即感知、按策略拉起、日志进 journald、
#     开机依赖排序（网络/数据库就绪后再起应用），这些 nohup 全都没有。
#   替代方案边界：容器编排（Kubernetes/Docker Swarm）在多实例弹性伸缩、
#     滚动发布、跨机调度上更优；单机单实例场景 systemd 更轻更直接，
#     本模板面向单机部署，多实例时迁移到编排层。
#   为什么非 root？——进程被攻破时攻击者只拿到 gavel 账号权限，
#     读不了 /etc/shadow、装不了系统级后门，损失面最小。
# 安装位置：/etc/systemd/system/gavel.service
# 安装命令：sudo systemctl daemon-reload && sudo systemctl enable --now gavel
# ============================================================

[Unit]
Description=Gavel Auction Service (fictional auction demo)
# Wants+After 网络就绪目标：数据库/Redis 可能在另一台机器上，
# 网络没就绪就启动会让连接池初始化失败。Wants 是弱依赖（网络目标失败
# 不连带本服务失败），After 只排顺序——两者必须成对写，只写 After
# 不会把 network-online.target 拉进本次启动事务。
Wants=network-online.target
After=network-online.target

[Service]
# Type=exec：进程完成 fork+exec 即视为"已启动"。
# 为什么不用 Type=notify（云端实测踩坑，必须写进注释）：
#   notify 类型要求主进程主动调 sd_notify 发送 READY=1，systemd 收到才判启动成功。
#   Spring Boot 应用不实现 sd_notify 协议；官方 Redis 8.2 deb 的二进制虽然支持，
#   但也必须在 redis.conf 显式 supervised systemd 才会发 READY=1——
#   否则 Type=notify 单元等不到通知，直接判 Result: protocol 失败并杀掉进程，
#   Restart=always 场景下 5 次循环触发 systemd 限流（Start request repeated too quickly），
#   解除限流要 systemctl reset-failed。Java 侧同理：不发通知就用 notify 类型必挂，
#   所以这里用 exec，Redis 侧模板用 supervised systemd + notify 配套。
Type=exec
# 专用低权限账号运行，绝不用 root。账号预先创建：
#   sudo useradd --system --home-dir /opt/gavel --shell /usr/sbin/nologin gavel
# --system 建系统账号（无登录 shell、UID 落在系统区间），nologin 禁止交互登录。
User=gavel
Group=gavel
# 工作目录：相对路径（如日志、临时文件）的落点，固定在应用根目录便于排查。
WorkingDirectory=/opt/gavel
# 敏感配置从环境文件注入（模板见 gavel.env.example）。真实文件 600 权限、
# 属主 gavel、不入库。前缀 - 表示"文件缺失不阻止启动"——这里故意不加 -：
# 缺了环境文件 prod 占位符必然解析失败，让 systemd 在启动前就报明确错误，
# 比应用启动到一半抛 Could not resolve placeholder 更好定位。
EnvironmentFile=/opt/gavel/config/gavel.env
# ExecStart 三要素：
# 1. $JVM_OPTS：systemd 对不带引号的 $VAR 做"按空白拆词"展开，
#    环境文件里的整串 JVM 参数在这里变成多个独立 argv（这正是我们要的）。
# 2. /opt/gavel/current/app.jar：current 是指向 releases/<时间戳> 的符号链接，
#    发布脚本只切换链接即可换版本/回滚，unit 文件永远不用改。
# 3. --spring.profiles.active=prod 激活全 env 占位的生产配置；
#    --server.address=127.0.0.1 让应用只监听回环——公网唯一入口是 Nginx，
#    8080 不暴露到外网（云安全组/防火墙之外的第二道纵深防御）。
ExecStart=/usr/bin/java $JVM_OPTS -jar /opt/gavel/current/app.jar --spring.profiles.active=prod --server.address=127.0.0.1
# 崩溃/异常退出后自动拉起；on-failure 只在"非正常退出"时重启，
# 管理员 systemctl stop 的正常停止不会被拉起（always 会连正常停止也拉起，
# 造成"停不掉"的运维困惑）。RestartSec=10 给 10 秒冷却，
# 防止启动即崩的缺陷版本疯狂重启刷爆日志、吃满 CPU。
Restart=on-failure
RestartSec=10
# SIGTERM 触发 Spring 优雅停机；JVM 收到 SIGTERM 的退出码是 143（128+15）。
# 不声明 SuccessExitStatus=143 的后果：每次正常停机都被 systemd 记为
# failed（Result: exit-code），监控误报、Restart 策略误触发。
SuccessExitStatus=143
# 停机总预算 30 秒：必须大于应用内优雅停机等待上限 20 秒
# （spring.lifecycle.timeout-per-shutdown-phase=20s，等在途请求处理完）。
# 设得比应用内等待短的后果：请求还在收尾就被 SIGKILL 强杀，
# 客户端收到连接重置，优雅停机形同虚设。超时后 systemd 才发 SIGKILL 兜底。
TimeoutStopSec=30
# 标准输出与错误统一交 journald：journalctl -u gavel 一条命令看全部日志，
# 自带时间戳/轮转/按单元过滤。不配日志落盘的后果：nohup.out 无限膨胀
# 吃满磁盘，或者日志直接丢失无从排查。
StandardOutput=journal
StandardError=journal
# journald 里的单元标识：journalctl -t gavel 也能按此标签过滤。
SyslogIdentifier=gavel
# ---- 安全加固（纵深防御，每项都限制被攻破后的破坏面）----
# 禁止进程及其子进程再获得新特权（setuid 位失效），堵死提权路径。
NoNewPrivileges=true
# /usr /boot /etc 只读：即使进程被攻破也改不了系统二进制与配置。
ProtectSystem=full
# /home /root 不可见：业务进程不需要任何用户家目录。
ProtectHome=true
# 独立 /tmp 命名空间：与其他服务的临时文件互相不可见，防临时文件竞态攻击。
PrivateTmp=true
# 文件描述符上限：默认 1024 在高并发下会 Too many open files
# （每个 TCP 连接/每个 jar 内嵌资源都占 fd），65536 给足余量。
LimitNOFILE=65536

[Install]
# enable 后挂到多用户目标：开机自启。不写 [Install] 的单元无法 enable。
WantedBy=multi-user.target
```

### 4.2 EnvironmentFile：把文件变成进程环境的那一行

```ini
EnvironmentFile=/opt/gavel/config/gavel.env
```

作用：systemd 在**每次启动服务时**读取该文件，把每行 KEY=VALUE 放进
即将 exec 的 java 进程的环境块。java 进程出生后，Spring Boot 把这块
环境收进 Environment 的 systemEnvironment 属性源——第二章的解析链
从这里接上。

解析语义（与 shell 的三点关键区别）：

1. **不做 shell 展开**：值里写 `$OTHER_VAR` 不会被替换成另一个变量的值，
   写 `$(date)` 也不会执行命令——它就是字面字符串。模板注释里专门警告了
   这一点。不设防的后果：有人按 .bashrc 的习惯写 `DB_PASSWORD=$REAL_PASS`，
   应用拿到的密码是字面量 `$REAL_PASS`，认证失败且一脸茫然。
2. **值按字面保留**：行尾的 `\r` 会留在值里（第三章 CRLF 陷阱的机制根源，
   第五章 P5 实测复现）。
3. **# 开头是注释行**，空行忽略——所以模板里可以写大段纪律注释。

### 4.3 故意不加 `-` 前缀：让缺文件在启动前就炸

systemd 允许 `EnvironmentFile=-/path`（前缀减号）表示「文件缺失不阻止启动」。
本模板**故意不加**，unit 注释里写明了理由：

- 加了 `-`：文件缺失 → 服务照常启动 → java 进程没有任何 DB_*/REDIS_* →
  prod 裸占位符绑定失败 → 应用启动被拦截（两种失败形态见 2.6，
  第五章 P4 实测）。失败发生在**应用层**，日志混在 Spring 启动输出里。
- 不加 `-`（本模板）：文件缺失 → systemd 在 exec 之前就失败，
  journalctl 里是明确的「Failed to load environment files」类错误
  （预期行为，静态审查结论），java 根本没出生。失败发生在**监管层**，
  一眼定位到「文件没就位」，而不是「配置解析出错」。

两种失败的区别与排查路径，第八章有对照表；第五章 P0 复现了
「缺文件 → 启动前拦截」的语义（探针在 java 启动前检查文件存在性，
不存在即中止并记录——与 systemd 的 fail-fast 同构）。

### 4.4 ExecStart 三要素：变量展开、符号链接、profile 激活

```ini
ExecStart=/usr/bin/java $JVM_OPTS -jar /opt/gavel/current/app.jar --spring.profiles.active=prod --server.address=127.0.0.1
```

**要素一：`$JVM_OPTS` 的按空白拆词展开。**systemd 对 ExecStart 里
**不带引号**的 `$VAR` 做「按空白拆词」：环境文件里的一整串
`-Xms512m -Xmx512m -XX:MaxMetaspaceSize=256m ...` 被拆成多个独立 argv
传给 java——这正是我们要的。两个反例：

- 写成 `"$JVM_OPTS"`（带引号）：整串变成**一个** argv，java 收到一个
  以 `-Xms512m -Xmx512m...` 开头的巨型「参数」，直接报 Unrecognized option。
- 环境文件里不设 JVM_OPTS：`$JVM_OPTS` 展开为空，java 用默认堆
  （宿主机物理内存的 1/4）——小内存混部机器上被 OOM Killer 杀掉的
  经典事故（模板注释已写明）。

第五章 P1 的探针 runner 用同样的拆词语义处理演示 env 文件里的 JVM_OPTS
（上下文文件里 JAVA-ARGV 一行可见拆词结果），语义复现与真跑的区别已标注。

**要素二：`/opt/gavel/current/app.jar` 符号链接。**current 指向
releases/<最新时间戳>，发布脚本只切换链接（第七章）。收益：unit 文件
永远不用改——改 unit 要 daemon-reload，切链接只要 restart。

**要素三：`--spring.profiles.active=prod`。**命令行参数激活 prod profile，
application-prod.yml 才被装载为高优先级属性源。不写它的后果：应用走默认
application.yml——H2 内存库 + localhost:6379，「生产服务」连的是开发配置，
而且**能正常启动**，是最危险的一类静默错误。`--server.address=127.0.0.1`
让应用只监听回环，公网唯一入口是 Nginx（第 21 篇），8080 不暴露外网。

### 4.5 WorkingDirectory 与低权限账号

- `WorkingDirectory=/opt/gavel`：相对路径（日志、临时文件）的落点固定，
  排查时不用猜「进程当时在哪个目录」。不设的后果：相对路径落到 /，
  文件散落根目录，且 ProtectSystem 等加固可能让它不可写。
- `User=gavel` / `Group=gavel`：专用系统账号（useradd --system --shell
  /usr/sbin/nologin，unit 注释给了完整命令）。进程被攻破时攻击者只拿到
  gavel 权限：读不了 /etc/shadow、装不了系统级后门。用 root 跑的后果：
  一个 RCE 漏洞 = 整台机器沦陷。
- 账号与文件权限的配套：gavel.env 属主 gavel + 600（第三章），
  进程以 gavel 运行才读得到——**属主、权限、运行账号三者必须一致**，
  错一个就是启动前失败或泄密面扩大。

### 4.6 与注入相关的其余各项（速览）

| 配置项 | 作用 | 不设/设错的后果 |
| --- | --- | --- |
| Type=exec | fork+exec 完成即判「已启动」；Spring Boot 不实现 sd_notify，不能用 notify | 用 notify → 等不到 READY=1 → Result: protocol 失败 → 重启限流（unit 注释含完整事故链） |
| Restart=on-failure + RestartSec=10 | 异常退出自动拉起，10 秒冷却 | always 会连正常 stop 也拉起（「停不掉」）；无冷却则坏版本疯狂重启刷爆日志 |
| SuccessExitStatus=143 | SIGTERM 优雅停机的退出码 143 记为成功 | 每次正常停机被记 failed，监控误报、Restart 误触发 |
| TimeoutStopSec=30 | 停机预算 30s > 应用内优雅停机等待 20s | 设短了 → 请求还在收尾就被 SIGKILL，客户端收到连接重置 |
| StandardOutput/Error=journal | 日志统一进 journald，journalctl -u gavel 一条命令全看 | nohup.out 无限膨胀吃满磁盘，或日志丢失无从排查 |
| NoNewPrivileges/ProtectSystem/ProtectHome/PrivateTmp | 纵深防御四件：禁提权、系统目录只读、家目录不可见、独立 /tmp | 被攻破后的破坏面逐项扩大 |
| LimitNOFILE=65536 | 文件描述符上限 | 默认 1024 高并发下 Too many open files |
| Wants+After=network-online.target | 网络就绪后再起应用（弱依赖+排序成对写） | 异机数据库场景连接池初始化失败 |

### 4.7 注入时机：什么时候重新读文件

systemd **每次启动服务时**重新读 EnvironmentFile。由此得到运维上最重要的
一张对照表：

| 改了什么 | 需要执行 | 为什么 |
| --- | --- | --- |
| gavel.env 的值（换密码/换坐标） | `systemctl restart gavel` | 重启时重新读文件、重新注入、Spring 重新解析 |
| gavel.service 本身（改 ExecStart 等） | `systemctl daemon-reload` + `systemctl restart gavel` | unit 文件由 systemd 管理器缓存，必须先 reload 再 restart |
| 只 daemon-reload 不 restart | 无效 | 运行中的进程环境是出生时的快照，不会热更新 |

不用 restart 而试图「热生效」的后果：改了密码但进程还拿着旧密码，
下一次 Redis/DB 重连时认证失败——故障延迟爆发，比立即失败更难排查。

下一章把整条链拼起来真跑：模板 → 演示 env → 进程环境 → Spring 解析 →
客户端建连接，正例、缺变量反例、缺文件反例、CRLF 反例一次看全。

## 五、完整链路正反例实测：演示值真跑，解析机制看得见

### 5.1 探针环境与诚实声明（先读这个再看实测）

本章把前四章的机制拼成一条完整链路真跑：**环境文件 → 进程环境 →
Spring 占位符解析 → 客户端拿坐标建连接**。先交代运行环境，每一处替代
都明确标注：

- **写作机器是 Windows**，没有 systemd、没有真实 MySQL、没有生产版 Redis。
- 被测产物是「落槌拍卖行」工程的**隔离副本 jar**（与仓库代码逐字一致，
  副本上 `mvn verify` 全绿：512 个测试 0 失败 0 错误，本地 Windows 口径
  37 跳过；云端无条件口径 512/0/0/0 见第六章）。
- **数据库用 H2 内存库替代 MySQL**：演示 env 文件里 DB_URL 指向
  `jdbc:h2:mem:gavelprod;MODE=MySQL`，并用命令行
  `--spring.datasource.driver-class-name=org.h2.Driver` 覆盖 prod 模板
  硬编码的 MySQL 驱动——这个覆盖动作本身就在演示「命令行是最高优先级
  属性源」（第二章）。真实生产时 DB_URL 是真实 MySQL 连接串、驱动保持
  `com.mysql.cj.jdbc.Driver`，不需要任何覆盖。
- **Redis 用内嵌 redis-server 5.0.14.1 替代**：从本地 Maven 仓库的
  embedded-redis jar 里提取 Windows 二进制，监听随机空闲端口（本轮 59639），
  `requirepass` 设演示密码。**演示密码 123456 仅演示用**，生产必须强随机
  密码（`openssl rand -base64 24`）。
- **systemd 语义用 PowerShell runner 复现**：KEY=VALUE 字面解析（值不
  trim、不做 shell 展开）、JVM_OPTS 按空白拆词进 argv、缺文件在 java
  启动前拦截——复现的是与 EnvironmentFile **语义等价**的行为，不是
  systemd 本身。涉及 systemd 特有行为的描述均标注「预期行为」。

**所以本章演示的是「占位符解析机制」，不是真实生产连接。** 机制链路
每一环都与生产同构：换掉演示值、换掉 H2/内嵌替代，就是真实生产的样子。

链路全景（探针 runner 的实际动作）：

```text
demo-prod-lf.env (KEY=VALUE, LF)
   │  runner 逐行字面解析（# 注释跳过，值不 trim、不展开 $VAR）
   ▼
进程环境变量块（Set-Item Env: → Start-Process java 继承）
   │  java 出生，Spring Boot 把环境块收进 Environment
   ▼
systemEnvironment 属性源（优先级高于一切 yml）
   │  容器 refresh，Bean 绑定时解析 ${DB_URL}/${REDIS_PORT}/...
   ▼
RedisProperties / DataSourceProperties 拿到真实坐标
   │  Redisson 建连接池、Hikari 建数据库连接
   ▼
health 端点全 UP ← 连接不会说谎，它比任何配置打印都权威
```

### 5.2 演示环境文件与内嵌 Redis 坐标

演示 env 文件与 gavel.env.example 格式完全一致（KEY=VALUE、# 注释、
不做 shell 展开），只是把 CHANGE_ME 换成演示值、把真实坐标换成 H2/内嵌
替代坐标。逐字注入（LF 换行）：

```text
# ============================================================
# 演示环境文件（第 30 篇第⑤章探针专用，全部为演示值）。
# 用途：复现「环境文件 -> 进程环境 -> Spring 占位符解析」完整链路。
# 诚实声明：本机没有安装真实 MySQL/Redis——
#   DB_URL 指向 H2 内存库（MySQL 兼容模式），REDIS_* 指向内嵌
#   redis-server 5.0.14.1（requirepass 为演示密码）。
#   本文件演示的是「占位符解析机制」，不是真实生产连接；
#   真实生产时 DB_URL 必须是真实 MySQL 连接串（见 gavel.env.example），
#   REDIS_PASSWORD 必须与服务器 requirepass 完全一致。
# 演示密码 123456 仅演示用，生产必须强随机密码（openssl rand -base64 24）。
# 格式与 gavel.env.example 完全一致：KEY=VALUE 行格式，# 开头是注释，
# 不做 shell 展开。REDIS_PORT 的 59639 由探针准备脚本替换为
# 内嵌 Redis 实际监听的随机端口。
# ============================================================
DB_URL=jdbc:h2:mem:gavelprod;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE
DB_USERNAME=sa
DB_PASSWORD=123456
REDIS_HOST=127.0.0.1
REDIS_PORT=59639
REDIS_PASSWORD=123456
# JVM_OPTS：systemd 的 ExecStart 以 $JVM_OPTS 按空白拆词展开本变量；
# 探针 runner 用同样的拆词语义把它变成 java 的多个独立参数。
JVM_OPTS=-Xms256m -Xmx512m -Dfile.encoding=UTF-8
```

内嵌 Redis 的准备记录（二进制来源、端口、口令、就绪握手逐字）：

```text
REDIS-SETUP (demo instance for article 30 probes)
BINARY-ENTRY=redis-server-5.0.14.1-windows-amd64.exe (from embedded-redis-1.4.4.jar in local .m2)
PORT=59639 (random free port, loopback only)
REQUIREPASS=123456 (DEMO ONLY - production: openssl rand -base64 24)
READINESS-TRANSCRIPT (inline AUTH+PING over TCP):
  +OK
  +PONG
  
```

就绪握手是裸 TCP 上发 `AUTH 123456`（演示口令，仅演示用）+ `PING`，
收到 `+OK` + `+PONG`——先确认服务端口令生效，再让应用去连，
排除「服务端没起好」的干扰变量。

### 5.3 P0：环境文件缺失，启动前就拦截

第四章讲过 gavel.service 故意不给 EnvironmentFile 加 `-` 前缀：缺文件
要在 exec 之前失败。探针复现这个语义——runner 在启动 java **之前**检查
文件存在性，不存在即中止，java 根本没出生：

```text
RUN=P0
PURPOSE=EnvironmentFile missing -> unit fails BEFORE ExecStart (semantic replica)
ENV-FILE-PATH=<PROBE_HOME>\no-such-file.env
CHECK: Test-Path -> False
RESULT=ABORT-BEFORE-LAUNCH (java never started; mirrors systemd "Failed to load environment files" pre-launch failure)
NOTE: Windows has no systemd; this run replicates the fail-fast semantics only. The real unit behavior is reviewed statically from gavel.service.
```

对照 systemd 的预期行为：`journalctl -u gavel` 里是「Failed to load
environment files」类错误，失败发生在**监管层**，一眼定位到「文件没就位」。
如果加了 `-` 前缀，失败就推迟到应用层（P4 的形态），排查路径完全不同。
第八章有两类失败的对照表。

### 5.4 P1 正例：演示 env 注入，全链路走通

runner 解析 5.2 的 LF 文件、注入进程环境、启动 java（prod profile +
H2 驱动覆盖 + health 明细开启）。运行上下文逐字注入（环境块、argv、
结局、health 响应体）：

```text
RUN=p1-prod-demo-env
PURPOSE=prod profile + demo env file -> placeholders resolve, app serves
EXPECT=up
ENV-INJECTED (demo values; 123456 is DEMO ONLY):
  DB_PASSWORD=123456
  DB_URL=jdbc:h2:mem:gavelprod;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE
  DB_USERNAME=sa
  JVM_OPTS=-Xms256m -Xmx512m -Dfile.encoding=UTF-8
  REDIS_HOST=127.0.0.1
  REDIS_PASSWORD=123456
  REDIS_PORT=59639
JAVA-ARGV: -Xms256m -Xmx512m -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -jar <APP_HOME>\target\gavel-auction-1.0.0.jar --server.port=59642 --spring.profiles.active=prod --spring.datasource.driver-class-name=org.h2.Driver --management.endpoint.health.show-details=always
OUTCOME=SERVING health HTTP=200
HEALTH-BODY: {"status":"UP","components":{"db":{"status":"UP","details":{"database":"H2","validationQuery":"isValid()"}},"diskSpace":{"status":"UP","details":{"total":170159763456,"free":142645321728,"threshold":10485760,"path":"<APP_HOME>","exists":true}},"ping":{"status":"UP"},"redis":{"status":"UP","details":{"version":"5.0.14.1"}},"ssl":{"status":"UP","details":{"validChains":[],"invalidChains":[]}}}}
```

三个关键读数：

1. **OUTCOME=SERVING health HTTP=200**，HEALTH-BODY 里
   `db` 组件 `database: H2` UP、`redis` 组件 `version: 5.0.14.1` UP——
   数据库和 Redis 两条连接都真实建立并通过健康校验。
2. **JAVA-ARGV** 里 JVM_OPTS 被拆成 `-Xms256m` `-Xmx512m`
   `-Dfile.encoding=UTF-8` 三个独立参数——与 systemd ExecStart 对
   不带引号 `$JVM_OPTS` 的按空白拆词语义一致（第四章）。
3. `--spring.profiles.active=prod` 激活了 prod 模板，所有裸占位符
   从环境块拿到值。

应用日志里的连接证据（逐字摘录）：

```text
2026-12-14T10:08:39.631+08:00  INFO 14952 --- [gavel-auction] [isson-netty-4-4] o.redisson.connection.ConnectionsHolder  : 1 connections initialized for 127.0.0.1/127.0.0.1:59639
2026-12-14T10:08:39.727+08:00  INFO 14952 --- [gavel-auction] [isson-netty-4-3] o.redisson.connection.ConnectionsHolder  : 24 connections initialized for 127.0.0.1/127.0.0.1:59639
```

Redisson 先建 1 条连接、再填满 24 条连接池，目标都是
`127.0.0.1:59639`——正是 env 文件里 REDIS_PORT 供的值。启动完成：

```text
2026-12-14T10:08:42.372+08:00  INFO 14952 --- [gavel-auction] [           main] o.s.b.w.embedded.tomcat.TomcatWebServer  : Tomcat started on port 59642 (http) with context path '/'
2026-12-14T10:08:43.360+08:00  INFO 14952 --- [gavel-auction] [           main] c.example.gavel.GavelAuctionApplication  : Started GavelAuctionApplication in 12.569 seconds (process running for 13.591)
```

Tomcat 监听探针分配的随机端口（避免与本机其他服务冲突），
`Started GavelAuctionApplication in 12.569 seconds`。从文件到连接，
链路闭环。

### 5.5 P4 反例：什么都不注入，启动即失败

撤掉全部环境变量，只激活 prod profile。prod 模板里全是裸占位符，
没有任何兜底——预期启动失败。运行上下文：

```text
RUN=p4-prod-no-env
PURPOSE=prod profile, no env injected -> bare placeholder binding failure (fail-fast; actual form: int bind NumberFormatException, see app log)
EXPECT=fail
ENV-INJECTED (demo values; 123456 is DEMO ONLY):
JAVA-ARGV: -Xms256m -Xmx512m -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -jar <APP_HOME>\target\gavel-auction-1.0.0.jar --server.port=59785 --spring.profiles.active=prod
OUTCOME=EXITED (exit code not captured by runner; authoritative evidence = application log)
```

失败现场（逐字摘录 APPLICATION FAILED TO START 块）：

```text
***************************
APPLICATION FAILED TO START
***************************

Description:

Failed to bind properties under 'spring.data.redis.port' to int:

    Property: spring.data.redis.port
    Value: "${REDIS_PORT}"
    Origin: class path resource [application-prod.yml] from gavel-auction-1.0.0.jar - 25:13
    Reason: failed to convert java.lang.String to int (caused by java.lang.NumberFormatException: For input string: "${REDIS_PORT}")

Action:

Update your application's configuration
```

**注意失败形态与很多文章的预设不同**（第二章 2.6 详解过）：这里最先炸的
不是 `Could not resolve placeholder 'DB_URL'`，而是
`Failed to bind properties under 'spring.data.redis.port' to int`——
Reason 是 `NumberFormatException: For input string: "${REDIS_PORT}"`。
原因：Boot 自动配置走 `@ConfigurationProperties` 绑定，绑定器对解析不到
的占位符保留字面量继续做类型转换，int 型端口先炸；而 Bean 依赖链里
Redis 连接工厂先于数据源创建（日志 WARN 行可见
hammerFallService → idService → stringRedisTemplate →
redisConnectionFactory → RedisProperties 的创建顺序），所以端口绑定
失败率先拦截启动，DB_URL 根本没轮到。

失败信息自带精确坐标：`Origin: class path resource
[application-prod.yml] ... - 25:13`——哪个文件第几行第几列，直接定位到
`port: ${REDIS_PORT}` 那一行。顺着 REDIS_PORT 查注入链（第八章四步法），
而不是漫无目的地翻配置。

**这就是裸占位符的价值**：缺注入时发布流程立刻被拦截，而不是服务带着
错误坐标「成功启动」、故障推迟到第一个业务请求。

### 5.6 P5 反例：CRLF 换行把密码污染成永远认证失败

第三章警告过 LF 纪律，这里用字节级证据 + 真实失败现场展示后果。
对照文件与 5.2 的 LF 版**仅有一处差异**：REDIS_PASSWORD 一行的行尾从
LF 改成 CRLF（模拟「在 Windows 上单独编辑了一行」的真实事故场景）。
runner 的解析与 systemd 同构：按 LF 切行、值按字面保留——CRLF 行的
行尾 `\r` 就留在了值里。解析结果的字节级对照（逐字注入）：

```text
HEX-DUMP of parsed REDIS_PASSWORD value (naive KEY=VALUE parse, value taken literally)
LF file  -> bytes of value:
31 32 33 34 35 36
CRLF file -> bytes of value (trailing 0D is the polluted CR):
31 32 33 34 35 36 0D
ASCII: LF value = "123456" (6 bytes); CRLF value = "123456\r" (7 bytes)
DEMO password 123456 is DEMO ONLY.
```

LF 版密码是 6 字节 `31 32 33 34 35 36`（"123456"，仅演示）；CRLF 版是 7 字节，
多出的 `0D` 就是污染的 CR。**密码「看起来」完全正确**——任何文本编辑器
都不会显示这个隐形字节，`echo $REDIS_PASSWORD` 也看不出异常。

运行上下文（注意 REDIS_PASSWORD 的值显示为 `123456<CR>`）：

```text
RUN=p5-crlf-password
PURPOSE=CRLF line ending pollutes REDIS_PASSWORD with trailing CR -> Redis auth ERR invalid password (Redis 5.0 wording; Redis 6+ reports WRONGPASS)
EXPECT=fail
ENV-INJECTED (demo values; 123456 is DEMO ONLY):
  DB_PASSWORD=123456
  DB_URL=jdbc:h2:mem:gavelprod;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE
  DB_USERNAME=sa
  JVM_OPTS=-Xms256m -Xmx512m -Dfile.encoding=UTF-8
  REDIS_HOST=127.0.0.1
  REDIS_PASSWORD=123456<CR>
  REDIS_PORT=59639
JAVA-ARGV: -Xms256m -Xmx512m -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -jar <APP_HOME>\target\gavel-auction-1.0.0.jar --server.port=59787 --spring.profiles.active=prod --spring.datasource.driver-class-name=org.h2.Driver
OUTCOME=EXITED (exit code not captured by runner; authoritative evidence = application log)
```

应用侧失败现场：Redisson 拿着被污染的密码去 AUTH，服务端拒绝。
顶层异常（逐字摘录）：

```text
Caused by: org.redisson.client.RedisConnectionException: Unable to connect to Redis server: 127.0.0.1/127.0.0.1:59639
```

深挖到根因（逐字摘录最深层 Caused by）：

```text
Caused by: org.redisson.client.RedisException: ERR invalid password. channel: [id: 0xabb27729, L:/127.0.0.1:59798 - R:127.0.0.1/127.0.0.1:59639] command: (AUTH), params: (password masked)
	... 23 common frames omitted
```

`ERR invalid password ... command: (AUTH), params: (password masked)`——
这是 Redis 5.0 的 AUTH 失败措辞（Redis 6+ 报 `WRONGPASS`，语义相同）。
Redisson 把密码打码是安全设计，但服务端明确拒绝：它收到的密码与
requirepass 不一致。应用启动失败，Tomcat 停止，进程退出。

**排查难点**：配置文件里的密码与服务端 requirepass「肉眼完全一致」，
唯一差异是一个不可见字节。如果没有字节级对照（hexdump / `od -c`），
这类故障可以耗掉一整天。第八章给出定位命令。

### 5.7 P6 对照组：同一份文件改回 LF，立刻成功

控制变量法：P6 与 P5 用**同一份 env 内容**，唯一差异是行尾（LF）。
运行上下文：

```text
RUN=p6-lf-password
PURPOSE=identical env file with LF endings -> auth OK, app serves (P5 control group)
EXPECT=up
ENV-INJECTED (demo values; 123456 is DEMO ONLY):
  DB_PASSWORD=123456
  DB_URL=jdbc:h2:mem:gavelprod;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE
  DB_USERNAME=sa
  JVM_OPTS=-Xms256m -Xmx512m -Dfile.encoding=UTF-8
  REDIS_HOST=127.0.0.1
  REDIS_PASSWORD=123456
  REDIS_PORT=59639
JAVA-ARGV: -Xms256m -Xmx512m -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -jar <APP_HOME>\target\gavel-auction-1.0.0.jar --server.port=60322 --spring.profiles.active=prod --spring.datasource.driver-class-name=org.h2.Driver --management.endpoint.health.show-details=always
OUTCOME=SERVING health HTTP=200
HEALTH-BODY: {"status":"UP","components":{"db":{"status":"UP","details":{"database":"H2","validationQuery":"isValid()"}},"diskSpace":{"status":"UP","details":{"total":170159763456,"free":142644805632,"threshold":10485760,"path":"<APP_HOME>","exists":true}},"ping":{"status":"UP"},"redis":{"status":"UP","details":{"version":"5.0.14.1"}},"ssl":{"status":"UP","details":{"validChains":[],"invalidChains":[]}}}}
```

```text
2026-12-14T10:18:09.732+08:00  INFO 22704 --- [gavel-auction] [isson-netty-4-5] o.redisson.connection.ConnectionsHolder  : 1 connections initialized for 127.0.0.1/127.0.0.1:59639
2026-12-14T10:18:09.864+08:00  INFO 22704 --- [gavel-auction] [isson-netty-4-3] o.redisson.connection.ConnectionsHolder  : 24 connections initialized for 127.0.0.1/127.0.0.1:59639
```

AUTH 通过、24 条连接建立、health HTTP=200 全项 UP（redis 5.0.14.1）。
P5 与 P6 对照，唯一变量是行尾——**CRLF 就是全部原因**，铁证。

### 5.8 五轮小结

| 轮次 | 变量 | 结局 | 证明的机制 |
| --- | --- | --- | --- |
| P0 | 环境文件缺失 | java 启动前拦截 | EnvironmentFile 无 `-` 前缀的 fail-fast 语义（复现） |
| P1 | 演示 env 全量注入 | health 200 全 UP，24 连接 | 文件→环境→占位符→连接全链路 |
| P4 | 无任何注入 | int 绑定 NumberFormatException，启动失败 | 裸占位符 fail-fast；失败形态取决于绑定方式 |
| P5 | 密码行 CRLF | AUTH ERR invalid password，启动失败 | 值按字面保留，\r 污染密码 |
| P6 | 同内容 LF | health 200 全 UP | P5 对照组，唯一变量行尾 |

优先级三层实测（P2 命令行压两层环境变量、P3 环境变量压 yml 占位符）
已在第二章给出；external profile 的兜底与注入对比（P7/P8）在第六章。
九轮探针共用同一份 jar、同一个内嵌 Redis 实例，每轮只改一个变量——
所有结论都有逐字日志背书。

## 六、本地、测试、云端对比：同一份 jar 的三种配置哲学

prod 全裸占位符是「生产哲学」，但同一份代码在本地开发、自动化测试、
云端实测时用的是另外两套 profile。本章把三者摆在一起对比——看懂差异，
才算真正理解「配置与代码分离」。

### 6.1 默认 application.yml：本地开发零环境变量

逐字注入默认配置（本地开发与自动化测试共用）：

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

与 prod 模板逐项对照：

| 配置项 | 默认 yml（本地/测试） | prod yml（生产） | 差异的理由 |
| --- | --- | --- | --- |
| 数据库 | H2 内存库 `mem:gavel`，sa/空密码，写死 | `${DB_URL}`/`${DB_USERNAME}`/`${DB_PASSWORD}` 全裸 | 本地要「clone 即跑」，不能要求开发者先装 MySQL |
| 建表灌数据 | `sql.init` 启动即执行 schema+data | `sql.init.mode: never` | 生产表结构由发布流程管理，应用绝不能自动改表 |
| Redis | `localhost:6379` 写死 | `${REDIS_HOST}`/`${REDIS_PORT}`/`${REDIS_PASSWORD}` 全裸 | 本地默认端口即可；生产坐标是环境差异 |
| 连接池 | lettuce 8/8/0/-1ms | lettuce 16/16/4/2s | 生产并发预算更高，借连接有限等待快速失败 |

**默认 yml 里没有一个 `${VAR}`**——本地开发不需要设任何环境变量。
这不是「忘了参数化」，而是刻意的双轨制：便利值写死在默认层，
敏感值裸占位在生产层，profile 激活决定走哪条轨。

### 6.2 测试设施：内嵌 Redis 随机端口，动态坐标最高优先级注入

本地跑测试连 localhost:6379 也不现实——CI 机器上未必有 Redis。
工程的解法是内嵌 redis-server + 动态坐标注入。核心接入器逐字注入
（initialize 方法，容器 refresh 前回调）：

```java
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
```

三个机制要点：

1. **随机端口 + 共享单例**：内嵌实例 JVM 级共享（双检锁懒启动），
   端口随机分配，多个测试类复用同一上下文与同一 Redis，避免每类
   起停进程。坐标通过 `TestPropertyValues.applyTo` 以**最高优先级**
   插入 Environment——比命令行还高，RedisProperties/Redisson 绑定到
   的就是内嵌坐标，默认 yml 的 localhost:6379 被压住。
2. **双通道同步**：同时写 System property——版本守卫等容器外设施
   只能从系统属性/环境变量拿坐标，两处必须一致，否则「守卫探内嵌、
   业务写云端」结论分家。
3. **external 分流**：激活 external profile 时不启动内嵌、不注入
   TestPropertyValues，让云端坐标生效（6.4 节）。

还有一条用实测踩坑换来的纪律（接入器 javadoc 原文要点）：
**绝不向 Environment 注入空字符串 password**——Redisson 自动装配
只判 null 不判空串，`password=""` 会触发 AUTH 空密码，无密码服务端
直接回 `ERR Client sent AUTH, but no password is set`。不设置该属性
保持 null，两端客户端自然跳过 AUTH。这正是第二章 2.3 表格里
「空串与 null 的区别」的实证来源。

### 6.3 本地流水线全绿：默认 profile 的完整验证

本地（Windows）一轮完整流水线的控制台记录逐字注入：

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

mvn verify 全绿 → 提取内嵌 redis-server → 启动 jar → 四个核心 API
探针（登录/拍品详情/出价/排行）全过 → 清理无残留。

**诚实标注一处 quirk**：记录里 health 聚合码是 503 而非 200——那轮
工作目录含中文路径，Windows 内嵌 Redis 的 INFO 输出触发
RedisReactiveHealthIndicator 解析失败，redis 组件被判 DOWN，但应用
本身功能正常（四个 API 探针全过）。这是环境路径问题，不是配置问题；
第五章探针路径无中文，health 200 全项 UP，两处记录对照恰好说明
「健康聚合码要结合组件明细看」。

本地副本构建的测试聚合与门禁结论（逐字摘录）：

```text
[INFO] Results:
[INFO] 
[INFO] Tests run: 512, Failures: 0, Errors: 0, Skipped: 37
```

```text
[INFO] All coverage checks have been met.
[INFO] ------------------------------------------------------------------------
[INFO] BUILD SUCCESS
[INFO] ------------------------------------------------------------------------
[INFO] Total time:  02:04 min
[INFO] Finished at: 2026-12-14T10:07:01+08:00
[INFO] ------------------------------------------------------------------------
```

512 个测试 0 失败 0 错误（本地 Windows 口径 37 跳过，系平台条件
守卫跳过 Windows 不适用项；云端无条件口径 0 跳过见 6.7），JaCoCo
覆盖率门禁通过，BUILD SUCCESS。

### 6.4 external profile：带兜底的云端实测配置

逐字注入 external 配置：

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

与 prod 的「全裸」相反，external **全兜底**：
`${REDIS_HOST:localhost}`、`${REDIS_PORT:16379}`、`${REDIS_PASSWORD:}`。
设计意图（第二章 2.3 已述）：云端实测坐标由实测者临时注入，忘设变量时
表现为「连不上兜底坐标」而不是「起不来」，失败信息直接暴露兜底坐标，
反而成了诊断线索。下面 P7 实测这一幕。

文件头的隔离纪律同样值得照搬到自己工程：实测数据独占 database 15
与业务库物理隔离；键名一律 TEST_PREFIX+runId（每次运行随机）互不踩踏；
收尾 SCAN 分批 UNLINK 只删自己的键；严禁 FLUSHDB/FLUSHALL（清掉别人
数据）、严禁 KEYS *（O(N) 阻塞主线程，生产大库上是事故级操作）。

### 6.5 P7 反例：不注入，兜底坐标拨号失败

external profile、不设任何环境变量。运行上下文：

```text
RUN=p7-external-defaults
PURPOSE=external profile, no env -> ${REDIS_HOST:localhost}/${REDIS_PORT:16379} defaults dial localhost:16379
EXPECT=fail
ENV-INJECTED (demo values; 123456 is DEMO ONLY):
JAVA-ARGV: -Xms256m -Xmx512m -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -jar <APP_HOME>\target\gavel-auction-1.0.0.jar --server.port=60371 --spring.profiles.active=external
OUTCOME=EXITED (exit code not captured by runner; authoritative evidence = application log)
```

失败现场（逐字摘录）：

```text
Caused by: org.redisson.client.RedisConnectionException: Unable to connect to Redis server: localhost/127.0.0.1:16379
```

```text
Caused by: io.netty.channel.AbstractChannel$AnnotatedConnectException: Connection refused: getsockopt: localhost/127.0.0.1:16379
Caused by: java.net.ConnectException: Connection refused: getsockopt
```

`Unable to connect to Redis server: localhost/127.0.0.1:16379` +
`Connection refused: getsockopt`——应用拨的是**兜底坐标** localhost:16379
（本机没有服务监听），不是内嵌 Redis 的 59639。这证明：

1. `${REDIS_HOST:localhost}`/`${REDIS_PORT:16379}` 的冒号兜底真实生效；
2. 失败信息里的坐标就是配置生效值——**报错即诊断**，一眼看出
   「变量没注入，走了兜底」，而不是对着 Could not resolve placeholder
   猜哪个键缺失。

注意数据库侧完全正常（上下文日志里 HikariPool 用默认 yml 的 H2
`mem:gavel` 建池成功）——external 只覆盖 Redis 坐标，数据源继承默认层。

### 6.6 P8 正例：$env: 注入，压过兜底连上真实例

PowerShell 里注入三个环境变量（与 Linux `export` 语义相同）：

```powershell
$env:REDIS_HOST = '127.0.0.1'
$env:REDIS_PORT = '59639'      # 内嵌 Redis 实际监听端口（演示）
$env:REDIS_PASSWORD = '123456' # 演示密码，仅演示用
```

运行上下文：

```text
RUN=p8-external-env
PURPOSE=external profile + env injection -> env overrides yml defaults, connects (database=15)
EXPECT=up
ENV-INJECTED (demo values; 123456 is DEMO ONLY):
  REDIS_HOST=127.0.0.1
  REDIS_PASSWORD=123456
  REDIS_PORT=59639
JAVA-ARGV: -Xms256m -Xmx512m -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -jar <APP_HOME>\target\gavel-auction-1.0.0.jar --server.port=60749 --spring.profiles.active=external --management.endpoint.health.show-details=always
OUTCOME=SERVING health HTTP=200
HEALTH-BODY: {"status":"UP","components":{"db":{"status":"UP","details":{"database":"H2","validationQuery":"isValid()"}},"diskSpace":{"status":"UP","details":{"total":170159763456,"free":142643388416,"threshold":10485760,"path":"<APP_HOME>","exists":true}},"ping":{"status":"UP"},"redis":{"status":"UP","details":{"version":"5.0.14.1"}},"ssl":{"status":"UP","details":{"validChains":[],"invalidChains":[]}}}}
```

连接证据（逐字摘录）：

```text
2026-12-14T10:21:01.579+08:00  INFO 22540 --- [gavel-auction] [isson-netty-4-4] o.redisson.connection.ConnectionsHolder  : 1 connections initialized for 127.0.0.1/127.0.0.1:59639
2026-12-14T10:21:01.700+08:00  INFO 22540 --- [gavel-auction] [isson-netty-4-3] o.redisson.connection.ConnectionsHolder  : 24 connections initialized for 127.0.0.1/127.0.0.1:59639
```

24 条连接建立到 59639，health HTTP=200 全 UP，database=15（external
yml 写死）。环境变量压过 yml 兜底值——第二章优先级表在 external
profile 上同样成立。Linux 侧等价操作就是 `export REDIS_HOST=...` 后
`java -jar app.jar --spring.profiles.active=external`，或把这三个 KEY
写进环境文件由 systemd 注入（第三、四章的机制原样复用）。

### 6.7 云端无条件全绿：真实 Redis 8.2.13 的实测记录

云端侧（Linux + 真实 Redis）已完成**无条件口径**全量实测：不依赖
任何环境前提、不带 failure.ignore、0 跳过。以下摘录引自云侧实测
记录（逐字，非本机运行）：

版本横幅：

```text
[external] 云 Redis 实测版本 redis_version=8.2.13 @ 127.0.0.1:16379（平台 Linux 6.8.0-147-generic x86_64）
```

测试聚合：

```text
[INFO] Results:
[INFO] Tests run: 512, Failures: 0, Errors: 0, Skipped: 0
```

构建结论：

```text
[INFO] BUILD SUCCESS
[INFO] Total time:  09:17 min
[INFO] Finished at: 2026-12-14T09:13:00+08:00
```

JaCoCo 覆盖率（门禁阈值 0.80）：

```text
CLASSES=155
LINE        missed=202  covered=3175  total=3377  COVEREDRATIO=**0.940184**
INSTRUCTION coveredratio=0.952145
BRANCH      coveredratio=0.751904
METHOD      missed=36   covered=1014  ratio=0.965714
```

512/0/0/0、LINE COVEREDRATIO=0.940184 ≥ 0.80 门禁 PASS、BUILD SUCCESS。
云坐标经环境变量注入（REDIS_HOST/REDIS_PORT/REDIS_PASSWORD），
external profile 的兜底设计让同一份 jar 在云侧不改一行代码直连真实
Redis——这正是「一套产物多环境」的实证。

### 6.8 三种 profile 一张表

| | 默认（本地/测试） | external（云端实测） | prod（生产） |
| --- | --- | --- | --- |
| 占位符策略 | 无占位符，便利值写死 | 全兜底 `${VAR:default}` | 全裸 `${VAR}` |
| 数据库 | H2 内存库 | 继承默认 H2 | 真实 MySQL（注入） |
| Redis | 内嵌随机端口（测试设施注入） | 注入云坐标，兜底 localhost:16379 | 注入生产坐标，无兜底 |
| 缺变量时 | 不存在缺变量 | 连兜底坐标失败，报错即诊断 | 启动即失败，发布拦截 |
| 激活方式 | 默认 | `--spring.profiles.active=external` | `--spring.profiles.active=prod` |

三套配置共用同一份 jar、同一套代码——差异全部收敛在「激活哪个 profile +
注入哪些变量」。下一章看生产侧的完整部署操作怎么把这套机制落地。

## 七、部署操作全流程：首次人工准备 + 发布只换 jar

前面六章讲透了机制，本章落到操作：一台全新的 Linux 服务器，从空目录
到服务上线，再到日常发布与回滚，每一步做什么、为什么、不做会怎样。

> 诚实标注：本机是 Windows，本章 Linux 命令均为**服务器侧操作模板**
> （未在本机执行）；deploy.sh 随仓库逐字给出，本机对它做字节级 LF
> 预检与逐行静态审查，bash -n 语法校验在云侧完成（第 23 篇流水线）。

### 7.1 目录约定：四个目录各司其职

```text
/opt/gavel/
├── releases/
│   ├── 20261214-093000/app.jar   ← 每次发布一个独立版本目录
│   └── 20261214-150000/app.jar
├── current -> releases/20261214-150000   ← 符号链接，systemd 只认它
├── config/
│   └── gavel.env                 ← 敏感配置，600 权限，不随发布覆盖
└── logs/                         ← OOM heap dump 落点（JVM_OPTS 引用）
```

设计要点：**版本目录 + 符号链接**让每次发布都是「新增」而非「覆盖」——
旧版本原样保留，回滚 = 切回链接，秒级；**config 与 releases 分离**——
发布脚本永远不碰环境文件，改密码与发版本是两条独立操作线。

### 7.2 首次部署：人工准备（只做一次）

```bash
# 1. 专用系统账号：无登录 shell，进程被攻破时攻击者只拿到 gavel 权限
sudo useradd --system --shell /usr/sbin/nologin gavel

# 2. 目录骨架
sudo mkdir -p /opt/gavel/{releases,config,logs}
sudo chown -R gavel:gavel /opt/gavel

# 3. 环境文件：从模板复制，填真实值（唯一需要人工填值的步骤）
sudo cp gavel.env.example /opt/gavel/config/gavel.env
sudo vim /opt/gavel/config/gavel.env   # 替换全部 CHANGE_ME 与坐标占位符
sudo chmod 600 /opt/gavel/config/gavel.env
sudo chown gavel:gavel /opt/gavel/config/gavel.env

# 4. 安装 systemd 单元并设开机自启
sudo cp gavel.service /etc/systemd/system/gavel.service
sudo systemctl daemon-reload
sudo systemctl enable gavel
```

每一步的「不做会怎样」：

- 不建专用账号、用 root 跑：一个 RCE 漏洞 = 整台机器沦陷（第四章）。
- 不 chmod 600：同机任何低权限账号都能 `cat` 出数据库密码（第三章）。
- 属主不是 gavel：进程以 gavel 运行读不到 600 文件，systemd 启动前
  失败——**属主、权限、运行账号三者必须一致**。
- 填值时留下 CHANGE_ME：应用能启动（CHANGE_ME 是合法字符串），但认证
  必然失败——CHANGE_ME 是「人肉断言」，不是能用的默认值（第一章 1.4）。
- 环境文件不是 LF：密码被 `\r` 污染，认证永远失败且极难排查
  （第五章 P5 实测）。

### 7.3 日常发布：deploy.sh 逐字全文

发布脚本随仓库逐字注入（122 行，含完整设计注释）：

```bash
#!/usr/bin/env bash
# ============================================================
# 【文章 27-18】服务器端发布脚本：版本目录 + 原子切换 + 健康轮询 + 自动回滚。
# 用法：./deploy.sh /path/to/gavel-auction-1.0.0.jar
# 目录约定：
#   /opt/gavel/releases/<时间戳>/app.jar   每次发布一个独立版本目录
#   /opt/gavel/current -> releases/<最新>  符号链接，systemd 只认它
#   /opt/gavel/config/gavel.env            敏感配置（不随发布覆盖，600 权限）
#   /opt/gavel/logs                        OOM heap dump 落点（JVM_OPTS 引用）
#
# 四问（方案级）：
#   为什么用"版本目录+符号链接"而不是直接覆盖 app.jar？
#     ——覆盖瞬间进程可能正在读 jar（类懒加载），读到半个文件直接
#     ClassNotFoundException；且覆盖后旧版本消失，回滚只能重新找包。
#     版本目录让每次发布都是"新增"，旧版本原样保留，回滚=切回链接，秒级。
#   为什么 ln -sfn 是"原子"的？——ln -sfn 内部先建临时链接再 rename(2)
#     覆盖旧链接，rename 在同一文件系统上是内核保证的原子操作：
#     任何观察者要么看到旧链接要么看到新链接，不存在"链接已删、
#     新链接未建"的中间态（rm+ln 两步写法就有这个致命窗口）。
#   为什么健康轮询而不是 sleep 固定秒数？——启动耗时随机器负载浮动，
#     sleep 短了误判失败、长了白等；轮询"就绪即通过、超时即失败"，
#     30 秒上限覆盖冷启动最慢场景。
#   为什么失败自动回滚？——恢复服务优先于排查问题：先切回已知可用的
#     旧版本止血，再慢慢看新版本日志。人工回滚的分钟级窗口就是事故时长。
#   替代方案边界：蓝绿发布（双环境整体切换）在零停机上更优——本脚本
#     restart 期间有秒级不可用窗口；滚动发布+多实例在持续可用上更优。
#     单机单实例预算下，版本目录+自动回滚是复杂度与收益的最佳平衡。
# 运行输出为英文：避免跨终端/跨 SSH 会话的中文转码问题。
# ============================================================
# set -e：任何命令非零立即退出（防止错误被后续命令掩盖）；
# set -u：引用未定义变量即报错（防拼写错误变成空字符串酿成 rm -rf /类事故）；
# set -o pipefail：管道任一环节失败整个管道算失败（curl|grep 里 curl 挂了
#   不能因为 grep 没匹配到就静默当成"健康检查未通过"继续走）。
set -euo pipefail

# ROOT：应用根目录，与 gavel.service 的 WorkingDirectory/current 路径一致。
ROOT=/opt/gavel
# JAR_SRC：第一个位置参数=待发布 jar 路径。:? 语法：参数缺失或为空时
# 打印 usage 并以非零退出——不带参数运行必须立刻报错，而不是发布一个空包。
JAR_SRC="${1:?usage: deploy.sh <path-to-jar>}"
# STAMP：秒级时间戳做版本目录名。字典序=时间序，ls -1dt 排序即发布顺序。
STAMP=$(date +%Y%m%d-%H%M%S)
RELEASE_DIR="$ROOT/releases/$STAMP"
# 健康端点走回环：应用只绑 127.0.0.1（gavel.service），本机 curl 必达。
HEALTH_URL=http://127.0.0.1:8080/actuator/health

# ---- 第 0 步：前置校验——把"必然失败"挡在发布动作之前 ----
# jar 必须真实存在且非空：上传中断的半个包发上去只会浪费一次回滚。
if [ ! -s "$JAR_SRC" ]; then
    echo "DEPLOY ABORTED: jar not found or empty: $JAR_SRC" >&2
    exit 1
fi
# 环境文件必须已就位（首次部署先按 gavel.env.example 准备好真实文件）：
# 缺了它 prod 占位符解析必失败，与其发布后回滚，不如发布前拦截。
if [ ! -f "$ROOT/config/gavel.env" ]; then
    echo "DEPLOY ABORTED: $ROOT/config/gavel.env missing (copy from gavel.env.example, chmod 600)" >&2
    exit 1
fi
# logs 目录必须存在且可写：JVM_OPTS 的 HeapDumpPath 指向这里，
# 目录缺失时 OOM dump 会静默失败，事故现场丢失。
mkdir -p "$ROOT/logs"

# ---- 第 1 步：新版本落盘（不动 current，线上仍在跑旧版本） ----
# mkdir -p 幂等建目录；cp 完整复制后才进入切换环节，
# 复制中断（磁盘满/上传包损坏）时 current 纹丝不动，线上零影响。
mkdir -p "$RELEASE_DIR"
cp "$JAR_SRC" "$RELEASE_DIR/app.jar"

# ---- 第 2 步：记住旧版本指向，供回滚使用 ----
# -L 判断 current 是符号链接（首次部署时不存在，OLD_TARGET 留空）。
# readlink -f 解析到真实目录绝对路径——回滚时直接用它重建链接。
OLD_TARGET=""
if [ -L "$ROOT/current" ]; then
    OLD_TARGET=$(readlink -f "$ROOT/current")
fi

# ---- 第 3 步：原子切换符号链接并重启服务 ----
# ln -sfn：-s 符号链接、-f 覆盖已存在目标、-n 把已存在的链接当普通文件
# 覆盖而不是钻进它指向的目录里建链接（漏 -n 会把新链接建到旧版本目录内部，
# current 指向不变，发布"成功"但跑的还是旧包——隐蔽事故）。
ln -sfn "$RELEASE_DIR" "$ROOT/current"
# restart 让 systemd 按新链接拉起新版本；unit 文件永远不用改。
sudo systemctl restart gavel

# ---- 第 4 步：健康轮询——30 秒内必须 UP，否则判定发布失败 ----
# 每秒探一次 /actuator/health；curl -f 让 4xx/5xx 返回非零（配合 pipefail），
# -sS 静默但保留错误输出。grep 精确匹配 "status":"UP"：
# 只看 HTTP 200 不够——health 端点在组件 DOWN 时也可能回 200 外壳（取决于
# show-details 配置），必须核对状态字段本身。
healthy=false
for i in $(seq 1 30); do
    sleep 1
    if curl -fsS "$HEALTH_URL" | grep -q '"status":"UP"'; then
        healthy=true
        break
    fi
done

if [ "$healthy" = true ]; then
    echo "DEPLOY OK: $STAMP is live"
    # ---- 保留最近 5 版：回滚余地与磁盘占用的平衡 ----
    # ls -1dt 按修改时间新→旧列出全部版本目录；tail -n +6 取第 6 个起
    # （即最旧的溢出部分）；xargs -r 在无输入时不执行 rm（GNU 扩展，
    # 防止 rm -rf 收到空参数报错）。5 版足够覆盖"连续发坏包"的极端场景，
    # 每版约 60MB，磁盘预算可控。不清理的后果：fat jar 逐版堆积吃满磁盘，
    # 磁盘满会连带 MySQL/Redis 写入失败，单点故障放大成全站事故。
    ls -1dt "$ROOT"/releases/* | tail -n +6 | xargs -r rm -rf
    exit 0
fi

# ---- 第 5 步：自动回滚——切回旧链接并重启，恢复服务优先于排查 ----
echo "DEPLOY FAILED: health check timeout, rolling back" >&2
if [ -n "$OLD_TARGET" ]; then
    ln -sfn "$OLD_TARGET" "$ROOT/current"
    sudo systemctl restart gavel
    echo "ROLLED BACK to $OLD_TARGET" >&2
else
    # 首次部署没有旧版本可回滚：如实告知，保留现场供排查。
    echo "NO PREVIOUS RELEASE to roll back to (first deploy); investigate journalctl -u gavel" >&2
fi
# 非零退出码：上层 CD 流水线据此标红本次发布。
exit 1
```

用法一行：`./deploy.sh /path/to/gavel-auction-1.0.0.jar`。
五个阶段拆解：

**第 0 步：前置校验——把「必然失败」挡在发布动作之前。**
jar 必须存在且非空（`[ ! -s ]`）；环境文件必须已就位（`[ ! -f ]`）；
logs 目录幂等创建。缺 env 时直接 `DEPLOY ABORTED` 退出——与其发布后
占位符失败再回滚，不如发布前拦截。这与第四章 EnvironmentFile 不加
`-` 前缀是同一哲学：**失败越早，定位越便宜**。

**第 1 步：新版本落盘，不动 current。**`cp` 到独立版本目录，复制中断
（磁盘满/包损坏）时线上纹丝不动。直接覆盖 app.jar 的后果：进程可能
正在懒加载类，读到半个文件直接 ClassNotFoundException。

**第 2 步：记住旧版本指向。**`readlink -f` 解析 current 真实目标，
供回滚使用；首次部署无链接，OLD_TARGET 留空。

**第 3 步：原子切换 + 重启。**`ln -sfn` 内部先建临时链接再 rename(2)
覆盖——rename 在同一文件系统上是内核保证的原子操作，任何观察者要么
看到旧链接要么看到新链接，不存在中间态。漏 `-n` 的隐蔽事故：新链接
建到旧版本目录内部，current 指向不变，发布「成功」但跑的还是旧包。
`systemctl restart gavel` 让 systemd 按新链接拉起新版本，**同时重新读
环境文件、重新注入、Spring 重新解析**（第四章 4.7）。

**第 4 步：健康轮询，30 秒内必须 UP。**每秒
`curl -fsS http://127.0.0.1:8080/actuator/health | grep -q '"status":"UP"'`。
两个细节：`curl -f` 让 4xx/5xx 返回非零（配合 pipefail，curl 挂了不能
静默当成「未通过」继续走）；**grep 状态字段而不只看 HTTP 200**——
health 端点在组件 DOWN 时也可能回 200 外壳（第六章 6.3 的 quirk 正是
实例），必须核对 `"status":"UP"` 本身。sleep 固定秒数的后果：短了误判
失败、长了白等，启动耗时随机器负载浮动。

**第 5 步：失败自动回滚。**切回旧链接 + restart，恢复服务优先于排查
问题——人工回滚的分钟级窗口就是事故时长。首次部署没有旧版本可回滚：
如实告知保留现场（`investigate journalctl -u gavel`）。非零退出码让
上层 CD 流水线标红本次发布。成功路径保留最近 5 版
（`ls -1dt | tail -n +6 | xargs -r rm -rf`）：5 版覆盖「连续发坏包」
极端场景，每版约 60MB 磁盘可控；不清理的后果：fat jar 逐版堆积吃满
磁盘，连带 MySQL/Redis 写入失败，单点故障放大成全站事故。

### 7.4 LF 纪律的字节级预检

deploy.sh 要在 Linux bash 下执行，CRLF 会让 bash 报
`$'\r': command not found`。本机无 bash，发布前做字节级预检（逐字摘录）：

```text
deploy.sh        bytes=7102 CR=0 LF=121 head=#!/usr/bin/env bash
```

7102 字节、CR=0、LF=121、文件头标准 shebang——纯 LF，无 CRLF 陷阱。
bash -n 语法校验本身在云侧完成（本机 Get-Command bash 不存在，
预检不替代语法校验，第 23 篇流水线有完整记录）。

### 7.5 发布只换 jar，环境文件永不覆盖

日常发布的操作边界，一张表说清：

| 操作 | 动什么 | 需要执行 | 环境文件 |
| --- | --- | --- | --- |
| 发新版本 | releases/ 新增 + current 切换 | `./deploy.sh <jar>`（内含 restart） | 不碰 |
| 轮换密码/换坐标 | config/gavel.env 的值 | `sudo systemctl restart gavel` | 改值后重启重新注入 |
| 改 unit 文件 | /etc/systemd/system/gavel.service | `daemon-reload` + `restart` | 不碰 |
| 回滚 | current 切回旧版本目录 | deploy.sh 自动，或手工 `ln -sfn` + restart | 不碰 |

**改 env 不重启 = 无效**：运行中进程的环境是出生时的快照，不会热更新。
改了密码但进程还拿着旧密码，下一次 Redis/DB 重连时认证失败——故障
延迟爆发，比立即失败更难排查（第四章 4.7）。

### 7.6 上线后第一件事：验证注入链

```bash
systemctl status gavel                 # active (running)，无 EnvironmentFile 报错
journalctl -u gavel -n 50              # 启动日志：profile active "prod"、无占位符异常
curl -s http://127.0.0.1:8080/actuator/health   # {"status":"UP",...}
```

health 全 UP 意味着：env 文件被读到 → 占位符全部解析 → DB/Redis 连接
真实建立。任何一环断裂都会在这里暴露——第五章的九轮探针演示的正是
这条验证链的每种断法。下一章把安全与排错收拢成速查表。

## 八、安全与排错：每类故障的定位命令与补救路径

本章把前七章埋下的所有「后果」收拢成排错手册：先分清故障发生在哪一层，
再按症状查表。所有命令均为服务器侧（Linux）操作模板。

### 8.1 误入库泄密：轮换是唯一补救

发现真实密码进了仓库（或 jar/镜像），处置顺序不能乱：

1. **立即轮换密码**（改 MySQL/Redis 服务端 + 改 gavel.env + restart）。
   这是唯一真正止血的动作——密码一旦进过仓库，就要假设已经泄露。
2. **清理 git 历史**（`git filter-repo` 或 BFG）并强推，通知所有协作者
   重新 clone。注意：删掉最新提交里的密码**没用**，历史提交里还在；
   清理历史也只是降低扩散面，不能替代第 1 步。
3. **审计访问日志**：数据库/Redis 的连接与命令日志，排查泄露窗口内
   有无异常访问。
4. **复盘入库路径**：.gitignore 是否覆盖、pre-commit 钩子是否拦截
   敏感模式、CI 日志是否打印了配置值。

为什么「改一行 yml 重新打包发布」的传统轮换方式危险：成本高到让人
拖延，拖延就是风险敞口。占位符方案把轮换降级成「改 env + restart」
（第七章），正是为了让止血动作快到不假思索。

### 8.2 CRLF 密码污染：看见那个隐形字节

症状：密码「肉眼完全正确」，认证永远失败（第五章 P5 实测）。
定位命令——让不可见字节现形：

```bash
# 看环境文件原始字节：行尾 0d 0a 即 CRLF（0a 才是 LF）
od -c /opt/gavel/config/gavel.env | head -20
# 或：cat -A 把 CR 显示为 ^M、行尾显示为 $
cat -A /opt/gavel/config/gavel.env | grep REDIS_PASSWORD
# 看运行中进程实际拿到的值（systemd 注入后）：
sudo systemctl show gavel -p Environment | tr ' ' '\n' | grep REDIS_PASSWORD
```

修复与预防：

```bash
# 修复：整文件转 LF
dos2unix /opt/gavel/config/gavel.env    # 或 sed -i 's/\r$//' gavel.env
sudo systemctl restart gavel            # 必须重启重新注入
```

```gitattributes
# 预防：仓库侧 .gitattributes 强制 LF（模板与脚本入库即规范化）
*.env.example text eol=lf
*.sh text eol=lf
*.service text eol=lf
```

编辑器侧把换行符设为 LF（VS Code 右下角 CRLF/LF 切换）。**单独编辑
一行也可能引入 CRLF**——P5 模拟的正是这个场景：整文件 LF，只有密码行
被 Windows 编辑器碰过。

### 8.3 口令一致性：REDIS_PASSWORD 必须等于 requirepass

应用侧 REDIS_PASSWORD 与 Redis 服务端 requirepass（第 27 篇第 18 章
redis-production.conf）必须**逐字节一致**。不一致时的报错对照：

| 报错 | 含义 | 首查 |
| --- | --- | --- |
| `NOAUTH Authentication required` | 服务端要密码，客户端没发 AUTH | env 里 REDIS_PASSWORD 缺失/为空，yml password 绑定到 null |
| `WRONGPASS invalid username-password pair`（Redis 6+） | 发了 AUTH，密码错 | 两侧密码逐字节比对（先查 CRLF） |
| `ERR invalid password`（Redis 5.0 措辞） | 同上，旧版本措辞 | 同上（第五章 P5 实测即此形态） |
| `ERR Client sent AUTH, but no password is set` | 服务端无密码，客户端却发了 AUTH | 客户端多设了密码；测试设施的空串纪律（第六章 6.2） |

比对时**永远用字节级命令**（8.2），不要相信肉眼与 echo。

### 8.4 权限与属主：三者一致

```bash
stat -c '%a %U:%G %n' /opt/gavel/config/gavel.env
# 期望输出：600 gavel:gavel /opt/gavel/config/gavel.env
```

| 错误状态 | 后果 | 修复 |
| --- | --- | --- |
| 644/664 | 同机低权限账号可读密码，泄密面扩大 | `chmod 600` |
| 属主 root | gavel 进程读不到文件，systemd 启动前失败 | `chown gavel:gavel` |
| 属主 gavel 但 unit User=root | 能读，但进程权限过大，RCE 即沦陷 | unit 改回 User=gavel |

### 8.5 占位符缺失：四步定位法

报错里拿到键名（如 REDIS_PORT，无论形态是 NumberFormatException 还是
Could not resolve placeholder，见第二章 2.6），顺注入链四步查：

```bash
# 1. 文件里有没有这个 KEY？
grep -n '^REDIS_PORT=' /opt/gavel/config/gavel.env
# 2. unit 的 EnvironmentFile 路径对不对？
grep EnvironmentFile /etc/systemd/system/gavel.service
# 3. 文件权限/属主能不能让 gavel 读？
stat -c '%a %U:%G' /opt/gavel/config/gavel.env
# 4. 值是不是 CHANGE_ME 没替换？是不是被 \r 污染？
sudo systemctl show gavel -p Environment | tr ' ' '\n' | grep REDIS_PORT
```

四步覆盖「没写 → 没注入 → 读不到 → 值不对」全链条。第 4 步的
`systemctl show -p Environment` 尤其关键：它显示的是 **systemd 实际
注入的值**，比看文件更接近真相（文件对但解析错，这里现形）。

### 8.6 两类失败：监管层 vs 应用层

| | EnvironmentFile 缺失 | 占位符缺失/值错 |
| --- | --- | --- |
| 失败层 | systemd（监管层），exec 之前 | Spring（应用层），容器 refresh 中 |
| java 进程 | 根本没出生 | 出生了，启动到一半失败 |
| 日志位置 | `journalctl -u gavel`：Failed to load environment files 类错误（预期行为） | journalctl 里混着 Spring 启动输出：APPLICATION FAILED TO START / 绑定异常 / AUTH 失败 |
| 首查命令 | `systemctl status gavel`、文件是否存在 | 8.5 四步法 |
| 设计意图 | unit 不加 `-` 前缀，把「文件没就位」拦截在最早处（第四章） | prod 全裸占位符，把「部署不完整」拦截在发布流程（第五章 P4） |

分清这两层，排错方向就不会错：监管层失败查文件与 unit，应用层失败查
注入链与值。

### 8.7 排错速查表

| 症状 | 第一条命令 | 常见原因 |
| --- | --- | --- |
| 服务起不来，journalctl 报 environment files | `ls -l /opt/gavel/config/gavel.env` | 文件缺失/路径错/权限属主错 |
| APPLICATION FAILED TO START + NumberFormatException | 8.5 四步法 | 裸占位符缺注入（第五章 P4） |
| Could not resolve placeholder 'XXX' | 8.5 四步法 | @Value 占位符缺注入 |
| AUTH 失败（WRONGPASS / ERR invalid password） | `od -c gavel.env` | CRLF 污染 / 两侧密码不一致（8.2/8.3） |
| NOAUTH | `systemctl show gavel -p Environment` | 密码变量缺失，客户端没发 AUTH |
| 连接拒绝（Connection refused） | 核对报错里的坐标与端口 | 坐标错/服务端没起/防火墙；external 兜底坐标暴露（第六章 P7） |
| 启动正常但连的是 localhost:6379 | `journalctl -u gavel \| grep 'profile is active'` | 忘了 --spring.profiles.active=prod，走了默认 yml（第四章 4.4） |
| 改了密码但认证还失败 | 是否 restart | 进程环境是出生快照，不热更新（第四章 4.7） |
| health 聚合 503 但 API 正常 | health 明细（show-details） | 单组件健康指示器 quirk，结合明细判断（第六章 6.3） |
| OOM 后无 dump | `ls -ld /opt/gavel/logs` | HeapDumpPath 目录缺失/不可写，dump 静默失败（第三章） |

下一章把全部纪律收拢成上线前自检清单与速查表。

## 九、生产级自检清单与速查表：把全部纪律收拢成两张表

前八章把机制、实测、操作、排错全部讲完。本章是给「即将上线的人」的
收尾工具：一份逐项打勾的自检清单，一组贴在工位旁的速查表。
清单里每一项都对应前文一个「不做会怎样」——忘了为什么，就回对应章节。

### 9.1 上线前自检清单

**仓库侧（可公开，人人可查）**

- [ ] application-prod.yml 敏感项全裸 `${VAR}`：无真实值、无冒号兜底（第一、二章）
- [ ] gavel.env.example 全部敏感值为 CHANGE_ME/坐标占位符，且**已入库**（第三章）
- [ ] 模板与 deploy.sh、gavel.service 均为 LF 换行（字节级 CR=0，第三、七章）
- [ ] .gitignore 覆盖真实环境文件（`*.env` + `!*.env.example` 反向豁免模板），
      用 `git check-ignore -v` 验证过命中规则（第三章 3.4）
- [ ] .gitattributes 对 `*.env.example`/`*.sh`/`*.service` 声明 `text eol=lf`（第八章 8.2）
- [ ] 仓库全文搜索无真实口令/内网地址残留（含历史提交，第八章 8.1）

**服务器侧（私有，只在目标机器上做）**

- [ ] 专用账号已建：`useradd --system --shell /usr/sbin/nologin gavel`（第四、七章）
- [ ] `/opt/gavel/config/gavel.env` 已从模板复制，**全部 CHANGE_ME 已替换**（第三章）
- [ ] DB_URL/REDIS_HOST/REDIS_PORT 与实际拓扑一致；REDIS_PASSWORD 与
      Redis 服务端 requirepass **逐字节一致**（第八章 8.3，第 27 篇第 18 章）
- [ ] `chmod 600` + `chown gavel:gavel`，`stat` 验证输出 `600 gavel:gavel`（第八章 8.4）
- [ ] `od -c` / `cat -A` 确认环境文件无 `^M`（CRLF 污染，第五章 P5 实测）
- [ ] `/opt/gavel/logs` 目录存在且 gavel 可写（HeapDumpPath 落点，第三章）
- [ ] 数据库侧已建库建表、应用账号只授 DML（模板注释、第七章 7.2）

**systemd 侧**

- [ ] unit 已安装到 /etc/systemd/system/gavel.service，`daemon-reload` + `enable` 已执行
- [ ] EnvironmentFile 指向真实路径且**不带 `-` 前缀**（缺文件要在启动前拦截，第四章 4.3）
- [ ] ExecStart 含 `--spring.profiles.active=prod`；`$JVM_OPTS` **不带引号**（第四章 4.4）
- [ ] `User=gavel` / `Group=gavel` / `WorkingDirectory=/opt/gavel`（第四章 4.5）

**发布与上线验证**

- [ ] 用 deploy.sh 发布（前置校验 jar 非空、env 就位），不手工覆盖 app.jar（第七章）
- [ ] `systemctl status gavel` 为 active (running)，journalctl 无 EnvironmentFile 报错
- [ ] 启动日志确认 profile active "prod"、无占位符绑定异常（第五章 P4 的反面）
- [ ] health 端点核对 `"status":"UP"` 本身，而不只看 HTTP 200（第七章 7.3、第六章 6.3）
- [ ] 回滚路径可用：current 能切回上一版本目录并 restart 恢复（第七章 7.3）

任何一项打不了勾，就不要点发布——清单的意义是把第五章九轮探针演示的
每种断法，都拦截在上线之前。

### 9.2 路径与命令速查表

**路径约定（一张表记住所有文件在哪）**

| 对象 | 路径 | 关键动作 |
| --- | --- | --- |
| 环境模板（入库） | 仓库 deploy/gavel.env.example | 只读参照，全 CHANGE_ME |
| 真实环境文件（不入库） | /opt/gavel/config/gavel.env | 填真值、600、属主 gavel |
| systemd 单元 | /etc/systemd/system/gavel.service | 改后 daemon-reload + restart |
| 版本产物 | /opt/gavel/releases/<时间戳>/app.jar | 发布只新增，不覆盖 |
| 当前版本链接 | /opt/gavel/current | ln -sfn 原子切换 |
| 运行日志 | journald | journalctl -u gavel |
| OOM 现场 | /opt/gavel/logs/*.hprof | 目录须存在且 gavel 可写 |

**高频命令（按操作意图查）**

| 意图 | 命令 |
| --- | --- |
| 发布新版本 | `./deploy.sh /path/to/gavel-auction-1.0.0.jar` |
| 改 env 后生效 | `sudo systemctl restart gavel` |
| 改 unit 后生效 | `sudo systemctl daemon-reload && sudo systemctl restart gavel` |
| 看服务状态 | `systemctl status gavel` |
| 看启动日志 | `journalctl -u gavel -n 100` |
| 看 systemd 实际注入的值 | `sudo systemctl show gavel -p Environment` |
| 查环境文件字节 | `od -c /opt/gavel/config/gavel.env` |
| 查权限属主 | `stat -c '%a %U:%G %n' /opt/gavel/config/gavel.env` |
| 验证忽略规则 | `git check-ignore -v deploy/gavel.env` |
| 健康检查 | `curl -s http://127.0.0.1:8080/actuator/health` |

**失败形态 → 章节索引（排错时按图索骥）**

| 形态 | 去哪章 |
| --- | --- |
| java 没出生，journalctl 报 environment files | 第四章 4.3、第五章 P0、第八章 8.6 |
| int 绑定 NumberFormatException / Could not resolve placeholder | 第二章 2.6、第五章 P4、第八章 8.5 |
| AUTH 失败（WRONGPASS / ERR invalid password） | 第五章 P5/P6、第八章 8.2/8.3 |
| 连的是兜底坐标 localhost:16379 | 第六章 P7（external 忘注入） |
| 连的是 localhost:6379 开发配置 | 第四章 4.4（忘激活 prod） |
| 改了密码不生效 | 第四章 4.7、第七章 7.5（没 restart） |

### 9.3 与第 27 篇第 18 章的分工：同一个口令的两端

本文与第 27 篇第 18 章讲的是**同一条连接的两端**，合起来才完整：

| | 第 27 篇第 18 章（服务器侧） | 本文（应用侧） |
| --- | --- | --- |
| 配置载体 | redis-production.conf | gavel.env + application-prod.yml |
| 口令项 | requirepass（服务端要求什么口令） | REDIS_PASSWORD（客户端发什么口令） |
| 坐标项 | bind / port（服务端监听哪里） | REDIS_HOST / REDIS_PORT（客户端拨哪里） |
| 生效方式 | redis-server 加载 conf | systemd 注入 → Spring 占位符解析 |
| 共同铁律 | 两端逐字节一致（含不可见字符）；同机部署 bind 与 REDIS_HOST 都收敛回环 | |

两端的衔接点就是第八章 8.3 那张报错对照表：NOAUTH/WRONGPASS 从来不是
「某一端配错了」，而是「两端不一致」——排错时永远同时看两端。
再往外扩一圈：第 21 篇的 Nginx 反向代理承接公网入口（应用只监听回环），
第 23 篇的流水线保证上生产的 jar 就是测试全绿的 jar。四篇各管一段，
本文管的是「值怎么安全地到达占位符」这一段。

### 9.4 收尾：一句话带走

生产配置的本质不是「把值填对」，而是**让值的存放位置与代码的生命周期解耦**：
代码进仓库、进产物、进镜像，随便流转；值只存在于服务器侧一个 600 权限的
文件里，由 systemd 在每次启动时注入，由 Spring 在绑定时解析。仓库零秘密、
一套产物多环境、轮换密码只需一次重启——这三个收益全部来自这一个设计。
而裸占位符的 fail-fast、EnvironmentFile 的前置拦截、deploy.sh 的健康轮询，
是同一哲学的三次重复：**让不完整的部署在最早、最便宜的位置失败**。

把 9.1 的清单打完勾，你就拥有了这条链路的完整闭环。
