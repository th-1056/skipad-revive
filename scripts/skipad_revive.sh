#!/system/bin/sh
# SkipAd Revive one-shot boot auto-start script for KernelSU / SukiSU Ultra (/data/adb/service.d)
# Runs non-blocking at boot, launches SkipAdDaemon once, and exits immediately (zero resident shell process).

(
  BASE_DIR="/data/local/tmp/skipad"
  BOOT_LOG="$BASE_DIR/boot.log"
  PID_FILE="$BASE_DIR/daemon.pid"
  STOP_FLAG="$BASE_DIR/daemon.stopped"
  PKG="com.skipad.revive"

  mkdir -p "$BASE_DIR"
  chmod 755 "$BASE_DIR"
  rm -f "$STOP_FLAG"

  log_boot() {
    echo "$(date '+%Y-%m-%d %H:%M:%S') $1" >> "$BOOT_LOG"
    chmod 644 "$BOOT_LOG" 2>/dev/null
  }

  log_boot "service.d one-shot triggered (pid=$$)"

  # 1. Wait until Android boot completes (bounded to 120s)
  i=0
  while [ "$(getprop sys.boot_completed)" != "1" ] && [ "$i" -lt 60 ]; do
    sleep 2
    i=$((i + 1))
  done

  if [ "$(getprop sys.boot_completed)" != "1" ]; then
    log_boot "abort: sys.boot_completed did not reach 1 within 120s"
    exit 0
  fi

  # 2. Give PackageManager & AccessibilityManagerService a short warm-up window
  sleep 6

  # 3. Resolve APK path dynamically so future APK upgrades never break boot auto-start
  APK=""
  j=0
  while [ -z "$APK" ] && [ "$j" -lt 20 ]; do
    APK="$(pm path "$PKG" 2>/dev/null | head -n 1 | cut -d: -f2 | tr -d '\r')"
    [ -n "$APK" ] && break
    sleep 2
    j=$((j + 1))
  done

  if [ -z "$APK" ] || [ ! -f "$APK" ]; then
    log_boot "abort: package $PKG not found"
    exit 0
  fi

  # 4. Skip if daemon is already running
  if [ -f "$PID_FILE" ]; then
    OLD_PID="$(cat "$PID_FILE" 2>/dev/null)"
    if [ -n "$OLD_PID" ] && [ -d "/proc/$OLD_PID" ] && grep -a -q "SkipAdDaemon" "/proc/$OLD_PID/cmdline" 2>/dev/null; then
      log_boot "already running (pid=$OLD_PID), exit"
      exit 0
    fi
  fi

  LIBDIR="$(dirname "$APK")/lib/arm64"
  log_boot "resolved APK=$APK LIBDIR=$LIBDIR"

  # 5. Launch with up to 4 attempts, lock OOM protection, and exit script completely
  attempt=1
  while [ "$attempt" -le 4 ]; do
    log_boot "launching SkipAdDaemon (attempt $attempt/4)"
    nohup sh -c "CLASSPATH=\"$APK\" app_process -Djava.library.path=\"$LIBDIR\" / com.skipad.revive.daemon.SkipAdDaemon" >/dev/null 2>&1 </dev/null &
    sleep 4

    NEW_PID="$(cat "$PID_FILE" 2>/dev/null)"
    if [ -n "$NEW_PID" ] && [ -d "/proc/$NEW_PID" ] && grep -a -q "SkipAdDaemon" "/proc/$NEW_PID/cmdline" 2>/dev/null; then
      echo -900 > "/proc/$NEW_PID/oom_score_adj" 2>/dev/null
      log_boot "success: SkipAdDaemon running (pid=$NEW_PID), one-shot script exiting"
      exit 0
    fi

    log_boot "attempt $attempt did not stay alive, retrying in 6s..."
    sleep 6
    attempt=$((attempt + 1))
  done

  log_boot "failed after 4 attempts (BOOT_COMPLETED receiver will retry after unlock)"
) &
