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