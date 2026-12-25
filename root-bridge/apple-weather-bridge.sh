#!/system/bin/sh
# Apple Weather root file bridge + auto-refresh daemon (v1.5, 2026-12-24)
# Installed to /data/adb/service.d/apple-weather-bridge.sh (KernelSU late_start).
#
# Why root daemon instead of su from Samsung hook: neither daemonapp nor
# the module is in the KernelSU allowlist, so su from those processes
# would pop a root approval dialog. This daemon runs as root from boot,
# no popup, no root grant to Samsung app.
#
# Jobs:
# 1) Event sync: inotifyd watches Hello forecast.json (CLOSE_WRITE /
#    MOVED_TO) and copies it to daemonapp + module filesDir as
#    apple_forecast.json (chown + restorecon). SamsungHook parses it.
# 2) Auto-refresh: every 30min (07:00-23:00) / 60min (night), if data is
#    stale >25min, wake Hello silently via widget-update broadcast (no
#    UI) then explicit refresh broadcast; HelloHook enqueues Hello's own
#    WidgetWorker in background. User never opens Hello.
# 3) Safety sync every 60s in case an inotify event is missed.
#
# Log: /data/local/tmp/apple-weather-bridge.log

SRC=/data/data/com.helloweatherapp/files/forecast.json
SRCDIR=/data/data/com.helloweatherapp/files
LOG=/data/local/tmp/apple-weather-bridge.log
PIDFILE=/data/local/tmp/apple-weather-bridge.pid

log() { echo "$(date '+%F %T') $*" >> "$LOG"; }

# keep log small
if [ -f "$LOG" ] && [ "$(stat -c %s "$LOG" 2>/dev/null || echo 0)" -gt 262144 ]; then
  tail -n 200 "$LOG" > "$LOG.tmp" && mv "$LOG.tmp" "$LOG"
fi

uid_of() { stat -c %u "/data/data/$1" 2>/dev/null; }

copy_to() {
  # $1 = package
  pkg="$1"
  destdir="/data/data/$pkg/files"
  [ -d "$destdir" ] || return 1
  uid=$(uid_of "$pkg")
  [ -n "$uid" ] || return 1
  tmp="$destdir/.apple_forecast.json.tmp"
  cp "$SRC" "$tmp" 2>/dev/null || return 1
  chown "$uid:$uid" "$tmp" 2>/dev/null
  chmod 600 "$tmp" 2>/dev/null
  restorecon "$tmp" 2>/dev/null
  mv -f "$tmp" "$destdir/apple_forecast.json" 2>/dev/null || return 1
  chown "$uid:$uid" "$destdir/apple_forecast.json" 2>/dev/null
  chmod 600 "$destdir/apple_forecast.json" 2>/dev/null
  restorecon "$destdir/apple_forecast.json" 2>/dev/null
  return 0
}

LAST_SYNC_MTIME=0
sync_now() {
  [ -f "$SRC" ] || return 1
  mtime=$(stat -c %Y "$SRC" 2>/dev/null || echo 0)
  if [ "$mtime" = "$LAST_SYNC_MTIME" ] && [ "$1" != "force" ]; then
    return 0
  fi
  ok=0
  if copy_to com.sec.android.daemonapp; then ok=1; fi
  copy_to com.dada.appleweather
  if [ "$ok" = "1" ]; then
    LAST_SYNC_MTIME="$mtime"
    log "synced forecast.json mtime=$mtime size=$(stat -c %s "$SRC" 2>/dev/null)"
  else
    log "sync failed mtime=$mtime"
  fi
}

fetched_at() {
  grep -o '"fetchedAt":[0-9]*' "$SRC" 2>/dev/null | head -1 | cut -d: -f2
}

# Toybox arithmetic/test is 32-bit signed: 13-digit epoch-ms overflows!
# Convert epoch-ms to 10-digit epoch-s before integer comparisons.
to_sec() {
  v=$(printf '%s' "$1" | tr -cd '0-9')
  if [ "${#v}" -gt 10 ]; then v=${v%???}; fi
  [ -n "$v" ] || v=0
  echo "$v"
}

# Gemini方案: Hello+宿主(daemonapp/模块)不冻结豁免+电池不受限制永不休眠.
# deviceidle whitelist=忽略电池优化; appops allow=后台不受限;
# standby active=永不进休眠档. 每小时重申, 防系统回收.
apply_exemptions() {
  for pkg in com.helloweatherapp com.sec.android.daemonapp com.dada.appleweather; do
    cmd deviceidle whitelist +"$pkg" >/dev/null 2>&1
    cmd appops set "$pkg" RUN_IN_BACKGROUND allow >/dev/null 2>&1
    cmd appops set "$pkg" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1
    am set-standby-bucket "$pkg" active >/dev/null 2>&1
  done
  log "exemptions applied hello+daemonapp+appleweather"
}

# OneUI rebuilds apps list and re-adds a placeholder item for Hello
# (installed, no launcher entry -> AppDetailsActivity). Deleting the row
# does not stick; hidden=1 does. Re-apply hourly with exemptions.
hide_hello_icon() {
  [ -f /data/adb/hidehello.jar ] || return 0
  app_process -Djava.class.path=/data/adb/hidehello.jar /system/bin Main hide >/dev/null 2>&1
}

VDISP_DEX=/data/adb/apple-weather-vdisp.dex
VDISP_LOG=/data/local/tmp/apple-weather-vdisp.log
wake_hello() {
  # v5.7 proven path (2026-12-24): WidgetWorker/broadcast never fetch.
  # Root helper creates a trusted invisible virtual display, Hello
  # HomeActivity launches into it (visible there, invisible to user),
  # fetches fresh Apple data in seconds. No foreground steal, no popup.
  base=$(fetched_at); [ -n "$base" ] || base=0
  base_s=$(to_sec "$base")
  log "wake hello via virtual display baseFetchedAt=$base"
  if [ ! -f "$VDISP_DEX" ]; then
    log "refresh FAIL vdisp dex missing $VDISP_DEX"
    sync_now force; return 1
  fi
  rm -f "$VDISP_LOG"
  app_process -Djava.class.path="$VDISP_DEX" /system/bin VDisp hold 50 \
    > "$VDISP_LOG" 2>&1 &
  vpid=$!
  disp=""
  i=0
  while [ "$i" -lt 10 ]; do
    sleep 1; i=$((i+1))
    disp=$(grep -o 'VDISP_ID=[0-9]*' "$VDISP_LOG" 2>/dev/null | head -1 | cut -d= -f2)
    [ -n "$disp" ] && break
  done
  if [ -z "$disp" ]; then
    log "refresh FAIL virtual display not created: $(cat "$VDISP_LOG" 2>/dev/null)"
    kill "$vpid" 2>/dev/null
    sync_now force; return 1
  fi
  am start --display "$disp" -n com.helloweatherapp/.feature.home.HomeActivityImpl \
    -f 0x10000000 >/dev/null 2>&1
  i=0
  while [ "$i" -lt 20 ]; do
    sleep 2; i=$((i+1))
    cur=$(fetched_at); [ -n "$cur" ] || cur=0
    cur_s=$(to_sec "$cur")
    if [ "$cur_s" -gt "$base_s" ] || { [ "$cur_s" -eq "$base_s" ] && [ "$cur" != "$base" ] && [ "$cur_s" -gt 0 ]; }; then
      log "refresh OK via vdisp$disp fetchedAt $base -> $cur after $((i*2))s"
      kill "$vpid" 2>/dev/null
      sync_now force; return 0
    fi
  done
  kill "$vpid" 2>/dev/null
  log "refresh TIMEOUT vdisp$disp fetchedAt still $base, degrade keep old snapshot"
  sync_now force
  return 1
}

# inotify handler mode: inotifyd calls "$0 EVENTS FILE [DIRFILE]"
case "$1" in
  *w*|*m*|*c*)
    if [ -n "$2" ]; then
      LAST_SYNC_MTIME=0
      sync_now force
      exit 0
    fi
    ;;
esac
if [ "$1" = "inotify" ]; then
  # separate process: force sync (mtime check inside daemon not shared)
  LAST_SYNC_MTIME=0
  sync_now force
  exit 0
fi

# singleton
if [ -f "$PIDFILE" ]; then
  OLDPID=$(cat "$PIDFILE" 2>/dev/null)
  if [ -n "$OLDPID" ] && kill -0 "$OLDPID" 2>/dev/null; then
    exit 0
  fi
fi
echo $$ > "$PIDFILE"

if [ "$1" != "supervised" ]; then
  ( while true; do "$0" supervised; log "daemon exited rc=$?, respawn in 5s"; sleep 5; done ) &
  log "supervisor started pid=$!"
  exit 0
fi
log "bridge daemon start pid=$$"
apply_exemptions
hide_hello_icon
sync_now force

# event-driven sync (toybox inotifyd: w=closed writable, m=moved in)
if [ -x /system/bin/inotifyd ]; then
  (
    while true; do
      /system/bin/inotifyd "$0" "$SRC:w" "$SRCDIR:mw" 2>>"$LOG"
      log "inotifyd exited, restart in 10s"
      sleep 10
    done
  ) &
  log "inotifyd watcher started"
fi

# v5.7: 2s loop for manual pull-refresh trigger file (module UI writes
# files/refresh_trigger; root daemon sees it and wakes Hello on virtual
# display). Heavy jobs (sync/alerts/stale check) run every 30 ticks=60s.
# Stale>15min auto-wakes Hello, throttled to 10min.
TRIGGER=/data/data/com.dada.appleweather/files/refresh_trigger
TRIGGER2=/data/data/com.sec.android.daemonapp/files/refresh_trigger
LAST_WAKE=0
# v7.1.19: trigger files carry epoch-ms content; compare content, not
# 1s-granularity mtime (two pulls in one second were missed), and
# seed from BOTH trigger files so a daemon restart does not replay.
# NOTE: toybox test/arithmetic is 32-bit: 13-digit epoch-ms overflows
# ([ 1798130002319 -gt 0 ] is false). Strip to seconds before compare.
LAST_TRIGGER=0
for tf in "$TRIGGER" "$TRIGGER2"; do
  if [ -f "$tf" ]; then
    v=$(cat "$tf" 2>/dev/null | tr -cd '0-9')
    v=${v%???}
    if [ -n "$v" ] && [ "$v" -gt "$LAST_TRIGGER" ]; then LAST_TRIGGER=$v; fi
  fi
done
LAST_EXEMPT=$(date +%s)
TICK=0
while true; do
  sleep 2
  TICK=$((TICK+1))
  tmt=0
  for tf in "$TRIGGER" "$TRIGGER2"; do
    if [ -f "$tf" ]; then
      v=$(cat "$tf" 2>/dev/null | tr -cd '0-9')
      v=${v%???}
      if [ -n "$v" ] && [ "$v" -gt "$tmt" ]; then tmt=$v; fi
    fi
  done
  if [ "$tmt" -gt 0 ]; then
    if [ "$tmt" -gt "$LAST_TRIGGER" ]; then
      LAST_TRIGGER=$tmt
      now=$(date +%s)
      if [ $((now - LAST_WAKE)) -ge 5 ]; then
        LAST_WAKE=$now
        log "manual refresh trigger, waking hello"
        wake_hello
      else
        log "manual refresh trigger throttled"
      fi
    fi
  fi
  [ $((TICK % 30)) -ne 0 ] && continue
  if [ $(( $(date +%s) - LAST_EXEMPT )) -ge 3600 ]; then
    LAST_EXEMPT=$(date +%s); apply_exemptions; hide_hello_icon
  fi
  sync_now
  # v3.9 fallback: copy Samsung official alerts to module filesDir
  ASRC=/data/data/com.sec.android.daemonapp/files/samsung_alerts.json
  if [ -f "$ASRC" ]; then
    AUID=$(uid_of com.dada.appleweather)
    if [ -n "$AUID" ]; then
      cp "$ASRC" /data/data/com.dada.appleweather/files/.samsung_alerts.tmp 2>/dev/null && \
      chown "$AUID:$AUID" /data/data/com.dada.appleweather/files/.samsung_alerts.tmp 2>/dev/null && \
      chmod 600 /data/data/com.dada.appleweather/files/.samsung_alerts.tmp 2>/dev/null && \
      restorecon /data/data/com.dada.appleweather/files/.samsung_alerts.tmp 2>/dev/null; \
      mv -f /data/data/com.dada.appleweather/files/.samsung_alerts.tmp /data/data/com.dada.appleweather/files/samsung_alerts.json 2>/dev/null
    fi
  fi
  now=$(date +%s)
  mtime=$(stat -c %Y "$SRC" 2>/dev/null || echo 0)
  fsec=$(to_sec "$(fetched_at)")
  ts="$mtime"
  if [ "$fsec" -gt 0 ] && [ "$fsec" -lt "$ts" ]; then
    ts="$fsec"
  fi
  age=$((now - ts))
  if [ "$age" -gt 900 ] && [ $((now - LAST_WAKE)) -ge 600 ]; then
    LAST_WAKE=$now
    log "data stale age=${age}s (mtime=$mtime fetched=$fsec), waking hello"
    wake_hello
  fi
done
