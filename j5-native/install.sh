#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail

RAW="https://raw.githubusercontent.com/renatenikeev09-code/MySchedule-iPhone/j5-native-migration/j5-native"
HTTPS="$HOME/myschedule_https"
NATIVE="$HTTPS/native"
SERVER_DIR="$HOME/DEREVNYA_MySchedule/DEREVNYA_MySchedule_Server"
CONFIG="$SERVER_DIR/config.json"
BOOT="$HOME/.termux/boot/20-myschedule"
LOGS="$NATIVE/logs"
NGINX_CONF_PATH="$NATIVE/nginx_conf_path"
NGINX_BACKUP_PATH="$NATIVE/nginx_backup_path"

fail(){ echo "ERROR: $*" >&2; exit 1; }
rollback_nginx(){
  if [ -f "$NGINX_CONF_PATH" ] && [ -f "$NGINX_BACKUP_PATH" ]; then
    CONF="$(cat "$NGINX_CONF_PATH")"
    BACKUP="$(cat "$NGINX_BACKUP_PATH")"
    if [ -f "$CONF" ] && [ -f "$BACKUP" ]; then
      cp "$BACKUP" "$CONF"
      nginx -t >/dev/null 2>&1 && nginx -s reload >/dev/null 2>&1 || true
    fi
  fi
}
command -v curl >/dev/null 2>&1 || fail "curl is not installed."
command -v python >/dev/null 2>&1 || fail "python is not installed."
command -v nginx >/dev/null 2>&1 || fail "nginx is not installed."
[ -f "$CONFIG" ] || fail "J5 server config not found: $CONFIG"
[ -f "$BOOT" ] || fail "Existing Termux:Boot script not found: $BOOT"

mkdir -p "$NATIVE/web" "$LOGS"
echo "[1/6] Downloading native J5 gateway and PWA..."
curl -fsSL "$RAW/server.py" -o "$NATIVE/server.py"
for f in app.js index.html style.css sw.js icon.svg manifest.webmanifest; do
  curl -fsSL "$RAW/web/$f" -o "$NATIVE/web/$f"
done
python -m py_compile "$NATIVE/server.py"
python -m json.tool "$NATIVE/web/manifest.webmanifest" >/dev/null

echo "[2/6] Configuring Google sign-in."
CURRENT_ID="$(python -c 'import json,sys; print(json.load(open(sys.argv[1])).get("google_client_id",""))' "$CONFIG")"
if [ -n "$CURRENT_ID" ]; then
  echo "Google Client ID is already configured; leaving it unchanged."
else
  printf "Enter Google OAuth Web Client ID (public ...apps.googleusercontent.com): "
  read -r GOOGLE_ID
  [ -n "$GOOGLE_ID" ] || fail "Google Client ID is required for sign-in."
  case "$GOOGLE_ID" in
    *.apps.googleusercontent.com) ;;
    *) fail "This does not look like a Google Web Client ID." ;;
  esac
  CONFIG_PATH="$CONFIG" GOOGLE_ID="$GOOGLE_ID" python - <<'PY'
import json, os, pathlib, tempfile
p=pathlib.Path(os.environ["CONFIG_PATH"])
d=json.loads(p.read_text("utf-8"))
d["google_client_id"]=os.environ["GOOGLE_ID"].strip()
tmp=p.with_suffix(".json.tmp")
tmp.write_text(json.dumps(d,ensure_ascii=False,indent=2)+"\n","utf-8")
tmp.replace(p)
PY
fi

echo "[3/6] Locating the active Nginx upstream safely."
PREFIX="${PREFIX:-/data/data/com.termux/files/usr}"
PREFIX="$PREFIX" HTTPS="$HTTPS" python - <<'PY'
import os, pathlib, shutil, sys
roots=[pathlib.Path(os.environ["HTTPS"]), pathlib.Path(os.environ["PREFIX"])/"etc/nginx", pathlib.Path.home()/".config/nginx"]
needle="proxy_pass http://127.0.0.1:8766;"
hits=[]
for root in roots:
    if not root.exists(): continue
    for p in root.rglob("*.conf"):
        if ".bak" in p.name or ".pre-j5-native" in p.name: continue
        try: s=p.read_text("utf-8")
        except Exception: continue
        if needle in s: hits.extend([(p,s.count(needle))])
needle_new="proxy_pass http://127.0.0.1:8767;"
hits_old=[]; hits_new=[]
for root in roots:
    if not root.exists(): continue
    for p in root.rglob("*.conf"):
        if ".bak" in p.name or ".pre-j5-native" in p.name: continue
        try: s=p.read_text("utf-8")
        except Exception: continue
        if needle in s: hits_old.append((p,s.count(needle)))
        if needle_new in s: hits_new.append((p,s.count(needle_new)))
if len(hits_old)==1 and hits_old[0][1]==1 and not hits_new:
    p=hits_old[0][0]
    backup=p.with_name(p.name+".pre-j5-native.bak")
    if not backup.exists(): shutil.copy2(p,backup)
    p.write_text(p.read_text("utf-8").replace(needle,needle_new,1),"utf-8")
elif len(hits_new)==1 and hits_new[0][1]==1 and not hits_old:
    p=hits_new[0][0]
    backup=p.with_name(p.name+".pre-j5-native.bak")
    if not backup.exists(): print("Missing original Nginx backup.",file=sys.stderr); sys.exit(3)
else:
    print("Could not identify exactly one active Nginx upstream (8766 or 8767).",file=sys.stderr)
    print("8766 matches:",[(str(p),n) for p,n in hits_old],file=sys.stderr)
    print("8767 matches:",[(str(p),n) for p,n in hits_new],file=sys.stderr)
    sys.exit(2)
pathlib.Path(os.environ["HTTPS"],"native","nginx_conf_path").write_text(str(p),"utf-8")
pathlib.Path(os.environ["HTTPS"],"native","nginx_backup_path").write_text(str(backup),"utf-8")
print("Nginx config:",p)
print("Backup:",backup)
PY

trap rollback_nginx ERR

echo "[4/6] Adding the native gateway to the existing boot script."
if ! grep -q "BEGIN MYSCHEDULE J5 NATIVE" "$BOOT"; then
cat >> "$BOOT" <<'EOF'

# BEGIN MYSCHEDULE J5 NATIVE
NATIVE="$HOME/myschedule_https/native"
NATIVE_PID="$NATIVE/native.pid"
mkdir -p "$NATIVE/logs"
if [ -f "$NATIVE_PID" ] && kill -0 "$(cat "$NATIVE_PID")" 2>/dev/null; then
  :
else
  nohup python "$NATIVE/server.py" >> "$NATIVE/logs/server.log" 2>&1 &
  echo $! > "$NATIVE_PID"
fi
# END MYSCHEDULE J5 NATIVE
EOF
fi

echo "[5/6] Starting the gateway and validating Nginx."
if [ -f "$NATIVE/native.pid" ]; then
  OLD_PID="$(cat "$NATIVE/native.pid" 2>/dev/null || true)"
  if [ -n "$OLD_PID" ] && kill -0 "$OLD_PID" 2>/dev/null; then kill "$OLD_PID" 2>/dev/null || true; sleep 1; fi
fi
nohup python "$NATIVE/server.py" >> "$LOGS/server.log" 2>&1 &
echo $! > "$NATIVE/native.pid"
sleep 2
LOCAL="$(curl -fsS --max-time 5 http://127.0.0.1:8767/health || true)"
echo "$LOCAL" | grep -q '"ok":true' || { tail -n 40 "$LOGS/server.log"; fail "Native gateway did not return ok:true."; }
nginx -t
if pgrep -f 'nginx: master process' >/dev/null 2>&1; then
  nginx -s reload
else
  nginx
fi
sleep 1

echo "[6/6] Checking HTTPS through local Nginx."
HTTPS_RESULT="$(curl -fsS --max-time 10 --resolve myschedule-j5.duckdns.org:18443:127.0.0.1 https://myschedule-j5.duckdns.org:18443/health || true)"
echo "$HTTPS_RESULT" | grep -q '"ok":true' || fail "Local HTTPS check failed. Native service remains on :8767; inspect Nginx and logs."
APP_RESULT="$(curl -fsS --max-time 5 http://127.0.0.1:8767/api/v2/config)"
echo "$APP_RESULT" | grep -q '"ok":true' || fail "J5 app config endpoint failed."

echo "=== VERIFIED ==="
echo "$LOCAL"
echo "$HTTPS_RESULT"
echo "PWA: https://myschedule-j5.duckdns.org/"
echo "Gateway log: $LOGS/server.log"
trap - ERR
