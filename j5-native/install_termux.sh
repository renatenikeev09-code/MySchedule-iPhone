#!/data/data/com.termux/files/usr/bin/bash
set -Eeuo pipefail
umask 077

# The gateway source is pinned to the reviewed commit; no GitHub login is needed.
RAW="https://raw.githubusercontent.com/renatenikeev09-code/MySchedule-iPhone/ba777d68d386e1ea7f80e49079f94322c4410077/j5-native"
HTTPS="$HOME/myschedule_https"
NATIVE="$HTTPS/native"
WEB="$NATIVE/web"
DATA="$NATIVE/data"
CONFIG="$HOME/DEREVNYA_MySchedule/DEREVNYA_MySchedule_Server/config.json"
BOOT_DIR="$HOME/.termux/boot"
BOOT_NATIVE="$BOOT_DIR/30-myschedule-native"
NGINX_CONF="$HTTPS/nginx.conf"
STAMP="$(date +%Y%m%d-%H%M%S)"
BACKUP="$HTTPS/backups/myschedule-native-$STAMP"
STAGE="$HOME/.myschedule-update-$STAMP"
PIDFILE="$NATIVE/native.pid"
LOG="$NATIVE/logs/server.log"
NEW_PID=""
BACKUP_READY=0
OLD_WEB="$NATIVE/web.old-$STAMP"

fail(){ printf '\nОШИБКА: %s\n' "$*" >&2; exit 1; }
say(){ printf '\n[%s] %s\n' "$1" "$2"; }

rollback(){
  rc=$?
  if [ "$rc" -ne 0 ] && [ "$BACKUP_READY" = "1" ]; then
    echo
    echo "ОШИБКА УСТАНОВКИ. ВОЗВРАЩАЮ ПРЕДЫДУЩИЕ ФАЙЛЫ..."
    if [ -n "$NEW_PID" ] && kill -0 "$NEW_PID" 2>/dev/null; then kill "$NEW_PID" 2>/dev/null || true; fi
    if [ -f "$BACKUP/server.py" ]; then cp -p "$BACKUP/server.py" "$NATIVE/server.py"; else rm -f "$NATIVE/server.py"; fi
    rm -rf "$WEB"
    if [ -d "$BACKUP/web" ]; then cp -a "$BACKUP/web" "$WEB"; fi
    if [ -f "$BACKUP/30-myschedule-native" ]; then cp -p "$BACKUP/30-myschedule-native" "$BOOT_NATIVE"; else rm -f "$BOOT_NATIVE"; fi
    nginx -t -c "$NGINX_CONF" >/dev/null 2>&1 && nginx -s reload -c "$NGINX_CONF" >/dev/null 2>&1 || true
    nohup python "$NATIVE/server.py" >> "$LOG" 2>&1 &
    echo $! > "$PIDFILE"
    echo "Предыдущие файлы восстановлены. SQLite и config.json не удалялись."
  fi
  rm -rf "$STAGE"
  exit "$rc"
}
trap rollback EXIT

[ -n "${PREFIX:-}" ] && [ -d "$PREFIX" ] || fail "Этот установщик предназначен для Termux."
command -v curl >/dev/null 2>&1 || fail "Не найден curl. Выполни: pkg install curl"
command -v python >/dev/null 2>&1 || fail "Не найден Python. Выполни: pkg install python"
command -v nginx >/dev/null 2>&1 || fail "Не найден Nginx."
[ -f "$CONFIG" ] || fail "Не найден существующий config.json: $CONFIG"
[ -f "$NGINX_CONF" ] || fail "Не найден ожидаемый Nginx config: $NGINX_CONF"

python - "$CONFIG" <<'PY'
import json,sys
d=json.load(open(sys.argv[1],encoding="utf-8"))
if not d.get("google_client_id"):
    raise SystemExit("В config.json отсутствует google_client_id. Конфиг не изменён.")
print("Google OAuth config найден; секретные значения не выводятся.")
PY

say 1 "Проверка Nginx upstream."
python - "$NGINX_CONF" <<'PY'
import pathlib,re,sys
s=pathlib.Path(sys.argv[1]).read_text("utf-8")
hits=re.findall(r'proxy_pass\s+http://127\.0\.0\.1:(\d+)\s*;',s)
if hits != ["8767"]:
    raise SystemExit("Ожидался ровно один proxy_pass на 127.0.0.1:8767; найдено: "+repr(hits)+". Ничего не менял.")
print("Nginx уже направляет HTTPS на J5 gateway :8767.")
PY

say 2 "Загрузка проверенной версии сервера и веб-файлов."
mkdir -p "$STAGE/web"
curl -fsSL --retry 3 "$RAW/server.py" -o "$STAGE/server.py"
for f in app.js index.html style.css sw.js icon.svg manifest.webmanifest native-login.css; do
  curl -fsSL --retry 3 "$RAW/web/$f" -o "$STAGE/web/$f"
done
python -m py_compile "$STAGE/server.py"
python -m json.tool "$STAGE/web/manifest.webmanifest" >/dev/null
if grep -RniE 'supabase|legacy_get|LEGACY_BASE|client_api_key' "$STAGE/web" "$STAGE/server.py"; then
  fail "В новых файлах обнаружена старая backend-зависимость."
fi

say 3 "Резервная копия файлов, настроек запуска и базы SQLite."
mkdir -p "$BACKUP" "$NATIVE" "$WEB" "$DATA" "$NATIVE/logs" "$BOOT_DIR"
[ ! -f "$NATIVE/server.py" ] || cp -p "$NATIVE/server.py" "$BACKUP/server.py"
[ ! -d "$WEB" ] || cp -a "$WEB" "$BACKUP/web"
[ ! -f "$BOOT_NATIVE" ] || cp -p "$BOOT_NATIVE" "$BACKUP/30-myschedule-native"
[ ! -f "$NGINX_CONF" ] || cp -p "$NGINX_CONF" "$BACKUP/nginx.conf"
[ ! -f "$CONFIG" ] || cp -p "$CONFIG" "$BACKUP/config.json"
if [ -f "$DATA/myschedule.sqlite3" ]; then
  python - "$DATA/myschedule.sqlite3" "$BACKUP/myschedule.sqlite3" <<'PY'
import sqlite3,sys
a=sqlite3.connect(sys.argv[1]); b=sqlite3.connect(sys.argv[2])
a.backup(b); b.close(); a.close()
print("SQLite backup completed.")
PY
fi
BACKUP_READY=1

say 4 "Обновление файлов без замены SQLite и config.json."
cp "$STAGE/server.py" "$NATIVE/server.py.new"
mv "$NATIVE/server.py.new" "$NATIVE/server.py"
if [ -d "$WEB" ]; then mv "$WEB" "$OLD_WEB"; fi
mkdir -p "$WEB"
cp -a "$STAGE/web/." "$WEB/"
python -m py_compile "$NATIVE/server.py"

say 5 "Настройка отдельного автозапуска Termux:Boot."
cat > "$BOOT_NATIVE" <<'BOOT'
#!/data/data/com.termux/files/usr/bin/bash
NATIVE="$HOME/myschedule_https/native"
PIDFILE="$NATIVE/native.pid"
mkdir -p "$NATIVE/logs"
if curl -fsS --max-time 2 http://127.0.0.1:8767/health >/dev/null 2>&1; then exit 0; fi
if [ -f "$PIDFILE" ]; then
  P="$(cat "$PIDFILE" 2>/dev/null || true)"
  [ -z "$P" ] || kill "$P" 2>/dev/null || true
fi
nohup python "$NATIVE/server.py" >> "$NATIVE/logs/server.log" 2>&1 &
echo $! > "$PIDFILE"
BOOT
chmod 700 "$BOOT_NATIVE"

say 6 "Перезапуск J5 gateway и локальная проверка."
if [ -f "$PIDFILE" ]; then
  OLD="$(cat "$PIDFILE" 2>/dev/null || true)"
  if [ -n "$OLD" ] && kill -0 "$OLD" 2>/dev/null; then kill "$OLD" 2>/dev/null || true; fi
fi
sleep 1
nohup python "$NATIVE/server.py" >> "$LOG" 2>&1 &
NEW_PID=$!
echo "$NEW_PID" > "$PIDFILE"
OK=""
for i in 1 2 3 4 5 6 7 8 9 10; do
  OK="$(curl -fsS --max-time 3 http://127.0.0.1:8767/health 2>/dev/null || true)"
  echo "$OK" | grep -q '"ok":true' && break
  sleep 1
done
echo "$OK" | grep -q '"ok":true' || { tail -n 50 "$LOG" || true; fail "Gateway не вернул ok:true."; }
CFG_RESULT="$(curl -fsS --max-time 5 http://127.0.0.1:8767/api/v2/config || true)"
echo "$CFG_RESULT" | grep -q '"ok":true' || fail "API config не вернул ok:true."
curl -fsS --max-time 5 http://127.0.0.1:8767/ >/dev/null || fail "Web UI не отдаётся."

say 7 "Проверка и перезагрузка Nginx."
nginx -t -c "$NGINX_CONF" || fail "Проверка Nginx не прошла."
nginx -s reload -c "$NGINX_CONF" || fail "Не удалось перезагрузить Nginx."
HTTPS_RESULT="$(curl -kfsS --max-time 10 --resolve myschedule-j5.duckdns.org:18443:127.0.0.1 https://myschedule-j5.duckdns.org:18443/health || true)"
echo "$HTTPS_RESULT" | grep -q '"ok":true' || fail "Локальный HTTPS через Nginx не вернул ok:true."

say 8 "Готово: локальный gateway и HTTPS отвечают."
printf '\nLOCAL: %s\nHTTPS: %s\n' "$OK" "$HTTPS_RESULT"
printf 'API CONFIG: %s\n' "$CFG_RESULT"
printf '\nРЕЗЕРВНАЯ КОПИЯ: %s\nЛОГ: %s\nАВТОЗАПУСК: %s\n' "$BACKUP" "$LOG" "$BOOT_NATIVE"
printf 'Внешняя проверка с другого интернета: https://myschedule-j5.duckdns.org:18445/health\n'
rm -rf "$OLD_WEB" "$STAGE"
BACKUP_READY=0
trap - EXIT
