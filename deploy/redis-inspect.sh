#!/usr/bin/env bash
# ============================================================
# 【文章 27-15】Redis 日常巡检脚本：一次跑完七项体检，输出英文报告。
# 用法：
#   REDIS_HOST=127.0.0.1 REDIS_PORT=6379 REDISCLI_AUTH='<密码>' ./redis-inspect.sh
#   启用 ACL 时再加 REDIS_USER=inspector（只读巡检用户，见 acl-users.acl）。
# 密码为什么走 REDISCLI_AUTH 环境变量而不是 -a 参数：
#   -a 的明文密码会出现在 ps 输出（同机任何用户可见）与 shell 历史里；
#   REDISCLI_AUTH 是 redis-cli 官方约定的环境变量通道，进程列表不可见。
# 巡检纪律：全部命令只读（INFO/SLOWLOG/SCAN 系/LATENCY/DBSIZE），
#   绝不写键、绝不 FLUSH、绝不 KEYS *——巡检本身不能成为事故源。
# 建议接入 cron 每日低峰执行并归档输出，趋势对比才能发现"缓慢劣化"。
# 运行输出英文：避免跨终端/SSH 会话中文转码问题。
# ============================================================
# set -u：未定义变量即报错；set -o pipefail：管道失败可感知。
# 故意不加 -e：巡检要跑完全部项目收集完整证据，单项失败（如 --hotkeys
# 需要 LFU 策略而实例是 LRU）只记录失败继续下一项，不能中断整份体检。
set -uo pipefail

# 连接坐标：默认回环+标准端口，环境变量可覆盖（与 gavel.env 同名约定）。
HOST="${REDIS_HOST:-127.0.0.1}"
PORT="${REDIS_PORT:-6379}"
# CLI 数组：把公共参数收敛一处，后面每项检查复用。
# Bash 数组+引号展开保证含空格参数也不被拆词（比字符串拼接安全）。
CLI=(redis-cli -h "$HOST" -p "$PORT")
# ACL 用户可选：设了 REDIS_USER 就加 --user（6.0+ 服务端）。
if [ -n "${REDIS_USER:-}" ]; then
    CLI+=(--user "$REDIS_USER")
fi

echo "==== Redis inspection: $HOST:$PORT ===="

# ---- 第 0 项：连通性闸门 ----
# PING 不通后面全部白跑：先探活，失败立即退出并给出排查方向。
# 不设闸门的后果：七项检查各自超时，报告刷满连接错误却看不出根因。
if ! "${CLI[@]}" PING | grep -q PONG; then
    echo "FATAL: cannot reach redis at $HOST:$PORT (check bind/port/password/firewall)" >&2
    exit 1
fi
echo "[0] PING OK"

# ---- 第 1 项：INFO 关键段（版本/内存/客户端/命中率/持久化/复制）----
# INFO 是全量指标快照；这里只挑关键行，避免几百行淹没重点。
# 每个字段的体检意义：
#   redis_version/redis_mode：版本与形态（standalone/sentinel/cluster），
#     升级前后对照的第一证据；
#   used_memory_human/maxmemory_human：水位——逼近上限说明该扩容或查大键；
#   mem_fragmentation_ratio：>1.5 碎片严重（考虑 activedefrag），
#     <1 说明已用 swap（性能灾难，立即查内存）；
#   connected_clients/blocked_clients：连接数趋势与阻塞客户端（BLPOP 等）；
#   rejected_connections：非零=连接数曾打满 maxclients，事故前兆；
#   instantaneous_ops_per_sec：实时 QPS，容量规划基线；
#   keyspace_hits/keyspace_misses：命中率=hits/(hits+misses)，
#     骤降说明缓存策略失效或雪崩正在发生；
#   expired_keys/evicted_keys：过期与淘汰速率——evicted 持续增长说明
#     内存不足在被动丢数据；
#   rdb_last_bgsave_status/aof_last_write_status/aof_last_bgrewrite_status：
#     持久化健康三灯，任何一个 err 都意味着重启可能丢数据；
#   latest_fork_usec：最近一次 fork 耗时（微秒）——BGSAVE/重写的主线程
#     停顿来源，毫秒级以上要关注实例内存规模；
#   role/connected_slaves/master_link_status：复制拓扑与链路健康。
echo "[1] INFO key fields"
"${CLI[@]}" INFO | grep -E '^(redis_version|redis_mode|uptime_in_days|used_memory_human|used_memory_peak_human|maxmemory_human|maxmemory_policy|mem_fragmentation_ratio|connected_clients|blocked_clients|rejected_connections|instantaneous_ops_per_sec|total_commands_processed|keyspace_hits|keyspace_misses|expired_keys|evicted_keys|rdb_last_bgsave_status|aof_enabled|aof_last_write_status|aof_last_bgrewrite_status|latest_fork_usec|role|connected_slaves|master_link_status|db[0-9]+):' || echo "  (INFO failed)"

# ---- 第 2 项：慢日志最近 10 条 ----
# SLOWLOG GET 返回：条目 ID/发生时间戳/耗时(微秒)/命令与参数。
# 体检意义：找出"谁在拖慢全站"——Redis 单线程，一条 O(N) 命令
# 阻塞期间所有请求排队。反复出现的 KEYS/大集合 SMEMBERS/HGETALL
# 就是整改清单（改 SCAN/拆分大键/分页读）。
echo "[2] SLOWLOG GET 10"
"${CLI[@]}" SLOWLOG GET 10 || echo "  (SLOWLOG failed)"

# ---- 第 3 项：大键分析 --bigkeys ----
# 原理：SCAN 渐进遍历（不阻塞主线程）+ TYPE/STRLEN/LLEN/HLEN/ZLEN/SCARD
# 取各类型长度，按类型记录最大者。这是生产安全的"找大键"姿势，
# 与 KEYS * 的事故级全量枚举有本质区别。
# -i 0.1：每 100 次 SCAN 调用歇 0.1 秒，主动给主线程让路——
# 巡检限速是"体检不能影响病人"的纪律。
# 大键危害：DEL/过期阻塞（lazyfree 缓解）、网络放大（一次 GET 几 MB）、
# 数据倾斜（集群单槽过热）。发现后走拆分+UNLINK 异步删除。
echo "[3] bigkeys scan (throttled)"
"${CLI[@]}" --bigkeys -i 0.1 || echo "  (bigkeys failed)"

# ---- 第 4 项：热键分析 --hotkeys ----
# 原理：SCAN + OBJECT FREQ 读访问频率计数器。
# ★ 前提：maxmemory-policy 必须是 LFU 系（allkeys-lfu/volatile-lfu）——
# FREQ 计数器只在 LFU 策略下维护。本套生产模板默认 volatile-lru，
# 此项会报 "An LFU maxmemory policy is not selected"，属预期失败：
# 需要热键分析时临时 CONFIG SET maxmemory-policy allkeys-lfu
# （LRU/LFU 元数据切换有适应期，读数稳定后再采信），分析完改回。
# 热键危害：单键 QPS 打满单分片；整改走本地缓存/读写分离/键拆分。
echo "[4] hotkeys scan (requires LFU policy)"
"${CLI[@]}" --hotkeys -i 0.1 || echo "  (hotkeys skipped: needs allkeys-lfu/volatile-lfu)"

# ---- 第 5 项：实时滚动统计 --stat ----
# 每秒一行：请求数/连接数/内存/命中率，直观看"当下"的负载形态。
# --stat 本身无限运行，必须用 timeout 截断（GNU coreutils），
# 10 秒采样足够看清趋势；不截断的后果：巡检脚本永远挂住。
echo "[5] live stat (10s sample)"
timeout 10 "${CLI[@]}" --stat || echo "  (stat sample finished/failed)"

# ---- 第 6 项：延迟监控 LATENCY ----
# LATENCY LATEST：各事件源（command/fork/aof-write/expire-cycle 等）
# 最近一次/最大/平均延迟。与慢日志互补：慢日志只记命令执行，
# LATENCY 还能抓 fork 停顿、AOF 刷盘卡顿这类"非命令"尖刺。
# LATENCY HISTORY command：命令执行事件的原始采样序列（时间戳,延迟），
# 供画趋势图定位尖刺发生时刻。前提：latency-monitor-threshold > 0
# （生产模板已设 100ms）；无采样时返回空属正常。
echo "[6] LATENCY LATEST / HISTORY command"
"${CLI[@]}" LATENCY LATEST || echo "  (LATENCY LATEST failed)"
"${CLI[@]}" LATENCY HISTORY command || echo "  (LATENCY HISTORY failed)"

# ---- 第 7 项：键总数 DBSIZE ----
# O(1) 读计数器（每个 db 维护键数统计），与 KEYS * 的 O(N) 枚举天壤之别。
# 体检意义：键规模趋势——暴涨说明有键泄漏（TTL 缺失/清理任务失效），
# 对照 INFO 的 db0:keys=...,expires=... 可算出"无 TTL 键占比"。
echo "[7] DBSIZE"
"${CLI[@]}" DBSIZE || echo "  (DBSIZE failed)"

echo "==== inspection done ===="