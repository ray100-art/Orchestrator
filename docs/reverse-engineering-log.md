# Reverse-engineering log

Each phase starts here: how do LangGraph, CrewAI and n8n handle this area, what actually ships, and what does Orchestrator do because of it?

Findings are labelled:

- **Observed:** seen directly in source or a shipped package.
- **Inferred:** a conclusion drawn from what was observed.
- **Unknown:** not established.

n8n is studied for capabilities and design ideas only. Its code must not be copied (see the licensing section of [capability-analysis.md](capability-analysis.md)).

## Targets

| Target | Version | SHA-256 of npm tarball |
|---|---|---|
| `n8n` | 2.46.5 (npm `latest` and `stable`) | `71BB9FFF5106D6F61302EB48EF82DE6A652D8FF6FECBB4E4B44F1A36CFDB5375` |
| `n8n-core` | 2.46.5 | `9E7F1199D1E942B17011933688C5D053D944C92B10955C33D863555177E26CF9` |
| LangGraph source | commit `ec72ddf3c28f` | not applicable |
| CrewAI source | commit `45e141a45e6e` | not applicable |

Packages were downloaded with install scripts disabled and were never executed. REA parsed them as inert text, so nothing below shows runtime behaviour.

**Version trap:** the `latest` tag on `n8n-core` points to an old 2.16.1, not the version the current `n8n` uses. That old build has only AES-CBC with an MD5-based key derivation. Always pick the version from the `n8n` package itself.

## What ships in n8n 2.46.5

**Observed:** Chat Hub, agents and the AI builder are all in the released package, with 33, 423 and 181 JavaScript files in `dist/modules/chat-hub`, `agents` and `instance-ai`. The `n8n` package also depends on `@n8n/chat-hub`, `@n8n/agents`, `@n8n/engine` and `@n8n/instance-ai`.

**Unknown:** whether they are on by default for a normal install. Each has its own enabled setting, so confirming this needs a running instance.

**Inferred:** these aren't just experiments in the repository, so n8n is a live competitor for "one place for AI chat". This raises the importance of Orchestrator's mobile-first and imported-history angle.

## Phase 1: credential storage and authentication

### n8n

REA evidence: `ev_af4010323e8bc2942fbd77ceb2e0f6b5f07ac69c395d14aefe8e26851285168e`. All 12 JavaScript sources parsed, though its semantic graph coverage is reported as unknown or partial, so findings below rest on reading the shipped files too.

**Observed, in shipped `dist/encryption`:**
- Both AES-256-CBC and AES-256-GCM are present.
- Data keys are wrapped with GCM under a separate wrapping key, with an active key and lookup of older keys by ID. This is envelope encryption with rotation.
- The GCM format starts with a version byte, then a 32-byte salt and a 16-byte tag. Key and nonce are derived per message with HKDF-SHA256.

**Observed, in source (`aes-256-gcm.ts`):** no additional authenticated data is used, so a ciphertext isn't cryptographically tied to the row or owner it belongs to.

**Observed:** older credentials are encrypted with a master key using CBC, and the old build used MD5. So n8n has had to carry a migration from a weaker format.

**Unknown:** which algorithm a normal install actively uses for new credentials.

### LangGraph

**Observed (`checkpoint/serde/encrypted.py`):**
- Checkpoint encryption is optional: `EncryptedSerializer` must be turned on.
- It uses one key from `LANGGRAPH_AES_KEY`, AES-EAX by default.
- `loads_typed` accepts unencrypted data when the type has no cipher marker.

**Inferred:** without this serializer, checkpoints would hold agent state in readable form. Agent state will include chat content, and possibly tool output containing secrets.

### CrewAI

Source read on 2026-11-06 at commit `7abc196`. The `crewai.auth` package only re-exports `crewai_core.auth` and `crewai_core.token_manager`, so those were read.

**Observed (`crewai_core/token_manager.py`):**
- This is sign-in for one person using the CrewAI command line, not storage for many users. It keeps one access token in a file on the computer.
- The token is encrypted with Fernet (AES-128-CBC with HMAC), but the key is stored as `secret.key` in the same folder as the encrypted token.
- The folder is set to owner-only (`0o700`), but failures are ignored, and on Windows that setting has little effect.
- Only an access token and its expiry are saved. There is no refresh token, so the person signs in again when it expires.

**Observed (`crewai_core/auth/utils.py`):** sign-in tokens are checked properly. It verifies the signature against the provider's published keys and requires `exp`, `iat`, `iss`, `aud` and `sub`, with 10 seconds of clock leeway.

**Observed (`crewai/security`):** `SecurityConfig` holds only an agent fingerprint. Credentials, scoping and delegation are marked `TODO` in its docstring.

**Inferred:**
- The encryption barely protects anything, because anyone who can read the token file can also read the key beside it. The real protection is file permissions.
- CrewAI has no multi-user key vault in open source. This is now confirmed by the code rather than guessed from file names.

**Checked against Orchestrator:** our sign-in check already requires the same claims. Our wrapping key is kept outside the database, unlike CrewAI's key beside its file. On Android, the session tokens must go in the Android Keystore, not a key file stored next to them.

### Decisions for Orchestrator

| Decision | Reason |
|---|---|
| Envelope encryption with a wrapping-key version | Same strong idea as n8n, written independently from the phase 1 plan |
| Version byte on the stored format, from day one | n8n's legacy path shows formats do have to change |
| Bind ciphertext to user and provider with authenticated data | Goes further than n8n, which suits many users sharing one database |
| AES-256-GCM only, no legacy modes | No old data to support |
| Phase 4: require encrypted LangGraph checkpoints, and reject unencrypted reads | LangGraph's default leaves this open |
| Android: store session tokens with the Android Keystore | CrewAI's key beside its token file shows the trap |

## Phase 1, step 7: account deletion

### n8n

Source read on 2026-11-06 at commit `6a021b7`: `UserService.deleteUser`, `UsersController`, `UserRepository.deleteAccount` and the public-API deletion DTO. This is current source, not the 2.46.5 package, so details may differ slightly from the shipped version.

**Observed:**
- **Admins delete users:** deletion goes through `DELETE /users/:id`, which requires the `user:delete` permission. A user can't delete themselves (`'Cannot delete your own user'`), and the instance owner can't be deleted at all.
- **Choice of what happens to work:** with `transferId`, workflows and credentials move to another project first. Without it, they are deleted.
- **Many steps, mostly outside one transaction:** owned workflows and credentials are deleted one at a time, then module data. Only the last step is in a transaction: removing the user's sign-in identities, personal project and user row. Database cascades handle the rest.
- **Rows are really deleted:** there is no soft delete or grace period.
- **After deletion:** a `user-deleted` event and an external `user.deleted` hook run, with whether data was moved or deleted.

**Inferred:**
- If the server stops partway through, some workflows or credentials may already be gone while the account still exists. Running it again would finish the job, but there is no single all-or-nothing step.
- n8n is built for teams with an administrator. Orchestrator is for individuals, who must be able to delete their own account from inside the app, as Google Play requires for apps with sign-in.

### LangGraph and CrewAI

**Observed:** neither has user accounts. LangGraph has `delete_thread` and `prune` for saved state, see [capability-analysis.md](capability-analysis.md).

**Inferred:** in phase 4, deleting an account must also delete that user's LangGraph threads and checkpoints, because they live outside our foreign keys.

### Decisions for Orchestrator

| Decision | Reason |
|---|---|
| A signed-in user deletes their own account; there are no admins in phase 1 | Individuals first, and Google Play requires in-app deletion |
| One database transaction deletes the user row, and `ON DELETE CASCADE` removes keys and sessions | Already in migration `0001`; avoids n8n's partial-deletion risk |
| Hard delete, no grace period | Simplest promise to keep, and matches the phase 1 goal "along with all its data" |
| Confirm with a Google sign-in to the same account from the last 10 minutes, not just the session token | Deletion is permanent, and a stolen session token alone can't do it |
| Sessions stop working straight after deletion, proven by a test | A deleted user's token must not keep working |
| No transfer option | There is nothing shared to hand over |
| Later phases: every new user-owned table cascades from `users`, and LangGraph threads are deleted alongside | Keeps deletion in one place as features grow |
