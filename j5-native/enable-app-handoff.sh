#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail
ROOT="$HOME/myschedule_https"; NATIVE="$ROOT/native"; WEB="$NATIVE/web"; SERVER="$NATIVE/server.py"; BOOT="$HOME/.termux/boot/30-myschedule-native"
RAW="https://raw.githubusercontent.com/renatenikeev09-code/MySchedule-iPhone/fix/oauth-return-to-app"
STAMP="$(date +%Y%m%d-%H%M%S)"; BACKUP="$ROOT/backups/eye-motion-$STAMP"; TMP="$(mktemp -d)"
mkdir -p "$BACKUP" "$WEB"; cp -a "$WEB" "$BACKUP/web"; cp -p "$SERVER" "$BACKUP/server.py"
echo "[1/5] Downloading new interface."
for f in app.js index.html style.css sw.js manifest.webmanifest; do curl -fsSL "$RAW/j5-native/web/$f" -o "$TMP/$f"; done
curl -fsSL "$RAW/icon.svg" -o "$TMP/icon.svg"; cp "$TMP/"* "$WEB/"
echo "[2/5] Adding existing-session OAuth handoff."
python - "$SERVER" <<'PY'
from pathlib import Path
import sys
p=Path(sys.argv[1]); s=p.read_text()
marker='        if path == "/api/v2/auth/handoff":'
if '/api/v2/auth/handoff/create' not in s:
    block='''        if path == "/api/v2/auth/handoff/create":
            try:
                profile = self.require_profile()
                if not profile:
                    return
                now = int(time.time())
                ticket = secrets.token_urlsafe(32)
                with connect() as db:
                    db.execute("DELETE FROM oauth_handoffs WHERE expires_at < ?", (now,))
                    db.execute("INSERT INTO oauth_handoffs(ticket_hash,google_sub,expires_at,created_at) VALUES(?,?,?,?)",
                               (hashlib.sha256(ticket.encode()).hexdigest(), profile["google_sub"], now + 120, now))
                self.send_json(200, {"ok":True,"handoff_ticket":ticket})
            except Exception as e:
                self.send_json(400, {"ok":False,"error":str(e)})
            return
'''
    if marker not in s: raise SystemExit("PATCH_FAILED: handoff marker not found")
    p.write_text(s.replace(marker,block+marker,1))
print("HANDOFF_PATCH_OK")
PY
echo "[3/5] Checking server syntax."; python -m py_compile "$SERVER"
echo "[4/5] Restarting J5 gateway."
[ -x "$BOOT" ] || { echo "BOOT_SCRIPT_MISSING"; exit 1; }
pkill -f '[p]ython.*native/server.py' 2>/dev/null || true; sleep 1; "$BOOT"; sleep 2
echo "[5/5] Health check."; curl -fsS --connect-timeout 4 --max-time 8 http://127.0.0.1:8767/health; echo
echo "UPDATE_OK"; echo "Backup: $BACKUP"; rm -rf "$TMP"
