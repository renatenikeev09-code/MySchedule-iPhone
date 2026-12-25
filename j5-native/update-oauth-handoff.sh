#!/data/data/com.termux/files/usr/bin/bash
set -Eeuo pipefail
umask 077
BASE="https://raw.githubusercontent.com/renatenikeev09-code/MySchedule-iPhone/fix/oauth-return-to-app/j5-native"
NATIVE="$HOME/myschedule_https/native"
WEB="$NATIVE/web"
STAMP="$(date +%Y%m%d-%H%M%S)"
mkdir -p "$NATIVE/backups" "$WEB" "$NATIVE/logs"
[ -f "$NATIVE/server.py" ] || { echo "ERROR: J5 gateway not found at $NATIVE/server.py"; exit 1; }
[ -f "$WEB/app.js" ] || { echo "ERROR: J5 web app not found at $WEB/app.js"; exit 1; }
TMP="$NATIVE/update-$STAMP"
mkdir -p "$TMP/web"
trap 'rm -rf "$TMP"' EXIT
curl -fsSL --max-time 20 "$BASE/server.py" -o "$TMP/server.py"
curl -fsSL --max-time 20 "$BASE/web/app.js" -o "$TMP/web/app.js"
python -m py_compile "$TMP/server.py"
grep -q 'oauth_handoffs' "$TMP/server.py"
grep -q 'handleAppAuthTicket' "$TMP/web/app.js"
cp -p "$NATIVE/server.py" "$NATIVE/backups/server.py.$STAMP"
cp -p "$WEB/app.js" "$NATIVE/backups/app.js.$STAMP"
cp "$TMP/server.py" "$NATIVE/server.py.new"
cp "$TMP/web/app.js" "$WEB/app.js.new"
mv "$NATIVE/server.py.new" "$NATIVE/server.py"
mv "$WEB/app.js.new" "$WEB/app.js"
PIDFILE="$NATIVE/native.pid"
if [ -f "$PIDFILE" ]; then
  PID="$(cat "$PIDFILE" 2>/dev/null || true)"
  if [ -n "$PID" ] && kill -0 "$PID" 2>/dev/null; then kill "$PID"; fi
fi
nohup python "$NATIVE/server.py" >> "$NATIVE/logs/server.log" 2>&1 &
NEWPID=$!
echo "$NEWPID" > "$PIDFILE"
sleep 2
HEALTH="$(curl -fsS --max-time 8 http://127.0.0.1:8767/health)"
echo "$HEALTH" | grep -q '"ok":true' || { echo "ERROR: gateway health failed"; tail -n 40 "$NATIVE/logs/server.log"; exit 1; }
CONFIG="$(curl -fsS --max-time 8 http://127.0.0.1:8767/api/v2/config)"
echo "$CONFIG" | grep -q '"ok":true' || { echo "ERROR: config endpoint failed"; exit 1; }
JS="$(curl -fsS --max-time 8 http://127.0.0.1:8767/app.js)"
echo "$JS" | grep -q 'handleAppAuthTicket' || { echo "ERROR: new app.js is not being served"; exit 1; }
echo "ok:true - J5 gateway restarted and serves OAuth app handoff."
echo "$HEALTH"
echo "Backups: $NATIVE/backups/*.$STAMP"
