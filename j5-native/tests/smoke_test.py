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

def get(path, cookie=None, token=None):
    headers = {"Cookie": cookie} if cookie else {}
    if token: headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request("http://127.0.0.1:18767" + path, headers=headers)
    with urllib.request.urlopen(req, timeout=5) as res:
        return res.status, json.loads(res.read().decode())

def post(path, payload, headers=None):
    h = {"Content-Type": "application/json"}
    h.update(headers or {})
    data = json.dumps(payload).encode() if payload is not None else None
    req = urllib.request.Request("http://127.0.0.1:18767" + path,
                                 data=data, headers=h, method="POST")
    with urllib.request.urlopen(req, timeout=5) as res:
        raw = res.read().decode()
        return res.status, json.loads(raw) if raw else {}, res.headers

def patch(path, payload, token):
    req = urllib.request.Request("http://127.0.0.1:18767" + path,
        data=json.dumps(payload).encode(),
        headers={"Authorization":"Bearer "+token,"Content-Type":"application/json","Prefer":"return=minimal"},
        method="PATCH")
    with urllib.request.urlopen(req, timeout=5) as res:
        raw = res.read().decode()
        return res.status, json.loads(raw) if raw else {}

try:
    status, health = get("/health")
    assert status == 200 and health["ok"] is True
    status, cfg = get("/api/v2/config")
    assert status == 200 and cfg["google_client_id"] == "test-client.apps.googleusercontent.com"
    status, public_current = get("/rest/v1/school_schedule_current")
    assert status == 200 and public_current[0]["schedule_switch_time"] == "14:15:00"
    # The old generic APIs remain private; only the narrow timetable read routes are public.
    try:
        get("/api/v1/schedule/current")
        raise AssertionError("Legacy API passthrough must not be public")
    except urllib.error.HTTPError as error:
        assert error.code == 404
    assert "admin_token" not in json.dumps(cfg) and "client_api_key" not in json.dumps(cfg)
    page_req = urllib.request.urlopen("http://127.0.0.1:18767/", timeout=5)
    page = page_req.read().decode("utf-8")
    assert page_req.status == 200 and "<html" in page.lower()

    now = 1_798_000_000
    with gateway.connect() as db:
        db.execute("""INSERT INTO profiles(google_sub,id,email,display_name,role,account_status,class_name,
                      teacher_subject,created_at,updated_at)
                      VALUES(?,?,?,?,?,?,?,?,?,?)""",
                   ("test-sub", "11111111-1111-4111-8111-111111111111", "student@example.invalid", "Test Student", "student", "active", "6-3", "", now, now))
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

    status, logout, headers = post("/api/v2/auth/logout", {}, {"Cookie": cookie})
    assert status == 200 and logout["ok"] is True
    try:
        get("/api/v2/me", cookie)
        raise AssertionError("Session remained valid after logout")
    except urllib.error.HTTPError as error:
        assert error.code == 401

    # The original Android APK's Supabase-shaped account and profile contract.
    status, signup, _ = post("/auth/v1/signup", {
        "email":"native@example.invalid", "password":"correct horse battery staple",
        "data":{"display_name":"Native Test","requested_role":"teacher","class_name":"6-3",
                "commute_enabled":True,"commute_weekdays":[1,3],"transport_mode":"bus",
                "origin_stop":"A","destination_stop":"B","route_number":"64"}
    })
    assert status == 200 and signup["access_token"] and signup["refresh_token"]
    native_token = signup["access_token"]
    native_id = signup["user"]["id"]
    assert signup["user"]["email"] == "native@example.invalid"
    status, native_profile = get("/rest/v1/profiles?select=id,display_name,role,requested_role,account_status,class_name,teacher_subject,commute_enabled,commute_weekdays,transport_mode,origin_stop,destination_stop,route_number&id=eq."+native_id,
                                 token=native_token)
    assert status == 200 and native_profile[0]["role"] == "student"
    assert native_profile[0]["requested_role"] == "teacher" and native_profile[0]["commute_weekdays"] == [1,3]
    status, _ = patch("/rest/v1/profiles?id=eq."+native_id, {
        "commute_enabled":False,"commute_weekdays":[2,4],"transport_mode":"tram",
        "origin_stop":"C","destination_stop":"D","route_number":"10"
    }, native_token)
    assert status == 204
    status, native_profile = get("/rest/v1/profiles?select=commute_enabled,commute_weekdays,transport_mode&id=eq."+native_id,
                                 token=native_token)
    assert status == 200 and native_profile[0]["commute_enabled"] is False
    assert native_profile[0]["commute_weekdays"] == [2,4]
    status, password_login, _ = post("/auth/v1/token?grant_type=password", {
        "email":"native@example.invalid","password":"correct horse battery staple"
    })
    assert status == 200 and password_login["access_token"]
    status, refresh, _ = post("/auth/v1/token?grant_type=refresh_token", {"refresh_token":password_login["refresh_token"]})
    assert status == 200 and refresh["access_token"]
    try:
        post("/auth/v1/token?grant_type=password", {"email":"native@example.invalid","password":"wrong"})
        raise AssertionError("Wrong password was accepted")
    except urllib.error.HTTPError as error:
        assert error.code == 400
    status, _, _ = post("/auth/v1/logout", None, {"Authorization":"Bearer "+refresh["access_token"]})
    assert status == 204
    try:
        get("/rest/v1/profiles?select=*&id=eq."+native_id, token=refresh["access_token"])
        raise AssertionError("Logged-out session remained valid")
    except urllib.error.HTTPError as error:
        assert error.code == 401
    try:
        post("/auth/v1/recover", {"email":"native@example.invalid"})
        raise AssertionError("SMTP-less recovery was falsely reported as successful")
    except urllib.error.HTTPError as error:
        assert error.code == 503
    print("ok:true - health, config secrecy, PWA, public timetable read, private legacy routes, sessions, schedule proxy, teacher gate, admin update, native signup/signin, profile PATCH, refresh rotation, logout, SMTP-safe recovery")
finally:
    app.shutdown()
    legacy.shutdown()
    app.server_close()
    legacy.server_close()
    TMP.cleanup()
