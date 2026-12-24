# MySchedule native J5 migration

This directory contains a replacement for the Supabase-backed PWA runtime.

## Target layout

- HTTPS/Nginx remains on the existing J5 setup.
- Nginx forwards requests to the new local gateway on `127.0.0.1:8767`.
- The gateway serves the PWA from `web/`, stores profiles and sessions in local SQLite, verifies Google ID tokens, and forwards the legacy schedule REST calls to the existing J5 schedule API on `127.0.0.1:8766`.
- The existing schedule engine, Yandex source sync, and current API remain on :8766. They are not replaced or exposed directly.
- The PWA has no Supabase SDK, project URL, anon key, or direct Supabase requests.

Google remains the identity provider, but authentication sessions and application profiles are stored on J5. Google ID tokens are verified server-side against Google's tokeninfo endpoint and the configured OAuth client ID. Sessions are random, stored hashed in SQLite, and delivered only in Secure, HttpOnly, SameSite=Lax cookies.

## Configuration

The installer updates the existing J5 server `config.json` with `google_client_id`. It does not print or change `admin_token` or `client_api_key`.

The Google OAuth Web client must allow this JavaScript origin (add it under Authorized JavaScript origins in Google Cloud; the old Supabase callback URL alone is not enough):

`https://myschedule-j5.duckdns.org`

Only the public OAuth Client ID is needed by this design. Do not put a Google client secret, J5 admin token, or J5 client API key in the PWA.

## Profile behavior

A first Google sign-in creates an active student profile with the existing app's default class `6-3`. Teacher privileges are never self-assigned. After the first sign-in, an administrator can update a profile on the J5 host using the protected `POST /api/v2/admin/profile` endpoint and the existing J5 `admin_token`. Supported fields: email, role, account_status, class_name, teacher_subject. This is the one-time bridge for transferring the existing profile after its owner signs in on J5; do not make a teacher role available from the public client.

The existing Supabase `profiles` table is not modified or deleted by this migration. It remains available as a source for a one-time profile transfer until the J5 version is verified.

## API

- `GET /health` - J5 gateway health.
- `GET /api/v2/config` - public Google client ID only.
- `POST /api/v2/auth/google` - verify Google credential and issue secure session cookie.
- `GET /api/v2/me` - current J5 profile.
- `POST /api/v2/auth/logout` - revoke current session.
- `GET /api/v2/schedule/current?class_name=...&date=YYYY-MM-DD` - J5 schedule.
- `GET /api/v2/teacher/archive?date=YYYY-MM-DD` - teacher-only archive.
- Legacy `/api/v1/*` and `/rest/v1/*` routes are reverse-proxied internally to the existing J5 API.

## Deployment

Run `install.sh` from Termux after reviewing it. It downloads this folder's files, compiles the Python server, backs up the active Nginx config, changes only the legacy upstream port from 8766 to 8767, adds the gateway to the existing Termux:Boot script, starts it, reloads Nginx, and checks local HTTPS. If the expected Nginx upstream or boot script cannot be found, it stops instead of guessing.

The installer does not delete Supabase data, pause the Supabase project, or change the old API process. Keep the existing setup until J5 checks pass and the PWA is verified from a separate network.

## Rollback

Restore the Nginx backup created by the installer, remove the marked native-gateway block from `~/.termux/boot/20-myschedule`, stop the process recorded in `~/myschedule_https/native/native.pid`, then reload Nginx. The original API remains on port 8766.
