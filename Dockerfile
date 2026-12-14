# ============================================================
# 【文章 27-18】gavel-auction 多阶段构建 Dockerfile。
# 构建：docker build -t gavel-auction:1.0.0 .
# 运行：docker run -d --name gavel --env-file /opt/gavel/config/gavel.env \
#         -p 127.0.0.1:8080:8080 gavel-auction:1.0.0
#   （--env-file 注入 DB_*/REDIS_* 真实值；端口只映射到宿主回环，
#     公网入口仍交给宿主 Nginx，与单机范式同一纵深防御思路）
#
# 四问（方案级）：
#   为什么多阶段构建？——构建需要 Maven+JDK+全部依赖缓存（数百 MB），
#     运行只需要 JRE+一个 fat jar。单阶段把构建工具链全留在最终镜像里：
#     体积翻倍、攻击面翻倍（镜像里带编译器/包管理器=给攻击者送工具）。
#     多阶段让最终镜像只 COPY 产物，构建环境用完即弃。
#   为什么非 root（appuser）？——容器逃逸漏洞发生时，root 容器=宿主 root
#     的前一站；非 root 进程即使逃逸也落在低权限账号，损失面最小。
#     这与 gavel.service 的 User=gavel 是同一条纪律的两种落地。
#   为什么固定堆 512m？——JDK 21 默认容器感知（UseContainerSupport），
#     按 cgroup 限额的 1/4 定堆；固定值给出确定性：同一镜像在任何宿主
#     行为一致，容量规划可复算。不设 -Xmx 且编排层忘配内存限额时，
#     JVM 按宿主全部内存做预算，多容器混部直接 OOM 连环杀。
#   替代方案边界：Spring Boot layered jar + 分层 COPY 在"依赖层缓存/
#     增量推送"上更优（改业务代码只推几 MB 层）；Buildpacks 免写
#     Dockerfile 更省心。本模板用 fat jar 单 COPY：结构最直观，
#     与 deploy.sh 的 app.jar 范式一致，学习成本最低。
# ============================================================

# ---- 阶段一：构建（Maven + JDK 21，产物之外的东西都不进最终镜像）----
# 基础镜像钉住 3.9 + temurin 21：与本地/CI 的 Maven 3.9.9 + JDK 21 对齐，
# 三处构建环境一致才能"本地能过 CI 能过镜像也能过"。
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build

# 先只 COPY pom.xml 并预下载依赖——Docker 层缓存的关键手筋：
# 层按指令顺序缓存，pom 不变则本层命中缓存，改业务代码重新构建时
# 数百 MB 依赖下载直接跳过，构建从分钟级降到秒级。
# 反过来（先 COPY 全部源码再 go-offline）：任何一行代码改动都让
# 依赖层缓存失效，每次构建重新下载全部依赖。
# -B 批处理模式（无交互提示/无进度条刷屏），-ntp 不打印传输进度，
# 两者都是 CI/镜像构建日志可读性的标准参数。
COPY pom.xml .
RUN mvn -B -ntp dependency:go-offline

# 再 COPY 源码并执行完整质量关卡：verify = 编译 + 单元测试(*Test)
# + 集成测试(*IT) + JaCoCo 0.80 覆盖率门禁 + repackage fat jar。
# 为什么镜像构建里也跑测试而不是 -DskipTests：坏包不进镜像是底线——
# 跳过测试等于把质量关卡外包给"希望"，镜像仓库里会躺进跑不起来的包。
# 测试自包含：embedded-redis jar 内置 linux-amd64 二进制，构建容器内
# 自动拉起真实 redis-server，无需 Docker-in-Docker 或外部服务。
COPY src ./src
RUN mvn -B -ntp verify

# ---- 阶段二：运行（仅 JRE + fat jar + 非 root 用户）----
# jre 而非 jdk：运行不需要编译器/调试工具，镜像更小攻击面更小。
FROM eclipse-temurin:21-jre
# 建系统组与系统用户：--system 无登录 shell、UID 落系统区间；
# 容器内进程以 appuser 运行，被攻破也拿不到 root。
RUN groupadd --system appgroup && useradd --system --gid appgroup --home-dir /app --shell /usr/sbin/nologin appuser
WORKDIR /app

# 只从构建阶段 COPY 最终产物，--chown 直接落属主，避免多一层 RUN chown
# （每多一层 RUN 就多一层镜像体积；COPY --chown 一步到位）。
COPY --from=build --chown=appuser:appgroup /build/target/gavel-auction-1.0.0.jar /app/app.jar

# 切换运行身份：此后所有指令与容器主进程都是 appuser。
USER appuser
# EXPOSE 是声明性文档（告诉使用者服务端口），不做实际端口映射；
# 实际映射由 docker run -p 决定——只映射宿主回环，公网走宿主 Nginx。
EXPOSE 8080

# ENTRYPOINT 固定堆 512m + UTF-8 + prod profile（全 env 占位，
# 真实值由 --env-file 注入；缺变量启动即报 Could not resolve placeholder，
# 快速失败优于带病运行）。exec 形式（JSON 数组）让 java 成为 PID 1
# 直接收 SIGTERM——shell 形式会套一层 /bin/sh，信号传不到 JVM，
# docker stop 等 10 秒后被 SIGKILL 强杀，优雅停机失效。
# 不配 HEALTHCHECK 的原因：jre 镜像无 curl/wget，探活命令没有载体；
# 健康检查交给编排层（K8s readinessProbe）或宿主监控打 /actuator/health。
ENTRYPOINT ["java", "-Xms512m", "-Xmx512m", "-Dfile.encoding=UTF-8", "-jar", "/app/app.jar", "--spring.profiles.active=prod"]