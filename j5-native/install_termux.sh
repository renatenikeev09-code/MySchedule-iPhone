#!/data/data/com.termux/files/usr/bin/bash
set -Eeuo pipefail
umask 077

ZIP="${1:-$HOME/storage/downloads/MySchedule-J5-Server-Update.zip}"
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

fail(){ printf '\nОШИБКА: %s\n' "$*" >&2; exit 1; }
say(){ printf '\n[%s] %s\n' "$1" "$2"; }

[ -n "${PREFIX:-}" ] && [ -d "$PREFIX" ] || fail "Этот установщик предназначен для Termux."
[ -f "$ZIP" ] || fail "Не найден архив: $ZIP. Сначала сохрани ZIP в Download."
command -v python >/dev/null 2>&1 || fail "Python не установлен. Выполни: pkg install python"
command -v curl >/dev/null 2>&1 || fail "curl не установлен. Выполни: pkg install curl"
command -v nginx >/dev/null 2>&1 || fail "Nginx не найден."
command -v unzip >/dev/null 2>&1 || fail "unzip не найден. Выполни: pkg install unzip"
[ -f "$CONFIG" ] || fail "Не найден существующий config.json: $CONFIG"
[ -f "$NGINX_CONF" ] || fail "Не найден ожидаемый Nginx config: $NGINX_CONF"

python - "$CONFIG" <<'PY'
import json,sys
d=json.load(open(sys.argv[1],encoding="utf-8"))
if not d.get("google_client_id"):
    raise SystemExit("В config.json отсутствует google_client_id. Существующий конфиг не изменён.")
print("Конфигурация Google OAuth найдена; секретные значения не выводятся.")
PY

say 1 "Проверка Nginx: он должен направлять HTTPS на локальный gateway :8767."
python - "$NGINX_CONF" <<'PY'
import pathlib,re,sys
p=pathlib.Path(sys.argv[1])
s=p.read_text("utf-8")
hits=re.findall(r'proxy_pass\s+http://127\.0\.0\.1:(\d+)\s*;',s)
if hits != ["8767"]:
    raise SystemExit("Ожидался ровно один proxy_pass на 127.0.0.1:8767; найдено: "+repr(hits)+". Nginx не изменён.")
print("Nginx upstream подтверждён: 127.0.0.1:8767")
PY

say 2 "Распаковка и проверка пакета."
mkdir -p "$STAGE"
unzip -t "$ZIP" >/dev/null || fail "ZIP повреждён."
unzip -q "$ZIP" -d "$STAGE"
PKG="$STAGE/package"
[ -s "$PKG/server.py" ] || fail "В архиве отсутствует server.py."
[ -s "$PKG/web/index.html" ] || fail "В архиве отсутствует web/index.html."
[ -s "$PKG/web/app.js" ] || fail "В архиве отсутствует web/app.js."
python -m py_compile "$PKG/server.py" || fail "Синтаксическая ошибка server.py."
python -m json.tool "$PKG/web/manifest.webmanifest" >/dev/null || fail "Некорректный web manifest."
if grep -RniE 'supabase|legacy_get|LEGACY_BASE|client_api_key' "$PKG/web" "$PKG/server.py"; then
  fail "В новом клиенте/сервере найдена старая backend-зависимость. Установка остановлена."
fi

say 3 "Резервная копия файлов, конфигурации запуска и SQLite."
mkdir -p "$BACKUP" "$NATIVE" "$WEB" "$DATA" "$NATIVE/logs" "$BOOT_DIR"
[ ! -f "$NATIVE/server.py" ] || cp -p "$NATIVE/server.py" "$BACKUP/server.py"
[ ! -d "$WEB" ] || cp -a "$WEB" "$BACKUP/web"
[ ! -f "$BOOT_NATIVE" ] || cp -p "$BOOT_NATIVE" "$BACKUP/30-myschedule-native"
[ ! -f "$NGINX_CONF" ] || cp -p "$NGINX_CONF" "$BACKUP/nginx.conf"
if [ -f "$DATA/myschedule.sqlite3" ]; then
  python - "$DATA/myschedule.sqlite3" "$BACKUP/myschedule.sqlite3" <<'PY'
import sqlite3,sys
src=sqlite3.connect(sys.argv[1]); dst=sqlite3.connect(sys.argv[2])
src.backup(dst); dst.close(); src.close()
print("SQLite backup completed.")
PY
fi
cp -p "$CONFIG" "$BACKUP/config.json"

say 4 "Установка backend и веб-интерфейса без замены базы и OAuth-конфига."
cp "$PKG/server.py" "$NATIVE/server.py.new"
mv "$NATIVE/server.py.new" "$NATIVE/server.py"
rm -rf "$WEB.new"
mkdir -p "$WEB.new"
cp -a "$PKG/web/." "$WEB.new/"
if [ -d "$WEB" ]; then mv "$WEB" "$WEB.old-$STAMP"; fi
mv "$WEB.new" "$WEB"
python -m py_compile "$NATIVE/server.py" || fail "Новая версия server.py не компилируется."

say 5 "Настройка отдельного автозапуска Termux:Boot."
cat > "$BOOT_NATIVE" <<'BOOT'
#!/data/data/com.termux/files/usr/bin/bash
NATIVE="$HOME/myschedule_https/native"
PIDFILE="$NATIVE/native.pid"
mkdir -p "$NATIVE/logs"
if curl -fsS --max-time 2 http://127.0.0.1:8767/health >/dev/null 2>&1; then
  exit 0
fi
if [ -f "$PIDFILE" ]; then
  P="$(cat "$PIDFILE" 2>/dev/null || true)"
  [ -z "$P" ] || kill "$P" 2>/dev/null || true
fi
nohup python "$NATIVE/server.py" >> "$NATIVE/logs/server.log" 2>&1 &
echo $! > "$PIDFILE"
BOOT
chmod 700 "$BOOT_NATIVE"

say 6 "Перезапуск J5 gateway."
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
echo "$OK" | grep -q '"ok":true' || { tail -n 50 "$LOG" || true; fail "Локальный gateway не вернул ok:true."; }
CFG_RESULT="$(curl -fsS --max-time 5 http://127.0.0.1:8767/api/v2/config || true)"
echo "$CFG_RESULT" | grep -q '"ok":true' || fail "API config не вернул ok:true."
echo "$CFG_RESULT" | grep -q '"google_client_id":"' || fail "Google Client ID не отдан API config."
curl -fsS --max-time 5 http://127.0.0.1:8767/ >/dev/null || fail "Веб-интерфейс не отдаётся."

say 7 "Проверка и перезагрузка Nginx."
nginx -t -c "$NGINX_CONF" || fail "Nginx config test failed; исходный конфиг сохранён."
nginx -s reload -c "$NGINX_CONF" || fail "Nginx reload failed."
HTTPS_RESULT="$(curl -kfsS --max-time 10 --resolve myschedule-j5.duckdns.org:18443:127.0.0.1 https://myschedule-j5.duckdns.org:18443/health || true)"
echo "$HTTPS_RESULT" | grep -q '"ok":true' || fail "Локальный HTTPS через Nginx не вернул ok:true."

say 8 "Итоговая проверка."
printf '\nLOCAL: %s\n' "$OK"
printf 'HTTPS: %s\n' "$HTTPS_RESULT"
printf 'API CONFIG: %s\n' "$CFG_RESULT"
printf '\nУСТАНОВКА СЕРВЕРНОЙ ЧАСТИ ЗАВЕРШЕНА.\n'
printf 'Резервная копия: %s\n' "$BACKUP"
printf 'Лог: %s\n' "$LOG"
printf 'Автозапуск: %s\n' "$BOOT_NATIVE"
printf 'Внешняя проверка с другого интернета: https://myschedule-j5.duckdns.org:18445/health\n'
rm -rf "$STAGE"
