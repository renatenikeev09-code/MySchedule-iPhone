#!/data/data/com.termux/files/usr/bin/bash
set -Eeuo pipefail
umask 077
PACKAGE="$(cd "$(dirname "$0")" && pwd)"
NATIVE="$HOME/myschedule_https/native"
WEB="$NATIVE/web"
STAMP="$(date +%Y%m%d-%H%M%S)"
BACKUP="$NATIVE/backups/glass-update-$STAMP"
PIDFILE="$NATIVE/native.pid"
LOG="$NATIVE/logs/server.log"
NEW_PID=""
UPDATED=0
fail(){ echo "ERROR: $*" >&2; exit 1; }
rollback(){
  rc=$?
  if [ "$rc" -ne 0 ] && [ "$UPDATED" = "1" ]; then
    echo "Update failed. Restoring previous web/server files..."
    [ ! -f "$BACKUP/server.py" ] || cp -p "$BACKUP/server.py" "$NATIVE/server.py"
    rm -rf "$WEB"
    [ ! -d "$BACKUP/web" ] || cp -a "$BACKUP/web" "$WEB"
    if [ -n "$NEW_PID" ] && kill -0 "$NEW_PID" 2>/dev/null; then kill "$NEW_PID" 2>/dev/null || true; fi
    nohup python "$NATIVE/server.py" >> "$LOG" 2>&1 &
    echo $! > "$PIDFILE"
    echo "Rollback attempted. SQLite and server config were not modified."
  fi
  exit "$rc"
}
trap rollback EXIT
[ -f "$PACKAGE/server.py" ] || fail "server.py missing from update package."
[ -d "$PACKAGE/web" ] || fail "web directory missing from update package."
command -v python >/dev/null 2>&1 || fail "Python is not installed."
command -v curl >/dev/null 2>&1 || fail "curl is not installed."
[ -d "$NATIVE" ] || fail "Existing J5 installation not found: $NATIVE"
mkdir -p "$BACKUP" "$NATIVE/logs" "$NATIVE/backups"
[ ! -f "$NATIVE/server.py" ] || cp -p "$NATIVE/server.py" "$BACKUP/server.py"
[ ! -d "$WEB" ] || cp -a "$WEB" "$BACKUP/web"
python -m py_compile "$PACKAGE/server.py"
python - "$PACKAGE/web/manifest.webmanifest" <<'PY'
import json,sys
json.load(open(sys.argv[1],encoding="utf-8"))
PY
UPDATED=1
cp "$PACKAGE/server.py" "$NATIVE/server.py.new"
mv "$NATIVE/server.py.new" "$NATIVE/server.py"
rm -rf "$WEB.new"
mkdir -p "$WEB.new"
cp -a "$PACKAGE/web/." "$WEB.new/"
rm -rf "$WEB.old"
[ ! -d "$WEB" ] || mv "$WEB" "$WEB.old"
mv "$WEB.new" "$WEB"
python -m py_compile "$NATIVE/server.py"
if [ -f "$PIDFILE" ]; then
  OLD_PID="$(cat "$PIDFILE" 2>/dev/null || true)"
  if [ -n "$OLD_PID" ] && kill -0 "$OLD_PID" 2>/dev/null; then
    CMD="$(ps -p "$OLD_PID" -o args= 2>/dev/null || true)"
    case "$CMD" in *"$NATIVE/server.py"*) kill "$OLD_PID" 2>/dev/null || true;; esac
  fi
fi
sleep 1
nohup python "$NATIVE/server.py" >> "$LOG" 2>&1 &
NEW_PID=$!
echo "$NEW_PID" > "$PIDFILE"
HEALTH=""
for i in 1 2 3 4 5 6 7 8 9 10; do
  HEALTH="$(curl -fsS --max-time 3 http://127.0.0.1:8767/health 2>/dev/null || true)"
  echo "$HEALTH" | grep -q '"ok":true' && break
  sleep 1
done
echo "$HEALTH" | grep -q '"ok":true' || { tail -n 40 "$LOG" || true; fail "J5 health did not return ok:true."; }
PAGE="$(curl -fsS --max-time 5 http://127.0.0.1:8767/ || true)"
echo "$PAGE" | grep -q 'myschedule-j5-glass-2' || fail "Updated web page version marker is missing."
API="$(curl -fsS --max-time 5 'http://127.0.0.1:8767/api/v2/public/schedule/current?class_name=6-3' || true)"
echo "$API" | grep -q '"ok":true' || fail "Public schedule API did not return ok:true."
rm -rf "$WEB.old"
echo "UPDATE_OK"
echo "Health: $HEALTH"
echo "Schedule API: ok:true"
echo "Backup: $BACKUP"
trap - EXIT
