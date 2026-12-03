#!/system/bin/sh
# ==============================================================================
# Sesame-AG 掉线看护脚本（由 自动任务/AutoTask 每分钟调用一次）
#
# 用法: sh checkAlive-Task.sh <TAG> <USER_ID> [ACCOUNT_ID]
#   TAG        设备上的实例号，例如 6098 / 7201 / 7914 / 3070 / 3787
#   USER_ID    Android 用户，0=主用户，999=分身
#   ACCOUNT_ID 该用户当前登录的芝麻账号，用于定位 status-<账号>.json；
#              省略时退化为“取最新的状态文件”
#
# 为什么需要 USER_ID：多用户设备上 pidof 会同时返回主用户与分身的 PID，
# 只按包名判断会把“分身已死、主用户还活着”误判成健康。
#
# 判定与动作都写在脚本里，AutoTask 只负责每分钟触发：
#   - 该用户支付宝进程不存在           -> am start --user <uid>
#   - 进程在但状态心跳超 STUCK_SEC 未更新 -> force-stop + am start
#   - 用户在支付宝前台 / 退避窗口内     -> 不做动作
#
# 心跳来源：Download/sesame-AG/status/status-<账号>.json 的写入时间。
# 模块任务运行中每 15 秒写一次，空闲时 5 分钟一次。
# ==============================================================================

TAG="${1:-default}"
USER_ID="${2:-0}"
ACCOUNT_ID="${3:-}"

BASE="/storage/emulated/0/Download/sesame-AG"
STATUS_DIR="$BASE/status"
LOG_FILE="$BASE/checkAlive_log-$TAG.txt"
STATE_DIR="$BASE/.alive-$TAG"
STATE_FILE="$STATE_DIR/state"
RUN_FILE="$STATE_DIR/last_run"
PKG="com.eg.android.AlipayGphone"
ACTIVITY="com.eg.android.AlipayGphone/com.alipay.mobile.framework.service.common.SchemeStartActivity"

# 阈值（秒）
STUCK_SEC=2400       # 进程在、但状态心跳超过 40 分钟未更新 -> 判定 hook 卡死
MIN_RETRY_SEC=600    # 两次动作之间至少间隔 10 分钟
MAX_BACKOFF_SEC=3600 # 连续失败时退避上限

# AutoTask 会把非空 stderr 视为执行失败，统一丢弃，诊断信息写日志文件。
exec 2>/dev/null

mkdir -p "$STATE_DIR" 2>/dev/null

now=$(date +%s)
log() {
  mkdir -p "$STATE_DIR" 2>/dev/null
  echo "[$(date '+%Y-%m-%d %H:%M:%S')] [$TAG] $1" >> "$LOG_FILE"
}

# 时间变化事件按秒触发，这里保证每分钟只真正执行一次
last_run=0
[ -f "$RUN_FILE" ] && read last_run < "$RUN_FILE" 2>/dev/null
case "$last_run" in ''|*[!0-9]*) last_run=0 ;; esac
[ "$((now - last_run))" -lt 45 ] && exit 0
echo "$now" > "$RUN_FILE"

# 日志轮转：超过 256KB 只保留最后 500 行
if [ -f "$LOG_FILE" ] && [ "$(wc -c < "$LOG_FILE" 2>/dev/null)" -gt 262144 ]; then
  tail -n 500 "$LOG_FILE" > "$LOG_FILE.tmp" 2>/dev/null && mv "$LOG_FILE.tmp" "$LOG_FILE"
fi

# 1) 该用户支付宝主进程（USER 列形如 u0_a266 / u999_a266）
alive=0
ps -A -o USER,NAME 2>/dev/null | awk -v u="u${USER_ID}_" -v p="$PKG" '
  index($1, u) == 1 && $2 == p { found = 1 }
  END { exit(found ? 0 : 1) }
' && alive=1

# 2) 该用户的状态心跳
status_file=""
if [ -n "$ACCOUNT_ID" ] && [ -f "$STATUS_DIR/status-$ACCOUNT_ID.json" ]; then
  status_file="$STATUS_DIR/status-$ACCOUNT_ID.json"
else
  # 未指定账号（或文件尚未生成）时退回最新文件；单用户设备上语义相同
  status_file=$(ls -t "$STATUS_DIR"/status-*.json 2>/dev/null | head -n 1)
fi
age=-1
if [ -n "$status_file" ]; then
  mtime=$(stat -c %Y "$status_file" 2>/dev/null)
  case "$mtime" in ''|*[!0-9]*) mtime=0 ;; esac
  [ "$mtime" -gt 0 ] && age=$((now - mtime))
fi

# 3) 上次动作记录: "<last_ts> <attempts>"
last_ts=0
attempts=0
if [ -f "$STATE_FILE" ]; then
  read last_ts attempts < "$STATE_FILE" 2>/dev/null
  case "$last_ts" in ''|*[!0-9]*) last_ts=0 ;; esac
  case "$attempts" in ''|*[!0-9]*) attempts=0 ;; esac
fi

# 4) 决策
decide=""
reason=""
if [ "$alive" -eq 0 ]; then
  decide="needStart"
  reason="进程不存在 user=$USER_ID"
elif [ "$age" -ge 0 ] && [ "$age" -gt "$STUCK_SEC" ]; then
  decide="restart"
  reason="进程在但心跳 ${age}s 未更新 user=$USER_ID"
fi

if [ -z "$decide" ]; then
  [ "$attempts" != "0" ] && echo "$last_ts 0" > "$STATE_FILE"
  echo "alive"
  exit 0
fi

# 5) 用户在支付宝前台时不打扰（仅当前活跃用户可判断）
current_user=$(am get-current-user 2>/dev/null | tr -d '\r\n ')
if [ "$current_user" = "$USER_ID" ]; then
  if dumpsys activity activities 2>/dev/null | grep -m1 'ResumedActivity' | grep -q "$PKG"; then
    log "$decide 跳过: 支付宝在前台 ($reason)"
    echo "skip:foreground"
    exit 0
  fi
fi

# 6) 退避：10 分钟起，连续失败翻倍，最长 60 分钟
interval=$MIN_RETRY_SEC
i=1
while [ "$i" -lt "$attempts" ] && [ "$interval" -lt "$MAX_BACKOFF_SEC" ]; do
  interval=$((interval * 2))
  i=$((i + 1))
done
[ "$interval" -gt "$MAX_BACKOFF_SEC" ] && interval=$MAX_BACKOFF_SEC
waited=$((now - last_ts))
if [ "$last_ts" -gt 0 ] && [ "$waited" -lt "$interval" ]; then
  log "$decide 节制: 距上次 ${waited}s (<${interval}s) ($reason)"
  echo "throttled"
  exit 0
fi

attempts=$((attempts + 1))
echo "$now $attempts" > "$STATE_FILE"

# 7) 执行恢复
if [ "$decide" = "restart" ]; then
  log "restart: $reason (attempt=$attempts)"
  am force-stop --user "$USER_ID" "$PKG" >/dev/null 2>&1
  sleep 2
else
  log "needStart: $reason (attempt=$attempts)"
fi
am start --user "$USER_ID" -n "$ACTIVITY" >/dev/null 2>&1

# 8) 拉起后确认，失败则保留失败计数以便退避
ok=0
for i in 1 2 3 4 5 6; do
  sleep 2
  if ps -A -o USER,NAME 2>/dev/null | awk -v u="u${USER_ID}_" -v p="$PKG" '
      index($1, u) == 1 && $2 == p { found = 1 }
      END { exit(found ? 0 : 1) }'; then
    ok=1
    break
  fi
done
if [ "$ok" = "1" ]; then
  log "$decide 成功: 进程已恢复 (${i} 次探测)"
  echo "$decide:ok"
  exit 0
fi

log "$decide 失败: 12s 内进程未出现 (attempt=$attempts)"
echo "$decide:failed"
exit 0
