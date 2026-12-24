#!/usr/bin/env python3
"""Narrow Supabase-compatible API surface for the original MySchedule Android APK.

Only school timetable reads are public. Account/profile operations require opaque
server-issued bearer tokens. Legacy J5 API keys never leave this server.
"""
from __future__ import annotations

import base64
import hashlib
import hmac
import html
import json
import re
import secrets
import time
import urllib.parse
import uuid
from datetime import datetime, timezone

CLASSES = {"3", "4", "5-1", "5-2", "6-1", "6-2", "6-3", "7-1", "7-2", "8-1", "8-2", "9-1", "9-2", "10-1", "10-2", "11-1", "11-2"}
TRANSPORT_MODES = {"bus", "trolleybus", "tram", "minibus", "other"}
PASSWORD_ITERATIONS = 210_000
REFRESH_SECONDS = 90 * 24 * 60 * 60
OAUTH_CODE_SECONDS = 5 * 60


def init_schema(g):
    """Add native-account fields without replacing the existing PWA database."""
    with g["connect"]() as db:
        cols = {r[1] for r in db.execute("PRAGMA table_info(profiles)").fetchall()}
        additions = {
            "id": "TEXT",
            "requested_role": "TEXT NOT NULL DEFAULT 'student'",
            "commute_enabled": "INTEGER NOT NULL DEFAULT 0",
            "commute_weekdays": "TEXT NOT NULL DEFAULT '[]'",
            "transport_mode": "TEXT",
            "origin_stop": "TEXT",
            "destination_stop": "TEXT",
            "route_number": "TEXT",
        }
        for name, definition in additions.items():
            if name not in cols:
                db.execute(f"ALTER TABLE profiles ADD COLUMN {name} {definition}")
        rows = db.execute("SELECT google_sub FROM profiles WHERE id IS NULL OR id='' ").fetchall()
        for row in rows:
            db.execute("UPDATE profiles SET id=? WHERE google_sub=?", (str(uuid.uuid4()), row["google_sub"]))
        db.execute("CREATE UNIQUE INDEX IF NOT EXISTS profiles_id_unique ON profiles(id)")
        db.executescript("""
        CREATE TABLE IF NOT EXISTS password_credentials (
          google_sub TEXT PRIMARY KEY,
          salt BLOB NOT NULL,
          password_hash BLOB NOT NULL,
          iterations INTEGER NOT NULL,
          created_at INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS native_refresh_tokens (
          token_hash TEXT PRIMARY KEY,
          google_sub TEXT NOT NULL,
          expires_at INTEGER NOT NULL,
          created_at INTEGER NOT NULL
        );
        CREATE INDEX IF NOT EXISTS native_refresh_expiry ON native_refresh_tokens(expires_at);
        CREATE TABLE IF NOT EXISTS native_oauth_codes (
          code_hash TEXT PRIMARY KEY,
          google_sub TEXT NOT NULL,
          code_challenge TEXT NOT NULL,
          redirect_to TEXT NOT NULL,
          expires_at INTEGER NOT NULL,
          created_at INTEGER NOT NULL
        );
        """)


def _json(handler, status, payload, headers=None):
    handler.send_json(status, payload, headers)


def _error(handler, status, message, code="api_error"):
    _json(handler, status, {"message": message, "msg": message, "error": code, "code": code})


def _empty(handler, status=204):
    handler.send_response(status)
    handler.send_header("Cache-Control", "no-store")
    handler.end_headers()


def _body(handler):
    payload = handler.body_json()
    if not isinstance(payload, dict):
        raise ValueError("JSON object expected")
    return payload


def _query(handler):
    return urllib.parse.parse_qs(urllib.parse.urlsplit(handler.path).query, keep_blank_values=True)


def _first(query, key, default=""):
    values = query.get(key)
    return values[0] if values else default


def _db_profile(g, sub):
    with g["connect"]() as db:
        return db.execute("SELECT * FROM profiles WHERE google_sub=?", (sub,)).fetchone()


def _profile_json(row):
    if row is None:
        return None
    try:
        weekdays = json.loads(row["commute_weekdays"] or "[]")
    except Exception:
        weekdays = []
    return {
        "id": row["id"],
        "email": row["email"],
        "display_name": row["display_name"],
        "role": row["role"],
        "requested_role": row["requested_role"],
        "account_status": row["account_status"],
        "class_name": row["class_name"],
        "teacher_subject": row["teacher_subject"],
        "commute_enabled": bool(row["commute_enabled"]),
        "commute_weekdays": weekdays,
        "transport_mode": row["transport_mode"],
        "origin_stop": row["origin_stop"],
        "destination_stop": row["destination_stop"],
        "route_number": row["route_number"],
    }


def _user_json(row):
    provider = "email" if str(row["google_sub"]).startswith("native:") else "google"
    return {
        "id": row["id"],
        "aud": "authenticated",
        "role": "authenticated",
        "email": row["email"],
        "email_confirmed_at": datetime.now(timezone.utc).isoformat(),
        "app_metadata": {"provider": provider, "providers": [provider]},
        "user_metadata": {"display_name": row["display_name"]},
        "created_at": datetime.fromtimestamp(row["created_at"], timezone.utc).isoformat(),
        "updated_at": datetime.fromtimestamp(row["updated_at"], timezone.utc).isoformat(),
    }


def _token_hash(token):
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


def _issue_auth(g, sub):
    now = int(time.time())
    access = g["issue_session"](sub)
    refresh = secrets.token_urlsafe(48)
    with g["connect"]() as db:
        db.execute("DELETE FROM native_refresh_tokens WHERE expires_at<?", (now,))
        db.execute("INSERT INTO native_refresh_tokens(token_hash,google_sub,expires_at,created_at) VALUES(?,?,?,?)",
                   (_token_hash(refresh), sub, now + REFRESH_SECONDS, now))
    row = _db_profile(g, sub)
    if not row:
        raise RuntimeError("Profile missing after token issue")
    return {
        "access_token": access,
        "token_type": "bearer",
        "expires_in": int(g["SESSION_SECONDS"]),
        "expires_at": now + int(g["SESSION_SECONDS"]),
        "refresh_token": refresh,
        "user": _user_json(row),
    }


def _profile_for_bearer(g, handler):
    token = handler.bearer()
    if not token:
        return None
    row = g["get_profile"](token)
    if row is None or row["account_status"] != "active":
        return None
    return row


def _create_google_profile(g, claims):
    sub = str(claims["sub"])
    email = str(claims["email"]).strip().lower()
    name = str(claims.get("name") or claims.get("given_name") or email.split("@")[0])[:120]
    now = int(time.time())
    with g["connect"]() as db:
        row = db.execute("SELECT * FROM profiles WHERE google_sub=? OR email=?", (sub, email)).fetchone()
        if row is None:
            db.execute("""INSERT INTO profiles(google_sub,id,email,display_name,role,requested_role,account_status,
                       class_name,teacher_subject,commute_enabled,commute_weekdays,created_at,updated_at)
                       VALUES(?,?,?,?,'student','student','active','6-3','',0,'[]',?,?)""",
                       (sub, str(uuid.uuid4()), email, name, now, now))
        elif row["google_sub"] != sub:
            raise ValueError("Этот адрес уже связан с другой учётной записью. Вход отклонён.")
        else:
            if not row["id"]:
                db.execute("UPDATE profiles SET id=? WHERE google_sub=?", (str(uuid.uuid4()), sub))
            db.execute("UPDATE profiles SET email=?,display_name=?,updated_at=? WHERE google_sub=?",
                       (email, name, now, sub))
        row = db.execute("SELECT * FROM profiles WHERE google_sub=?", (sub,)).fetchone()
    if row["account_status"] != "active":
        raise PermissionError("Учётная запись ожидает подтверждения администратора.")
    return row


def _handle_auth_get(handler, g, path, query):
    if path == "/auth/v1/authorize":
        client_id = str(g["CFG"].get("google_client_id") or "")
        redirect_to = _first(query, "redirect_to")
        challenge = _first(query, "code_challenge")
        method = _first(query, "code_challenge_method")
        provider = _first(query, "provider")
        if not client_id:
            _error(handler, 503, "Google Client ID не настроен на сервере J5.", "configuration_error"); return True
        if provider != "google" or redirect_to != "myschedule://auth-callback" or method != "s256" or not re.fullmatch(r"[A-Za-z0-9_-]{43,128}", challenge):
            _error(handler, 400, "Некорректные параметры OAuth/PKCE.", "invalid_request"); return True
        cid = html.escape(client_id, quote=True)
        rt = html.escape(redirect_to, quote=True)
        ch = html.escape(challenge, quote=True)
        page = f'''<!doctype html><html lang="ru"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Вход в MySchedule</title><script src="https://accounts.google.com/gsi/client" async defer></script><style>body{{margin:0;min-height:100vh;display:grid;place-items:center;background:#f4f6fb;color:#172033;font:16px system-ui}}main{{width:min(360px,calc(100% - 40px));padding:28px;border-radius:22px;background:#fff;box-shadow:0 12px 40px #17203318;text-align:center}}h1{{font-size:23px;margin:0 0 10px}}p{{color:#586174;line-height:1.5}}#google{{display:flex;justify-content:center;margin:24px 0}}#status{{min-height:24px;color:#b3261e;font-size:14px}}</style></head><body><main><h1>Вход в MySchedule</h1><p>Продолжи с аккаунтом Google, который используешь в приложении.</p><div id="google"></div><div id="status" role="status"></div></main><script>
const clientId="{cid}", redirectTo="{rt}", challenge="{ch}";
function report(s){{document.getElementById('status').textContent=s;}}
async function onCredential(response){{report('Проверяем аккаунт…');try{{const r=await fetch('/auth/v1/google/credential',{{method:'POST',headers:{{'Content-Type':'application/json'}},body:JSON.stringify({{credential:response.credential,redirect_to:redirectTo,code_challenge:challenge}})}});const d=await r.json();if(!r.ok||!d.redirect)throw new Error(d.message||d.error||'Не удалось выполнить вход');location.href=d.redirect;}}catch(e){{report(e.message||'Ошибка входа');}}}}
function init(attempt=0){{if(!window.google||!google.accounts){{if(attempt<30){{setTimeout(()=>init(attempt+1),500);return;}}report('Google Sign-In не загрузился. Проверь подключение к интернету.');return;}}google.accounts.id.initialize({{client_id:clientId,callback:onCredential,auto_select:false,cancel_on_tap_outside:true}});google.accounts.id.renderButton(document.getElementById('google'),{{theme:'outline',size:'large',shape:'pill',text:'continue_with',locale:'ru'}});}}
window.addEventListener('load',()=>init());
</script></body></html>'''
        data = page.encode("utf-8")
        handler.send_response(200)
        handler.send_header("Content-Type", "text/html; charset=utf-8")
        handler.send_header("Cache-Control", "no-store")
        handler.send_header("Content-Security-Policy", "default-src 'self' https://accounts.google.com https://*.gstatic.com; script-src 'self' 'unsafe-inline' https://accounts.google.com https://*.gstatic.com; style-src 'self' 'unsafe-inline'; frame-src https://accounts.google.com; connect-src 'self' https://accounts.google.com")
        handler.send_header("X-Content-Type-Options", "nosniff")
        handler.send_header("Content-Length", str(len(data)))
        handler.end_headers()
        handler.wfile.write(data)
        return True
    return False


def handle_get(handler, g):
    path = urllib.parse.urlsplit(handler.path).path
    query = _query(handler)
    try:
        if path.startswith("/auth/v1/"):
            return _handle_auth_get(handler, g, path, query)
        if path == "/rest/v1/school_schedule_current":
            rows = g["legacy_get"]("/rest/v1/school_schedule_current", {
                "select": "schedule_data,sync_status,last_error,updated_at,last_checked_at,schedule_switch_time,schedule_timezone",
                "id": "eq.1",
            })
            _json(handler, 200, rows if isinstance(rows, list) else [])
            return True
        if path == "/rest/v1/school_schedule_archive":
            date_filter = _first(query, "schedule_date")
            match = re.fullmatch(r"eq\.(\d{4}-\d{2}-\d{2})", date_filter)
            if not match:
                _error(handler, 400, "schedule_date=eq.YYYY-MM-DD is required", "invalid_query"); return True
            class_filter = _first(query, "class_name")
            class_match = re.fullmatch(r"eq\.([0-9]{1,2}(?:-[12])?)", class_filter) if class_filter else None
            if class_filter and not class_match:
                _error(handler, 400, "Invalid class_name filter", "invalid_query"); return True
            class_name = class_match.group(1) if class_match else None
            rows = g["archive_rows"](match.group(1), class_name)
            selected = _first(query, "select", "class_name,lessons")
            fields = [x.strip() for x in selected.split(",") if x.strip()]
            allowed = {"schedule_date", "class_name", "lessons"}
            if not fields or any(x not in allowed for x in fields):
                _error(handler, 400, "Unsupported select fields", "invalid_query"); return True
            result = []
            for row in rows:
                item = {
                    "schedule_date": row.get("schedule_date", match.group(1)),
                    "class_name": row.get("class_name", ""),
                    "lessons": row.get("lessons", []),
                }
                result.append({k: item[k] for k in fields})
            _json(handler, 200, result)
            return True
        if path == "/rest/v1/profiles":
            row = _profile_for_bearer(g, handler)
            if not row:
                _error(handler, 401, "Invalid or expired session", "invalid_token"); return True
            id_filter = _first(query, "id")
            if id_filter != "eq." + row["id"]:
                _error(handler, 403, "Profile access denied", "insufficient_privilege"); return True
            profile = _profile_json(row)
            requested = _first(query, "select", "*")
            if requested != "*":
                fields = [x.strip() for x in requested.split(",") if x.strip()]
                allowed = set(profile)
                if any(k not in allowed for k in fields):
                    _error(handler, 400, "Unsupported profile fields", "invalid_query"); return True
                profile = {k: profile[k] for k in fields}
            _json(handler, 200, [profile])
            return True
        return False
    except PermissionError as exc:
        _error(handler, 403, str(exc), "forbidden")
        return True
    except Exception:
        _error(handler, 502, "J5 schedule backend is temporarily unavailable", "upstream_error")
        return True


def _auth_response(handler, g, row):
    payload = _issue_auth(g, row["google_sub"])
    _json(handler, 200, payload)


def _signup(handler, g, payload):
    email = str(payload.get("email", "")).strip().lower()
    password = str(payload.get("password", ""))
    metadata = payload.get("data") if isinstance(payload.get("data"), dict) else {}
    name = str(metadata.get("display_name") or email.split("@")[0])[:120].strip()
    if not re.fullmatch(r"[^\s@]+@[^\s@]+\.[^\s@]+", email):
        _error(handler, 400, "Укажи корректный адрес электронной почты.", "validation_failed"); return
    if len(password) < 8 or len(password) > 1024:
        _error(handler, 400, "Пароль должен содержать не менее 8 символов.", "weak_password"); return
    req_role = str(metadata.get("requested_role", "student"))
    if req_role not in ("student", "teacher"):
        req_role = "student"
    class_name = str(metadata.get("class_name", "6-3"))
    if class_name not in CLASSES:
        class_name = "6-3"
    transport = metadata.get("transport_mode")
    if transport not in TRANSPORT_MODES:
        transport = None
    weekdays = metadata.get("commute_weekdays", [])
    if not isinstance(weekdays, list):
        weekdays = []
    weekdays = sorted({int(x) for x in weekdays if str(x).isdigit() and 1 <= int(x) <= 7})
    sub = "native:" + str(uuid.uuid4())
    user_id = str(uuid.uuid4())
    salt = secrets.token_bytes(16)
    digest = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), salt, PASSWORD_ITERATIONS)
    now = int(time.time())
    try:
        with g["connect"]() as db:
            db.execute("""INSERT INTO profiles(google_sub,id,email,display_name,role,requested_role,account_status,
                       class_name,teacher_subject,commute_enabled,commute_weekdays,transport_mode,origin_stop,
                       destination_stop,route_number,created_at,updated_at)
                       VALUES(?,?,?,?,'student',?,'active',?,?,?,?,?,?,?,?,?,?)""",
                       (sub, user_id, email, name, req_role, class_name,
                        str(metadata.get("teacher_subject", ""))[:120],
                        1 if metadata.get("commute_enabled") else 0,
                        json.dumps(weekdays), transport,
                        str(metadata.get("origin_stop", ""))[:120] or None,
                        str(metadata.get("destination_stop", ""))[:120] or None,
                        str(metadata.get("route_number", ""))[:30] or None, now, now))
            db.execute("INSERT INTO password_credentials(google_sub,salt,password_hash,iterations,created_at) VALUES(?,?,?,?,?)",
                       (sub, salt, digest, PASSWORD_ITERATIONS, now))
    except g["sqlite3"].IntegrityError:
        _error(handler, 409, "Аккаунт с такой почтой уже существует. Попробуй войти.", "user_already_exists"); return
    _auth_response(handler, g, _db_profile(g, sub))


def _password_signin(handler, g, payload):
    email = str(payload.get("email", "")).strip().lower()
    password = str(payload.get("password", ""))
    with g["connect"]() as db:
        row = db.execute("SELECT p.*,c.salt,c.password_hash,c.iterations FROM profiles p JOIN password_credentials c ON c.google_sub=p.google_sub WHERE p.email=?", (email,)).fetchone()
    if row is None:
        _error(handler, 400, "Неверная почта или пароль.", "invalid_grant"); return
    attempted = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), row["salt"], int(row["iterations"]))
    if not hmac.compare_digest(attempted, row["password_hash"]):
        _error(handler, 400, "Неверная почта или пароль.", "invalid_grant"); return
    if row["account_status"] != "active":
        _error(handler, 403, "Учётная запись ожидает подтверждения администратора.", "account_not_active"); return
    _auth_response(handler, g, row)


def _refresh(handler, g, payload):
    token = str(payload.get("refresh_token", ""))
    if not token:
        _error(handler, 400, "Refresh token is required", "invalid_grant"); return
    now = int(time.time())
    h = _token_hash(token)
    with g["connect"]() as db:
        row = db.execute("SELECT google_sub,expires_at FROM native_refresh_tokens WHERE token_hash=?", (h,)).fetchone()
        if row is None or int(row["expires_at"]) <= now:
            db.execute("DELETE FROM native_refresh_tokens WHERE token_hash=?", (h,))
            _error(handler, 400, "Refresh token is invalid or expired", "invalid_grant"); return
        sub = row["google_sub"]
        db.execute("DELETE FROM native_refresh_tokens WHERE token_hash=?", (h,))
    profile = _db_profile(g, sub)
    if profile is None or profile["account_status"] != "active":
        _error(handler, 400, "Account is not active", "invalid_grant"); return
    _auth_response(handler, g, profile)


def _pkce_exchange(handler, g, payload):
    code = str(payload.get("auth_code", ""))
    verifier = str(payload.get("code_verifier", ""))
    if not code or not re.fullmatch(r"[A-Za-z0-9._~-]{43,128}", verifier):
        _error(handler, 400, "Invalid PKCE authorization code", "invalid_grant"); return
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode("ascii")).digest()).rstrip(b"=").decode("ascii")
    now = int(time.time())
    h = _token_hash(code)
    with g["connect"]() as db:
        row = db.execute("SELECT * FROM native_oauth_codes WHERE code_hash=?", (h,)).fetchone()
        if row is None or int(row["expires_at"]) <= now or not hmac.compare_digest(row["code_challenge"], challenge):
            _error(handler, 400, "OAuth code expired or PKCE check failed", "invalid_grant"); return
        db.execute("DELETE FROM native_oauth_codes WHERE code_hash=?", (h,))
    profile = _db_profile(g, row["google_sub"])
    if profile is None or profile["account_status"] != "active":
        _error(handler, 400, "Account is not active", "invalid_grant"); return
    _auth_response(handler, g, profile)


def _google_credential(handler, g, payload):
    redirect_to = str(payload.get("redirect_to", ""))
    challenge = str(payload.get("code_challenge", ""))
    credential = str(payload.get("credential", ""))
    if redirect_to != "myschedule://auth-callback" or not re.fullmatch(r"[A-Za-z0-9_-]{43,128}", challenge) or not credential:
        _error(handler, 400, "Invalid OAuth callback parameters", "invalid_request"); return
    claims = g["verify_google_id_token"](credential)
    profile = _create_google_profile(g, claims)
    code = secrets.token_urlsafe(36)
    now = int(time.time())
    with g["connect"]() as db:
        db.execute("DELETE FROM native_oauth_codes WHERE expires_at<?", (now,))
        db.execute("INSERT INTO native_oauth_codes(code_hash,google_sub,code_challenge,redirect_to,expires_at,created_at) VALUES(?,?,?,?,?,?)",
                   (_token_hash(code), profile["google_sub"], challenge, redirect_to, now + OAUTH_CODE_SECONDS, now))
    target = redirect_to + "?" + urllib.parse.urlencode({"code": code})
    _json(handler, 200, {"ok": True, "redirect": target})


def handle_post(handler, g):
    path = urllib.parse.urlsplit(handler.path).path
    query = _query(handler)
    try:
        if path.startswith("/auth/v1/"):
            if path == "/auth/v1/logout":
                token = handler.bearer()
                if token:
                    profile = g["get_profile"](token)
                    with g["connect"]() as db:
                        db.execute("DELETE FROM sessions WHERE token_hash=?", (_token_hash(token),))
                        if profile:
                            db.execute("DELETE FROM native_refresh_tokens WHERE google_sub=?", (profile["google_sub"],))
                _empty(handler, 204)
                return True
            if path in ("/auth/v1/otp", "/auth/v1/recover"):
                _body(handler)
                _error(handler, 503, "Отправка почты не настроена на сервере J5. Для восстановления нужен почтовый SMTP-сервис.", "email_delivery_unavailable")
                return True
            payload = _body(handler)
            if path == "/auth/v1/signup":
                _signup(handler, g, payload); return True
            if path == "/auth/v1/google/credential":
                _google_credential(handler, g, payload); return True
            if path == "/auth/v1/token":
                grant = _first(query, "grant_type")
                if grant == "password": _password_signin(handler, g, payload)
                elif grant == "refresh_token": _refresh(handler, g, payload)
                elif grant == "pkce": _pkce_exchange(handler, g, payload)
                else: _error(handler, 400, "Unsupported authentication grant", "unsupported_grant_type")
                return True
            _error(handler, 404, "Auth endpoint not found", "not_found")
            return True
        if path == "/rest/v1/profiles":
            row = _profile_for_bearer(g, handler)
            if not row:
                _error(handler, 401, "Invalid or expired session", "invalid_token"); return True
            qid = _first(query, "id")
            if qid != "eq." + row["id"]:
                _error(handler, 403, "Profile access denied", "insufficient_privilege"); return True
            method = handler.command.upper()
            if method == "PATCH":
                payload = _body(handler)
                allowed = {"commute_enabled", "commute_weekdays", "transport_mode", "origin_stop", "destination_stop", "route_number"}
                if any(k not in allowed for k in payload):
                    _error(handler, 403, "Profile field update denied", "insufficient_privilege"); return True
                weekdays = payload.get("commute_weekdays", json.loads(row["commute_weekdays"] or "[]"))
                if not isinstance(weekdays, list): weekdays = []
                weekdays = sorted({int(x) for x in weekdays if str(x).isdigit() and 1 <= int(x) <= 7})
                mode = payload.get("transport_mode", row["transport_mode"])
                if mode not in TRANSPORT_MODES: mode = None
                def clean(value, maxlen):
                    if value is None: return None
                    return str(value).strip()[:maxlen] or None
                with g["connect"]() as db:
                    db.execute("""UPDATE profiles SET commute_enabled=?,commute_weekdays=?,transport_mode=?,
                               origin_stop=?,destination_stop=?,route_number=?,updated_at=? WHERE google_sub=?""",
                               (1 if payload.get("commute_enabled", bool(row["commute_enabled"])) else 0,
                                json.dumps(weekdays), mode,
                                clean(payload.get("origin_stop", row["origin_stop"]), 120),
                                clean(payload.get("destination_stop", row["destination_stop"]), 120),
                                clean(payload.get("route_number", row["route_number"]), 30),
                                int(time.time()), row["google_sub"]))
                _empty(handler, 204)
                return True
            _error(handler, 405, "Method not allowed", "method_not_allowed")
            return True
        return False
    except g["urllib"].error.HTTPError:
        _error(handler, 401, "Google rejected the identity token", "invalid_grant")
        return True
    except PermissionError as exc:
        _error(handler, 403, str(exc), "forbidden")
        return True
    except ValueError as exc:
        _error(handler, 400, str(exc), "invalid_request")
        return True
    except Exception:
        _error(handler, 500, "Authentication service failed on J5", "server_error")
        return True
