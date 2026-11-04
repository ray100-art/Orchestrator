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

**Observed:** the open-source `auth` and `security` folders are small, with files named for OAuth2 tokens and agent fingerprints. Only the file listing was checked, not the code.

**Inferred:** a multi-user key vault probably isn't part of the open-source framework. This is low confidence, and nothing here depends on it.

### Decisions for Orchestrator

| Decision | Reason |
|---|---|
| Envelope encryption with a wrapping-key version | Same strong idea as n8n, written independently from the phase 1 plan |
| Version byte on the stored format, from day one | n8n's legacy path shows formats do have to change |
| Bind ciphertext to user and provider with authenticated data | Goes further than n8n, which suits many users sharing one database |
| AES-256-GCM only, no legacy modes | No old data to support |
| Phase 4: require encrypted LangGraph checkpoints, and reject unencrypted reads | LangGraph's default leaves this open |
