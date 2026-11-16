# Phase 1 plan: foundation

Date: 2026-11-04
Status: in progress. Steps 1, 2, 3, 5, 6 and 7 are done, except that step 6 hasn't been tried with real working keys. Step 4 is built and tested against a simulated Google, and still needs a Google Cloud project to try real sign-in. Rate limits are held in memory, so public hosting will need a shared store.

Based on [capability-analysis.md](capability-analysis.md) and these decisions: Python backend, individuals first, users' own API keys first.

## Goal

A person can sign in on the Android app, save an API key for Claude, ChatGPT or Gemini, see that it works, and delete it or their whole account.

Phase 1 is complete when all of this works on an emulator against a local backend:

1. Sign in, close the app, reopen it and still be signed in.
2. Add a valid key and see it confirmed. Add an invalid key and see a clear error.
3. See only a saved key's provider, last four characters and status, never the full key.
4. Delete a key, sign out, and delete the account along with all its data.
5. One user can't read or change another user's keys, proven by automated tests.
6. Backend and Android tests all pass.

**Not included:** chat, LangGraph, agents, automations, imports, public hosting and Play Store release. LangGraph arrives with durable agents in phase 4.

## Recommended technical choices

| Area | Choice | Why |
|---|---|---|
| API | FastAPI | Async, and suits the streaming needed in phase 2 |
| Database | PostgreSQL, with SQLAlchemy and Alembic | Also supports the later LangGraph checkpoints and vector search |
| Python tooling | uv, with a pinned Python version | Repeatable installs |
| Sign-in | Google sign-in only, verified by the backend | No passwords to store or reset, and most Android users have an account |
| App sessions | Short-lived access token and rotating refresh token | A stolen token expires, and sessions can be revoked |
| Android networking | OkHttp and Retrofit, with kotlinx.serialization | Widely used; the serialization plugin is already in the project |

Package versions get confirmed at setup. Your Python is 3.14.3, so if a dependency doesn't support it yet, the backend will pin 3.13. CrewAI's README requires Python below 3.14, another reason not to depend on it now.

## Layout

```text
orchestrator/
  app/       Android app (exists)
  backend/   Python service (new)
  docs/
```

## API

| Method and path | Purpose |
|---|---|
| `GET /health` | Service and database status |
| `POST /v1/auth/google` | Exchange a Google ID token for app tokens |
| `POST /v1/auth/refresh` | Rotate tokens |
| `POST /v1/auth/logout` | Revoke the session |
| `GET /v1/me` | Current user |
| `POST /v1/me/delete` | Delete the account and all its data. Needs a Google sign-in from the last 10 minutes for the same account, sent in the body, so a stolen session token can't delete the account. POST, not DELETE, because some proxies and clients drop a DELETE request's body |
| `GET /v1/provider-keys` | List saved keys, masked |
| `PUT /v1/provider-keys/{provider}` | Validate and save a key. A rejected key isn't saved. If the provider gives no clear answer, the key is saved as unchecked |
| `POST /v1/provider-keys/{provider}/test` | Re-check a saved key |
| `DELETE /v1/provider-keys/{provider}` | Delete a key |

Each user gets one key per provider in this phase. No endpoint ever returns a full key.

## Data

- **users:** ID, Google subject ID, email, name, timestamps.
- **sessions:** user ID, hashed refresh token, expiry, revoked time.
- **provider_keys:** user ID, provider, encrypted key, wrapped data key, encryption key version, last four characters, status, last checked time. Unique per user and provider.

## Security requirements

**API keys on the server**
- Encrypt each key with AES-256-GCM using its own data key. A master key held outside the database wraps the data keys.
- Bind each ciphertext to its user and provider, so a value copied to another row fails to decrypt.
- Decrypt only when validating or using a key, and only in a single dedicated module.
- Store a version with each key, so the master key can be rotated later.
- The local master key comes from an untracked `.env` file. Production uses a managed key service, chosen with hosting.

**API keys elsewhere**
- Keys are sent once over HTTPS, then never stored on the phone.
- Clear the input field after submitting and block screenshots on the key screen.
- Keep keys out of logs, error messages and error reporting, with automated tests using a marker key.

**App and server**
- Protect app tokens with the Android Keystore and exclude them from cloud backup and device transfer.
- Verify Google tokens on the server, including audience, issuer and expiry.
- Treat a reused refresh token as theft and revoke that session.
- Check ownership in every data query.
- Rate-limit sign-in and key endpoints.
- Allow plain HTTP only in debug builds, only for the emulator's local address.

## Build steps

Each step ends with passing tests.

1. **Repository:** create a separate Git repo in `orchestrator`, check `.gitignore` covers secrets, and make a first commit. Confirm the Android app builds, since this hasn't been verified.
2. **Backend skeleton:** project, settings, `/health`, structured logging with redaction, test setup and local Postgres.
3. **Database:** the three tables and first migration.
4. **Sign-in:** Google verification, tokens, refresh, logout and `/v1/me`.
5. **Key vault:** the encryption module, tested alone before any endpoint uses it.
6. **Provider keys:** endpoints and validation with a low-cost call to each provider, such as listing models. Confirm each call against current provider docs. Tests use fake provider responses.
7. **Account deletion:** remove all user data and test that nothing remains.
8. **Android networking:** API client, secure token storage and automatic refresh.
9. **Android screens:** sign-in, API key management, account settings, and clear loading, error and offline states.
10. **Full check:** run the completion list above on an emulator, then a `/security-review` of the changes.

## Needed from you

**Before step 2**
- Install **Docker Desktop**. Neither Docker nor Postgres is on this computer. Installing PostgreSQL directly also works.
- I'll install `uv` if you approve it at that step.

**Before step 4**
- A **Google Cloud project** with OAuth clients for the backend and the Android app. The Android client needs the app ID and your signing certificate fingerprint. I can guide you through it.
- Any change to the app ID also means updating this setup, so a final name is useful soon. `com.orchestrator.app` is fine for development.

**Before step 10**
- A test API key for each provider you want checked for real. Enter them only in the app or a local `.env` file, not in this chat.

## Later decisions

These don't block phase 1, but must be settled before public release:

- Hosting provider and managed key service.
- Provider terms for apps that use people's own keys.
- Privacy policy, and data rules for your launch countries. This needs legal review because the service stores people's chats and API keys.
- Final product name and app ID.
