#!/usr/bin/env bash
# ==============================================================================
# DB Migrator · 本机高性能大数据量演示启动脚本 (Apple M5 Pro 18C / 48G 定制版)
# ------------------------------------------------------------------------------
# 针对本机硬件 (18 核 CPU / 48GB 统一内存 / Zulu JDK 8 aarch64) 深度调优：
#   1. JVM 层：16G 锁定堆 (-Xms16g -Xmx16g，保持 Compressed OOPs 32-bit 紧凑指针
#      同时预留 32G 给 macOS、浏览器与 OS Page Cache / MapDB 堆外索引) +
#      G1GC (16m Region, 100ms 目标停顿, 12 并行/4 并发 GC 线程, AlwaysPreTouch,
#      StringDeduplication) + 4G 堆外 DirectMemory，杜绝演示中途扩容抖动与 GC 卡顿。
#   2. 引擎层：全面拉高并发分片闸门 (24 分片 / SSH 隧道 12 分片)、拉取与批量写缓冲
#      (fetchSize=5000, batchSize=10000, queueCapacity=32, maxPoolSize=64,
#      sshMinimumIdle=8 预热连接) 与 Lookup 内存预加载阈值，充分释放 50万→200万行
#      异构重构迁移吞吐能力。
#
# 用法：
#   ./start-perf-demo.sh start    # 启动（若已有普通模式进程运行会先提示或可用 restart）
#   ./start-perf-demo.sh restart  # 停止旧服务（含其他方式启动的 8899 进程）并以性能模式重启
#   ./start-perf-demo.sh stop     # 优雅停止服务
#   ./start-perf-demo.sh status   # 查看运行状态与生效参数
# ==============================================================================
set -euo pipefail

PROJECT_ROOT="$(CDPATH= cd "$(dirname "$0")" && pwd)"
JAR="${JAR:-$PROJECT_ROOT/backend/target/db-migrator-app.jar}"
if [ ! -f "$JAR" ] && [ -f "$PROJECT_ROOT/db-migrator-app.jar" ]; then
    JAR="$PROJECT_ROOT/db-migrator-app.jar"
fi

WORK_DIR="${WORK_DIR:-$PROJECT_ROOT/data}"
DRIVERS_DIR="${DRIVERS_DIR:-$PROJECT_ROOT/drivers}"
LOG_DIR="$WORK_DIR/logs"
PID_FILE="$LOG_DIR/app.pid"
OUT_LOG="$LOG_DIR/app-perf.out.log"
ERR_LOG="$LOG_DIR/app-perf.err.log"
GC_LOG="$LOG_DIR/gc-perf.log"
PORT="${PORT:-8899}"
APP_URL="http://127.0.0.1:${PORT}"

# -----------------------------
# 1. 本机 18C 48G 专属 JVM 参数
# -----------------------------
DEFAULT_JVM_OPTS=(
    -server
    -Dfile.encoding=UTF-8
    -Xms16g
    -Xmx16g
    -XX:+UseG1GC
    -XX:MaxGCPauseMillis=100
    -XX:G1HeapRegionSize=16m
    -XX:InitiatingHeapOccupancyPercent=40
    -XX:G1ReservePercent=15
    -XX:ParallelGCThreads=12
    -XX:ConcGCThreads=4
    -XX:+ParallelRefProcEnabled
    -XX:+AlwaysPreTouch
    -XX:+UseStringDeduplication
    -XX:MetaspaceSize=256m
    -XX:MaxMetaspaceSize=512m
    -XX:MaxDirectMemorySize=4g
    -XX:+HeapDumpOnOutOfMemoryError
    -XX:HeapDumpPath="$LOG_DIR"
    -XX:+PrintGCDetails
    -XX:+PrintGCDateStamps
    -Xloggc:"$GC_LOG"
    -XX:+UseGCLogFileRotation
    -XX:NumberOfGCLogFiles=5
    -XX:GCLogFileSize=20M
)

# -----------------------------------------
# 2. 大数据量演示专属 Migrator 引擎调优参数
# -----------------------------------------
PERF_APP_OPTS=(
    --server.port="${PORT}"
    --migrator.work-dir="${WORK_DIR}"
    --migrator.drivers-dir="${DRIVERS_DIR}"
    # 并发与分片闸门（适配 18 核 CPU + 云端 SSH 隧道）
    --migrator.max-concurrent-jobs=6
    --migrator.max-concurrent-shards=24
    --migrator.ssh-max-concurrent-shards=12
    --migrator.max-auto-shards=12
    --migrator.default-parallel-shards=8
    # 流水线拉取 / 批量写入 / 异步队列深度
    --migrator.default-fetch-size=5000
    --migrator.default-batch-size=10000
    --migrator.default-commit-batch-count=8
    --migrator.default-queue-capacity=32
    --migrator.enable-async-writer=true
    --migrator.enable-column-pruning=true
    # 方言加速与连接池预热
    --migrator.opengauss-async-commit=true
    --migrator.enable-staging-upsert=true
    --migrator.enable-client-not-null-precheck=true
    --migrator.max-pool-size=64
    --migrator.connection-timeout-ms=15000
    --migrator.ssh-connection-timeout-ms=45000
    --migrator.ssh-minimum-idle=8
    # Lookup 缓存与内存预加载放大（充分利用 16G 堆 + 32G OS 缓存）
    --migrator.lookup-cache-max-entries=500000
    --migrator.lookup-batch-size=500
    --migrator.lookup-composite-batch-size=250
    --migrator.lookup-small-table-preload-threshold=200000
    --migrator.lookup-off-heap-preload-threshold=3000000
    --migrator.lookup-preload-max-time-ms=30000
    --migrator.enable-source-lookup-join-pushdown=true
)

is_valid_java() {
    local bin="$1"
    [ -n "$bin" ] && [ -x "$bin" ] && "$bin" -version >/dev/null 2>&1
}

resolve_java_bin() {
    if [ -n "${JAVA_HOME:-}" ] && is_valid_java "$JAVA_HOME/bin/java"; then
        echo "$JAVA_HOME/bin/java"
        return 0
    fi
    if command -v java >/dev/null 2>&1 && is_valid_java "$(command -v java)"; then
        command -v java
        return 0
    fi
    if [ -x "/bin/zsh" ]; then
        local detected
        detected="$(/bin/zsh -lc 'if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then echo "$JAVA_HOME/bin/java"; else command -v java 2>/dev/null || true; fi' 2>/dev/null || true)"
        if is_valid_java "$detected"; then
            echo "$detected"
            return 0
        fi
    fi
    if [ -x "/usr/libexec/java_home" ]; then
        local jh
        jh="$(/usr/libexec/java_home -v 1.8 2>/dev/null || /usr/libexec/java_home 2>/dev/null || true)"
        if [ -n "$jh" ] && is_valid_java "$jh/bin/java"; then
            echo "$jh/bin/java"
            return 0
        fi
    fi
    return 1
}

JAVA_BIN="$(resolve_java_bin || true)"

stop_pid() {
    local target_pid="$1"
    if [ -z "$target_pid" ] || ! kill -0 "$target_pid" 2>/dev/null; then
        return 1
    fi
    echo "[INFO] 正在优雅停止 db-migrator-app (PID=$target_pid)..."
    kill "$target_pid" 2>/dev/null || true
    for _ in $(seq 1 20); do
        if ! kill -0 "$target_pid" 2>/dev/null; then
            return 0
        fi
        sleep 1
    done
    if kill -0 "$target_pid" 2>/dev/null; then
        echo "[WARN] 优雅停止超时，强制终止 PID=$target_pid"
        kill -9 "$target_pid" 2>/dev/null || true
        for _ in $(seq 1 5); do
            if ! kill -0 "$target_pid" 2>/dev/null; then
                return 0
            fi
            sleep 1
        done
    fi
    ! kill -0 "$target_pid" 2>/dev/null
}

find_all_app_pids() {
    {
        if [ -f "$PID_FILE" ]; then
            cat "$PID_FILE" 2>/dev/null || true
        fi
        ps -eo pid=,args= 2>/dev/null | awk -v self="$$" '
            $1 != self && index($0, "db-migrator-app.jar") > 0 && index($0, "java") > 0 {
                print $1
            }
        ' || true
        if command -v lsof >/dev/null 2>&1; then
            for p in $(lsof -tiTCP:"${PORT}" -sTCP:LISTEN 2>/dev/null || true); do
                if ps -p "$p" -o command= 2>/dev/null | grep -q "db-migrator-app\.jar"; then
                    echo "$p"
                fi
            done
        fi
    } | awk '/^[0-9]+$/ && !seen[$0]++'
}

do_stop() {
    local pids
    pids="$(find_all_app_pids)"
    if [ -n "$pids" ]; then
        local pid
        for pid in $pids; do
            stop_pid "$pid" || true
        done
    fi
    rm -f "$PID_FILE"
    echo "[OK] 服务已停止。"
}

do_start() {
    if [ ! -f "$JAR" ]; then
        echo "[ERROR] 找不到 JAR 文件: $JAR" >&2
        echo "        请先构建打包: mvn clean package -DskipTests" >&2
        exit 1
    fi
    if [ -z "${JAVA_BIN:-}" ] || ! is_valid_java "$JAVA_BIN"; then
        echo "[ERROR] 未找到可用的 java 可执行文件，请检查 JAVA_HOME 或 PATH。" >&2
        exit 1
    fi

    mkdir -p "$WORK_DIR" "$DRIVERS_DIR" "$LOG_DIR"

    local existing_pids
    existing_pids="$(find_all_app_pids)"
    if [ -n "$existing_pids" ]; then
        echo "[INFO] 检测到已有 db-migrator-app 在运行 (PID: $(echo "$existing_pids" | tr '\n' ' '))。"
        echo "       如需切换为高性能演示模式，请执行: ./start-perf-demo.sh restart"
        exit 0
    fi

    if command -v lsof >/dev/null 2>&1; then
        local port_pids
        port_pids="$(lsof -tiTCP:"${PORT}" -sTCP:LISTEN 2>/dev/null || true)"
        if [ -n "$port_pids" ]; then
            echo "[ERROR] 端口 ${PORT} 已被非 db-migrator 进程占用 (PID: $port_pids)，请先释放端口。" >&2
            exit 1
        fi
    fi

    # 拉高文件句柄上限（高并发连接池 + MapDB 堆外分片 + SSH 隧道）
    ulimit -n 65535 2>/dev/null || true

    echo "=========================================================================="
    echo "[PERF] 正在以「本机 18C 48G · 大数据量性能演示模式」启动 db-migrator-app"
    echo "=========================================================================="
    echo "  JAR     : $JAR"
    echo "  JAVA    : $JAVA_BIN"
    echo "  PORT    : $PORT"
    echo "  JVM     : -Xms16g -Xmx16g | G1GC (16m, 100ms, 12P/4C) | DirectMem=4g"
    echo "  ENGINE  : jobs=6 | shards=24 (ssh=12, auto=12) | fetch=5000 | batch=10000"
    echo "  POOL    : maxPool=64 | sshWarmIdle=8 | queue=32 | lookupCache=500k"
    echo "  LOG     : $OUT_LOG"
    echo "=========================================================================="

    local jvm_arr=()
    if [ -n "${JVM_OPTS:-}" ]; then
        read -r -a jvm_arr <<< "$JVM_OPTS"
    else
        jvm_arr=("${DEFAULT_JVM_OPTS[@]}")
    fi

    cd "$PROJECT_ROOT"
    nohup "$JAVA_BIN" "${jvm_arr[@]}" \
        -jar "$JAR" \
        "${PERF_APP_OPTS[@]}" \
        </dev/null >>"$OUT_LOG" 2>>"$ERR_LOG" &

    local pid=$!
    disown "$pid" 2>/dev/null || true
    echo "$pid" > "$PID_FILE"
    echo "[INFO] 后台进程已启动 (PID=$pid)，正在预热 16G 堆并等待端口 ${PORT} 就绪..."

    for i in $(seq 1 60); do
        if ! kill -0 "$pid" 2>/dev/null; then
            rm -f "$PID_FILE"
            echo "[ERROR] 进程启动失败，请检查日志: $OUT_LOG | $ERR_LOG" >&2
            exit 1
        fi
        if curl -fsS "${APP_URL}/api/system/info" >/dev/null 2>&1; then
            echo "[OK] 高性能演示模式启动成功 (${i}s)！访问地址: ${APP_URL}"
            exit 0
        fi
        sleep 1
    done
    echo "[WARN] 60 秒内未收到健康检查 200，请查看日志: $OUT_LOG"
}

do_status() {
    local pids
    pids="$(find_all_app_pids)"
    if [ -n "$pids" ]; then
        local first_pid
        first_pid="$(echo "$pids" | head -n 1)"
        echo "[RUNNING] PID=$first_pid, URL=$APP_URL"
        ps -p "$first_pid" -o pid=,rss=,%cpu=,command= 2>/dev/null | awk '{
            printf "  MEM(RSS)=%.1f MB | CPU=%s%% | CMD=%s\n", $2/1024, $3, substr($0, index($0,$4))
        }' || true
        curl -fsS "${APP_URL}/api/system/info" 2>/dev/null || true
        echo ""
        exit 0
    fi
    echo "[STOPPED] db-migrator-app 未运行"
}

ACTION="${1:-start}"
case "$ACTION" in
    start)   do_start ;;
    stop)    do_stop ;;
    restart) do_stop; sleep 1; do_start ;;
    status)  do_status ;;
    *)
        echo "用法: $0 {start|stop|restart|status}" >&2
        exit 1
        ;;
esac
