#!/usr/bin/env bash
# ==============================================================================
# DB Migrator · 8C 32G 独享服务器生产启动脚本 (Linux / macOS)
# - 16G 锁定堆 (-Xms16g -Xmx16g) + G1GC 16m Region + StringDeduplication
# - 预留 ~16G 物理内存给 OS Page Cache，全内存缓存 4000 万级 MapDB 堆外索引
# - 用法：./start-8c32g.sh [start|stop|restart|status]
# ==============================================================================
set -euo pipefail

PROJECT_ROOT="$(CDPATH= cd "$(dirname "$0")" && pwd)"
JAR="${JAR:-$PROJECT_ROOT/backend/target/db-migrator-app.jar}"
# 若把 JAR 直接放在脚本同级目录也自动兼容
if [ ! -f "$JAR" ] && [ -f "$PROJECT_ROOT/db-migrator-app.jar" ]; then
    JAR="$PROJECT_ROOT/db-migrator-app.jar"
fi

WORK_DIR="${WORK_DIR:-$PROJECT_ROOT/data}"
DRIVERS_DIR="${DRIVERS_DIR:-$PROJECT_ROOT/drivers}"
LOG_DIR="$WORK_DIR/logs"
PID_FILE="$LOG_DIR/app.pid"
OUT_LOG="$LOG_DIR/app.out.log"
ERR_LOG="$LOG_DIR/app.err.log"
PORT="${PORT:-8899}"
APP_URL="http://127.0.0.1:${PORT}"

DEFAULT_JVM_OPTS=(
    -Dfile.encoding=UTF-8
    -Xms16g
    -Xmx16g
    -XX:+UseG1GC
    -XX:MaxGCPauseMillis=150
    -XX:G1HeapRegionSize=16m
    -XX:InitiatingHeapOccupancyPercent=45
    -XX:ParallelGCThreads=8
    -XX:ConcGCThreads=2
    -XX:+ParallelRefProcEnabled
    -XX:+AlwaysPreTouch
    -XX:+UseStringDeduplication
    -XX:MetaspaceSize=256m
    -XX:MaxMetaspaceSize=512m
    -XX:MaxDirectMemorySize=2g
    -XX:+HeapDumpOnOutOfMemoryError
    -XX:HeapDumpPath="$LOG_DIR"
    -XX:+PrintGCDetails
    -XX:+PrintGCDateStamps
    -Xloggc:"$LOG_DIR/gc.log"
    -XX:+UseGCLogFileRotation
    -XX:NumberOfGCLogFiles=5
    -XX:GCLogFileSize=20M
)

JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/java}"
if [ -z "${JAVA_BIN:-}" ] || [ ! -x "$JAVA_BIN" ]; then
    JAVA_BIN="$(command -v java || true)"
fi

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

find_pids_by_jar() {
    ps -eo pid=,args= 2>/dev/null | awk -v jar="$JAR" -v self="$$" '
        $1 != self {
            pid = $1
            sub(/^[[:space:]]*[0-9]+[[:space:]]+/, "", $0)
            if (index($0, "java") > 0) {
                needle = "-jar " jar
                pos = index($0, needle)
                if (pos > 0) {
                    after = substr($0, pos + length(needle), 1)
                    if (after == "" || after == " " || after == "\t") {
                        print pid
                    }
                }
            }
        }
    ' || true
}

do_stop() {
    local stopped=0
    if [ -f "$PID_FILE" ]; then
        local pid
        pid="$(cat "$PID_FILE" 2>/dev/null || true)"
        if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
            if stop_pid "$pid"; then
                stopped=1
            fi
        fi
        rm -f "$PID_FILE"
    fi

    # 仅在 PID 文件缺失、过期或停机失败时，按精确 JAR 路径做兜底检查
    if [ "$stopped" -eq 0 ]; then
        local fallback_pids
        fallback_pids="$(find_pids_by_jar)"
        if [ -n "$fallback_pids" ]; then
            echo "[WARN] 未通过 PID 文件完成停机，按精确路径兜底检查进程: $JAR"
            local fpid
            for fpid in $fallback_pids; do
                stop_pid "$fpid" || true
            done
        fi
    fi
    echo "[OK] 服务已停止。"
}

do_start() {
    if [ ! -f "$JAR" ]; then
        echo "[ERROR] 找不到 JAR 文件: $JAR" >&2
        exit 1
    fi
    if [ -z "$JAVA_BIN" ] || [ ! -x "$JAVA_BIN" ]; then
        echo "[ERROR] 未找到可用的 java 可执行文件，请检查 JAVA_HOME 或 PATH。" >&2
        exit 1
    fi

    mkdir -p "$WORK_DIR" "$DRIVERS_DIR" "$LOG_DIR"

    if [ -f "$PID_FILE" ]; then
        local old_pid
        old_pid="$(cat "$PID_FILE" 2>/dev/null || true)"
        if [ -n "$old_pid" ] && kill -0 "$old_pid" 2>/dev/null; then
            echo "[INFO] 服务已在运行中 (PID=$old_pid)，访问地址: $APP_URL"
            exit 0
        fi
    fi

    # 提高文件句柄上限（4000 万级多并发连接池 + MapDB 分片需要足够 FD）
    ulimit -n 65535 2>/dev/null || true

    echo "[INFO] 正在以 8C32G 独享配置启动 db-migrator-app..."
    echo "  JAR : $JAR"
    echo "  JAVA: $JAVA_BIN"
    echo "  PORT: $PORT"

    local jvm_arr=()
    if [ -n "${JVM_OPTS:-}" ]; then
        read -r -a jvm_arr <<< "$JVM_OPTS"
    else
        jvm_arr=("${DEFAULT_JVM_OPTS[@]}")
    fi

    cd "$PROJECT_ROOT"
    nohup "$JAVA_BIN" "${jvm_arr[@]}" \
        -jar "$JAR" \
        --server.port="${PORT}" \
        --migrator.work-dir="${WORK_DIR}" \
        --migrator.drivers-dir="${DRIVERS_DIR}" \
        </dev/null >>"$OUT_LOG" 2>>"$ERR_LOG" &

    local pid=$!
    disown "$pid" 2>/dev/null || true
    echo "$pid" > "$PID_FILE"
    echo "[INFO] 后台进程已启动 (PID=$pid)，等待端口 ${PORT} 就绪..."

    for i in $(seq 1 45); do
        if ! kill -0 "$pid" 2>/dev/null; then
            rm -f "$PID_FILE"
            echo "[ERROR] 进程启动失败，请检查日志: $OUT_LOG | $ERR_LOG" >&2
            exit 1
        fi
        if curl -fsS "${APP_URL}/api/system/info" >/dev/null 2>&1; then
            echo "[OK] 启动成功 (${i}s)！访问地址: ${APP_URL}"
            exit 0
        fi
        sleep 1
    done
    echo "[WARN] 45 秒内未收到健康检查 200，请查看日志: $OUT_LOG"
}

do_status() {
    if [ -f "$PID_FILE" ]; then
        local pid
        pid="$(cat "$PID_FILE" 2>/dev/null || true)"
        if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
            echo "[RUNNING] PID=$pid, URL=$APP_URL"
            curl -fsS "${APP_URL}/api/system/info" 2>/dev/null || true
            echo ""
            exit 0
        fi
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
