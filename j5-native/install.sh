#!/data/data/com.termux/files/usr/bin/bash
set -Eeuo pipefail
umask 077

RAW="https://raw.githubusercontent.com/renatenikeev09-code/MySchedule-iPhone/native-apk-j5-compat/j5-native"
HTTPS="$HOME/myschedule_https"
NATIVE="$HTTPS/native"
SERVER_DIR="$HOME/DEREVNYA_MySchedule/DEREVNYA_MySchedule_Server"
CONFIG="$SERVER_DIR/config.json"
BOOT="$HOME/.termux/boot/20-myschedule"
LOGS="$NATIVE/logs"
STAMP="$(date +%Y%m%d-%H%M%S)"
CONFIG_BACKUP=""
BOOT_BACKUP=""
NGINX_CONF=""
NGINX_BACKUP=""
NEW_PID=""

fail(){ echo "ERROR: $*" >&2; exit 1; }

rollback(){
  rc=$?
  if [ "$rc" -ne 0 ]; then
    echo "Installation failed. Restoring previous configuration..."
    if [ -n "$NEW_PID" ] && kill -0 "$NEW_PID" 2>/dev/null; then kill "$NEW_PID" 2>/dev/null || true; fi
    if [ -n "$NGINX_CONF" ] && [ -n "$NGINX_BACKUP" ] && [ -f "$NGINX_BACKUP" ]; then
      cp "$NGINX_BACKUP" "$NGINX_CONF"
    fi
    if [ -n "$BOOT_BACKUP" ] && [ -f "$BOOT_BACKUP" ]; then cp "$BOOT_BACKUP" "$BOOT"; fi
    if [ -n "$CONFIG_BACKUP" ] && [ -f "$CONFIG_BACKUP" ]; then cp "$CONFIG_BACKUP" "$CONFIG"; fi
    if [ -n "$NGINX_CONF" ] && [ -f "$NGINX_CONF" ]; then nginx -t -c "$NGINX_CONF" >/dev/null 2>&1 && nginx -s reload -c "$NGINX_CONF" >/dev/null 2>&1 || true; fi
    echo "Rollback attempted. Existing :8766 schedule server was not changed."
  fi
  exit "$rc"
}
trap rollback EXIT

command -v curl >/dev/null 2>&1 || fail "curl is not installed."
command -v python >/dev/null 2>&1 || fail "Python is not installed."
command -v nginx >/dev/null 2>&1 || fail "Nginx is not installed."
[ -f "$CONFIG" ] || fail "Existing J5 server config not found: $CONFIG"
[ -f "$BOOT" ] || fail "Existing Termux:Boot startup script not found: $BOOT"
[ -d "$SERVER_DIR" ] || fail "Existing schedule server directory not found."
python - "$CONFIG" <<'PYCFG'
import json,sys
c=json.load(open(sys.argv[1],encoding="utf-8"))
if not c.get("client_api_key"): raise SystemExit("ERROR: client_api_key is missing in the existing server config.")
if not c.get("admin_token"): raise SystemExit("ERROR: admin_token is missing in the existing server config.")
PYCFG
curl -fsS --max-time 4 http://127.0.0.1:8766/health >/dev/null || fail "Existing schedule API on 127.0.0.1:8766 is not responding. Start the old server first."
python - "$CONFIG" <<'PYCHECK'
import json,sys,urllib.parse,urllib.request
cfg=json.load(open(sys.argv[1],encoding="utf-8"))
base="http://127.0.0.1:8766/rest/v1/"
headers={"apikey":cfg["client_api_key"],"Authorization":"Bearer "+cfg["client_api_key"],"Accept":"application/json"}
def read(table,params):
    url=base+table+"?"+urllib.parse.urlencode(params)
    req=urllib.request.Request(url,headers=headers)
    with urllib.request.urlopen(req,timeout=8) as res:
        return json.loads(res.read().decode("utf-8"))
rows=read("school_schedule_current",{"select":"schedule_data,schedule_switch_time,updated_at","id":"eq.1"})
if not isinstance(rows,list) or not rows or not isinstance(rows[0].get("schedule_data"),dict):
    raise SystemExit("ERROR: J5 local current-schedule REST endpoint returned no usable schedule.")
current=rows[0]
payload_date=current["schedule_data"].get("date","unknown")
print("J5 current schedule API: ok; payload date:",payload_date,"updated_at:",current.get("updated_at","unknown"))
archive=read("school_schedule_archive",{"select":"schedule_date,class_name,lessons","schedule_date":"eq."+str(payload_date)})
if not isinstance(archive,list):
    raise SystemExit("ERROR: J5 archive endpoint returned an unexpected response.")
print("J5 archive API: ok; rows for payload date:",len(archive))
PYCHECK

mkdir -p "$NATIVE/web" "$LOGS"
echo "[1/8] Downloading and validating the J5 gateway and PWA..."
STAGE="$NATIVE/stage-$STAMP"
mkdir -p "$STAGE/web"
curl -fsSL "$RAW/server.py" -o "$STAGE/server.py"
curl -fsSL "$RAW/native_compat.py" -o "$STAGE/native_compat.py"
curl -fsSL "$RAW/migrate_archive.py" -o "$STAGE/migrate_archive.py"
for f in app.js index.html style.css sw.js icon.svg manifest.webmanifest; do
  curl -fsSL "$RAW/web/$f" -o "$STAGE/web/$f"
done
python -m py_compile "$STAGE/server.py" "$STAGE/native_compat.py" "$STAGE/migrate_archive.py"
python -m json.tool "$STAGE/web/manifest.webmanifest" >/dev/null
if grep -Rni supabase "$STAGE/web"; then fail "Supabase reference found in the new PWA."; fi

echo "[2/8] Checking Google sign-in configuration..."
CURRENT_ID="$(python -c 'import json,sys; print(json.load(open(sys.argv[1])).get("google_client_id",""))' "$CONFIG")"
if [ -n "$CURRENT_ID" ]; then
  echo "Google Client ID already exists. It will be preserved."
else
  printf "Enter the public Google OAuth Web Client ID (ends in .apps.googleusercontent.com): "
  read -r GOOGLE_ID
  case "$GOOGLE_ID" in
    *.apps.googleusercontent.com) ;;
    *) fail "Invalid Google Web Client ID format. Nothing was changed." ;;
  esac
  CONFIG_BACKUP="$CONFIG.pre-j5-native-$STAMP"
  cp -p "$CONFIG" "$CONFIG_BACKUP"
  CONFIG_PATH="$CONFIG" GOOGLE_ID="$GOOGLE_ID" python - <<'PY'
import json, os, pathlib
p=pathlib.Path(os.environ["CONFIG_PATH"])
d=json.loads(p.read_text("utf-8"))
d["google_client_id"]=os.environ["GOOGLE_ID"].strip()
tmp=p.with_name(p.name+".tmp")
tmp.write_text(json.dumps(d,ensure_ascii=False,indent=2)+"\n","utf-8")
tmp.replace(p)
PY
fi

echo "[3/8] Backing up startup configuration..."
BOOT_BACKUP="$BOOT.pre-j5-native-$STAMP"
cp -p "$BOOT" "$BOOT_BACKUP"

echo "[4/8] Finding exactly one Nginx upstream and preserving its original file..."
PREFIX="${PREFIX:-/data/data/com.termux/files/usr}"
PREFIX="$PREFIX" HTTPS="$HTTPS" NATIVE="$NATIVE" STAMP="$STAMP" python - <<'PY'
import os, pathlib, shutil, sys
roots=[pathlib.Path(os.environ["HTTPS"]), pathlib.Path(os.environ["PREFIX"])/"etc/nginx", pathlib.Path.home()/".config/nginx"]
old="proxy_pass http://127.0.0.1:8766;"
new="proxy_pass http://127.0.0.1:8767;"
old_hits=[]; new_hits=[]
for root in roots:
    if not root.exists(): continue
    for p in root.rglob("*.conf"):
        if any(x in p.name for x in (".bak",".pre-j5-native","stage-")): continue
        try: s=p.read_text("utf-8")
        except Exception: continue
        if old in s: old_hits.append((p,s.count(old)))
        if new in s: new_hits.append((p,s.count(new)))
if len(old_hits)==1 and old_hits[0][1]==1 and not new_hits:
    p=old_hits[0][0]
    backup=p.with_name(p.name+".pre-j5-native-"+os.environ["STAMP"]+".bak")
    shutil.copy2(p,backup)
    p.write_text(p.read_text("utf-8").replace(old,new,1),"utf-8")
elif len(new_hits)==1 and new_hits[0][1]==1 and not old_hits:
    p=new_hits[0][0]
    backups=sorted(p.parent.glob(p.name+".pre-j5-native-*.bak"))
    if not backups:
        print("Nginx already points to :8767 but its original backup is missing.",file=sys.stderr); sys.exit(3)
    backup=backups[-1]
else:
    print("Could not safely identify exactly one Nginx proxy_pass line.",file=sys.stderr)
    print("8766 matches:",[(str(p),n) for p,n in old_hits],file=sys.stderr)
    print("8767 matches:",[(str(p),n) for p,n in new_hits],file=sys.stderr)
    sys.exit(2)
base=pathlib.Path(os.environ["NATIVE"])
(base/"nginx_conf_path").write_text(str(p),"utf-8")
(base/"nginx_backup_path").write_text(str(backup),"utf-8")
print("Nginx config:",p)
print("Backup:",backup)
PY
NGINX_CONF="$(cat "$NATIVE/nginx_conf_path")"
NGINX_BACKUP="$(cat "$NATIVE/nginx_backup_path")"

echo "[5/8] Installing the gateway files and adding the startup hook..."
cp "$STAGE/server.py" "$NATIVE/server.py"
cp "$STAGE/native_compat.py" "$NATIVE/native_compat.py"
cp "$STAGE/migrate_archive.py" "$NATIVE/migrate_archive.py"
cp "$STAGE/web/"* "$NATIVE/web/"
mkdir -p "$NATIVE/data"
echo "[6/8] Importing the 17-row historical timetable archive snapshot into local SQLite..."
MIGRATION_RESULT="$(python "$NATIVE/migrate_archive.py" "$NATIVE/data/myschedule.sqlite3")"
echo "$MIGRATION_RESULT" | grep -q '"ok": true' || fail "Local archive import did not return ok:true."
echo "$MIGRATION_RESULT"
rm -f "$NATIVE/migrate_archive.py"
rm -rf "$STAGE"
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

echo "[7/8] Starting gateway and validating local endpoints..."
if [ -f "$NATIVE/native.pid" ]; then
  OLD_PID="$(cat "$NATIVE/native.pid" 2>/dev/null || true)"
  if [ -n "$OLD_PID" ] && kill -0 "$OLD_PID" 2>/dev/null; then kill "$OLD_PID" 2>/dev/null || true; sleep 1; fi
fi
nohup python "$NATIVE/server.py" >> "$LOGS/server.log" 2>&1 &
NEW_PID=$!
echo "$NEW_PID" > "$NATIVE/native.pid"
sleep 2
LOCAL="$(curl -fsS --max-time 5 http://127.0.0.1:8767/health || true)"
echo "$LOCAL" | grep -q '"ok":true' || { tail -n 40 "$LOGS/server.log"; fail "Gateway health did not return ok:true."; }
APP="$(curl -fsS --max-time 5 http://127.0.0.1:8767/api/v2/config || true)"
echo "$APP" | grep -q '"ok":true' || fail "Gateway config endpoint failed."
curl -fsS --max-time 5 http://127.0.0.1:8767/ >/dev/null || fail "PWA static page is not being served."
nginx -t -c "$NGINX_CONF"
nginx -s reload -c "$NGINX_CONF"

echo "[8/8] Checking HTTPS through local Nginx..."
HTTPS_RESULT="$(curl -fsS --max-time 10 --resolve myschedule-j5.duckdns.org:18443:127.0.0.1 https://myschedule-j5.duckdns.org:18443/health || true)"
echo "$HTTPS_RESULT" | grep -q '"service":"DEREVNYA MySchedule J5"' || fail "HTTPS did not reach the new J5 gateway. The rollback will restore Nginx and startup config."
HTTPS_CONFIG="$(curl -fsS --max-time 10 --resolve myschedule-j5.duckdns.org:18443:127.0.0.1 https://myschedule-j5.duckdns.org:18443/api/v2/config || true)"
echo "$HTTPS_CONFIG" | grep -q '"ok":true' || fail "The HTTPS v2 config endpoint did not reach the new gateway."

echo "=== INSTALLATION CHECKS PASSED ==="
echo "$LOCAL"
echo "$HTTPS_RESULT"
echo "$HTTPS_CONFIG" | python -c 'import json,sys; d=json.load(sys.stdin); print("HTTPS gateway config: ok:true; Google Client ID:", "configured" if d.get("google_client_id") else "missing")'
echo "PWA: https://myschedule-j5.duckdns.org/"
echo "Gateway log: $LOGS/server.log"
echo "Backup files: $BOOT_BACKUP"
[ -z "$CONFIG_BACKUP" ] || echo "$CONFIG_BACKUP"
trap - EXIT
