# MySchedule Android

Native Android shell for the existing MySchedule J5 service.

- The screen is still the existing MySchedule web UI served by the J5 gateway. The original stylesheet is preserved byte-for-byte.
- The APK loads only `https://myschedule-j5.duckdns.org/`.
- Google sign-in uses Android Credential Manager. The app reads the public Web OAuth Client ID from `/api/v2/config`, obtains a Google ID token, and sends it to the J5 `/api/v2/auth/google` endpoint.
- Schedule data continues to come from J5. No Supabase client or service credentials are bundled in the APK.

## Build

Pushes to `j5-android-apk` run GitHub Actions. A successful run uploads the artifact `MySchedule-debug-apk` containing `app-debug.apk`. The debug APK is intended for device testing, not Play Store distribution.

## Google OAuth

The Web OAuth Client ID must be configured on J5 as already done. Android Credential Manager also identifies the signed Android package `ru.derevnya.myschedule`; if Google rejects sign-in, register an Android OAuth client for that package and the SHA-1 fingerprint of the APK's signing certificate. The CI job prints the debug certificate fingerprint after a successful build.

A release APK should later be signed with a dedicated release keystore stored as GitHub Actions secrets. Do not commit keystores or OAuth secrets to the repository.
