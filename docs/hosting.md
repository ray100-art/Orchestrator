# Hosting

Date: 2026-12-10

Orchestrator is hosted on free plans:

| Part | Where | Notes |
|---|---|---|
| API | Render free web service `orchestrator-api` at https://orchestrator-api-nca1.onrender.com, Docker, Frankfurt | From [render.yaml](../render.yaml). Sleeps after 15 minutes without requests and takes about a minute to wake. |
| Database | Neon free Postgres | Use the **direct** (unpooled) address. asyncpg's prepared statements don't work through Neon's pooler. |
| Android app | GitHub release, built by [android-release.yml](../.github/workflows/android-release.yml) | Always-current link: `https://github.com/ray100-art/Orchestrator/releases/latest/download/Orchestrator.apk` |

## What the free plans mean

- **Schedules can run late.** Render stops the server when nobody has used it for 15 minutes, and the schedule checker stops with it. A missed time runs once when the server next wakes. Webhooks still work: a call wakes the server, but the caller may wait about a minute.
- **Imports are limited to 10 MB** (`ORCHESTRATOR_MAX_IMPORT_MEGABYTES`), because the server has 512 MB of memory and parsing needs several times the file's size.
- **One server process.** Request limits and the schedule checker live in memory. Don't raise the instance count.

## Settings on Render

Set in [render.yaml](../render.yaml): `ORCHESTRATOR_ENVIRONMENT=production`, `ORCHESTRATOR_CLIENT_IP_HEADER=True-Client-IP`, `ORCHESTRATOR_MAX_IMPORT_MEGABYTES=10` and `ORCHESTRATOR_ACTIVE_MASTER_KEY_VERSION=1`.

Entered in the Render dashboard, never committed:

| Variable | Value |
|---|---|
| `ORCHESTRATOR_DATABASE_URL` | Neon's address exactly as copied, with **Connection pooling switched off** (the host must not contain `-pooler`). The server converts `postgresql://…?sslmode=require` itself. |
| `ORCHESTRATOR_MASTER_KEYS` | `1:<key>`. Make the key with `uv run python -m orchestrator_api.vault`. **Keep a copy somewhere safe**: saved API keys can't be read without it. |
| `ORCHESTRATOR_ACCESS_TOKEN_SECRET` | Another value from the same command |
| `ORCHESTRATOR_GOOGLE_CLIENT_ID` | The Web client ID from Google Cloud. The server won't start in production without it. |

Migrations run on every start, before the server.

## Google sign-in

Set up through Firebase project `orchestrator-31ab8` (free Spark plan). The Google Cloud console for this account is in Express mode, whose trial has ended, and it asks for billing before creating sign-in clients. Firebase doesn't, and switching on its Google provider creates the same OAuth clients.

- **Web client ID** (not secret): `758531587110-5h4cqhapnb3pc50095pr9tlg69lfo1tr.apps.googleusercontent.com`. It is `ORCHESTRATOR_GOOGLE_CLIENT_ID` on Render and the GitHub variable `ORCHESTRATOR_GOOGLE_WEB_CLIENT_ID`.
- **Android app** `com.orchestrator.app` with the release key's SHA-1 `58:65:5A:84:FB:57:CD:D8:34:DA:C7:4F:A0:AE:5A:6F:8A:86:DF:BB`, under Project settings > Your apps. Add the debug key's SHA-1 there too to sign in from debug builds.
- The app doesn't use the Firebase SDK or `google-services.json`: it signs in with Credential Manager and sends the Google ID token to the API, which checks it against the Web client ID.

## Releasing the app

The release signing key is kept outside the repository and in the repository's Actions secrets:

| Secret | Value |
|---|---|
| `ORCHESTRATOR_KEYSTORE_BASE64` | The keystore file, base64 |
| `ORCHESTRATOR_KEYSTORE_PASSWORD`, `ORCHESTRATOR_KEY_PASSWORD` | Its password |

Repository variables: `ORCHESTRATOR_GOOGLE_WEB_CLIENT_ID`, and `ORCHESTRATOR_API_BASE_URL` if the API isn't at `https://orchestrator-api-nca1.onrender.com/`.

Release certificate SHA-256: `E2:36:10:77:AA:5A:4C:5F:FC:8D:74:B6:B2:E2:50:88:7F:33:C7:B2:EE:03:B6:D9:FB:FC:F4:6F:B9:CC:E0:82`

To release: raise `versionCode` and `versionName` in `app/build.gradle.kts`, merge, then push a tag such as `v1.0.1`. The workflow runs the unit tests, builds and signs the APK, checks the certificate and publishes the release.

If the signing key is lost, people must uninstall the app before installing a new version.
