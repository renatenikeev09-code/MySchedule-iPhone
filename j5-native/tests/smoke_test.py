#!/usr/bin/env python3
"""Offline smoke tests for the J5 gateway. Uses only Python's standard library."""
import importlib.util
import json
import os
import tempfile
import threading
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
TMP = tempfile.TemporaryDirectory()
BASE = Path(TMP.name)
CONFIG = BASE / "config.json"
CONFIG.write_text(json.dumps({
    "google_client_id": "test-client.apps.googleusercontent.com",
    "client_api_key": "test-client-key",
    "admin_token": "test-admin-token"
}), encoding="utf-8")
os.environ["MYSCHEDULE_DATA_DIR"] = str(BASE / "data")
os.environ["MYSCHEDULE_LEGACY_CONFIG"] = str(CONFIG)
os.environ["MYSCHEDULE_LEGACY_BASE"] = "http://127.0.0.1:18768"
os.environ["MYSCHEDULE_NATIVE_PORT"] = "18767"

spec = importlib.util.spec_from_file_location("j5_gateway", ROOT / "server.py")
gateway = importlib.util.module_from_spec(spec)
spec.loader.exec_module(gateway)
gateway.init_db()

class Legacy(BaseHTTPRequestHandler):
    def do_GET(self):
        assert self.headers.get("apikey") == "test-client-key"
        assert self.headers.get("Authorization") == "Bearer test-client-key"
        if self.path.startswith("/rest/v1/school_schedule_current"):
            data = [{
                "schedule_data": {"classes": {"6-3": {"date": "2026-12-24", "lessons": [
                    {"number": 1, "subject": "Тест", "start": "08:15", "end": "08:55", "room": "1"}
                ]}}},
                "schedule_switch_time": "14:15:00",
                "updated_at": "2026-12-24T10:00:00Z"
            }]
        elif self.path.startswith("/rest/v1/school_schedule_archive"):
            data = [{"schedule_date": "2026-12-24", "class_name": "6-3",
                     "lessons": [{"number": 1, "subject": "Архив", "start": "08:15", "end": "08:55"}]}]
        else:
            data = []
        raw = json.dumps(data, ensure_ascii=False).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)
    def log_message(self, *_):
        pass

legacy = ThreadingHTTPServer(("127.0.0.1", 18768), Legacy)
app = ThreadingHTTPServer(("127.0.0.1", 18767), gateway.Handler)
threading.Thread(target=legacy.serve_forever, daemon=True).start()
threading.Thread(target=app.serve_forever, daemon=True).start()

def get(path, cookie=None):
    req = urllib.request.Request("http://127.0.0.1:18767" + path,
                                 headers={"Cookie": cookie} if cookie else {})
    with urllib.request.urlopen(req, timeout=5) as res:
        return res.status, json.loads(res.read().decode())

def post(path, payload, headers=None):
    h = {"Content-Type": "application/json"}
    h.update(headers or {})
    req = urllib.request.Request("http://127.0.0.1:18767" + path,
                                 data=json.dumps(payload).encode(), headers=h, method="POST")
    with urllib.request.urlopen(req, timeout=5) as res:
        return res.status, json.loads(res.read().decode()), res.headers

try:
    status, health = get("/health")
    assert status == 200 and health["ok"] is True
    status, cfg = get("/api/v2/config")
    assert status == 200 and cfg["google_client_id"] == "test-client.apps.googleusercontent.com"
    for private_path in ("/rest/v1/school_schedule_current", "/api/v1/schedule/current"):
        try:
            get(private_path)
            raise AssertionError("Legacy API passthrough must not be public")
        except urllib.error.HTTPError as error:
            assert error.code == 404
    assert "admin_token" not in json.dumps(cfg) and "client_api_key" not in json.dumps(cfg)
    page_req = urllib.request.urlopen("http://127.0.0.1:18767/", timeout=5)
    page = page_req.read().decode("utf-8")
    assert page_req.status == 200 and "<html" in page.lower()

    now = 1_798_000_000
    with gateway.connect() as db:
        db.execute("""INSERT INTO profiles(google_sub,email,display_name,role,account_status,class_name,
                      teacher_subject,created_at,updated_at)
                      VALUES(?,?,?,?,?,?,?,?,?)""",
                   ("test-sub", "student@example.invalid", "Test Student", "student", "active", "6-3", "", now, now))
    token = gateway.issue_session("test-sub")
    cookie = "ms_session=" + token

    status, me = get("/api/v2/me", cookie)
    assert status == 200 and me["profile"]["class_name"] == "6-3"
    status, schedule = get("/api/v2/schedule/current?class_name=6-3&date=2026-12-24", cookie)
    assert status == 200 and schedule["current"]["schedule_data"]["classes"]["6-3"]["lessons"][0]["subject"] == "Тест"
    assert schedule["archive"]["lessons"][0]["subject"] == "Архив"
    with gateway.connect() as db:
        db.execute("INSERT OR REPLACE INTO schedule_archive(schedule_date,class_name,lessons_json,source) VALUES(?,?,?,?)",
                   ("2026-12-10","6-3",json.dumps([{"subject":"Локальный архив","start":"08:15","end":"08:55"}]),"supabase_snapshot"))
    status, local_archive = get("/api/v2/schedule/archive?date=2026-12-10&class_name=6-3", cookie)
    assert status == 200 and local_archive["items"][0]["lessons"][0]["subject"] == "Локальный архив"

    status, admin, _ = post("/api/v2/admin/profile", {
        "email": "student@example.invalid", "role": "teacher", "account_status": "active",
        "class_name": "6-3", "teacher_subject": "Тест"
    }, {"X-Admin-Token": "test-admin-token"})
    assert status == 200 and admin["ok"] is True
    status, teacher = get("/api/v2/teacher/archive?date=2026-12-24", cookie)
    assert status == 200 and teacher["items"][0]["class_name"] == "6-3"

    # Browser OAuth must issue a short-lived, single-use ticket that the Android deep link redeems.
    gateway.verify_google_id_token = lambda token: {
        "sub": "handoff-sub", "email": "handoff@example.invalid",
        "email_verified": True, "name": "Handoff User"
    }
    status, auth, auth_headers = post("/api/v2/auth/google", {
        "credential": "test-google-id-token", "handoff": True
    })
    assert status == 200 and auth["ok"] is True and auth.get("handoff_ticket")
    assert auth_headers.get("Set-Cookie", "").startswith("ms_session=")
    status, redeemed, handoff_headers = post("/api/v2/auth/handoff", {
        "ticket": auth["handoff_ticket"]
    })
    assert status == 200 and redeemed["ok"] is True
    assert handoff_headers.get("Set-Cookie", "").startswith("ms_session=")
    handoff_cookie = handoff_headers["Set-Cookie"].split(";", 1)[0]
    status, handoff_me = get("/api/v2/me", handoff_cookie)
    assert status == 200 and handoff_me["profile"]["email"] == "handoff@example.invalid"
    try:
        post("/api/v2/auth/handoff", {"ticket": auth["handoff_ticket"]})
        raise AssertionError("OAuth handoff ticket was reusable")
    except urllib.error.HTTPError as error:
        assert error.code in (400, 401)

    status, logout, headers = post("/api/v2/auth/logout", {}, {"Cookie": cookie})
    assert status == 200 and logout["ok"] is True
    try:
        get("/api/v2/me", cookie)
        raise AssertionError("Session remained valid after logout")
    except urllib.error.HTTPError as error:
        assert error.code == 401

    print("ok:true - health, config secrecy, static PWA, session, schedule proxy, teacher gate, admin update, logout")
finally:
    app.shutdown()
    legacy.shutdown()
    app.server_close()
    legacy.server_close()
    TMP.cleanup()
