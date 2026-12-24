#!/data/data/com.termux/files/usr/bin/bash
# Add the native APK compatibility API to an already-running J5 gateway.
# This is an additive update: it does not touch the legacy :8766 service or Nginx.
set -Eeuo pipefail
umask 077

RAW="https://raw.githubusercontent.com/renatenikeev09-code/MySchedule-iPhone/native-apk-j5-compat/j5-native"
HTTPS="$HOME/myschedule_https"
NATIVE="$HTTPS/native"
SERVER="$NATIVE/server.py"
MODULE="$NATIVE/native_compat.py"
PIDFILE="$NATIVE/native.pid"
LOGS="$NATIVE/logs"
DB="$NATIVE/data/myschedule.sqlite3"
STAMP="$(date +%Y%m%d-%H%M%S)"
BACKUP="$HOME/myschedule_backup_native_compat_$STAMP"
STAGE="$NATIVE/native-compat-stage-$STAMP"
NEW_PID=""

fail(){ echo "ERROR: $*" >&2; exit 1; }
UPDATED=0
PREVIOUS_PID=""

rollback(){
  rc=$?
  if [ "$rc" -ne 0 ] && [ "$UPDATED" -eq 1 ]; then
    echo "Update failed. Restoring the previous gateway and database..."
    if [ -n "$NEW_PID" ] && kill -0 "$NEW_PID" 2>/dev/null; then kill "$NEW_PID" 2>/dev/null || true; fi
    cp -p "$BACKUP/server.py" "$SERVER"
    if grep -q "previous_module=present" "$BACKUP/state"; then
      cp -p "$BACKUP/native_compat.py" "$MODULE"
    else
      rm -f "$MODULE"
    fi
    if [ -f "$BACKUP/myschedule.sqlite3" ]; then
      DB_SOURCE="$BACKUP/myschedule.sqlite3" DB_TARGET="$DB" python - <<'PY'
import os, sqlite3
src=sqlite3.connect(os.environ["DB_SOURCE"])
dst=sqlite3.connect(os.environ["DB_TARGET"])
try: src.backup(dst)
finally: dst.close(); src.close()
PY
    fi
    nohup python "$SERVER" >> "$LOGS/server.log" 2>&1 &
    echo $! > "$PIDFILE"
    echo "Previous gateway restored and restarted."
  fi
  rm -rf "$STAGE"
  exit "$rc"
}
trap rollback EXIT

[ -f "$SERVER" ] || fail "Existing J5 native gateway was not found. The legacy server will not be changed."
[ -d "$HTTPS" ] || fail "Existing HTTPS folder not found."
OLD_HEALTH="$(curl -fsS --max-time 4 http://127.0.0.1:8767/health 2>/dev/null || true)"
echo "$OLD_HEALTH" | grep -q '"ok":true' || fail "The existing native gateway is not responding. No files were changed."
[ -f "$HOME/DEREVNYA_MySchedule/DEREVNYA_MySchedule_Server/config.json" ] || fail "Existing J5 server config not found."
command -v curl >/dev/null 2>&1 || fail "curl is not installed."
command -v python >/dev/null 2>&1 || fail "Python is not installed."

mkdir -p "$BACKUP" "$STAGE" "$LOGS"
cp -p "$SERVER" "$BACKUP/server.py"
if [ -f "$MODULE" ]; then
  cp -p "$MODULE" "$BACKUP/native_compat.py"
  echo "previous_module=present" > "$BACKUP/state"
else
  echo "previous_module=absent" > "$BACKUP/state"
fi
if [ -f "$DB" ]; then
  DB_SOURCE="$DB" DB_TARGET="$BACKUP/myschedule.sqlite3" python - <<'PY'
import os, sqlite3
src=sqlite3.connect(os.environ["DB_SOURCE"])
dst=sqlite3.connect(os.environ["DB_TARGET"])
try: src.backup(dst)
finally: dst.close(); src.close()
PY
fi

echo "[1/5] Downloading the compatibility layer and updated gateway..."
curl -fsSL "$RAW/server.py" -o "$STAGE/server.py"
curl -fsSL "$RAW/native_compat.py" -o "$STAGE/native_compat.py"
python -m py_compile "$STAGE/server.py" "$STAGE/native_compat.py"
grep -q "native_compat.handle_get" "$STAGE/server.py" || fail "Updated server is missing native GET routing."
grep -q "def handle_post" "$STAGE/native_compat.py" || fail "Compatibility module is incomplete."

echo "[2/5] Installing the files (the old schedule database is backed up)..."
cp "$STAGE/server.py" "$SERVER.new"
cp "$STAGE/native_compat.py" "$MODULE.new"
UPDATED=1
mv "$SERVER.new" "$SERVER"
mv "$MODULE.new" "$MODULE"
rm -rf "$STAGE"

echo "[3/5] Restarting only the native gateway on port 8767..."
if [ -f "$PIDFILE" ]; then
  OLD_PID="$(cat "$PIDFILE" 2>/dev/null || true)"
  if [ -n "$OLD_PID" ] && kill -0 "$OLD_PID" 2>/dev/null; then
    kill "$OLD_PID" 2>/dev/null || true
    for _ in 1 2 3 4 5 6 7 8 9 10; do
      kill -0 "$OLD_PID" 2>/dev/null || break
      sleep 0.3
    done
  fi
fi
nohup python "$SERVER" >> "$LOGS/server.log" 2>&1 &
NEW_PID=$!
echo "$NEW_PID" > "$PIDFILE"
HEALTH=""
for _ in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15; do
  HEALTH="$(curl -fsS --max-time 2 http://127.0.0.1:8767/health 2>/dev/null || true)"
  echo "$HEALTH" | grep -q '"ok":true' && break
  sleep 0.4
done
echo "$HEALTH" | grep -q '"ok":true' || fail "The native gateway did not return ok:true after restart."

echo "[4/5] Checking the APK-compatible timetable API over HTTPS..."
HOST="myschedule-j5.duckdns.org"
HTTPS_BASE="https://$HOST:18443"
HEALTH_TLS="$(curl -fsS --max-time 10 --resolve "$HOST:18443:127.0.0.1" "$HTTPS_BASE/health" || true)"
echo "$HEALTH_TLS" | grep -q '"ok":true' || fail "HTTPS health check failed."
CURRENT="$(curl -fsS --max-time 10 --resolve "$HOST:18443:127.0.0.1" "$HTTPS_BASE/rest/v1/school_schedule_current" || true)"
printf '%s' "$CURRENT" | python -c 'import json,sys; d=json.load(sys.stdin); assert isinstance(d,list) and d and isinstance(d[0].get("schedule_data"),dict); print("current timetable: ok:true")'
ARCHIVE="$(curl -fsS --max-time 10 --resolve "$HOST:18443:127.0.0.1" "$HTTPS_BASE/rest/v1/school_schedule_archive?select=class_name,lessons&schedule_date=eq.2026-12-10" || true)"
printf '%s' "$ARCHIVE" | python -c 'import json,sys; d=json.load(sys.stdin); assert isinstance(d,list); print("archive API:",len(d),"rows")'
CONFIG="$(curl -fsS --max-time 10 --resolve "$HOST:18443:127.0.0.1" "$HTTPS_BASE/api/v2/config" || true)"
printf '%s' "$CONFIG" | python -c 'import json,sys; d=json.load(sys.stdin); assert d.get("ok") is True; print("Google client ID:", "configured" if d.get("google_client_id") else "missing")'
PUBLIC_HEALTH="$(curl -fsS --max-time 10 "https://$HOST/health" 2>/dev/null || true)"
if echo "$PUBLIC_HEALTH" | grep -q '"ok":true'; then
  echo "External HTTPS on the standard port 443: ok:true"
else
  echo "WARNING: public port 443 was not verified from inside Termux; the local TLS listener on 18443 passed."
fi

echo "[5/5] Checking the Google PKCE login page..."
CHALLENGE="abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQ"
LOGIN="$(curl -fsS --max-time 10 --resolve "$HOST:18443:127.0.0.1" "$HTTPS_BASE/auth/v1/authorize?provider=google&redirect_to=myschedule%3A%2F%2Fauth-callback&code_challenge=$CHALLENGE&code_challenge_method=s256" || true)"
echo "$LOGIN" | grep -q "accounts.google.com/gsi/client" || fail "Google PKCE login page did not render."
echo "ok:true - native gateway, HTTPS, APK timetable endpoints and Google PKCE login page"
echo "Backup: $BACKUP"
echo "Gateway log: $LOGS/server.log"
trap - EXIT
