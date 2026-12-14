# ============================================================
# 【文章 27-18】本地流水线：一条命令复现 CI 全部质量关卡 + 真启动冒烟。
# 用法：powershell -ExecutionPolicy Bypass -File pipeline.ps1
# 三阶段：
#   [1/3] mvn verify：编译 + *Test + *IT + JaCoCo 0.80 门禁 + fat jar；
#   [2/3] 真启动冒烟：从 .m2 的 embedded-redis jar 解压 Windows 版
#         redis-server 到 temp，随机端口拉起；java -jar 启动刚打出的
#         fat jar 指向该 Redis；健康轮询 60s；核心 API 四连探针；
#   [3/3] 收尾：停 jar、停 redis、清理 temp（日志留在 target 供复盘）。
# 为什么测试全绿还要真启动：测试证明"代码对"，冒烟证明"产物能跑"——
#   打包配置错误（主清单/依赖缺失）只有 java -jar 真启动才暴露。
# 编码纪律（既有踩坑，逐条规避）：
#   1. 证据落盘一律 Start-Process -RedirectStandardOutput/-RedirectStandardError
#      （原始字节直写文件）。严禁 PS 5.1 的 *> 重定向——它把输出转成
#      UTF-16 再经 GBK 控制台转码，中文不可逆损坏。
#   2. Invoke-WebRequest 遇到不带 charset 的 Content-Type（application/json）
#      时 Content 是 byte[] 而非字符串，直接 -match 会把字节数组拼成
#      数字串导致匹配永远失败——统一走 BodyText 解码。
#   3. 运行输出全英文；代码区字符串常量全 ASCII（PS 5.1 按 ANSI 读取
#      无 BOM 脚本，代码区中文常量会乱码；期望标题用 UTF-8 字节数组构造）。
#      中文只出现在注释里，不参与执行。
#   4. 探针捕获 4xx/5xx 时从异常对象取真实响应体——错误路径也是必测项。
# ============================================================
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot

# ---- 构建环境会话级切换（默认 java 可能是 JDK8，必须前置 JDK21）----
$jdk = 'D:\software\jdk21'
if (Test-Path $jdk) {
    $env:JAVA_HOME = $jdk
    $env:Path = "$jdk\bin;$env:Path"
}
# MAVEN_OPTS 三编码参数：Windows 默认 GBK，不显式 UTF-8 则中文断言消息乱码。
$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8'

# ---- 冒烟探针契约（冻结版，集中一处便于与模块交付对齐）----
# 1. POST /api/auth/login {"username":"bidder_a","password":"123456"}
#      -> HTTP 200 + Result.code=200 + data.token 非空
#    （演示密码 123456 仅演示用，生产必须强随机密码 openssl rand -base64 24）
# 2. GET /api/lots/1 -> HTTP 200 + data.id=1 + data.title 非空且等于种子标题
#      + randomCode 为 null 或字段不存在（实体置 null 方案，二者皆过）
#      + 读取 data.currentPrice 供动态出价
# 3. POST /api/lots/1/bids  header "token:<登录返回>"  body {"amount":<currentPrice+1000>}
#      -> HTTP 200 + Result.code=200（金额动态计算，不硬编码，防种子价差误报；
#      默认 profile 不预热 RANDOM_CODE 键，出价降级放行，无需携带 randomCode）
# 4. GET /api/lots/1/rank -> HTTP 200 + data 数组含 username="bidder_a"
#      （排行契约 [{userId,username,amount,rank}]，按 username 匹配）
# 认证头名称统一 "token"；拦截器向 request 注入 gavelUserId 属性（跨模块契约）。
$jar = Join-Path $root 'target\gavel-auction-1.0.0.jar'
# 探针证据文件：每个探针的 HTTP 码+响应体以原始 UTF-8 字节直写（不经控制台）。
# 为什么需要：PS 5.1 子进程经控制台重定向时，Write-Host 的中文按 OEM 代码页
#   编码会不可逆丢失成 '?'；响应体里的中文错误消息必须绕过控制台才能取证。
$probeLog = Join-Path $root 'target\smoke-probes.log'
$utf8NoBom = New-Object System.Text.UTF8Encoding $false

# ---- 工具函数 ----
# BodyText：把响应体统一成字符串（byte[] 陷阱规避，见文件头纪律 2）。
function BodyText($content) {
    if ($content -is [byte[]]) { return [Text.Encoding]::UTF8.GetString($content) }
    return [string]$content
}
# ParseJson：容错解析——404 时响应可能是 HTML/空体，解析失败返回 null
# 而不是让流水线崩在 JSON 解析上（失败要计入断言而非中断取证）。
function ParseJson($text) {
    try { return ($text | ConvertFrom-Json) } catch { return $null }
}
# Get-FreePort：让 OS 分配空闲端口（TcpListener 绑 0 再立即释放）。
# 随机端口让多轮流水线/并行模块互不撞端口；释放->被抢的竞态窗口极小，
# 真撞上时启动失败会暴露端口号，重跑即可。
function Get-FreePort {
    $l = New-Object System.Net.Sockets.TcpListener([System.Net.IPAddress]::Loopback, 0)
    $l.Start()
    $p = $l.LocalEndpoint.Port
    $l.Stop()
    return $p
}
# Test-RedisReady：裸 TCP 发内联命令 PING，期待 +PONG。
# 不依赖 redis-cli（本机未装）；内联命令是 Redis 原生支持的文本协议，
# 5.0.14 无 HELLO，RESP2 内联 PING 最稳。
function Test-RedisReady($port) {
    try {
        $c = New-Object System.Net.Sockets.TcpClient('127.0.0.1', $port)
        $s = $c.GetStream()
        $s.ReadTimeout = 1000
        $b = [Text.Encoding]::ASCII.GetBytes("PING`r`n")
        $s.Write($b, 0, $b.Length)
        $buf = New-Object byte[] 64
        $n = $s.Read($buf, 0, 64)
        $txt = [Text.Encoding]::ASCII.GetString($buf, 0, $n)
        $c.Close()
        return ($txt -match 'PONG')
    } catch { return $false }
}
# Send-RedisInline：发一条内联命令（收尾 SHUTDOWN NOSAVE 用）。
# 服务端收到 SHUTDOWN 直接关连接，读失败属预期，一律吞掉。
function Send-RedisInline($port, $cmd) {
    try {
        $c = New-Object System.Net.Sockets.TcpClient('127.0.0.1', $port)
        $s = $c.GetStream()
        $s.ReadTimeout = 1000
        $b = [Text.Encoding]::ASCII.GetBytes("$cmd`r`n")
        $s.Write($b, 0, $b.Length)
        $buf = New-Object byte[] 64
        $s.Read($buf, 0, 64) | Out-Null
        $c.Close()
    } catch { }
}
# Probe：发请求返回 @{Code;Body}。4xx/5xx 在 PS 5.1 会抛异常，
# 从异常.Response 取真实状态码与响应体（纪律 4）；连接级失败记 Code=0。
function Probe($method, $path, $body, $token) {
    $result = $null
    try {
        $params = @{ Uri = "$base$path"; UseBasicParsing = $true; TimeoutSec = 10 }
        if ($method -ne 'GET') {
            $params.Method = $method
            $params.ContentType = 'application/json'
            $params.Body = $body
        }
        if ($token) { $params.Headers = @{ token = $token } }
        $r = Invoke-WebRequest @params
        # 用 RawContentStream 取原始字节再显式 UTF-8 解码：响应若声明
        # charset=ISO-8859-1，PS 会先把 Content 解成 Latin1 字符串导致中文乱码，
        # 进而让标题精确断言误判。原始字节+UTF8.GetString 不受声明 charset 影响。
        if ($r.RawContentStream) { $result = @{ Code = $r.StatusCode; Body = [Text.Encoding]::UTF8.GetString($r.RawContentStream.ToArray()) } }
        else { $result = @{ Code = $r.StatusCode; Body = (BodyText $r.Content) } }
    } catch {
        $resp = $_.Exception.Response
        if ($null -eq $resp) { $result = @{ Code = 0; Body = $_.Exception.Message } }
        else {
            $code = [int]$resp.StatusCode
            $reader = New-Object IO.StreamReader($resp.GetResponseStream(), [Text.Encoding]::UTF8)
            $result = @{ Code = $code; Body = $reader.ReadToEnd() }
        }
    }
    # 证据落盘：原始 UTF-8 字节直写（连接级失败 Code=0 不记，避免轮询噪声）。
    if ($probeLog -and $result.Code -gt 0) {
        [IO.File]::AppendAllText($probeLog, "[$method $path] HTTP=$($result.Code) BODY=$($result.Body)`r`n", $utf8NoBom)
    }
    return $result
}

# ---- 进程/资源句柄预置 null：finally 清理时按非 null 判断 ----
$app = $null
$redisProc = $null
$tempDir = $null
$redisPort = 0
$exitCode = 1

try {
    # ==== 阶段 1：mvn verify（原始字节重定向落盘，纪律 1）====
    Write-Host '[1/3] mvn verify (compile, unit tests, integration tests, coverage gate, package)'
    $targetDir = Join-Path $root 'target'
    New-Item -ItemType Directory -Path $targetDir -Force | Out-Null
    # 清空上一轮探针证据（原始 UTF-8 无 BOM 写入，不用 Set-Content 避免 PS5.1 加 BOM）。
    [IO.File]::WriteAllText($probeLog, '', $utf8NoBom)
    # 定位 mvn.cmd：优先 MAVEN_HOME，其次 PATH。Start-Process 需要可执行
    # 文件真实路径，mvn 的 shell 包装脚本不能直接被 CreateProcess 拉起。
    $mvn = $null
    if ($env:MAVEN_HOME -and (Test-Path (Join-Path $env:MAVEN_HOME 'bin\mvn.cmd'))) {
        $mvn = Join-Path $env:MAVEN_HOME 'bin\mvn.cmd'
    } else {
        $cmd = Get-Command mvn.cmd -ErrorAction SilentlyContinue
        if ($cmd) { $mvn = $cmd.Source }
    }
    if (-not $mvn) { Write-Host 'PIPELINE FAILED: mvn.cmd not found (set MAVEN_HOME or PATH)'; exit 1 }
    $p = Start-Process -FilePath $mvn -ArgumentList '-B', '-ntp', 'verify' `
        -WorkingDirectory $root -NoNewWindow -Wait -PassThru `
        -RedirectStandardOutput (Join-Path $targetDir 'pipeline-verify.log') `
        -RedirectStandardError (Join-Path $targetDir 'pipeline-verify-err.log')
    if ($p.ExitCode -ne 0) { Write-Host 'PIPELINE FAILED at verify (see target\pipeline-verify.log)'; exit 1 }
    if (-not (Test-Path $jar)) { Write-Host 'PIPELINE FAILED: jar not found after verify'; exit 1 }
    Write-Host '  verify PASSED, fat jar present'

    # ==== 阶段 2：真启动冒烟 ====
    Write-Host '[2/3] smoke: extract embedded redis-server, start jar, probe core APIs'

    # -- 2a. 从 .m2 的 embedded-redis jar 解压 Windows 二进制 --
    # 作用：免安装获得真实 redis-server（5.0.14.1 windows-amd64，jar 内置，
    # 已解包核实条目名）。System.IO.Compression 直接按条目提取，
    # 不经过 Expand-Archive（它要求 .zip 扩展名且整包解压浪费）。
    $embeddedJar = Join-Path $env:USERPROFILE '.m2\repository\com\github\codemonstur\embedded-redis\1.4.4\embedded-redis-1.4.4.jar'
    if (-not (Test-Path $embeddedJar)) {
        Write-Host 'PIPELINE FAILED: embedded-redis jar not in .m2 (run mvn verify first)'
        exit 1
    }
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $tempDir = Join-Path $env:TEMP ('gavel-smoke-' + [guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Path $tempDir -Force | Out-Null
    $exePath = Join-Path $tempDir 'redis-server.exe'
    $zip = [System.IO.Compression.ZipFile]::OpenRead($embeddedJar)
    try {
        $entry = $zip.Entries | Where-Object { $_.FullName -eq 'redis-server-5.0.14.1-windows-amd64.exe' }
        if (-not $entry) { Write-Host 'PIPELINE FAILED: windows binary entry not found in jar'; exit 1 }
        [System.IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $exePath, $true)
    } finally { $zip.Dispose() }

    # -- 2b. 随机端口拉起 redis-server --
    # bind 127.0.0.1：只绑回环，Windows 防火墙不弹授权框（无人值守必需）。
    # appendonly no：冒烟数据全在 temp，无需持久化；dir 指向 temp，
    # 即便默认 save 策略触发 BGSAVE 也只写 temp，随清理消失。
    $redisPort = Get-FreePort
    $redisArgs = @('--port', "$redisPort", '--bind', '127.0.0.1', '--maxmemory', '128mb', '--appendonly', 'no', '--dir', $tempDir)
    $redisProc = Start-Process -FilePath $exePath -ArgumentList $redisArgs `
        -WorkingDirectory $tempDir -NoNewWindow -PassThru `
        -RedirectStandardOutput (Join-Path $tempDir 'redis-out.log') `
        -RedirectStandardError (Join-Path $tempDir 'redis-err.log')
    # 就绪轮询 20s：进程启动不等于可服务，PING->PONG 才放行。
    $redisReady = $false
    for ($i = 0; $i -lt 40; $i++) {
        Start-Sleep -Milliseconds 500
        if (Test-RedisReady $redisPort) { $redisReady = $true; break }
    }
    if (-not $redisReady) { Write-Host "PIPELINE FAILED: embedded redis not ready on port $redisPort"; exit 1 }
    Write-Host "  embedded redis UP on 127.0.0.1:$redisPort"

    # -- 2c. 启动 fat jar（默认 profile：H2 内存库 + 指向冒烟 Redis）--
    $appPort = Get-FreePort
    $base = "http://127.0.0.1:$appPort"
    $javaExe = 'java'
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME 'bin\java.exe'))) {
        $javaExe = Join-Path $env:JAVA_HOME 'bin\java.exe'
    }
    $appArgs = @('-Dstdout.encoding=UTF-8', '-Dstderr.encoding=UTF-8', '-Xms256m', '-Xmx512m',
        '-jar', $jar, "--server.port=$appPort",
        '--spring.data.redis.host=127.0.0.1', "--spring.data.redis.port=$redisPort")
    $app = Start-Process -FilePath $javaExe -ArgumentList $appArgs `
        -WorkingDirectory $root -NoNewWindow -PassThru `
        -RedirectStandardOutput (Join-Path $targetDir 'smoke-app.log') `
        -RedirectStandardError (Join-Path $targetDir 'smoke-app-err.log')

    # -- 2d. 就绪轮询 60s（不盲 sleep）--
    # 就绪信号 = app 能响应 HTTP（Tomcat + actuator 已服务），而非强制聚合 UP。
    # 为什么这样设计：Windows 内嵌 redis 5.0.14 的 INFO 输出里 executable: 是
    #   含反斜杠的 Windows 路径，Spring Data Redis 的 RedisReactiveHealthIndicator
    #   用 java.util.Properties.load 解析 INFO 时把反斜杠序列当转义，抛
    #   IllegalArgumentException: Malformed \uxxxx encoding -> redis 健康分量
    #   DOWN -> 聚合 /actuator/health 返回 503。但 app 本身完全可服务：Redisson
    #   已连上 redis、Tomcat 已起、DispatcherServlet 已初始化。这是 Windows 内嵌
    #   redis 专属的环境 quirk；真实 Linux + Redis 8.2 部署 INFO 是 POSIX 路径，
    #   无此问题（故 deploy/ 生产资产不受影响）。冒烟要证明"产物能跑"，故以
    #   "能响应 HTTP"为就绪闸门，聚合 health 状态如实记录（UP/DOWN 都打印），
    #   DOWN 不阻断后续 API 探针取证。仅当 60s 内完全无 HTTP 响应（app 真没起）
    #   才判失败。Probe 在连接级失败返回 Code=0，在 4xx/5xx 返回真实码+响应体。
    $ready = $false
    $healthCode = 0
    $healthBody = ''
    for ($i = 0; $i -lt 60; $i++) {
        Start-Sleep -Seconds 1
        $h = Probe 'GET' '/actuator/health' $null $null
        if ($h.Code -gt 0) { $ready = $true; $healthCode = $h.Code; $healthBody = $h.Body; break }
    }
    if (-not $ready) { Write-Host 'SMOKE FAILED: app never responded on /actuator/health within 60s (see target\smoke-app.log)'; exit 1 }
    if ($healthCode -eq 200 -and $healthBody -match '"status":"UP"') {
        Write-Host '  app health UP (200)'
    } else {
        Write-Host "  app serving HTTP (health code=$healthCode); aggregate not UP - proceeding to API probes"
        Write-Host '        (known Windows embedded-redis quirk: RedisReactiveHealthIndicator cannot parse INFO -> redis component DOWN; app itself is functional)'
    }

    # -- 2e. 核心 API 四连探针（冻结契约，见文件头注释）--
    $fail = 0

    # 探针 1：登录取 token。种子账号 bidder_a（data.sql），演示密码 123456
    # 仅演示用，生产必须强随机密码（openssl rand -base64 24）。
    $token = $null
    $r = Probe 'POST' '/api/auth/login' '{"username":"bidder_a","password":"123456"}' $null
    $j = ParseJson $r.Body
    if ($r.Code -eq 200 -and $j -and $j.code -eq 200 -and $j.data.token) {
        $token = [string]$j.data.token
        Write-Host '  [1/4] login 200, token acquired'
    } else {
        Write-Host "  [1/4] FAIL login: code=$($r.Code) body=$($r.Body)"
        if ($r.Code -eq 404) { Write-Host '        (404: auth controller not merged yet - M4 in progress)' }
        $fail++
    }

    # 探针 2：拍品详情。精确标题断言：期望值用 UTF-8 字节数组构造——
    # PS 5.1 按 ANSI 读无 BOM 脚本，代码区直接写中文常量会乱码（纪律 3）。
    # 该字节序列即种子标题（青釉缠枝莲纹瓶，data.sql lot id=1）的 UTF-8 编码。
    $expectedTitle = [Text.Encoding]::UTF8.GetString([byte[]](0xE9,0x9D,0x92,0xE9,0x87,0x89,0xE7,0xBC,0xA0,0xE6,0x9E,0x9D,0xE8,0x8E,0xB2,0xE7,0xBA,0xB9,0xE7,0x93,0xB6))
    $price = $null
    $r = Probe 'GET' '/api/lots/1' $null $token
    $j = ParseJson $r.Body
    if ($r.Code -eq 200 -and $j -and $j.code -eq 200 -and $j.data) {
        $ok = $true
        if ([int]$j.data.id -ne 1) { Write-Host '  [2/4] FAIL detail: data.id != 1'; $ok = $false }
        $title = [string]$j.data.title
        if (-not $title -or $title -ne $expectedTitle) { Write-Host "  [2/4] FAIL detail: title mismatch (got '$title')"; $ok = $false }
        # randomCode 裁定：null 或字段不存在皆过（实体置 null 方案）。
        $rc = $j.data.PSObject.Properties['randomCode']
        if ($null -ne $rc -and $null -ne $rc.Value) { Write-Host '  [2/4] FAIL detail: randomCode leaked (must be null or absent)'; $ok = $false }
        if ($null -eq $j.data.currentPrice) { Write-Host '  [2/4] FAIL detail: currentPrice missing'; $ok = $false }
        else { $price = [decimal]$j.data.currentPrice }
        if ($ok) { Write-Host "  [2/4] lot detail 200, id/title/randomCode OK, currentPrice=$price" }
        else { $fail++ }
    } else {
        Write-Host "  [2/4] FAIL detail: code=$($r.Code) body=$($r.Body)"
        if ($r.Code -eq 404) { Write-Host '        (404: catalog controller not merged yet - M1 in progress)' }
        $fail++
    }

    # 探针 3：出价。金额=currentPrice+1000 动态计算（防种子价差误报）；
    # invariant culture 保证小数点是 '.'（JSON 数字语法），不受区域设置影响。
    if ($token -and $null -ne $price) {
        $amount = ($price + 1000).ToString([System.Globalization.CultureInfo]::InvariantCulture)
        $r = Probe 'POST' '/api/lots/1/bids' ('{"amount":' + $amount + '}') $token
        $j = ParseJson $r.Body
        if ($r.Code -eq 200 -and $j -and $j.code -eq 200) {
            Write-Host "  [3/4] bid 200, amount=$amount accepted"
        } else {
            Write-Host "  [3/4] FAIL bid: code=$($r.Code) body=$($r.Body)"
            $fail++
        }
    } else {
        Write-Host '  [3/4] SKIP bid: no token or no currentPrice (upstream probe failed)'
        $fail++
    }

    # 探针 4：排行榜。契约 [{userId,username,amount,rank}]，按 username 匹配
    # （M3 经 UserRepository 补 username）；@() 强制数组防单元素解包。
    if ($token) {
        $r = Probe 'GET' '/api/lots/1/rank' $null $token
        $j = ParseJson $r.Body
        $hit = $false
        if ($r.Code -eq 200 -and $j -and $j.code -eq 200) {
            $rows = @($j.data)
            foreach ($row in $rows) { if ($row.username -eq 'bidder_a') { $hit = $true } }
        }
        if ($hit) { Write-Host '  [4/4] rank 200, bidder_a present' }
        else {
            Write-Host "  [4/4] FAIL rank: code=$($r.Code) body=$($r.Body)"
            $fail++
        }
    } else {
        Write-Host '  [4/4] SKIP rank: no token (login probe failed)'
        $fail++
    }

    if ($fail -gt 0) {
        Write-Host "SMOKE RESULT: $fail API check(s) failed (verify+startup passed, app serving HTTP; API probes need merged controllers)"
        $exitCode = 1
    } else {
        Write-Host 'SMOKE RESULT: all 4 API checks passed'
        $exitCode = 0
    }
}
finally {
    # ==== 阶段 3：收尾——停 jar、停 redis、清理 temp ====
    # finally 保证任何失败路径都执行清理：残留进程会占端口/吃内存，
    # 残留 temp 会堆积二进制副本。日志文件留在 target 供复盘，不删。
    Write-Host '[3/3] cleanup: stop app, stop redis, remove temp'
    if ($app) {
        Stop-Process -Id $app.Id -Force -ErrorAction SilentlyContinue
        Write-Host '  app process stopped'
    }
    if ($redisProc) {
        # 先礼后兵：SHUTDOWN NOSAVE 让 redis 正常退出（冒烟数据无需保存），
        # 5 秒不退再强杀兜底——Windows 上偶发进程残留，必须双保险。
        if ($redisPort -gt 0) { Send-RedisInline $redisPort 'SHUTDOWN NOSAVE' }
        Wait-Process -Id $redisProc.Id -Timeout 5 -ErrorAction SilentlyContinue
        if (-not $redisProc.HasExited) { Stop-Process -Id $redisProc.Id -Force -ErrorAction SilentlyContinue }
        Write-Host '  redis process stopped'
    }
    if ($tempDir -and (Test-Path $tempDir)) {
        # 删除重试：redis-server.exe 在进程刚退出时文件句柄可能尚未被 OS 释放，
        # 立即 Remove-Item 会静默跳过被锁的 exe 留下残目录。重试至多 5 次（每次
        # 间隔 600ms）等句柄释放；如实报告是否真删掉，不再无条件宣称 removed。
        $removed = $false
        for ($t = 0; $t -lt 5; $t++) {
            try { Remove-Item $tempDir -Recurse -Force -ErrorAction Stop; $removed = $true; break }
            catch { Start-Sleep -Milliseconds 600 }
        }
        if ($removed) { Write-Host '  temp dir removed' }
        else { Write-Host "  WARNING: temp dir not fully removed (locked handle), manual cleanup may be needed: $tempDir" }
    }
}

if ($exitCode -eq 0) { Write-Host 'PIPELINE PASSED' } else { Write-Host 'PIPELINE FAILED' }
exit $exitCode