#!/usr/bin/env python3
"""Native MySchedule gateway for J5. Python stdlib only; preserves the legacy API on :8766."""
from __future__ import annotations
import hashlib, hmac, json, os, secrets, sqlite3, time, urllib.parse, urllib.request, urllib.error
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from http.cookies import SimpleCookie
from datetime import datetime, timezone

ROOT = Path(__file__).resolve().parent
DATA = Path(os.environ.get("MYSCHEDULE_DATA_DIR", str(ROOT / "data")))
DATA.mkdir(parents=True, exist_ok=True)
DB = DATA / "myschedule.sqlite3"
CONFIG_FILE = Path(os.environ.get("MYSCHEDULE_CONFIG", str(Path.home() / "DEREVNYA_MySchedule/DEREVNYA_MySchedule_Server/config.json")))
PORT = int(os.environ.get("MYSCHEDULE_NATIVE_PORT", "8767"))
SESSION_SECONDS = 7 * 24 * 60 * 60

def load_config():
    try:
        data = json.loads(CONFIG_FILE.read_text("utf-8"))
    except Exception:
        data = {}
    return {
        "google_client_id": os.environ.get("MYSCHEDULE_GOOGLE_CLIENT_ID", data.get("google_client_id", "")),
        "admin_token": os.environ.get("MYSCHEDULE_ADMIN_TOKEN", data.get("admin_token", "")),
    }
CFG = load_config()

def connect():
    db = sqlite3.connect(DB, timeout=15)
    db.row_factory = sqlite3.Row
    return db

def init_db():
    with connect() as db:
        db.executescript("""
        PRAGMA journal_mode=WAL;
        CREATE TABLE IF NOT EXISTS profiles (
          google_sub TEXT PRIMARY KEY, email TEXT NOT NULL UNIQUE,
          display_name TEXT NOT NULL DEFAULT '', role TEXT NOT NULL DEFAULT 'student',
          account_status TEXT NOT NULL DEFAULT 'active', class_name TEXT NOT NULL DEFAULT '6-3',
          teacher_subject TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL,
          updated_at INTEGER NOT NULL,
          CHECK(role IN ('student','teacher')),
          CHECK(account_status IN ('active','pending','rejected'))
        );
        CREATE TABLE IF NOT EXISTS sessions (
          token_hash TEXT PRIMARY KEY, google_sub TEXT NOT NULL,
          expires_at INTEGER NOT NULL, created_at INTEGER NOT NULL,
          FOREIGN KEY(google_sub) REFERENCES profiles(google_sub) ON DELETE CASCADE
        );
        CREATE INDEX IF NOT EXISTS sessions_expiry ON sessions(expires_at);
        CREATE TABLE IF NOT EXISTS oauth_handoffs (
          ticket_hash TEXT PRIMARY KEY, google_sub TEXT NOT NULL,
          expires_at INTEGER NOT NULL, created_at INTEGER NOT NULL,
          FOREIGN KEY(google_sub) REFERENCES profiles(google_sub) ON DELETE CASCADE
        );
        CREATE INDEX IF NOT EXISTS oauth_handoffs_expiry ON oauth_handoffs(expires_at);
        CREATE TABLE IF NOT EXISTS schedule_archive (
          schedule_date TEXT NOT NULL, class_name TEXT NOT NULL,
          lessons_json TEXT NOT NULL,
          source TEXT NOT NULL DEFAULT 'j5',
          imported_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
          PRIMARY KEY(schedule_date,class_name)
        );
        CREATE TABLE IF NOT EXISTS schedule_current (
          id INTEGER PRIMARY KEY CHECK(id=1),
          schedule_data_json TEXT NOT NULL,
          schedule_switch_time TEXT NOT NULL DEFAULT '14:15',
          updated_at TEXT NOT NULL
        );
        """)

def json_bytes(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":")).encode("utf-8")

BELL_TIMES = [
    ("08:15","08:55"), ("09:00","09:40"), ("09:55","10:35"),
    ("10:50","11:30"), ("11:45","12:25"), ("12:40","13:20"),
    ("13:35","14:15"), ("14:20","15:00"),
]
CLASSES = ("3","4","5-1","5-2","6-1","6-2","6-3","7-1","7-2","8-1","8-2","9-1","9-2","10-1","10-2","11-1","11-2")

def bell_schedule():
    return [{"number":i+1,"subject":"Урок","start":start,"end":end,"room":""}
            for i,(start,end) in enumerate(BELL_TIMES)]

def init_local_schedule():
    now = datetime.now(timezone.utc).isoformat()
    data = {"classes": {cls: {"lessons": bell_schedule()} for cls in CLASSES}}
    with connect() as db:
        db.execute("""INSERT OR IGNORE INTO schedule_current
                      (id,schedule_data_json,schedule_switch_time,updated_at)
                      VALUES(1,?,'14:15',?)""", (json_bytes(data).decode("utf-8"), now))

def archive_rows(date, class_name=None):
    with connect() as db:
        if class_name:
            rows = db.execute("SELECT schedule_date,class_name,lessons_json FROM schedule_archive WHERE schedule_date=? AND class_name=?",
                              (date,class_name)).fetchall()
        else:
            rows = db.execute("SELECT schedule_date,class_name,lessons_json FROM schedule_archive WHERE schedule_date=? ORDER BY class_name",
                              (date,)).fetchall()
    result = []
    for row in rows:
        try: lessons = json.loads(row["lessons_json"])
        except Exception: lessons = []
        result.append({"schedule_date":row["schedule_date"],"class_name":row["class_name"],"lessons":lessons})
    return result

def verify_google_id_token(token):
    if not CFG["google_client_id"]:
        raise ValueError("Google OAuth client ID is not configured on J5.")
    url = "https://oauth2.googleapis.com/tokeninfo?" + urllib.parse.urlencode({"id_token": token})
    req = urllib.request.Request(url, headers={"Accept": "application/json"})
    with urllib.request.urlopen(req, timeout=12) as res:
        claims = json.loads(res.read().decode("utf-8"))
    if claims.get("aud") != CFG["google_client_id"]:
        raise ValueError("Google token audience mismatch.")
    if claims.get("iss") not in ("accounts.google.com", "https://accounts.google.com"):
        raise ValueError("Invalid Google token issuer.")
    if claims.get("email_verified") not in (True, "true"):
        raise ValueError("Google email is not verified.")
    if int(claims.get("exp", "0")) <= int(time.time()):
        raise ValueError("Google token has expired.")
    if not claims.get("sub") or not claims.get("email"):
        raise ValueError("Google token is missing account identity.")
    return claims

def profile_dict(row):
    return {k: row[k] for k in ("email","display_name","role","account_status","class_name","teacher_subject")}

def issue_session(sub):
    token = secrets.token_urlsafe(36)
    now = int(time.time())
    with connect() as db:
        db.execute("DELETE FROM sessions WHERE expires_at < ?", (now,))
        db.execute("INSERT INTO sessions(token_hash,google_sub,expires_at,created_at) VALUES(?,?,?,?)",
                   (hashlib.sha256(token.encode()).hexdigest(), sub, now + SESSION_SECONDS, now))
    return token

def get_profile(token):
    if not token:
        return None
    h = hashlib.sha256(token.encode()).hexdigest()
    with connect() as db:
        row = db.execute("""SELECT p.* FROM sessions s JOIN profiles p ON p.google_sub=s.google_sub
                            WHERE s.token_hash=? AND s.expires_at>?""", (h, int(time.time()))).fetchone()
    return row

class Handler(BaseHTTPRequestHandler):
    server_version = "MyScheduleJ5/2"
    def log_message(self, fmt, *args):
        # Avoid logging authorization headers, tokens, or request bodies.
        print("%s - %s" % (self.address_string(), fmt % args))

    def send_json(self, status, value, extra_headers=None):
        body = json_bytes(value)
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        for key, value in (extra_headers or {}).items(): self.send_header(key, value)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def body_json(self):
        size = int(self.headers.get("Content-Length", "0"))
        if size < 1 or size > 65536:
            raise ValueError("Invalid request body size.")
        return json.loads(self.rfile.read(size).decode("utf-8"))

    def bearer(self):
        value = self.headers.get("Authorization", "")
        return value[7:] if value.startswith("Bearer ") else ""

    def session_token(self):
        if self.bearer(): return self.bearer()
        cookie = SimpleCookie()
        try: cookie.load(self.headers.get("Cookie", ""))
        except Exception: return ""
        return cookie["ms_session"].value if "ms_session" in cookie else ""

    def require_profile(self):
        row = get_profile(self.session_token())
        if not row:
            self.send_json(401, {"ok":False,"error":"unauthorized"})
            return None
        if row["account_status"] != "active":
            self.send_json(403, {"ok":False,"error":"account_" + row["account_status"]})
            return None
        return row

    def do_GET(self):
        parsed = urllib.parse.urlsplit(self.path)
        path, q = parsed.path, urllib.parse.parse_qs(parsed.query)
        if path == "/health":
            self.send_json(200, {"ok":True,"service":"DEREVNYA MySchedule J5","time":datetime.now(timezone.utc).isoformat()})
            return
        if path == "/api/v2/config":
            self.send_json(200, {"ok":True,"google_client_id":CFG["google_client_id"]})
            return
        if path == "/api/v2/me":
            row = self.require_profile()
            if row: self.send_json(200, {"ok":True,"profile":profile_dict(row)})
            return
        if path == "/api/v2/public/schedule/current":
            try:
                cls = (q.get("class_name") or ["6-3"])[0]
                if cls not in CLASSES:
                    self.send_json(400, {"ok":False,"error":"invalid_class"}); return
                date = (q.get("date") or [datetime.now().date().isoformat()])[0]
                datetime.strptime(date, "%Y-%m-%d")
                with connect() as db:
                    saved = db.execute("SELECT schedule_data_json,schedule_switch_time,updated_at FROM schedule_current WHERE id=1").fetchone()
                current = None
                if saved:
                    current = {"schedule_data":json.loads(saved["schedule_data_json"]),
                               "schedule_switch_time":saved["schedule_switch_time"],
                               "updated_at":saved["updated_at"]}
                archive = archive_rows(date, cls)
                self.send_json(200, {"ok":True,"class_name":cls,"current":current,
                                     "archive":archive[0] if archive else None})
            except ValueError:
                self.send_json(400, {"ok":False,"error":"invalid_date"})
            except Exception as e:
                self.send_json(500, {"ok":False,"error":str(e)})
            return
        if path == "/api/v2/public/schedule/archive":
            try:
                cls = (q.get("class_name") or ["6-3"])[0]
                if cls not in CLASSES:
                    self.send_json(400, {"ok":False,"error":"invalid_class"}); return
                date = (q.get("date") or [""])[0]
                if not date: raise ValueError("date is required")
                datetime.strptime(date, "%Y-%m-%d")
                self.send_json(200, {"ok":True,"items":archive_rows(date, cls)})
            except ValueError:
                self.send_json(400, {"ok":False,"error":"invalid_date"})
            except Exception as e:
                self.send_json(500, {"ok":False,"error":str(e)})
            return
        if path.startswith("/api/v2/"):
            row = self.require_profile()
            if not row: return
            try:
                if path == "/api/v2/schedule/current":
                    cls = (q.get("class_name") or [row["class_name"]])[0]
                    if row["role"] == "student": cls = row["class_name"]
                    with connect() as db:
                        saved = db.execute("SELECT schedule_data_json,schedule_switch_time,updated_at FROM schedule_current WHERE id=1").fetchone()
                    current = None
                    if saved:
                        current = {"schedule_data":json.loads(saved["schedule_data_json"]),
                                   "schedule_switch_time":saved["schedule_switch_time"],
                                   "updated_at":saved["updated_at"]}
                    archive = archive_rows((q.get("date") or [datetime.now().date().isoformat()])[0], cls)
                    self.send_json(200, {"ok":True,"class_name":cls,"current":current,
                                         "archive":archive[0] if archive else None})
                    return
                if path == "/api/v2/schedule/archive":
                    cls = (q.get("class_name") or [row["class_name"]])[0]
                    if row["role"] == "student": cls = row["class_name"]
                    date = (q.get("date") or [""])[0]
                    if not date: raise ValueError("date is required")
                    data = archive_rows(date, cls)
                    self.send_json(200, {"ok":True,"items":data})
                    return
                if path == "/api/v2/teacher/archive":
                    if row["role"] != "teacher":
                        self.send_json(403, {"ok":False,"error":"teacher_only"}); return
                    date = (q.get("date") or [""])[0]
                    if not date: raise ValueError("date is required")
                    data = archive_rows(date)
                    self.send_json(200, {"ok":True,"items":data})
                    return
                self.send_json(404, {"ok":False,"error":"not_found"})
            except Exception as e:
                self.send_json(500, {"ok":False,"error":str(e)})
            return
        # Legacy API credentials stay server-side. Never expose the old REST/API
        # proxy as a public passthrough from the internet-facing gateway.
        if path.startswith("/api/v1/") or path.startswith("/rest/v1/"):
            self.send_json(404, {"ok":False,"error":"not_found"})
            return
        self.serve_static(path)

    def do_POST(self):
        path = urllib.parse.urlsplit(self.path).path
        if path == "/api/v2/auth/google":
            try:
                payload = self.body_json()
                claims = verify_google_id_token(str(payload.get("credential", "")))
                now = int(time.time())
                sub, email = claims["sub"], claims["email"].lower()
                name = claims.get("name") or claims.get("given_name") or email.split("@")[0]
                with connect() as db:
                    row = db.execute("SELECT * FROM profiles WHERE google_sub=? OR email=?", (sub,email)).fetchone()
                    if row is None:
                        db.execute("""INSERT INTO profiles(google_sub,email,display_name,role,account_status,class_name,created_at,updated_at)
                                      VALUES(?,?,?,'student','active','6-3',?,?)""", (sub,email,name,now,now))
                        row = db.execute("SELECT * FROM profiles WHERE google_sub=?", (sub,)).fetchone()
                    elif row["google_sub"] != sub:
                        raise ValueError("This email is already linked to a different Google identity.")
                    else:
                        db.execute("UPDATE profiles SET email=?,display_name=?,updated_at=? WHERE google_sub=?",
                                   (email,name,now,sub))
                        row = db.execute("SELECT * FROM profiles WHERE google_sub=?", (sub,)).fetchone()
                if row["account_status"] != "active":
                    self.send_json(403, {"ok":False,"error":"account_"+row["account_status"]}); return
                token = issue_session(sub)
                cookie = "ms_session=%s; Path=/; Max-Age=%s; HttpOnly; Secure; SameSite=Lax" % (token, SESSION_SECONDS)
                response = {"ok":True,"profile":profile_dict(row)}
                if payload.get("handoff") is True:
                    ticket = secrets.token_urlsafe(32)
                    now = int(time.time())
                    with connect() as db:
                        db.execute("DELETE FROM oauth_handoffs WHERE expires_at < ?", (now,))
                        db.execute("INSERT INTO oauth_handoffs(ticket_hash,google_sub,expires_at,created_at) VALUES(?,?,?,?)",
                                   (hashlib.sha256(ticket.encode()).hexdigest(), sub, now + 120, now))
                    response["handoff_ticket"] = ticket
                self.send_json(200, response, {"Set-Cookie":cookie})
            except urllib.error.HTTPError as e:
                self.send_json(401, {"ok":False,"error":"google_token_rejected"})
            except Exception as e:
                self.send_json(400, {"ok":False,"error":str(e)})
            return
        if path == "/api/v2/auth/handoff/create":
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
        if path == "/api/v2/auth/handoff":
            try:
                payload = self.body_json()
                ticket = str(payload.get("ticket", ""))
                if not ticket or len(ticket) > 256:
                    raise ValueError("Invalid app handoff ticket.")
                digest = hashlib.sha256(ticket.encode()).hexdigest()
                now = int(time.time())
                with connect() as db:
                    row = db.execute("SELECT google_sub FROM oauth_handoffs WHERE ticket_hash=? AND expires_at>?",
                                     (digest, now)).fetchone()
                    if not row:
                        self.send_json(401, {"ok":False,"error":"handoff_expired_or_used"})
                        return
                    deleted = db.execute("DELETE FROM oauth_handoffs WHERE ticket_hash=? AND expires_at>?",
                                         (digest, now)).rowcount
                    if deleted != 1:
                        self.send_json(401, {"ok":False,"error":"handoff_expired_or_used"})
                        return
                    profile = db.execute("SELECT * FROM profiles WHERE google_sub=?", (row["google_sub"],)).fetchone()
                if not profile or profile["account_status"] != "active":
                    self.send_json(403, {"ok":False,"error":"account_not_active"})
                    return
                token = issue_session(row["google_sub"])
                cookie = "ms_session=%s; Path=/; Max-Age=%s; HttpOnly; Secure; SameSite=Lax" % (token, SESSION_SECONDS)
                self.send_json(200, {"ok":True,"profile":profile_dict(profile)},
                               {"Set-Cookie":cookie})
            except Exception as e:
                self.send_json(400, {"ok":False,"error":str(e)})
            return
        if path == "/api/v2/auth/logout":
            token = self.session_token()
            if token:
                with connect() as db:
                    db.execute("DELETE FROM sessions WHERE token_hash=?", (hashlib.sha256(token.encode()).hexdigest(),))
            self.send_json(200, {"ok":True}, {"Set-Cookie":"ms_session=; Path=/; Max-Age=0; HttpOnly; Secure; SameSite=Lax"})
            return
        if path == "/api/v2/admin/profile":
            supplied = self.headers.get("X-Admin-Token", "")
            if not CFG["admin_token"] or not hmac.compare_digest(supplied, CFG["admin_token"]):
                self.send_json(401, {"ok":False,"error":"admin_unauthorized"}); return
            try:
                payload = self.body_json()
                email = str(payload.get("email", "")).strip().lower()
                role = str(payload.get("role", "student"))
                status = str(payload.get("account_status", "active"))
                class_name = str(payload.get("class_name", "6-3"))
                subject = str(payload.get("teacher_subject", ""))
                if not email or role not in ("student","teacher") or status not in ("active","pending","rejected"):
                    raise ValueError("Invalid profile fields.")
                if class_name not in ("3","4","5-1","5-2","6-1","6-2","6-3","7-1","7-2","8-1","8-2","9-1","9-2","10-1","10-2","11-1","11-2"):
                    raise ValueError("Invalid class_name.")
                with connect() as db:
                    cur = db.execute("UPDATE profiles SET role=?,account_status=?,class_name=?,teacher_subject=?,updated_at=? WHERE email=?",
                                     (role,status,class_name,subject,int(time.time()),email))
                    if cur.rowcount != 1: raise ValueError("Profile not found; sign in with Google once first.")
                self.send_json(200, {"ok":True,"updated":True})
            except Exception as e:
                self.send_json(400, {"ok":False,"error":str(e)})
            return
        # No public passthrough to the legacy API.
        self.send_json(404, {"ok":False,"error":"not_found"})

    def serve_static(self, url_path):
        clean = urllib.parse.unquote(url_path).lstrip("/")
        if not clean: clean = "index.html"
        if ".." in Path(clean).parts: self.send_json(400,{"ok":False,"error":"bad_path"}); return
        file = (ROOT / "web" / clean).resolve()
        webroot = (ROOT / "web").resolve()
        if webroot not in file.parents and file != webroot:
            self.send_json(403,{"ok":False,"error":"forbidden"}); return
        if not file.is_file():
            file = webroot / "index.html"
        if not file.is_file(): self.send_json(404,{"ok":False,"error":"not_found"}); return
        mime = "text/html; charset=utf-8" if file.suffix == ".html" else {
            ".js":"text/javascript; charset=utf-8",".css":"text/css; charset=utf-8",
            ".svg":"image/svg+xml",".webmanifest":"application/manifest+json"
        }.get(file.suffix,"application/octet-stream")
        data=file.read_bytes()
        self.send_response(200); self.send_header("Content-Type",mime)
        self.send_header("X-Content-Type-Options","nosniff")
        self.send_header("Content-Length",str(len(data)))
        self.send_header("Cache-Control","no-cache" if file.name in ("app.js","index.html","sw.js") else "public, max-age=3600")
        self.end_headers(); self.wfile.write(data)

    def do_HEAD(self):
        self.do_GET()

if __name__ == "__main__":
    init_db()
    init_local_schedule()
    if not CFG["google_client_id"]:
        print("WARNING: MYSCHEDULE_GOOGLE_CLIENT_ID is not configured; Google login is disabled.")
    print("MySchedule J5 native gateway listening on 127.0.0.1:%s" % PORT, flush=True)
    ThreadingHTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
