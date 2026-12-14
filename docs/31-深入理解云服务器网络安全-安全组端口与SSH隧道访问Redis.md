# 深入理解云服务器网络安全——安全组端口与SSH隧道访问Redis

> 本文为原创内容。文中示例采用虚构的「落槌拍卖行」在线竞拍场景（模块名 gavel-auction，
> 包名 com.example.gavel），与任何真实业务、真实机构、真实平台无关。
> 技术基线：云侧 Ubuntu 24.04 + Redis 8.2.13（官方 deb）+ systemd + Nginx；
> 本地 Windows + JDK 21 + Spring Boot 3.5.16 + 内嵌 redis-server 5.0.14.1（本地演示用）。
>
> **诚实声明（先读这个再读正文）**：
> 1. 第二章的本地演示用 **Windows 版 Redis 5.0.14.1 真跑**（与测试内嵌的是同一二进制）：
>    bind 回环拒绝跨网卡连接、NOAUTH、密码错误、正确密码 PONG 全部是实测逐字输出。
>    bind/AUTH 语义与 Linux 构建一致；唯一差异是 protected-mode 的拒绝形式——
>    本 Windows 构建表现为**立即 TCP 重置**（实测记录在案），Linux 构建会回复标准
>    DENIED 文案，该文案从二进制字符串表逐字提取并明确标注来源，不冒充实测。
> 2. 哨兵（Sentinel）与集群（Cluster）配置属于**生产 HA 模板**：本机没有真跑，
>    文中做逐段静态审查，端口与网络语义按模板注释与官方约定讲解。
> 3. 云侧数字（Redis 8.2.13、PING=PONG、bind/protected-mode/requirepass 行号、
>    公网 6379 连接超时）引自已在云侧完成的升级与只读审计记录，摘录逐字给出；
>    云端口探针只做只读 TCP 连接，不登录、不发命令、不改任何配置与数据。
> 4. 演示密码 123456 仅演示用，生产必须强随机密码（openssl rand -base64 24）。
>    文中所有真实值一律以 CHANGE_ME/<你的IP>/<你的服务器IP>/<你的用户名>/
>    <你的私钥路径>/<你的内网网段> 等占位符出现；云厂商、账号、安全组 ID 一律泛化。
>
> **与相邻文章的分工**：第 21 篇讲部署形态（内嵌 Tomcat、可执行 jar、Nginx 反向代理）；
> 第 27 篇第 15 章讲 Redis ACL 与危险命令治理，第 18 章讲 **Redis 服务器侧**生产配置
> （持久化、内存淘汰、systemd 监管）；第 30 篇讲**应用侧**环境文件放置与占位符注入。
> 本文是这条链的**网络层**一环：安全组该开哪些端口、服务该绑哪个地址、
> 本地怎么通过 SSH 隧道安全地够到云上的回环服务。四篇合起来才是完整的
> 「从代码到生产」图景，本文独立成篇，不依赖其他篇也能读懂。
>
> **本文讲什么**：把「云服务器上的 Redis 怎么既够得着又摸不着」这一个问题讲到底——
> 安全组是什么、该开哪些端口、为什么 6379 绝不能开公网？bind 回环、protected-mode、
> requirepass 三道防线各挡什么？**为什么安全组放开了端口服务依然连不上**？
> 为什么安全组拒绝 6379 反而不耽误 SSH 隧道和应用访问？本地 16379 隧道口是怎么回事？
> 生产流量到底怎么流动？每个端口是干什么的、不用会怎样？连不上时怎么按错误形态分层定位？
> 每个机制都回答三个问题：为什么需要它、它解决什么问题、不用它会怎样。

## 全文导览

| 章 | 主题 | 一句话 |
| --- | --- | --- |
| 一 | 安全组该开哪些端口 | 云的第一道闸门：白名单思维，6379 不能开公网 |
| 二 | 服务内三道防线 | bind 回环 + protected-mode + requirepass 各挡一层 |
| 三 | ★放开端口 ≠ 服务可达 | 安全组与 bind 是两个独立开关，缺一不可 |
| 四 | SSH 隧道 | 本地 16379 → 云 6379 回环，只需 22 一个口 |
| 五 | 两种场景端口清单 | 验证场景与生产部署场景分别开什么 |
| 六 | 生产流量拓扑 | 公网唯一入口 Nginx，应用与 Redis 全在回环 |
| 七 | 项目端口全景 | 每个端口的作用、归属与「不用会怎样」 |
| 八 | 公网 6379 事故 | 扫描器怎么进来、防线怎么逐环掐断（泛化） |
| 九 | 排错 | 按错误形态分层：超时/拒绝/DENIED/NOAUTH/WRONGPASS |
| 十 | 自检清单 + 速查表 | 上线前逐项打勾，排错时按表速查 |

## 一、安全组该开哪些端口：云的第一道闸门

### 1.1 先分清三道门

把一台云服务器想象成一栋房子，访问控制有三道独立的门：

```text
公网客户端
   │
   ▼
┌─────────────────────────────┐
│ ① 云安全组（小区大门）        │  云平台提供，作用在虚拟网卡之外，
│    决定哪些流量能进这台机器    │  只过滤「进出机器」的外部流量
└─────────────────────────────┘
   │
   ▼
┌─────────────────────────────┐
│ ② 主机防火墙（楼栋门禁）      │  机器内部的 ufw/iptables，
│    操作系统内核过滤           │  与安全组互为冗余（可选第二层）
└─────────────────────────────┘
   │
   ▼
┌─────────────────────────────┐
│ ③ 服务自身访问控制（房门）    │  bind 决定监听哪个地址，
│    bind/protected-mode/密码   │  protected-mode/requirepass 决定接不接
└─────────────────────────────┘
```

三道门**各自独立生效**：任何一道关着，流量就到不了服务。这个「独立性」
是全文最重要的认知，第三章会用实测把它讲透。本章先讲第一道门——安全组。

### 1.2 安全组是什么

安全组（Security Group）是云平台在**虚拟机之外**实现的一层虚拟防火墙：

- **作用位置**：挂在云主机的虚拟网卡上，过滤的是「进出这台机器」的外部流量。
  机器内部回环地址（127.0.0.1）上的流量**不经过虚拟网卡，也就不经过安全组**——
  这一点是第四章 SSH 隧道能成立的根基，先记住。
- **白名单思维**：默认拒绝一切入站，你显式放行的才放行。不是「列出要挡的」，
  而是「列出要放的」——没写进规则的一律进不来。
- **有状态**：放行一条入站连接后，它的回程流量自动放行，不用反向再开一条规则。
- **规则要素**：方向（入/出）、协议（TCP/UDP/ICMP）、端口范围、源/目的地址段
  （CIDR 写法，如 <你的IP>/32 表示单个 IP，0.0.0.0/0 表示任意来源）、允许/拒绝。

它解决什么问题：云主机的公网 IP 是**全互联网可达**的，任何一台机器上的任何
进程都能向它发起连接。没有安全组，等于把整栋房子的所有门都朝大街敞开，
只能指望每个服务自己锁好门——而服务配置失误是常态，不是例外。

### 1.3 该开哪些端口：最小放行清单

对「单机部署 Web 应用 + 同机 Redis/MySQL」的形态，入站规则只需要这几条：

| 端口 | 协议 | 来源 | 动作 | 为什么 |
| --- | --- | --- | --- | --- |
| 22 | TCP | <你的IP>/32（运维出口 IP） | 允许 | SSH 运维与隧道的唯一通道；限源 IP 挡掉全网暴力破解 |
| 80 | TCP | 0.0.0.0/0 | 允许 | HTTP 公网入口（Nginx），生产上 301 跳转到 443 |
| 443 | TCP | 0.0.0.0/0 | 允许 | HTTPS 公网入口（Nginx 终结 TLS） |
| 其余全部 | — | — | 拒绝（默认） | 6379/8080/3306/26379/7000-7005 等一律不进公网 |

三个要点：

1. **22 必须限源 IP**。开放 22 给 0.0.0.0/0 的后果：全网扫描器几分钟内就开始
   试密码，日志被爆破尝试刷满；一旦口令弱或密钥泄露，整机沦陷。
   限制到自己的出口 IP（家庭宽带/公司出口），攻击面直接归零。
   出口 IP 变了（换网络）就去控制台更新白名单——这是有意识的运维动作，不是故障。
2. **80/443 是唯一面向公众的口**。公众只需要访问网站，不需要也不应该
   直接碰到应用进程、数据库、缓存。
3. **其余端口默认拒绝，不需要逐条写「拒绝」**——白名单模式下没放行就是拒绝。
   但显式写一条「拒绝 6379 来自 0.0.0.0/0」仍然有价值：它是**防误操作的保险**，
   第三章 3.6 节专门讲为什么这道保险不能省。

### 1.4 为什么 6379 绝不能开公网

Redis 的设计取向决定了它**不适合直接面对公网**，四条原因：

1. **协议明文**。Redis 默认不启用 TLS，AUTH 密码与全部数据在链路上明文传输，
   公网路径上任何一跳都可能被嗅探。
2. **密码是唯一身份闸门**。Redis 6.0 之前连用户名概念都没有；即便有 ACL，
   弱密码/无密码实例在公网等于裸奔。而「无密码」恰恰是 Redis 的**历史默认值**——
   大量事故实例不是被攻破的，是压根没设防。
3. **单线程 + 全量命令**。一条 O(N) 命令（KEYS *、大集合 SMEMBERS）就能阻塞
   所有请求；FLUSHALL 一条命令全站数据归零。公网直连意味着把「一键灭库」
   的按钮交给任何能连上端口的人。
4. **写文件能力可被滥用**。Redis 能把数据持久化到指定目录——这个正当功能
   在无防护实例上会被用来写定时任务/公钥文件，直接拿下整机（第八章展开）。

关键认知：**公网扫描是自动化的，不是「有没有人盯上你」的问题**。
扫描器 7×24 小时扫全网地址段的常见端口，一个无防护的 6379 从暴露到被写入
恶意内容，时间以分钟计。改端口号没用——扫描器扫的是全端口段，
「换个端口藏起来」只是隐匿，不是安全（redis-production.conf 的 port 注释
原话：改非标端口只是隐匿不是安全，真正的防线是 bind+密码+安全组）。

### 1.5 实测：云主机的端口现在是什么状态

从本地机器对云主机做只读 TCP 连接探针（不登录、不发任何命令），逐字记录：

```text
# Cloud port probe from the author machine (read-only TCP connect, sanitized).
# Date(UTC): 2026-12-14 02:34:13
# Target: <SERVER_IP> (cloud host, sanitized). Method: TcpClient.ConnectAsync, 8s budget.
# No SSH session, no Redis command, no config/data change on the server.

probe: TCP connect <SERVER_IP>:6379   # Redis port, public path
result: TIMEOUT_no_RST_after_ms=8000
probe: TCP connect <SERVER_IP>:16379  # tunnel local port must NOT be cloud-listening
result: TIMEOUT_no_RST_after_ms=8000
probe: TCP connect <SERVER_IP>:22     # SSH control probe (whitelisted source IP)
result: CONNECT_OK elapsed_ms=18

# reading: TIMEOUT with no RST = packets silently dropped on the path
# (cloud security-group deny), NOT a host-side "connection refused".
# A host that receives the SYN but has no listener answers RST (refused).
# 22 CONNECT_OK proves the host is up and the source IP is whitelisted for SSH.
```

逐条解读：

- **6379 超时（8 秒无 RST）**：SYN 包在路上被**静默丢弃**——这是安全组拒绝的
  典型形态。注意不是「连接被拒绝」：拒绝（RST）是主机内核收到包后发现没人监听
  才会回的；超时说明包根本没到主机内核，在云平台边缘就被拦了。
- **16379 同样超时**：隧道本地转发口在云上**本来就不该有监听**（它只存在于
  本地机器，第七章澄清），公网探测超时符合预期。
- **22 连接成功（18ms）**：主机活着、网络通、本地出口 IP 在 SSH 白名单里。
  这条对照证明 6379 的超时**不是主机宕机或网络故障**，而是端口级拦截。

「超时」与「拒绝」的形态差异是排错的金钥匙——第九章整章按这个思路分层定位。

### 1.6 一份泛化的安全组规则清单

下面是一份典型云主机的入站规则形态（泛化示意，不对应任何真实账号/安全组）：

| 方向 | 协议/端口 | 来源 | 动作 | 说明 |
| --- | --- | --- | --- | --- |
| 入 | TCP 22 | <你的IP>/32 | 允许 | SSH 运维+隧道，限自己出口 IP |
| 入 | TCP 80 | 0.0.0.0/0 | 允许 | HTTP（301 → HTTPS） |
| 入 | TCP 443 | 0.0.0.0/0 | 允许 | HTTPS 公网入口 |
| 入 | TCP 6379 | 0.0.0.0/0 | 拒绝 | Redis：纵深防御保险（3.6 节） |
| 入 | TCP 5672 | 0.0.0.0/0 | 拒绝 | AMQP（消息队列数据口） |
| 入 | TCP 15672 | 0.0.0.0/0 | 拒绝 | 消息队列管理界面（弱口令高发） |
| 入 | TCP 27017 | 0.0.0.0/0 | 拒绝 | MongoDB（无认证实例事故高发） |
| 入 | 其余 | — | 默认拒绝 | 白名单之外一律不进 |

为什么 5672/15672/27017 也在拒绝名单里：它们和 6379 是**同一类风险**——
中间件数据口/管理口，历史上都有大量「默认无认证 + 公网暴露」事故。
即使本机现在没装这些服务，显式拒绝也是零成本的保险：将来某天装了、
忘了配 bind，安全组这道闸还在。第八章 8.5 节展开这个「同类同防」范式。

### 1.7 安全组与主机防火墙的分工

云主机内部通常还有一层操作系统防火墙（ufw/iptables）。实测记录里这台云主机
ufw 处于 inactive、iptables INPUT 链默认 ACCEPT——也就是说**主机层没有过滤，
安全组是唯一的网络边界**。这能工作，但不是最稳的形态：

- 安全组规则在云平台控制台改，改错了（比如误放 0.0.0.0/0 全端口）主机内没有
  第二层兜底；
- 推荐纵深防御：安全组管「公网边界」，主机防火墙管「即使边界失守后的最小放行」，
  服务 bind 管「最后一米」。三层各自独立，任何一层失误都有下一层接着。

本文以安全组为边界基线讲解；主机防火墙的启用属于加固项，不改变本文任何结论。

### 1.8 不用安全组白名单会怎样（小结）

- 全部端口默认暴露 → 每个服务都必须自己完美设防，任何一个配置失误即全网可达；
- 22 不限源 IP → 爆破尝试刷满日志，弱口令即整机沦陷；
- 6379 开公网 → 分钟级被扫描器发现，无密码即被写恶意任务（第八章）；
- 没有显式拒绝规则 → 未来新增服务/误改 bind 时没有兜底保险（第三章）。

安全组把「哪些流量能进机器」收敛成一张可审计的小表。但进了机器就万事大吉了吗？
下一章看服务内部的三道防线——然后第三章把两层合起来，回答那个最容易踩的坑：
**为什么安全组放开了端口，服务还是连不上**。

## 二、服务内三道防线：bind 回环 + protected-mode + requirepass

安全组把流量挡在机器之外，但「机器之内」同样要设防——内网不可信，
配置失误更是常态。Redis 侧的三道防线各挡一层，先看生产模板的网络段原文
（逐字注入，与仓库文件一字不差；完整模板的持久化/内存/systemd 部分见
第 27 篇第 18 章，本文不重复）：

```conf
# ---- 网络与访问控制（安全第一道门）----
# bind 127.0.0.1 -::1：只监听 IPv4/IPv6 回环地址。
# 为什么：应用与 Redis 同机部署（gavel.env 的 REDIS_HOST=127.0.0.1），
#   回环之外的任何网卡都不该收到 Redis 流量。
# 不设的后果：默认绑所有网卡，公网扫描器可直接摸到 6379。
# 异机部署时改为 bind 127.0.0.1 <内网IP>，并配安全组只放行应用服务器。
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
# tcp-keepalive 300：每 300 秒对空闲连接发 TCP keepalive 探测。
# 为什么：客户端崩溃/网络中断留下的半开连接不会自己消失，
#   keepalive 让内核发现死连接并回收。
# 不设的后果（设 0 关闭）：死连接堆积占满 maxclients，新客户端连不上。
tcp-keepalive 300
# timeout 0：空闲客户端永不主动断开。
# 为什么：应用侧 Lettuce 连接池复用长连接，池里的空闲连接是正常状态；
#   服务端主动踢空闲连接会让池借出已被断开的连接，报连接重置。
#   死连接问题交给 tcp-keepalive 解决，两者分工明确。
# 设非 0 的后果：连接池周期性闪断，排查成本极高。
timeout 0
# tcp-backlog 511：TCP 全连接队列长度。
# 为什么：瞬时大量新连接（应用集群同时重启）时，队列太短会让内核
#   直接丢 SYN，客户端表现为连接超时。511 与常见内核 somaxconn 对齐。
# 不设的后果：默认 511 其实够用，显式声明防止发行版补丁改动默认值。
tcp-backlog 511
```

这一段 39 行就是「网络与访问控制」的全部。下面按三道防线逐一拆解，
每道防线都配本地真跑实测或云侧实测记录。

### 2.1 第一道：bind——决定服务在哪个地址上监听

**作用**：`bind` 指定 redis-server 的监听套接字绑定到哪些本地地址。
`bind 127.0.0.1 -::1` 表示只绑 IPv4 回环与 IPv6 回环（`-::1` 前缀的 `-`
表示「可选」：系统没有 IPv6 时不报错）。

**为什么需要**：一台机器有多个网络地址——回环 127.0.0.1、内网网卡地址、
公网网卡地址。服务默认（不写 bind 时）监听**所有**地址；显式绑回环，
等于宣布「我只服务本机进程，任何网卡进来的连接都不接」。
应用与 Redis 同机部署时（gavel.env 的 REDIS_HOST=127.0.0.1），
回环之外的任何网卡都不该收到 Redis 流量。

**不用会怎样**：默认绑所有网卡，公网扫描器可直接摸到 6379——
此时唯一挡在前面的只剩安全组一道闸（第三章讲为什么一道闸不够）。

关键机制：**bind 是套接字层的选择，发生在 TCP 握手时**。内核收到 SYN 后
查「这个目的地址+端口有没有监听套接字」：绑了回环的服务，在公网/内网地址上
**根本没有监听**，内核直接回 RST（连接拒绝）——包到了机器也没用。
这正是「安全组放开端口 ≠ 服务可达」的技术根源，第三章实测验证。

### 2.2 本地实测：bind 回环 → 跨网卡连接拒绝

用与测试内嵌相同的 Windows 版 Redis 5.0.14.1 起两个一次性实例真跑：

- 实例 A：`--port 16399 --bind 127.0.0.1 --requirepass 123456`（演示密码，仅演示用）
- 实例 B：`--port 16398`，**不写 bind、不设密码**，protected-mode yes

探针用原始 TCP 连接 + RESP 内联命令（Windows 无 redis-cli，语义等价），
全部输出逐字记录（局域网 IP 已脱敏为 <LAN_IP>）：

```text
# Local probe: bind loopback vs cross-NIC, protected-mode, AUTH (sanitized, verbatim).
# Date(UTC): 2026-12-14 02:33:26
# Server: 14 Dec 10:33:25.613 # Redis version=5.0.14.1, bits=64, commit=ec77f72d, modified=0, pid=13536, just started
# Binary: Redis 5.0.14.1 Windows-amd64 build (same binary the test suite embeds).
# Semantics probed (bind/protected-mode/AUTH) are identical on Linux builds.
# <LAN_IP> = this machine's non-loopback IPv4 (sanitized). 123456 = demo password, DEMO ONLY.
# Method: raw TCP connect + RESP inline commands via PowerShell TcpClient (no redis-cli on Windows).

=== A1 instance A (port 16399, bind 127.0.0.1, requirepass set) ===
probe: TCP connect <LAN_IP>:16399   # cross-NIC attempt, server bound to loopback only
result: CONNECT_FAILED SocketError=ConnectionRefused NativeErrorCode=10061
probe: TCP connect 127.0.0.1:16399  # loopback attempt
result: CONNECT_OK
probe: PING without AUTH (loopback)
response: -NOAUTH Authentication required.
probe: AUTH wrongpass (loopback)
response: -ERR invalid password
# note: Redis 5.0 wording is "ERR invalid password"; Redis 6+ reports WRONGPASS.
probe: AUTH 123456 (demo password, DEMO ONLY) then PING, same connection (loopback)
response: +OK | +PONG

=== B1 instance B (port 16398, NO bind directive, NO password, protected-mode yes) ===
probe: TCP connect <LAN_IP>:16398   # TCP layer accepts: server listens on all interfaces
result: CONNECT_OK
probe: connect from <LAN_IP>, read greeting then send PING (protected mode rejects non-loopback)
greeting: (none received)
response: 
# note: on this Windows build the rejection surfaces as an immediate TCP reset
# (ConnectionReset 10054); Linux builds reply with the standard -DENIED text
# (quoted in the article from the Redis binary string table, with source noted).
probe: PING from 127.0.0.1 (loopback source, protected mode allows)
response: +PONG

=== cleanup ===
listeners_16399_16398_after_shutdown=none
processA_exited=True processB_exited=True
```

逐条解读实例 A（bind 回环 + 有密码）：

1. **跨网卡连接被拒**：连 <LAN_IP>:16399 得到 `ConnectionRefused`
   （Windows 错误码 10061，即 WSAECONNREFUSED；Linux 上 redis-cli 的对应
   文案是 `Could not connect to Redis at <地址>:16399: Connection refused`）。
   注意 TCP 层就失败了——**还没轮到密码出场**。bind 决定的是「这个地址上
   有没有人监听」，与认证无关。
2. **回环连接成功**：连 127.0.0.1:16399 立即 CONNECT_OK。同一个进程、
   同一个端口，换个目的地址结果完全不同——这就是 bind 的全部语义。
3. **NOAUTH**：回环连上后不发密码直接 PING，服务端回
   `-NOAUTH Authentication required.`——requirepass 在应用层把关。
4. **密码错误**：`AUTH wrongpass` 回 `-ERR invalid password`
   （这是 Redis 5.0 的措辞；Redis 6+ 报 `WRONGPASS invalid username-password
   pair or user is disabled`，第九章排错表两种都列）。
5. **正确密码**：同一条连接上 `AUTH 123456`（演示密码，仅演示用）回 `+OK`，
   随后 PING 回 `+PONG`。注意 AUTH 与后续命令必须在**同一连接**上——
   认证状态是连接级的，换一条连接又要重新 AUTH。

### 2.3 第二道：protected-mode——配置失误时的最后兜底

**作用**：保护模式。当**同时满足**「没有显式 bind、没有设置密码、
protected-mode yes（默认值）」三个条件时，只接受回环来源的连接，
非回环连接一律拒绝。

**为什么需要**：它是「配置失误时的最后兜底」——即使有人误删了
requirepass 和 bind 两行，保护模式仍把外部连接拒之门外。
显式写 `protected-mode yes` 表明这是有意识的防线，而不是依赖默认值的巧合。

**触发边界（容易误解的地方）**：只要设置了密码**或**显式 bind 了任意地址，
保护模式就不再拦截——它不是「永远只许回环」，而是「在你忘了设防时替你设防」。
实例 A 设了密码，所以保护模式不参与，把关的是 bind 与 requirepass。

实例 B 的实测（不写 bind、不设密码）：TCP 连接 <LAN_IP>:16398 **成功**
（服务监听所有地址，套接字层放行），但连接随即被服务端重置——
非回环来源被保护模式拒绝。诚实标注：本 Windows 构建的拒绝形式是**立即 RST**
（实测 `greeting: (none received)` + 写入时连接已被重置）；Linux 构建会先回复
一段标准 DENIED 文案再断开。该文案从同一二进制的字符串表逐字提取如下
（来源标注：二进制字符串表，非本机网络实测）：

```text
# Verbatim -DENIED reply text, extracted from the string table of the
# redis-server 5.0.14.1 Windows-amd64 binary used by the local probe.
# Linux builds send this message to non-loopback clients when protected-mode
# is on, no bind address is specified and no password is set. On this Windows
# build the observed rejection was an immediate TCP reset (local-bind-demo.txt).

DENIED Redis is running in protected mode because protected mode is enabled, no bind address was specified, no authentication password is requested to clients. In this mode connections are only accepted from the loopback interface. If you want to connect from external computers to Redis you may adopt one of the following solutions: 1) Just disable protected mode sending the command 'CONFIG SET protected-mode no' from the loopback interface by connecting to Redis from the same host the server is running, however MAKE SURE Redis is not publicly accessible from internet if you do so. Use CONFIG REWRITE to make this change permanent. 2) Alternatively you can just disable the protected mode by editing the Redis configuration file, and setting the protected mode option to 'no', and then restarting the server. 3) If you started the server manually just for testing, restart it with the '--protected-mode no' option. 4) Setup a bind address or an authentication password. NOTE: You only need to do one of the above things in order for the server to start accepting connections from the outside.
```

文案给了四条「解法」，**正确姿势是第 4 条：设置 bind 地址或认证密码**。
第 1 条（CONFIG SET protected-mode no）是给「确知自己在做什么」的人的逃生门——
生产上关掉保护模式等于拆掉兜底，绝不应该作为「连不上」的修复手段。
回环来源的 PING 在实例 B 上回 `+PONG`（实测最后一行）：保护模式只挡外部，
不挡本机——这个「只挡外部」的语义与 bind 不同，第三章会对比。

### 2.4 第三道：requirepass——身份闸门

**作用**：连接必须通过 AUTH 命令提交正确密码，否则除 AUTH/HELLO/QUIT 等
少数命令外一律拒绝（NOAUTH）。密码错误回 WRONGPASS（5.0 措辞 ERR invalid password）。

**为什么需要**：能连上端口不等于有权操作。内网也不可信——横向移动的攻击者
第一站就是无密码中间件；同机其他进程/被攻破的邻居服务同样不该随意读写缓存。
密码是唯一身份闸门（Redis 6.0 前无用户名；6.0+ 的 ACL 多用户精细授权
见第 27 篇第 15 章，本文不展开）。

**生产纪律**：

- 演示密码 123456 仅演示用。生产必须强随机密码：`openssl rand -base64 24`。
- 密码不入库：模板里是 `requirepass CHANGE_ME`，真实值走服务器侧环境文件
  （第 30 篇讲注入链路）；应用侧 REDIS_PASSWORD 必须与 requirepass 完全一致，
  否则所有操作报 NOAUTH/WRONGPASS。
- 启用 aclfile 时，requirepass 与 aclfile 对 default 用户二选一管理，
  避免两处密码互相覆盖（模板尾部注释原话）。
- 密码挡不住链路嗅探（协议明文）——所以密码是最后一道闸，
  **不是把端口暴露到公网的理由**。

### 2.5 云侧实测：三道防线在真实云主机上的状态

云主机（Redis 8.2.13 官方 deb）的升级与只读审计记录摘录，逐字给出
（口令已掩码；演示环境口令为演示 123456，仅演示用）：

```text
# Cloud Redis network-hardening audit excerpt (sanitized).
# Source: 2026-12-13 upgrade record + 2026-12-14 read-only hardening audit
# on the cloud host. Commands shown as executed; responses verbatim as recorded.
# <REDIS_PASS> = demo password 123456, DEMO ONLY (production must use a strong
# random password). No real IP / user / hostname appears in this file.

=== service and version ===
$ systemctl is-active redis-server
active
$ redis-server --version
v=8.2.13 jemalloc-5.3.0

=== auth + liveness (on the cloud host, loopback) ===
$ redis-cli -a '<REDIS_PASS>' --no-auth-warning PING
PONG

=== INFO server (selected fields, verbatim) ===
redis_version:8.2.13
process_supervised:systemd

=== conf hardening lines (line numbers from the audit; password masked) ===
87:bind 127.0.0.1 -::1
111:protected-mode yes
2289:bind 127.0.0.1 -::1
2290:protected-mode yes
2293:requirepass <REDIS_PASS>
2329:rename-command FLUSHALL ""
2330:rename-command FLUSHDB ""
2331:rename-command KEYS ""
2338:supervised systemd

=== dangerous command really disabled (verbatim error) ===
$ redis-cli -a '<REDIS_PASS>' --no-auth-warning KEYS "x*"
ERR unknown command 'KEYS'

=== data untouched by the audit ===
$ redis-cli -a '<REDIS_PASS>' --no-auth-warning DBSIZE
0
(db0 = 0 and db15 = 0, full SCAN of both databases returned zero keys)

=== 2026-12-14 hardening additions (read-back after restart) ===
CONFIG GET notify-keyspace-events -> gxE   (written as Egx; flag order normalized, same semantics)
CONFIG GET lazyfree-lazy-user-del -> yes
conf backup kept as /etc/redis/redis.conf.bak-<tag> (reversible)
```

对照解读：

- `bind 127.0.0.1 -::1` 在 conf 中出现两次（87 行原始段、2289 行尾部加固段），
  Redis 按「后出现的覆盖先出现的」解析，终态一致：只听回环。
- `protected-mode yes` 同样两处（111/2290 行），显式声明兜底防线。
- `requirepass` 在 2293 行（值掩码），PING 带口令回 PONG——conf 与运行态一致。
- `rename-command FLUSHALL/FLUSHDB/KEYS ""`（2329-2331 行）：危险命令直接移除，
  实测 `KEYS "x*"` 回 `ERR unknown command 'KEYS'`——即使密码泄露，
  一键灭库与全量枚举也做不了（治理细节见第 27 篇第 15 章）。
- `supervised systemd`（2338 行）：进程监管配套，与网络无关但同属生产基线
  （机制见第 27 篇第 18 章）。
- db0/db15 DBSIZE=0、全量 SCAN 零键：审计全程只读，数据零触碰。

### 2.6 三道防线叠加表

| 防线 | 作用层 | 挡什么 | 缺失后果 |
| --- | --- | --- | --- |
| bind 127.0.0.1 -::1 | 套接字层（TCP 握手） | 非回环地址上根本无监听，内核回 RST | 服务在所有网卡可达，只剩安全组一道闸 |
| protected-mode yes | 应用层（连接准入） | 无 bind+无密码时的非回环来源 | 配置被误改后实例直接裸奔 |
| requirepass 强密码 | 应用层（命令准入） | 未认证/密码错误的连接 | 任何能连上端口的人可读全量数据、写恶意键 |

三道防线都在**机器内部**。它们与机器之外的安全组是什么关系？
「我在安全组放开了 6379，为什么还是连不上？」「安全组拒绝 6379，
会不会把隧道和应用也挡了？」——下一章用四象限实测把这两个问题一次讲透。

## 三、★安全组放开端口 ≠ 服务可达：两个独立开关，缺一不可

这一章是全文的核心。两个最常见的误解——「安全组开了 6379 就能连上云 Redis」
和「安全组拒绝 6379 会把隧道/应用也挡死」——都源于把两层防线当成了一层。

### 3.1 一个公网连接要过的全部关卡

从公网客户端到 Redis 进程，一个连接请求要依次通过：

```text
公网客户端 redis-cli -h <你的服务器IP> -p 6379
   │  SYN
   ▼
[关卡1] 云平台边缘：安全组入站规则
   │      拒绝 → 静默丢包 → 客户端「超时」（无 RST）
   ▼  允许
[关卡2] 云主机虚拟网卡 → 内核协议栈
   │      查「目的地址:端口」有无监听套接字
   │      bind 只绑回环 → 公网地址上无监听 → 内核回 RST
   │      → 客户端「Connection refused」
   ▼  有监听
[关卡3] Redis 进程：protected-mode（无 bind+无密码时挡非回环来源）
   │      命中 → DENIED 文案（Linux）/ 立即重置（本 Windows 构建）
   ▼  放行
[关卡4] Redis 进程：requirepass 认证
   │      未认证 → NOAUTH；密码错 → WRONGPASS
   ▼  认证通过
命令执行（rename-command 移除的命令在这一步报 unknown command）
```

**每一关独立判断，任何一关失败，连接就到不了下一关。**
安全组是关卡 1，bind 是关卡 2，protected-mode/requirepass 是关卡 3/4。
「放开安全组」只是打开了关卡 1——关卡 2 的 bind 若只绑回环，
公网地址上根本没有监听套接字，内核直接回 RST。

### 3.2 两个独立开关

把两层抽象成两个开关：

- **安全组开关**：这个端口的流量**能不能进机器**（云平台边缘决定）。
- **bind 开关**：这个地址上**有没有人监听**（服务进程决定）。

两者相与才是「公网可达」：**可达 = 安全组允许 ∧ bind 覆盖该地址**。
类比：小区大门放行（安全组），不等于你家房门开着（bind）——
你家门牌号只挂在「回环」这条内部走廊上，大街上的人按公网地址找过来，
发现那个地址上根本没有门。

### 3.3 四象限：每种组合的实测形态

| 安全组 6379 | Redis bind | 公网直连结果 | 错误形态 | 证据 |
| --- | --- | --- | --- | --- |
| 允许 | 非回环（内网/公网地址） | **可达**（危险组合） | PING 直达，NOAUTH/WRONGPASS 或裸奔 | 第八章事故形态 |
| 允许 | 仅回环 127.0.0.1 | 不可达 | **Connection refused**（RST） | 本地实例 A 实测：跨网卡 10061 |
| 拒绝 | 非回环 | 不可达 | **超时**（静默丢包，无 RST） | 云探针实测：8 秒无响应 |
| 拒绝 | 仅回环（推荐） | 不可达 | 超时（双保险） | 云现状：探针超时 + conf bind 回环 |

两个实测证据正好覆盖两种失败形态：

- 本地实例 A（bind 127.0.0.1）：从局域网地址连 16399 →
  `CONNECT_FAILED SocketError=ConnectionRefused NativeErrorCode=10061`。
  这就是「安全组允许但 bind 回环」的等价形态——包到了机器，内核发现
  该地址无监听，回 RST。
- 云主机（安全组拒绝 6379）：从本地连 <SERVER_IP>:6379 →
  `TIMEOUT_no_RST_after_ms=8000`。包在云平台边缘就被丢了，根本没到内核。

**「拒绝」与「超时」的区别由此成为定位利器**：收到 RST 说明包到了机器、
问题在 bind/监听；超时无 RST 说明包没到机器、问题在安全组/路由。
第九章把这条规则扩展成完整排错决策树。

### 3.4 场景复盘：「我在安全组开了 6379，为什么还是连不上？」

把一次真实排查泛化成标准案例：

1. 现象：本地 `redis-cli -h <你的服务器IP> -p 6379 PING` 连不上。
2. 第一反应：安全组没开？去控制台把 6379 加进允许规则。
3. 再试：**还是连不上**（若之前是超时，此时可能变成 Connection refused——
   形态变化恰恰证明安全组已放行、包到了机器）。
4. 真相：云 Redis 的 conf 写着 `bind 127.0.0.1 -::1`（审计摘录 87/2289 行），
   公网地址上没有监听套接字。安全组放行只是打开了关卡 1，关卡 2 依然关着。
5. 正确修法：**不是改 bind 去公网**（那等于拆防线），而是走 SSH 隧道
   （第四章）——让连接从云主机本机的回环进去。
6. 收尾：把第 2 步临时加的 6379 允许规则**删掉或改回拒绝**。
   临时开口忘了关，是公网暴露事故的头号来源（3.6 节）。

结论一句话：**安全组放开端口是「公网可达」的必要条件，不是充分条件；
bind 覆盖该地址是另一个必要条件。两层缺一不可。**

### 3.5 反向问题：「安全组拒绝 6379，会不会把隧道和应用也挡死？」

不会。原因是 1.2 节埋下的那句话：**安全组只过滤进出虚拟网卡的外部流量，
回环流量不经过安全组**。

看两条正当访问路径：

```text
路径A：同机应用（生产形态）
  app 进程 ──connect 127.0.0.1:6379──► 内核回环 ──► redis-server
  全程在本机内核里，不出虚拟网卡 → 安全组根本看不到这条流量

路径B：SSH 隧道（验证形态）
  本地 redis-cli ──127.0.0.1:16379──► 本地 ssh 客户端
     ──加密流量:22──► [安全组:22 允许] ──► 云 sshd
     ──sshd 在云主机本机 connect 127.0.0.1:6379──► 内核回环 ──► redis-server
  过安全组的只有 22 端口的 SSH 流量；
  云主机内 sshd→Redis 那一跳是回环，同样不经过安全组
```

实测佐证这两条路径与「公网拒绝」并存：

- 云探针：公网 6379 超时（安全组拒绝生效）；
- 云审计：在云主机本机 `redis-cli PING` 回 PONG（回环路径畅通）；
- 隧道实测横幅：本地 127.0.0.1:16379 拿到云 Redis 8.2.13 版本（第四章逐字给出）。

三者同时成立，互不矛盾。**安全组的 6379 拒绝规则只挡「公网直连」这一种
访问方式，不挡任何正当的内部/隧道访问。**

### 3.6 那为什么不干脆「允许 6379」？——拒绝规则是纵深防御的保险

既然 bind 回环已经兜底，安全组那条「拒绝 6379」是不是多余？不是。
推演一下「不拒绝」的世界：

- 现状：bind 回环 + 安全组允许 6379 → 公网依然连不上（关卡 2 关着），
  **看起来**一切正常。
- 某天：有人为了「临时调试」把 bind 改成 0.0.0.0；或新起一个实例忘了配 bind；
  或配置合并出错把 bind 行弄丢；或升级后发行版默认配置覆盖了加固段——
  **关卡 2 一旦打开，公网立即直达 Redis**。没有拒绝规则，没有任何东西
  再挡一道；扫描器分钟级发现，第八章的事故链随即启动。
- 有拒绝规则的世界：同样的 bind 失误发生，公网流量依然被关卡 1 拦死，
  事故被降级成「内网可达」——损失面小一个数量级，且给你留出发现与修复的时间。

这就是纵深防御（defense in depth）的含义：**每一层都假设其他层可能失效**。
bind 回环与安全组拒绝互为冗余，两道锁不嫌多——「当前没暴露」是两层共同
作用的结果，不是任何一层的单独功劳。拆掉任何一层，系统就从「双保险」
退化成「单点正确性依赖」，而配置失误恰恰是大概率事件。

所以纪律是：**6379 的拒绝规则保留，永远不要为了「方便验证」去放开它**——
验证有不需要放开它的正道（3.7 节）。

### 3.7 验证只需要 22：最小开口原则

本地开发/测试要访问云 Redis，需要的全部开口是：

| 开口 | 来源限制 | 用途 |
| --- | --- | --- |
| 云安全组 TCP 22 | <你的IP>/32 | SSH 登录 + 隧道载体，唯一需要的口 |
| 本地 16379 监听 | 仅 127.0.0.1（ssh -L 默认） | 隧道本地转发口，不对外 |

不需要开 6379，不需要开 8080，不需要改 bind，不需要关 protected-mode。
第四章给出完整命令与实测；第五章把「验证场景」与「生产部署场景」的
端口清单分别列全。

### 3.8 本章小结

- 公网可达 = 安全组允许 ∧ bind 覆盖该地址 ∧（protected-mode/密码放行）。
  三层独立，任何一层关着都不可达。
- bind 回环时，安全组允许 6379 也连不上（RST 拒绝）；安全组拒绝时，
  公网直连超时——两种错误形态对应两层，是排错的第一线索。
- 安全组拒绝 6379 **不阻碍**隧道与应用：回环流量不经过安全组。
- 拒绝规则是纵深防御的保险：bind 一旦被改/失误，它是最后一道闸，应保留。
- 验证只需 22 限自己 IP；「临时开 6379」是不需要也不应该的弯路。

## 四、SSH 隧道：本地 16379 → 云 6379 回环

第三章的结论落到操作上就是一句话：**验证只需要 22 一个口**。
这一章给出完整命令、逐字实测与工程里的配套配置，把「本地够到云上回环服务」
这条路走通。

### 4.1 隧道解决什么问题

云 Redis 只绑回环（第二章），安全组拒绝 6379（第一章）——公网直连被两层
独立防线挡死，这是**正确的形态**，不该为了本地验证去拆任何一层。
但本地开发/测试确实需要访问云上的真实 Redis（比如验证生产版本行为、
排查只在云上复现的问题）。SSH 本地端口转发就是为此而生的正道：

- 不改云 Redis 的 bind，不关 protected-mode，不动安全组 6379 规则；
- 复用已经开放的 22 端口（限自己 IP），流量全程 SSH 加密；
- 对本地应用来说，云 Redis 就像跑在本机 127.0.0.1:16379 上一样。

### 4.2 工作原理：一条加密通道 + 两跳回环

```text
本地机器                                云主机
┌──────────────────────┐               ┌─────────────────────────────┐
│ redis-cli/应用        │               │                             │
│   │ connect           │               │   sshd ──connect──► Redis   │
│   ▼ 127.0.0.1:16379   │   SSH 加密    │        127.0.0.1:6379       │
│ ssh 客户端 ───────────┼──:22──────────┼──► （云本机回环，不出网卡）   │
│   （-L 本地转发监听）  │  [安全组:22允许]│                             │
└──────────────────────┘               └─────────────────────────────┘
```

拆开看三跳：

1. **本地跳**：客户端连本地 127.0.0.1:16379，这个监听是 ssh 客户端自己开的
   （`-L` 参数），不是 Redis。
2. **跨网跳**：ssh 把这条连接的数据装进 SSH 加密通道，从 22 端口送到云 sshd。
   过安全组的只有这一跳——22 允许即畅通，6379 拒绝规则与此无关。
3. **云内跳**：sshd 在云主机**本机**发起 `connect 127.0.0.1:6379`。
   对 Redis 来说，这条连接的来源就是回环——bind 回环放行、
   protected-mode 放行（来源是回环）、安全组根本看不到（3.5 节路径 B）。

所以隧道不是「绕过」防线，而是**把连接的发起点搬到云主机内部**，
让每一层防线都按自己的规则正常放行。这正是它安全的原因：
防线一个没拆，访问却成立了。

### 4.3 命令与参数

```bash
ssh -i <你的私钥路径> -p 22 -N -L 16379:127.0.0.1:6379 <你的用户名>@<你的服务器IP>
```

| 参数 | 含义 | 为什么 |
| --- | --- | --- |
| -i <你的私钥路径> | 指定 SSH 私钥文件 | 密钥登录，不用口令；私钥路径不入库不外传 |
| -p 22 | SSH 服务端口 | 与安全组放行的口一致 |
| -N | 不执行远程命令，只做转发 | 隧道的全部目的就是转发，不开 shell 攻击面更小 |
| -L 16379:127.0.0.1:6379 | 本地转发：本地 16379 → （经 SSH）→ 云侧视角的 127.0.0.1:6379 | 冒号后半段的地址是**在云主机上解析的**——写 127.0.0.1 就是云本机回环 |
| <你的用户名>@<你的服务器IP> | 登录目标 | 全部占位符，真实值只存在于本机配置 |

三个容易踩的细节：

1. **-L 的本地监听默认只绑 127.0.0.1**。完整语法是
   `-L [绑定地址:]本地端口:目标地址:目标端口`，不写绑定地址时 ssh 只监听回环——
   隧道口不会暴露给局域网里的其他机器。**不要**画蛇添足写成
   `-L 0.0.0.0:16379:...`：那等于把云 Redis 的入口开放给你所在的整个网段，
   亲手拆掉「隧道只服务本机」这道默认防线。
2. **保持会话开着**。-N 模式下 ssh 前台挂住就是隧道活着；窗口关掉/Ctrl+C
   隧道即断，本地 16379 监听随之消失（第九章的「隧道断」形态）。
3. **为什么本地口选 16379 而不是 6379**：16379 = 6379 + 10000，是个好记的
   「转发版 6379」专用口，与标准 6379 区分开——本地若另有服务占着 6379
   也不会撞。（内嵌测试 Redis 用的是随机空闲端口、并不占 6379，见 5.1 节。）
   16379 的来历与「+10000 恰合集群总线约定」的澄清见第七章专节。

### 4.4 工程里的隧道脚本（变体说明）

gavel-auction 工程的部署辅助目录里有一个现成的隧道脚本，核心命令块逐字如下
（变量来自本机 deploy.config，真实值不入库）：

```powershell
ssh -i $key -p $port -N `
    -L 3306:127.0.0.1:3306 `
    -L 6379:127.0.0.1:6379 `
    "$user@$ip"
```

注意这个脚本用的是**本地 6379/3306 映射变体**：本地端口与云端口同号，
适合本地 6379 空闲的场景，后端配置不用改（仍连 localhost:6379）。
而 external 实测约定（4.6 节）用专用口 **16379**，与标准 6379 区分开，
本地即使另有服务占着 6379 也不冲突。两种写法原理完全相同，按本地端口
占用情况选一种即可；`-L 3306:127.0.0.1:3306` 同理把云 MySQL 映射到本地——
数据库与缓存都不需要开公网口。

### 4.5 验证：隧道通了是什么样子

隧道建立后，在本地另开一个终端：

```bash
redis-cli -h 127.0.0.1 -p 16379 -a 123456 --no-auth-warning PING   # 演示密码 123456 仅演示用
# 期望输出：PONG
redis-cli -h 127.0.0.1 -p 16379 -a 123456 --no-auth-warning INFO server   # 演示密码 123456 仅演示用
# 看 redis_version 字段：应为云侧版本，而不是本地内嵌版本
```

版本字段是「隧道确实通到云上」的铁证——本地内嵌是 5.0.14.1，云侧是 8.2.13，
两者不可能混淆。云外部实测记录的路由横幅逐字摘录（已去标识）：

```text
# Tunnel route evidence (reused from the cloud external verification record,
# sanitized excerpt; owner/task identifiers removed). 2026-12-14.
# Local tunnel 127.0.0.1:16379 -> cloud 127.0.0.1:6379 over SSH port 22.

=== VERSION BANNER (external route confirmed) ===
[external] 云 Redis 实测版本 redis_version=8.2.13 @ 127.0.0.1:16379（平台 Linux 6.8.0-147-generic x86_64）
```

对照第一章的云探针：同一时刻，公网 <你的服务器IP>:6379 直连**超时**
（安全组拒绝生效），而本地 127.0.0.1:16379 经隧道拿到云 Redis 的 PONG 与
版本横幅。**「公网摸不着」与「隧道够得着」并存**——这就是第三章
「拒绝规则不阻碍正当访问」的完整实证。

顺带两条纪律：

- `-a` 在命令行明文传密码会留在 shell 历史里，redis-cli 也会告警；
  演示环境图方便可以加 `--no-auth-warning`，生产交互建议进入 redis-cli 后
  再 `AUTH`，或用 `REDISCLI_AUTH` 环境变量。
- 演示密码 123456 仅演示用；云侧真实口令是强随机值，只存在于服务器侧
  环境文件与本机私有配置（第 30 篇讲注入链路）。

### 4.6 应用侧怎么连：external profile 整文件

本地应用连隧道口不需要改代码，工程里备好了 external profile
（整文件逐字注入）：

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

逐点解读：

- `port: ${REDIS_PORT:16379}`：缺省就是隧道本地口。环境变量可覆盖，
  真实坐标不落地到仓库——与第 30 篇的占位符注入是同一套纪律。
- `host: ${REDIS_HOST:localhost}`：隧道监听在本地回环，localhost 即达。
- `password: ${REDIS_PASSWORD:}`：口令走环境变量，仓库里永远是空兜底。
- `database: 15`：实测数据独占 15 号库，与业务库物理隔离。
- 头部注释的隔离纪律值得照抄到任何「连真实环境做验证」的场景：
  键名一律 TEST_PREFIX + runId（每次运行随机生成，多人/多次互不踩踏）；
  收尾用 SCAN 分批匹配 + UNLINK 只删自己的键；**严禁 FLUSHDB/FLUSHALL**
  （会清掉别人的数据）、**严禁 KEYS ***（O(N) 阻塞主线程，
  生产大库上是事故级操作——云侧审计里 KEYS 已被 rename-command 移除，
  第二章实测 `ERR unknown command 'KEYS'`）。

启动方式：`--spring.profiles.active=external`，配合 REDIS_PASSWORD 环境变量。
应用眼里的云 Redis 就是「本机 16379 上的一个普通 Redis」，
连接池、序列化、命令语义全部与生产一致——这正是用隧道做验证的价值：
**验证环境与生产环境的差异被压缩到只剩一条 SSH 通道**。

### 4.7 隧道的使用纪律

- **性能预期**：每条新建 SSH 会话有握手开销（秒级）；隧道建好后，
  每条 Redis 命令只增加约一个网络往返（RTT）的延迟。所以正确姿势是
  **一条持久隧道 + 应用连接池复用**，而不是每个请求新开 ssh。
- **用完即关**：隧道是临时验证通道，不是常驻生产链路。验证结束 Ctrl+C
  关掉，本地 16379 监听消失，攻击面归零。生产应用连的是云本机回环 6379
  （第六章），根本不经过隧道。
- **断了会怎样**：SSH 会话因网络切换/超时断开后，本地 16379 要么拒绝连接
  （ssh 已退出），要么命令挂起无响应（半开连接）。重建隧道即恢复；
  应用侧表现为连接池报错，重连机制会自愈。第九章有专门条目。
- **多人多跑**：runId 隔离（4.6 节）保证共用一条云 Redis 互不踩踏；
  隧道本身每人各建各的，本地口互不冲突。

### 4.8 本章小结

- 隧道 = 本地 ssh 监听 16379 + SSH 加密通道（22）+ 云 sshd 本机回环连 6379。
- 过安全组的只有 22；云内那一跳是回环，6379 拒绝规则与 bind 回环都正常放行。
- 验证只需 22 限自己 IP，不改任何云上防线；本地口 16379 是专用隧道转发口。
- 应用走 external profile（REDIS_PORT 缺省 16379、database 15、runId 隔离）。
- 隧道是临时通道，用完即关；生产链路不经过它。

下一章把「验证场景」与「生产部署场景」的端口清单分别列全——
两个场景各开什么口、各不该开什么口，一张表看清。

## 五、验证场景 vs 生产部署场景：端口清单分别列全

同一个工程有两种「跑起来」的场景：本地开发/测试要够到云 Redis（验证场景），
云上正式对外服务（生产部署场景）。两种场景的端口清单**不一样**，
混在一起是「该开的没开、不该开的开了」的根源。这一章分别列全。

### 5.1 验证场景：本地开发/测试 → 云 Redis

形态：本地跑应用与测试（内嵌 Redis 供单元测试），需要连云上真实 Redis 时
走第四章的 SSH 隧道。

**云侧需要开的口（安全组入站）：**

| 端口 | 来源 | 动作 | 用途 |
| --- | --- | --- | --- |
| 22 | <你的IP>/32 | 允许 | SSH 登录 + 隧道载体，**唯一需要的口** |
| 6379 | 0.0.0.0/0 | 拒绝（保留） | 纵深防御保险，验证不需要放开它 |
| 其余 | — | 默认拒绝 | 白名单之外一律不进 |

**本地机器上的监听（全部只绑回环，不对外）：**

| 端口 | 谁在监听 | 用途 | 存在时机 |
| --- | --- | --- | --- |
| 随机空闲端口 | 内嵌 redis-server（测试拉起） | 单元/集成测试的本地 Redis；ServerSocket(0) 由 OS 分配，并行测试不撞口 | 测试运行期间 |
| 16379 | ssh 客户端（-L 转发） | 隧道本地口 → 云 6379 回环 | 隧道开着期间 |
| 8080 | 本地 Spring Boot 应用 | 本地调试 HTTP 接口 | 应用运行期间 |

**云侧不需要任何改动**：Redis 照常 bind 回环 + protected-mode + requirepass，
应用照常不对外。验证场景的全部新增开口只有「安全组 22 限自己 IP」一条，
而这一条通常早就存在（运维本来就要 SSH）。

### 5.2 生产部署场景：云对外服务

形态：公网用户访问网站，应用与 Redis/MySQL 同机，全部数据服务只绑回环。

**安全组入站：**

| 端口 | 来源 | 动作 | 用途 |
| --- | --- | --- | --- |
| 80 | 0.0.0.0/0 | 允许 | HTTP 入口（Nginx，301 → HTTPS） |
| 443 | 0.0.0.0/0 | 允许 | HTTPS 入口（Nginx 终结 TLS） |
| 22 | <你的IP>/32（运维出口） | 允许 | 运维通道，限源 IP |
| 6379/8080/3306/26379/7000-7005/17000-17005 | 0.0.0.0/0 | 拒绝/默认拒绝 | 数据口与管理口一律不进公网 |

**云主机内部的监听：**

| 端口 | 谁在监听 | 绑定地址 | 谁能访问 |
| --- | --- | --- | --- |
| 80/443 | Nginx | 0.0.0.0（对外） | 公网用户（唯一公开面） |
| 8080 | Spring Boot（--server.address=127.0.0.1） | 仅回环 | 只有同机 Nginx |
| 6379 | redis-server（bind 127.0.0.1 -::1） | 仅回环 | 只有同机应用/本机运维 |
| 3306 | MySQL | 仅回环/内网 | 只有同机应用 |

**HA 扩展（生产模板，本机未真跑，第六章逐段审查）：**

| 端口 | 角色 | 绑定/放行范围 |
| --- | --- | --- |
| 26379 | Sentinel 哨兵 | 内网（哨兵之间 + 应用客户端），公网拒绝 |
| 7000-7005 | Cluster 数据节点 | 内网（节点互连 + 客户端），公网拒绝 |
| 17000-17005 | Cluster 总线（port+10000） | 内网，**必须与节点端口同时放行** |

生产场景**不存在 16379**：没有隧道，应用直连云本机回环 6379。
16379 只在验证场景的本地机器上存在（第七章澄清）。

### 5.3 两个场景的对照与共同点

| 维度 | 验证场景 | 生产部署场景 |
| --- | --- | --- |
| 公网入口 | 无（本地应用不对外） | Nginx 80/443 |
| 云安全组新增口 | 22 限自己 IP（通常已有） | 80/443 对公众 + 22 限运维 IP |
| 应用连 Redis 的路径 | 本地 16379 → SSH → 云回环 6379 | 云本机回环 6379 直连 |
| 16379 | 本地隧道口（ssh 监听） | 不存在 |
| 6379 公网 | 拒绝（保留） | 拒绝（保留） |
| Redis bind | 云侧回环，不改 | 云侧回环 |

共同点是底线：**两个场景都不把 6379 暴露公网，都不改 bind 去公网，
都不关 protected-mode**。差异只在「流量从哪进来」：验证从 22 的加密通道进，
生产从 80/443 的 Nginx 进——数据口永远藏在回环/内网后面。

### 5.4 常见错误清单（不用会怎样）

1. **为了验证方便把 6379 加进安全组允许**：不需要（隧道就够了），
   而且忘了删就是公网暴露事故的头号来源（3.6 节）。
2. **把 8080 开公网「省掉 Nginx」**：管理端点/错误堆栈/慢连接攻击直达应用，
   TLS 与限流都要应用自己扛（第六章 Nginx 注释原话）。
3. **22 不限源 IP**：全网爆破尝试刷满日志，弱口令即整机沦陷（1.3 节）。
4. **生产照搬验证场景的隧道当常驻链路**：隧道是临时通道，ssh 会话一断
   应用就断连；生产应用与 Redis 同机回环直连，没有中间环节（4.7 节）。
5. **HA 模板只放行 7000 段忘了 17000 段**：节点互相失联，集群建不起来
   或频繁误判下线（第六章集群模板注释原话，第七章展开）。

清单列完了，下一章把生产形态的完整流量拓扑画出来——每一跳为什么这么走，
配置文件逐字给出。

## 六、生产流量拓扑：公网唯一入口 Nginx（含 HA 模板）

第五章给了清单，这一章把清单背后的**流量走向**画清楚，并把工程里的
生产配置逐字给出。部署形态本身（内嵌 Tomcat、可执行 jar、发布目录结构）
见第 21 篇；systemd 监管机制与 Redis 服务器侧持久化/内存配置见第 27 篇
第 18 章；环境文件的放置与注入链路见第 30 篇。本章只聚焦**网络层**：
每一跳从哪来、到哪去、为什么这么走。

### 6.1 全景拓扑

```text
公网用户
   │  HTTPS 443（HTTP 80 → 301 跳转）
   ▼
[安全组：80/443 允许，其余拒绝]
   │
   ▼
Nginx（监听 0.0.0.0:80/443，TLS 终结/限流/入口日志）
   │  proxy_pass http://127.0.0.1:8080   ← 回环，不出网卡
   ▼
Spring Boot 应用（--server.address=127.0.0.1，只听回环）
   │  connect 127.0.0.1:6379             ← 回环
   ▼
redis-server（bind 127.0.0.1 -::1 + protected-mode yes + requirepass）

旁路：
  /actuator/* ── Nginx allow 127.0.0.1 + <你的内网网段>，其余 deny（403）
  MySQL 3306 ── 仅回环/内网，应用同机直连
  运维 ── SSH 22（限 <你的IP>/32），验证时叠加隧道（第四章）
```

三条设计原则贯穿全图：

1. **公网唯一入口是 Nginx**：经过充分加固的成熟入口组件，TLS/限流/日志
   都在这一层；应用进程与数据服务从公网根本不可达。
2. **机器内部全走回环**：Nginx→应用、应用→Redis 都是 127.0.0.1，
   不出虚拟网卡，安全组看不到也不需要看到（3.5 节）。
3. **每一层都有自己的防线**：安全组管边界，bind 管监听地址，
   密码管身份——任何一层失误都有下一层接着（第三章）。

### 6.2 入口层：Nginx 站点配置整文件

```nginx
# ============================================================
# 【文章 27-18】Nginx 反向代理站点配置：公网流量的唯一入口。
# 作用：外部请求 → Nginx(80) → 回环 127.0.0.1:8080 → Spring Boot。
# 为什么需要反向代理而不是让 Tomcat 直接面向公网：
#   1. 应用只监听回环（gavel.service 的 --server.address=127.0.0.1），
#      8080 从公网根本不可达，攻击面只剩 Nginx 一个经过充分加固的入口；
#   2. 慢客户端隔离：公网慢连接由 Nginx 缓冲承接，Tomcat 线程不被拖住；
#   3. 统一入口日志/限流/TLS 终结都在这一层做，应用零改动。
# 不用会怎样：Tomcat 直接暴露公网，管理端点/错误堆栈/慢连接攻击
#   全部直达应用进程，且 TLS、静态资源、多站点路由都要应用自己实现。
# 替代方案边界：云负载均衡（SLB/ALB）+ 多实例在弹性与高可用上更优；
#   单机单实例场景 Nginx 反代是最轻的完整方案。
# 安装位置：/etc/nginx/conf.d/gavel.conf（或直接放入 sites-enabled 目录）
# 生效命令：sudo nginx -t && sudo systemctl reload nginx
#   nginx -t 先做语法校验——配置写错直接 reload 会让整站 502，
#   先校验再加载是零事故变更的基本纪律。
# ============================================================

server {
    # 监听 80（HTTP）。生产上 TLS 证书配好后应加 listen 443 ssl 并把
    # 80 整体 301 到 https；本模板聚焦反代骨架，证书路径不落地任何真实域名。
    listen 80;
    # server_name：占位符，部署时替换为 <你的域名或服务器IP>。
    # 不匹配任何 Host 的请求会落到 default_server——显式写清本站域名
    # 可避免"任意域名解析到本机都能访问本站"的寄生解析问题。
    server_name <你的域名或服务器IP>;

    # 请求体上限 1m：本服务只有 JSON 小报文（出价/登录），1m 绰绰有余。
    # 不设的后果：Nginx 默认也是 1m，但显式声明让"超大报文被 413 拒绝"
    # 成为有意识的防线，而不是依赖默认值的巧合——恶意大包体是常见 DoS 手法。
    client_max_body_size 1m;

    # 访问日志独立成文件：排查"谁在什么时间请求了什么"的第一现场。
    # 与应用日志（journald）分开，入口层与业务层证据互不淹没。
    access_log /var/log/nginx/gavel-access.log;
    error_log  /var/log/nginx/gavel-error.log;

    # ---- 业务流量：全部转发到回环上的应用 ----
    location / {
        # 上游地址：应用只绑 127.0.0.1:8080（见 gavel.service），
        # Nginx 与应用同机，走回环转发，不出网卡。
        proxy_pass http://127.0.0.1:8080;

        # proxy_set_header 四件套（缺一件就有一类信息在代理层丢失）：
        # Host：把原始 Host 传给应用。不传的后果：应用看到的 Host 是
        #   127.0.0.1:8080，生成绝对 URL/重定向地址全部指回回环，外部不可达。
        proxy_set_header Host $host;
        # X-Real-IP：客户端真实 IP。不传的后果：应用日志/风控/限流看到的
        #   全是 127.0.0.1（Nginx 的地址），按 IP 限流会把所有用户当成同一人。
        proxy_set_header X-Real-IP $remote_addr;
        # X-Forwarded-For：完整代理链（client, proxy1, proxy2...）。
        #   $proxy_add_x_forwarded_for = 已有 XFF + 本次 remote_addr，
        #   多层代理时链路不丢。应用取第一个非可信段即真实客户端。
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        # X-Forwarded-Proto：原始协议（http/https）。TLS 在 Nginx 终结后
        #   应用侧只见 http；不传的后果：应用生成的重定向/绝对 URL 用 http，
        #   浏览器从 https 页面跳 http 触发混合内容拦截。
        proxy_set_header X-Forwarded-Proto $scheme;

        # 连接超时 5s：与上游建立 TCP 连接的上限。回环连接毫秒级完成，
        # 5s 还连不上说明应用进程没起来——快速失败返回 502，
        # 不让请求挂 60s（默认值）拖死 Nginx worker 连接数。
        proxy_connect_timeout 5s;
        # 读超时 30s：等上游响应体的上限。要大于应用最慢接口的 P99 耗时，
        # 小于用户可忍受的等待。设太短：慢接口被 504 误杀；
        # 设太长：应用卡死时请求堆积，连接池耗尽雪崩。
        proxy_read_timeout 30s;
        # 发送超时 30s：向上游写请求体的上限，与读超时对称设置。
        proxy_send_timeout 30s;
    }

    # ---- 运维端点：只放行内网，公网一律 403 ----
    # /actuator/health 与 /actuator/info 会暴露组件拓扑/版本信息，
    # 是攻击者侦察的第一目标。allow/deny 按书写顺序匹配，命中即止：
    # 回环（本机监控探针）→ 内网网段（监控系统）→ 其余全拒。
    # 不限制的后果：任何人可枚举健康详情，数据库/Redis 故障状态对外直播。
    location /actuator/ {
        allow 127.0.0.1;
        # 内网监控网段占位：部署时替换为 <你的内网网段>（私有网段 CIDR 形态）。
        # 严禁写成 allow all——那等于没配。
        allow <你的内网网段>;
        deny all;
        # 被放行的内网请求同样走四件套转发（这里只需 Host 与真实 IP，
        # 监控探针不依赖协议头，保持最小配置）。
        proxy_pass http://127.0.0.1:8080;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_connect_timeout 5s;
        proxy_read_timeout 30s;
    }
}
```

网络层要点（其余注释已把「为什么/不用会怎样」写全，这里只串主线）：

- `listen 80` + 注释里的 443 规划：生产配好证书后加 `listen 443 ssl`，
  80 整体 301 到 https——安全组对应放行 80/443 两个口。
- `proxy_pass http://127.0.0.1:8080`：上游是**回环地址**，与 6.3 节应用的
  `--server.address=127.0.0.1` 严格配套。这一行就是「公网流量进不了应用进程，
  只能经 Nginx 转发」的落点。
- 四件套 header（Host/X-Real-IP/X-Forwarded-For/X-Forwarded-Proto）：
  代理层不丢客户端信息，应用侧限流/风控/重定向才正确。
- `location /actuator/`：`allow 127.0.0.1` → `allow <你的内网网段>` →
  `deny all`，按书写顺序命中即止。运维端点只放行本机探针与内网监控，
  公网一律 403——**管理口绝不随业务口一起暴露**。
- 生效纪律：`sudo nginx -t && sudo systemctl reload nginx`，
  先语法校验再加载，配置写错直接 reload 会让整站 502。

### 6.3 应用层：systemd 单元整文件（网络相关行重点看）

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

97 行里与本文网络主题直接相关的是这几处：

- **ExecStart 行的 `--server.address=127.0.0.1`**：应用只监听回环。
  这是 Tomcat 层的「bind」，与 Redis 的 bind 同构——8080 在公网地址上
  根本没有监听，即使安全组误放 8080，公网也连不上（第三章四象限同样适用）。
  注释原话：公网唯一入口是 Nginx，8080 不暴露到外网，是安全组/防火墙之外的
  第二道纵深防御。
- **EnvironmentFile=/opt/gavel/config/gavel.env**：Redis/数据库坐标与口令
  从环境文件注入，真实值不入库（6.4 节；链路细节见第 30 篇）。
- **User=gavel 非 root + NoNewPrivileges/ProtectSystem/ProtectHome/PrivateTmp**：
  进程被攻破时的破坏面限制——网络防线之外的主机层纵深（第八章事故链的
  最后一环兜底）。

其余（Type=exec 与 notify 的坑、Restart 策略、优雅停机预算、journald 日志）
属于进程监管主题，第 27 篇第 18 章已展开，本文不重复。

### 6.4 应用侧 Redis 坐标：环境文件 Redis 段

```bash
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
```

三个变量把「应用怎么连 Redis」收敛成一张小表：

- `REDIS_HOST=127.0.0.1`：与 Redis 的 bind 回环**配套**——同机部署，
  回环直连，不经过任何网络设备。异机部署才改内网地址并同步调整 bind
  （注释原话），同时安全组只放行应用服务器来源。
- `REDIS_PORT=6379`：与 redis-production.conf 的 port 一致。
  注意与验证场景的 16379 区分：生产没有隧道，直连 6379（第五章）。
- `REDIS_PASSWORD=CHANGE_ME`：必须与 requirepass 完全一致，
  否则所有操作报 NOAUTH/WRONGPASS（第九章排错表）。
  演示密码 123456 仅演示用，生产必须强随机密码。

### 6.5 HA 模板之一：Sentinel 哨兵（26379）

以下两份是**生产 HA 模板**：本机没有真跑，按模板注释与官方约定做逐段
静态审查（诚实声明见文首）。单机形态（6.1-6.4）不需要它们；
当 Redis 要主从+自动故障转移时，哨兵登场。端口与 bind 段逐字如下：

```conf
# 哨兵监听端口：26379 是社区约定，客户端（Lettuce/Redisson）按
# sentinel 模式连接时先问哨兵"当前主库是谁"，再连主库。
port 26379
# 与数据节点同范式：systemd Type=notify 单元必须 supervised systemd
# 才发 READY=1（机制与坑详见 redis-production.conf 同名注释）。
supervised systemd
daemonize no
# 只绑回环+内网占位：哨兵端口同样不该暴露公网。
# 异机部署时改为 bind 127.0.0.1 <本机内网IP>。
bind 127.0.0.1 -::1
protected-mode yes
```

网络层解读：

- **26379 是社区约定端口**：客户端（Lettuce/Redisson）按 sentinel 模式
  连接时先问哨兵「当前主库是谁」，再连主库——哨兵是**控制面**，
  数据流量仍走主库 6379。
- **bind 127.0.0.1 -::1 + protected-mode yes**：与数据节点同范式，
  哨兵端口同样不该暴露公网。异机部署改 `bind 127.0.0.1 <本机内网IP>`，
  安全组/防火墙只放行内网来源（其他哨兵 + 应用客户端）。
- 部署形态注释：至少 3 个哨兵分布在不同机器（quorum=2 的多数派前提），
  全放一台机器上机器挂=全灭。哨兵之间、哨兵与数据节点之间的 26379/6379
  互访全部走**内网**——这就是「HA 端口仅内网」的具体含义。

### 6.6 HA 模板之二：Cluster 集群（7000-7005 + 总线 17000-17005）

数据分片场景用 Cluster。节点端口段逐字如下：

```conf
# 节点端口：7000-7005 是社区约定段。每个节点还会占用 port+10000
# （17000）作为集群总线端口（gossip/故障检测/选举通道），
# 防火墙必须同时放行两个端口——只放 7000 的后果：节点互相失联，
# 集群永远建不起来或频繁误判下线。
port 7000
```

安全段逐字如下：

```conf
# ---- 安全（集群版比单机多一条 masterauth）----
supervised systemd
daemonize no
# bind：集群节点必须绑内网可达地址（其他节点要连进来），
# 只绑 127.0.0.1 的后果：跨机节点握手失败，集群建不起来。
# 占位 <本机内网IP> 部署时替换；公网一律安全组拒绝。
bind 127.0.0.1 <本机内网IP>
protected-mode yes
# requirepass：客户端连接密码，全集群所有节点必须一致。
# CHANGE_ME 占位；演示密码 123456 仅演示用，生产必须强随机密码
# （openssl rand -base64 24）。
requirepass CHANGE_ME
# masterauth：本节点作为从库连主库时用的密码。
# 为什么集群必须配：故障转移后主从角色互换，今天的从库明天晋升主库、
# 今天的主库降级从库——每个节点都可能当从库，都要带密码连主。
# 不设的后果：故障转移后新从库连不上新主（NOAUTH），复制中断，
# 集群退化成无副本裸奔。值必须与 requirepass 相同。
masterauth CHANGE_ME
```

网络层解读：

- **7000-7005 是社区约定段**：三主三从共六个节点，每个节点一个端口。
- **每个节点还占 port+10000 作集群总线**（7000→17000，……，7005→17005）：
  gossip/故障检测/选举通道。注释原话：**防火墙必须同时放行两个端口**——
  只放 7000 的后果：节点互相失联，集群永远建不起来或频繁误判下线。
  这是 HA 端口清单里最容易漏的一项（第七章专节再讲）。
- **bind 127.0.0.1 <本机内网IP>**：集群与单机相反，**必须**绑内网可达地址
  （其他节点要连进来）；只绑回环的后果：跨机节点握手失败，集群建不起来。
  但公网一律安全组拒绝——「内网可达」与「公网不可达」并存，
  正是第三章两个开关的集群版应用。
- **requirepass + masterauth 全集群一致**：客户端密码之外多一条 masterauth
  （本节点当从库时连主库用的密码）。故障转移后主从角色互换，
  每个节点都可能当从库——不设 masterauth 的后果：故障转移后新从库连不上
  新主（NOAUTH），复制中断，集群退化成无副本裸奔。
- 客户端视角：集群模式下客户端要能直达**每个**数据节点（MOVED/ASK 重定向），
  所以 7000-7005 对应用所在内网全部放行——这也是集群不适合跨公网访问的
  原因之一：重定向会把客户端引向另一个节点地址，公网路径根本不可达。

### 6.7 本章小结

- 生产流量一条主线：公网 → Nginx 80/443 → 回环 8080 应用 → 回环 6379 Redis；
  /actuator 只放行回环+内网；MySQL 3306 同理藏回环。
- 应用 `--server.address=127.0.0.1` 与 Redis `bind 127.0.0.1 -::1` 同构配套，
  都是「公网地址上无监听」的套接字层防线。
- HA 模板把「仅回环」放宽为「仅内网」：哨兵 26379、集群 7000-7005 +
  总线 17000-17005，公网仍然一律拒绝；总线端口必须与节点端口同时放行。
- 所有真实值走环境文件占位注入（第 30 篇），仓库里只有 CHANGE_ME。

拓扑讲完了，但端口数字散落在六章里容易记混。下一章做一张**端口全景表**：
每个端口是干什么的、归哪个场景、不用会怎样——并专门澄清 16379 的来历。

## 七、项目端口全景：每个端口的作用与归属

前面六章出现了十来个端口号，初学者最容易记混的是「这个口到底在哪台机器上、
谁在监听、什么时候存在」。这一章做一张全景表，按**三类归属**分清，
再逐个讲透，最后专门澄清 16379 的来历。

### 7.1 三类归属（先分清这个，表才不会看混）

- **A 类：本地运行时实际使用**——本地开发/测试期间真实存在的监听：
  内嵌测试 Redis 的随机空闲端口（ServerSocket(0) 由 OS 分配，不占 6379）、
  本地应用 8080、隧道本地口 16379。
- **B 类：云生产实际使用**——云主机上真实存在的监听：Nginx 80/443、
  应用回环 8080、Redis 回环 6379、MySQL 3306、SSH 22。
- **C 类：生产 HA 模板**——工程备好了配置模板、单机形态不启用：
  哨兵 26379、集群节点 7000-7005、集群总线 17000-17005。

特别强调：**16379 是隧道转发口，只存在于 A 类（本地机器、隧道开着期间）**。
云上从来没有 16379 监听——第一章云探针实测 <你的服务器IP>:16379 超时，
就是这个事实的直接证据。

### 7.2 全景表

| 端口 | 归属 | 在哪台机器 | 谁监听/绑定 | 作用 | 公网安全组 |
| --- | --- | --- | --- | --- | --- |
| 22 | A+B | 云（sshd）；本地 ssh 为出站 | 0.0.0.0（限源 IP 放行） | SSH 运维 + 隧道载体 | 允许，限 <你的IP>/32 |
| 80 | B | 云 | Nginx，0.0.0.0 | HTTP 入口，301 → HTTPS | 允许 |
| 443 | B | 云 | Nginx，0.0.0.0 | HTTPS 入口，TLS 终结 | 允许 |
| 8080 | A+B | 本地应用 / 云应用 | 本地调试 / 云仅 127.0.0.1 | Spring Boot HTTP | 拒绝（云）；本地不对外 |
| 6379 | B（云） | 云 Redis；本地仅变体隧道映射 | 云仅 127.0.0.1 -::1 | Redis 数据口（内嵌测试用随机口，不占 6379） | 拒绝（保留保险） |
| 随机空闲端口 | A | 本地（测试拉起） | 内嵌 redis-server，仅 127.0.0.1 | 单元/集成测试 Redis，ServerSocket(0) 由 OS 分配 | 本地不对外 |
| 16379 | A（隧道） | **仅本地** | ssh 客户端 -L，仅 127.0.0.1 | 隧道本地转发口 → 云 6379 | 云上无此口（探针超时实证） |
| 3306 | B | 云 | MySQL，仅回环/内网 | 数据库 | 拒绝 |
| 26379 | C（HA） | 云（哨兵机器） | bind 回环+内网 | Sentinel 监控/故障转移/通知 | 拒绝，仅内网 |
| 7000-7005 | C（HA） | 云（集群机器） | bind 回环+内网 | Cluster 数据节点（三主三从） | 拒绝，仅内网 |
| 17000-17005 | C（HA） | 云（集群机器） | 节点自动占用 port+10000 | Cluster 总线：gossip/故障检测/选举 | 拒绝，仅内网，与节点口同时放行 |

### 7.3 逐端口三问（作用/为什么/不用会怎样）

**22（SSH）**：运维与隧道的唯一通道。为什么限源 IP：全网爆破是常态，
限到自己出口 IP 攻击面归零。不用会怎样：没有它就没有任何正当的远程运维
与验证通道——它是「最小开口清单」里唯一不可省的口。

**80/443（Nginx）**：公网唯一入口。为什么要两个：80 承接明文 HTTP 并 301
跳转到 443，443 终结 TLS——用户输 http 也能安全到达。不用会怎样：
要么网站不可达，要么应用直接暴露公网（5.4 节错误 2）。

**8080（应用）**：Spring Boot 的 HTTP 口。为什么云上只绑回环：
公网流量必须经 Nginx（TLS/限流/日志/慢客户端隔离），应用进程不该被公网
直接摸到。不用会怎样（指「不绑回环」）：管理端点/错误堆栈直达公网，
攻击面翻倍。本地调试时它是 A 类口，浏览器直接访问。

**6379（Redis）**：数据口。为什么只绑回环+密码+安全组拒绝：第一章四条
原因（明文协议/密码唯一闸门/单线程全量命令/写文件能力）。不用会怎样
（指「不设防」）：分钟级被扫描器写入恶意内容（第八章）。

**16379（隧道本地口）**：ssh -L 在本地开的转发监听。为什么需要它：
本地应用/redis-cli 连它就像连云 Redis，而云上防线一个不用拆（第四章）。
为什么选 16379 不选 6379：它是专用的「转发版 6379」（= 6379 + 10000，好记、
与标准 6379 区分开），本地即使另有服务占着 6379 也不撞口。注意内嵌测试
Redis 用的是随机空闲端口、并不占 6379（5.1 节）；4.4 节的变体脚本把本地口
也设成 6379，适合本地没有其它服务占用 6379 的场景。不用会怎样：本地验证只能
「开公网 6379」走弯路——那是不需要也不应该的（3.6 节）。

**3306（MySQL）**：与 6379 同范式的数据口，仅回环/内网。隧道脚本的
`-L 3306:127.0.0.1:3306` 同理映射到本地。不用会怎样（指「开公网」）：
数据库爆破/拖库事故与 Redis 同类。

**26379（Sentinel）**：HA 控制面。为什么需要：主从切换不能靠人肉——
哨兵监控主库、多数派判定下线、自动故障转移、通知客户端新主地址。
不用会怎样：主库挂了只能人工切换，故障窗口以分钟/小时计。
为什么仅内网：哨兵掌握「谁是主」的指挥权，公网暴露等于把切换指挥权
交给攻击者（可伪造主库地址实施中间人）。

**7000-7005（Cluster 节点）**：数据分片。为什么需要：单机内存/写入有上限，
集群把 16384 个槽分散到多个主节点，容量与吞吐水平扩展。
不用会怎样：单点容量天花板，大库场景撑不住。为什么仅内网：
节点间复制与客户端重定向都要求低延迟可信网络，公网路径既慢又不安全。

**17000-17005（Cluster 总线）**：节点间的「悄悄话通道」。为什么需要：
gossip 心跳交换状态、PFAIL/FAIL 故障判定、从库选举拉票，全走总线端口
（约定 = 节点端口 + 10000）。不用会怎样（指「防火墙漏放」）：
数据口通而总线不通，节点互相失联——集群永远建不起来，或运行中频繁
误判下线触发无谓选举。**放行集群必须成对放行两个端口段**，
这是 HA 网络清单里最容易漏的一项。

### 7.4 ★澄清：16379 = 6379 + 10000，是巧合还是约定？

细心的读者会发现：16379 恰好等于 6379 + 10000——而 7.3 节刚讲过
「集群总线端口 = 节点端口 + 10000」。两者有关系吗？**没有，纯属数字巧合，
必须分清**：

1. **Cluster 总线约定**是 Redis 官方机制：节点端口 + 10000 自动占用。
   本工程的集群模板用 **7000-7005** 段，所以总线是 **17000-17005**——
   与 16379 毫无关系。假如集群节点用 6379，总线才会是 16379，
   但本工程不是这个形态。
2. **本文的 16379 专指 SSH 隧道本地转发口**：它出现在
   application-external.yml 的 `REDIS_PORT:16379` 缺省值里，
   是「给隧道一个专用的转发版 6379，与标准 6379 区分开、本地即使另有服务
   占着 6379 也不撞口」的人为选择——选 6379+10000 只是好记（比 6379 大一万），
   不是任何 Redis 机制。（内嵌测试 Redis 用随机空闲端口、并不占 6379，见 5.1 节。）
3. **存在位置完全不同**：总线端口在**云主机**上由 redis-server 自动监听
   （C 类，仅内网）；隧道口在**本地机器**上由 ssh 客户端监听（A 类，仅回环）。
   云探针实测 16379 超时（第一章）证明云上根本没有这个口。

一句话记忆：**16379 在本工程里 = 隧道本地口，与集群总线无关；
集群总线看节点端口 + 10000，本项目是 17000-17005。**

### 7.5 本章小结

- 端口分三类：本地运行时（内嵌随机空闲端口/8080/16379 隧道）、云生产
  （80/443/8080 回环/6379 回环/3306/22）、HA 模板（26379/7000-7005/17000-17005）。
- 公网安全组只放 22（限源）/80/443；其余一律拒绝或默认拒绝。
- 16379 只在本地、只在隧道开着时存在；「6379+10000」是巧合不是机制。
- 集群放行必须成对：节点段 + 总线段，漏一个集群就失联。

端口都认清了，下一章看反面教材：一个无防护的 6379 暴露到公网后，
事故是怎么一环环发生的——以及本文的防线各在哪一环掐断它。

## 八、公网 6379 事故：扫描器是怎么进来的（泛化）

这一章讲反面教材。公开报道里「Redis 暴露公网导致整机沦陷」的事故反复出现，
形态高度一致。这里把事故链**泛化**成标准模型——只讲每一环的机理与防线
在哪掐断，不给可照做的攻击步骤（防御视角，不是攻击手册）。

### 8.1 标准事故链（五环）

```text
[环1] 暴露：6379 开公网 + bind 非回环（或默认未配）
   ▼
[环2] 发现：自动化扫描器扫到开放端口（分钟级）
   ▼
[环3] 进入：无密码/弱密码 → 直接获得命令执行权
   ▼
[环4] 滥用：侦察（INFO 看版本/路径）→ 利用持久化写文件能力
        把恶意内容写进定时任务目录/SSH 公钥文件等敏感位置
   ▼
[环5] 沦陷：恶意任务以 Redis 进程权限执行 → 整机控制权易手
        → 勒索删库 / 挖矿 / 数据窃取 / 作为跳板横向移动
```

逐环拆解：

- **环 1（暴露）**：两个开关同时打开——安全组允许 6379，且 bind 覆盖
  公网地址（第三章四象限的第一行「危险组合」）。常见来源：图方便临时开口
  忘了关、新实例忘配 bind、发行版默认配置覆盖加固段。
- **环 2（发现）**：扫描是**全自动、无差别**的。扫描器 7×24 小时扫全网
  地址段的常见端口清单，6379 赫然在列。从端口开放到被第一批扫描器摸到，
  时间以分钟计——不存在「我的小服务器没人注意」的侥幸。改端口号没用：
  全端口段扫描面前，换口只是隐匿不是安全（redis-production.conf 注释原话）。
- **环 3（进入）**：Redis 的历史默认值是**无密码**。大量事故实例不是
  「被攻破」的，是压根没设防——连上即全权。弱密码（如 123456，仅演示用）在
  字典面前同样等于没设。演示密码 123456 仅演示用，生产必须强随机密码。
- **环 4（滥用）**：Redis 的正当功能——把数据持久化到指定目录——在无防护
  实例上被滥用：攻击者把持久化目标指向系统的敏感目录，把恶意载荷
  （定时任务条目、SSH 公钥等）当作「数据」写进去。这里不展开具体参数组合，
  只需记住机理：**一个能写任意文件的服务权限，等价于半个系统权限**。
- **环 5（沦陷）**：恶意定时任务到点执行/公钥生效，攻击者拿到 shell。
  若 Redis 以 root 跑（常见错误），直接整机最高权限；随后是公开报道里
  那些结局：数据被删并留勒索信息、CPU 被挖矿占满、数据被打包外传。

### 8.2 本文防线各在哪一环掐断

| 事故环 | 掐断它的防线 | 机理 |
| --- | --- | --- |
| 环 1 暴露 | 安全组拒绝 6379（保留保险） | 包进不了机器，bind 失误也不暴露（3.6 节） |
| 环 1 暴露 | bind 127.0.0.1 -::1 | 公网地址上无监听，安全组误放也连不上（第三章） |
| 环 2 发现 | 前两层任一生效 | 扫描器摸不到开放端口，事故链根本不启动 |
| 环 3 进入 | requirepass 强密码 | 连上也要 AUTH，弱口令字典失效 |
| 环 3 进入 | protected-mode yes | 忘配 bind/密码时兜底拒绝非回环来源（第二章） |
| 环 4 滥用 | rename-command 移除 FLUSHALL/FLUSHDB/KEYS | 一键灭库与全量枚举做不了（云审计实测 unknown command） |
| 环 5 沦陷 | 非 root 运行 + systemd 加固 | 即使进程被攻破，写不了系统目录、拿不到新特权（gavel.service 的 User=gavel/ProtectSystem/NoNewPrivileges） |

看这张表的正确方式：**任何一层单独失效，事故链都还有下一层接着**。
反过来，事故实例往往是「一层都没有」：默认无密码 + 默认 bind 所有网卡 +
安全组全放 + root 运行——四环全空，扫描器一来即沦陷。
纵深防御不是锦上添花，是把「大概率发生的配置失误」从事故降级为虚惊。

### 8.3 公开事故的两种常见结局（泛化）

- **勒索型**：数据被清空，库里留下勒索信息要求支付赎金。公开报道中
  这类事件曾成批出现——攻击者甚至不需要「盯上你」，脚本批量扫到即动手。
  教训：备份（RDB/AOF 异地副本）是最后一道挽回手段，但**防线在前，
  备份在后**——不能拿备份当不设防的理由。
- **挖矿型**：整机 CPU 被占满，业务响应劣化，恶意进程常驻。入口同样常见
  于无防护中间件。教训：资源监控告警能发现，但发现时已经沦陷，
  成本远高于事前一条拒绝规则。

两种结局的共同点：**入口都是一个「本来不该开公网」的数据口**。
6379 如此，3306/27017/9200 亦如此。

### 8.4 同类同防：拒绝名单为什么不止 6379

第一章的泛化规则表里，5672/15672/27017 与 6379 并列拒绝。它们是同一类风险：

| 端口 | 服务类型 | 同类风险点 |
| --- | --- | --- |
| 5672 | 消息队列数据口（AMQP） | 默认口令/无认证实例可被投递恶意消息、窃取业务数据 |
| 15672 | 消息队列管理界面 | 管理口暴露公网，弱口令高发，可看全量队列拓扑 |
| 27017 | 文档数据库 | 历史上默认无认证，公网暴露即拖库/勒索 |

范式是一致的：**数据口与管理口一律不进公网；需要访问就走回环/内网/隧道**。
即使本机现在没装这些服务，显式拒绝也是零成本保险——将来装了、忘配 bind，
安全组这道闸还在（3.6 节的推演对任何中间件成立）。

### 8.5 万一发现已经暴露：处置清单

按顺序做，不要跳步：

1. **先断暴露**：安全组立即改回拒绝（或下线公网 IP），别先急着删键。
2. **保全证据**：导出日志（Redis 日志/系统日志/登录记录）、快照当前状态——
   事后溯源与评估损失全靠它。
3. **查持久化痕迹**：检查定时任务目录、SSH 公钥文件、异常进程与外连——
   环 4/环 5 的载荷可能已经落地，**只删 Redis 里的键不等于处置完成**。
4. **轮换全部口令**：Redis 密码、SSH 密钥、数据库口令、应用凭据一律换新。
5. **评估重建**：确认被写入过系统级载荷的机器，最稳妥的处置是重建实例、
   从干净备份恢复数据——「清理过的机器」永远不如「新建的机器」可信。
6. **复盘补防线**：对照 8.2 节表逐层补齐，把临时开口的流程漏洞堵上。

### 8.6 本章小结

- 事故链五环：暴露 → 扫描发现 → 无/弱密码进入 → 写文件滥用 → 整机沦陷。
- 扫描是自动化无差别的，分钟级发现；改端口只是隐匿不是安全。
- 本文每一层防线各掐一环；事故实例的共同点是「一层都没有」。
- 同类数据口/管理口同范式拒绝；发现暴露先断口、保证据、查落地、换口令、
  必要时重建。

事故讲完了，回到日常：连不上时怎么快速定位是哪一层的问题？
下一章把全文的错误形态汇总成一棵决策树。

## 九、排错：开了端口还是连不上

全文的机制到这里可以兑换成排错能力了。核心思路一句话：
**错误形态就是分层定位的指纹**——每一层防线失败时，客户端看到的错误
不一样，按形态就能反推问题在哪一层，不用瞎猜。

### 9.1 第一原理：形态 → 层

| 客户端看到的形态 | 说明包走到了哪 | 问题层 |
| --- | --- | --- |
| 超时（无 RST，干等） | 包没到主机内核，路上被静默丢弃 | 安全组拒绝 / 路由 / 主机防火墙 DROP |
| Connection refused（RST） | 包到了内核，但该地址:端口无监听 | bind 只绑回环 / 服务没起 / 端口写错 |
| DENIED 文案（或连上即被重置） | TCP 通了，Redis 进程拒绝准入 | protected-mode（无 bind+无密码+非回环来源） |
| NOAUTH Authentication required | 准入过了，命令被认证闸拦 | 没发 AUTH / 应用没配密码 |
| WRONGPASS / ERR invalid password | AUTH 发了但不对 | 密码不一致 |
| ERR unknown command 'XXX' | 认证都过了，命令本身没了 | rename-command 治理（是防线不是故障） |
| 本来通着，突然拒绝/挂起 | 路径中途变了 | 隧道断 / 服务重启 / 规则被改 |

这张表的依据全部来自前文实测：超时形态见第一章云探针（8 秒无 RST），
refused 形态见第二章本地实例 A（10061），DENIED/重置形态见实例 B，
NOAUTH/密码错误/unknown command 见第二章逐字输出。

### 9.2 决策树：从症状到修法

```text
连不上云 Redis
│
├─ 症状：超时（干等无响应）
│    → 包没到机器。查安全组 6379 是否拒绝（本文形态下这是【正确】的！）
│    → 对照探针：22 能通说明主机活着，是端口级拦截
│    → 修法：不要开 6379！走 SSH 隧道（第四章）
│
├─ 症状：Connection refused
│    → 包到了机器，该地址无监听。两种可能：
│      a) 你直连的是公网/内网地址，而 bind 只绑回环 → 这是【正确防线】
│         修法：走隧道，不改 bind
│      b) 你在云本机连 127.0.0.1:6379 也 refused → 服务真没起/端口不对
│         修法：systemctl status redis-server；ss -lntp 看实际监听
│
├─ 症状：DENIED 文案（Linux）/ 连上立即被重置（本 Windows 构建）
│    → protected-mode 兜底生效：没配 bind 也没配密码
│    → 修法：补上 bind 与 requirepass（第二章）；严禁关保护模式
│
├─ 症状：NOAUTH Authentication required
│    → 连上了但没认证。修法：redis-cli 里先 AUTH；
│      应用侧检查 REDIS_PASSWORD 是否注入（第 30 篇链路）
│
├─ 症状：WRONGPASS（6+）/ ERR invalid password（5.0）
│    → 密码不一致。修法：比对 requirepass 与 REDIS_PASSWORD 逐字符一致；
│      注意环境文件改后应用要重启才生效
│
├─ 症状：ERR unknown command 'KEYS'/'FLUSHALL'
│    → 不是故障，是 rename-command 防线生效（云审计实测）
│    → 修法：改用 SCAN 分批遍历；灭库类命令生产本来就该禁
│
└─ 症状：隧道本来通着，突然本地 16379 refused 或命令挂起
     → SSH 会话断了（网络切换/超时/窗口被关）
     → 修法：重建隧道；应用连接池会重连自愈（4.7 节）
```

### 9.3 高频错误速查表

| # | 症状 | 根因 | 修法 | 详见 |
| --- | --- | --- | --- | --- |
| 1 | 公网直连 6379 超时 | 安全组拒绝（正确形态） | 走隧道，不开 6379 | 一/三/四章 |
| 2 | 开了安全组 6379 仍连不上，变成 refused | bind 回环，公网地址无监听 | 走隧道；删掉临时允许规则 | 3.4 节 |
| 3 | 云本机连 6379 也 refused | 服务没起/端口错 | systemctl status + ss -lntp | 9.2 |
| 4 | DENIED / 连上即重置 | 无 bind+无密码触发保护模式 | 补 bind+密码，不关保护 | 2.3 节 |
| 5 | NOAUTH | 未发 AUTH/应用没配密码 | AUTH；查 REDIS_PASSWORD 注入 | 2.4/6.4 节 |
| 6 | WRONGPASS / ERR invalid password | 两侧密码不一致 | 逐字符比对；改后重启应用 | 2.2/6.4 节 |
| 7 | unknown command 'KEYS' | rename-command 治理生效 | 用 SCAN；这是防线不是故障 | 2.5 节 |
| 8 | 本地 16379 refused | 隧道没建/ssh 已退出 | 重建隧道，保持窗口开着 | 4.7 节 |
| 9 | 隧道命令挂起无响应 | SSH 半开连接 | 断开重连；可配 ServerAliveInterval | 4.7 节 |
| 10 | ssh -L 报 bind: Address already in use | 本地口被占（变体脚本映射 6379 撞上本地已有 6379 服务） | 隧道口换专用 16379 | 4.3/7.4 节 |
| 11 | 集群建不起来/节点频繁误判下线 | 只放行 7000 段漏了 17000 总线段 | 成对放行两个端口段（仅内网） | 6.6/7.3 节 |
| 12 | 集群跨机握手失败 | 节点只绑了回环 | bind 回环+内网地址（模板占位） | 6.6 节 |

### 9.4 定位工具箱（只读命令，放心用）

云主机上：

```bash
systemctl status redis-server        # 服务活着吗
ss -lntp | grep -E '6379|26379'      # 实际监听在哪个地址:端口（看 bind 的铁证）
redis-cli -h 127.0.0.1 -p 6379 PING  # 回环路径通吗（有密码则先 AUTH）
journalctl -u redis-server -n 50     # 最近日志有没有启动报错
```

本地 Windows 上：

```powershell
Test-NetConnection <你的服务器IP> -Port 22    # SSH 口通吗（对照探针）
Test-NetConnection 127.0.0.1 -Port 16379     # 隧道本地口在吗
```

`ss -lntp` 的输出是 bind 问题的终审证据：`127.0.0.1:6379` 表示只绑回环，
`0.0.0.0:6379` 表示绑了所有地址——看到后者要立刻警觉（防线被拆了，
回第二章补 bind，并确认安全组拒绝规则还在）。

### 9.5 排错三不（红线）

定位归定位，修法不能拆防线。三条红线任何排错场景都不越过：

1. **不关 protected-mode**：DENIED 的正确修法是补 bind/密码，
   不是 `CONFIG SET protected-mode no`（2.3 节：那是拆兜底）。
2. **不改 bind 去 0.0.0.0/公网**：「连不上」的正确修法是走隧道，
   不是把服务暴露出去（3.4 节：那是拆第二道闸）。
3. **不开安全组 6379 公网**：验证只需 22；临时开口忘了关是事故头号来源
   （3.6/8.1 节）。排错结束若曾临时改过规则，**改回去并复核**。

三条红线的共同逻辑：**排错的目标是恢复正当访问路径，不是扩大暴露面**。
凡是「改完就能连上但防线少了一层」的修法，都是错修法。

### 9.6 本章小结

- 形态即指纹：超时=包没到（安全组），refused=到了没监听（bind），
  DENIED=保护模式，NOAUTH/WRONGPASS=认证层，unknown command=治理生效。
- 先对照探针分清「主机活不活」与「端口拦不拦」，再按决策树逐层下钻。
- 隧道类故障看本地 16379 监听在不在；集群类故障先查总线端口成对放行。
- 三不红线：不关保护模式、不改 bind 去公网、不开 6379——修法不拆防线。

最后一章把全文收敛成上线前自检清单与一页速查表。

## 十、自检清单 + 速查表 + 分工收尾

### 10.1 上线前自检清单（逐项打勾）

**安全组（云平台控制台）：**

- [ ] 入站只放行 22（限 <你的IP>/32）、80、443 三类口
- [ ] 6379 显式拒绝规则在（纵深防御保险，不因「当前 bind 回环」而省）
- [ ] 8080/3306/26379/7000-7005/17000-17005 一律不进公网
- [ ] 5672/15672/27017 等同类中间件口在拒绝名单（装了没装都拒绝）
- [ ] 没有遗留的「临时调试」允许规则；出口 IP 变更后白名单已更新

**Redis 服务器侧：**

- [ ] bind 127.0.0.1 -::1（异机部署才加内网地址，且安全组只放行应用来源）
- [ ] protected-mode yes 显式声明
- [ ] requirepass 为强随机密码（openssl rand -base64 24），非演示值
- [ ] 演示密码 123456 仅演示用——生产任何位置不得出现
- [ ] rename-command 移除 FLUSHALL/FLUSHDB/KEYS（治理见第 27 篇第 15 章）
- [ ] ss -lntp 复核实际监听地址与 conf 一致（后行覆盖前行，看运行态为准）

**应用与入口层：**

- [ ] 应用 --server.address=127.0.0.1（只听回环）
- [ ] Nginx proxy_pass 指向回环 8080；/actuator/ 只 allow 回环+内网，deny all
- [ ] REDIS_HOST/REDIS_PORT/REDIS_PASSWORD 走环境文件注入，仓库只有 CHANGE_ME
- [ ] REDIS_PASSWORD 与 requirepass 逐字符一致；环境文件 600 权限不入库

**HA 模板（启用时才检查）：**

- [ ] 哨兵 26379 仅内网；至少 3 哨兵分布在不同机器
- [ ] 集群节点 7000-7005 与总线 17000-17005 **成对**放行（仅内网）
- [ ] 集群 bind 回环+内网地址；requirepass 与 masterauth 全集群一致

**验证通道：**

- [ ] 本地验证走 SSH 隧道（-L 16379:127.0.0.1:6379），不开 6379
- [ ] -L 未写 0.0.0.0 绑定（默认仅回环，别亲手拆掉）
- [ ] 隧道用完即关；实测键 runId 隔离、SCAN+UNLINK 收尾，严禁 FLUSH/KEYS

### 10.2 一页速查表

**端口速查（归属见第七章）：**

| 端口 | 一句话 | 公网 |
| --- | --- | --- |
| 22 | SSH 运维+隧道载体 | 允许，限自己 IP |
| 80/443 | Nginx 公网唯一入口 | 允许 |
| 8080 | 应用 HTTP，云仅回环 | 拒绝 |
| 6379 | Redis 数据口，云仅回环 | 拒绝（保留保险） |
| 16379 | 隧道本地口，仅在本地、仅隧道期间 | 云上无此口 |
| 3306 | MySQL，仅回环/内网 | 拒绝 |
| 26379 | Sentinel 控制面 | 拒绝，仅内网 |
| 7000-7005 | Cluster 数据节点 | 拒绝，仅内网 |
| 17000-17005 | Cluster 总线（+10000），与节点口成对放行 | 拒绝，仅内网 |

**错误形态速查（决策树见第九章）：**

| 形态 | 层 | 第一反应 |
| --- | --- | --- |
| 超时无 RST | 安全组/路由 | 正确形态，走隧道；22 对照探针 |
| Connection refused | bind/监听 | 直连公网被拒=防线正常；本机也拒=查服务 |
| DENIED/连上即重置 | protected-mode | 补 bind+密码，不关保护 |
| NOAUTH | 认证 | 发 AUTH/查 REDIS_PASSWORD 注入 |
| WRONGPASS/ERR invalid password | 认证 | 两侧密码逐字符比对 |
| unknown command | 命令治理 | 防线生效，改 SCAN |
| 隧道突然断 | SSH 会话 | 重建隧道，连接池自愈 |

**三层防线速查：**

| 层 | 开关 | 失败形态 | 红线 |
| --- | --- | --- | --- |
| 云边界 | 安全组白名单 | 超时（静默丢包） | 不为验证开 6379 |
| 套接字 | bind 地址 | refused（RST） | 不改 bind 去公网 |
| 进程 | protected-mode + requirepass | DENIED/NOAUTH/WRONGPASS | 不关保护模式 |

### 10.3 全文五个核心认知（带走这五句就够）

1. **公网可达 = 安全组允许 ∧ bind 覆盖该地址**——两个独立开关，缺一不可；
   「开了端口还连不上」多半是 bind 回环在正常履职。
2. **回环流量不经过安全组**——所以拒绝 6379 不阻碍同机应用与 SSH 隧道；
   隧道是把连接发起点搬进云主机内部，不是绕过防线。
3. **拒绝规则是纵深防御的保险**——bind 一旦被改/失误，它是最后一道闸；
   「当前没暴露」是两层共同的功劳，拆任何一层都退化成单点依赖。
4. **验证只需 22 限自己 IP**——本地 16379 → 云回环 6379，云上防线一个不拆。
5. **错误形态即分层指纹**——超时找安全组，refused 找 bind，DENIED 找
   保护模式，NOAUTH/WRONGPASS 找密码；修法永远不拆防线。

### 10.4 分工与延伸阅读

本文是「从代码到生产」链条的网络层一环，相邻分工：

- **第 21 篇**：部署形态——内嵌 Tomcat、可执行 jar、Nginx 反向代理的
  整体部署图景（本文第六章只取网络视角）。
- **第 27 篇第 15 章**：Redis ACL 多用户精细授权与危险命令治理
  （本文只到 requirepass 与 rename-command 的网络相关部分）。
- **第 27 篇第 18 章**：Redis 服务器侧生产配置——持久化、内存淘汰、
  systemd 监管（本文只取网络与访问控制段）。
- **第 30 篇**：应用侧环境文件放置与占位符注入链路
  （本文的 CHANGE_ME 真实值从哪来、怎么进进程，看那篇）。

四篇合起来是完整图景；本文独立成篇，只读这一篇也能把
「安全组该开哪些口、服务该绑哪个地址、本地怎么安全够到云上回环服务」
这三个问题彻底弄清。

（全文完）
