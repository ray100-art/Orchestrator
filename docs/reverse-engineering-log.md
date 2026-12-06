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
| `n8n` Chat Hub source (phase 2) | tag `n8n@2.46.5`, commit `e78ad8c` | not applicable |
| LangGraph source (phase 2) | commit `02f2c2e` | not applicable |
| CrewAI source (phase 2) | commit `758b2c1` | not applicable |
| LangGraph source (phase 3) | commit `1947e3b` | not applicable |
| CrewAI source (phase 3) | commit `4a8b2e5` | not applicable |
| LangGraph 1.2.25 and MCP SDK 2.3.0 (phase 4) | installed packages | not applicable |
| Sources for phases 4 to 6 | the phase 3 commits above, n8n at `n8n@2.46.5` | not applicable |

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

## Phase 2: chat

This study was done on 2026-11-16, after steps 2 to 4 (provider adapters, chat API, models list) had already been built. It should have come first. The tables at the end say what changes because of it.

Sources were read at the release tag or commit listed under Targets. Nothing was run.

### n8n Chat Hub

Read in `packages/cli/src/modules/chat-hub` and `packages/@n8n/api-types/src/chat-hub.ts`.

**Observed, how replies reach the screen:**
- Sending a message returns `{status: 'streaming'}` at once. The reply is produced on the server as a workflow execution. Its pieces go to every open window of that user over n8n's WebSocket push, not over the request.
- Each piece carries a `sequenceNumber`. Recent pieces are kept for `streamStateTtl` seconds, up to `maxBufferedChunks`, with the oldest dropped first. They're kept in memory, or in Redis when there are several servers. `POST /conversations/:id/reconnect?lastSequence=n` returns what was missed.
- Stop is its own request, `POST .../messages/:id/stop`. It stops the execution and marks the message `cancelled`. Closing the window doesn't stop a reply.
- Statuses are `success`, `error`, `running`, `cancelled` and `waiting`.

**Observed, how conversations are stored:**
- Each message has `previousMessageId`. A regenerated reply also has `retryOfMessageId`, and an edited message has `revisionOfMessageId`. This is a tree, like ours.
- Only the person's own messages can be edited (`'Editing AI messages is not supported'`).
- The browser creates the message ID and the conversation ID (both UUIDs) and says which message the new one follows. The server doesn't record which version is being shown; the browser decides which branch to continue.
- The request schema puts no length limit on message text.

**Observed, errors:** when a reply fails before any text, the execution's error text is saved as the reply's content and pushed to the browser. That text can be the provider's own message.

**Observed, titles:** a separate workflow asks the chosen model to write the title, using the person's credential.

**Observed, model lists:**
- Each provider is asked in parallel, and one failing doesn't hide the others.
- Every failure gives the same text, `'Could not retrieve models. Verify credentials.'`
- Nothing is cached.
- The Google list drops only names containing `embedding`.

**Observed, long chats:** by default only the last 20 messages are sent (`DEFAULT_CONTEXT_WINDOW_LENGTH`). A token cap also comes from a hand-written table of models, which the file describes as "a snapshot of model capabilities as of October 2025". Models that aren't in the table get no cap.

**Inferred:**
- Keeping the reply on the server means a dropped connection doesn't lose it. This matters more on a phone than in a browser, because switching apps or changing network is normal there.
- Saving the provider's error text as the reply shows people wording the product doesn't control, and it can't be translated.
- The 20-message window silently drops earlier parts of a conversation without telling the person. The token table goes out of date as models change.
- Titles written by the model cost the person money on every new chat.

### LangGraph

**Observed (`types.py`):** the stream modes are `values`, `updates`, `checkpoints`, `tasks`, `debug`, `messages` (model output piece by piece, with metadata) and `custom`.

**Observed (`stream/_types.py`):** the newer stream protocol gives every event a `seq` number from one counter, and says to order events by `seq`, not by time.

**Observed (`errors.py`, `pregel/_runner.py`):**
- Cancellation started by the framework is treated as quiet tear-down.
- A node that raises `CancelledError` itself gets `NodeCancelledError` instead, so the run reports an error rather than silently succeeding.
- `NodeTimeoutError` covers both an idle timeout and a total run timeout.

**Inferred:** in phase 4, agent runs should be streamed in `messages` mode for the text, with `tasks` for progress. LangGraph numbers its events as n8n does, so a reconnecting app can ask for what it missed.

### CrewAI

**Observed (`llms/retry.py`):** a rate-limit error gets up to 3 attempts in total.
- The wait follows the provider's `Retry-After` when there is one. Otherwise it starts at 1 s and doubles, up to 8 s, with 20% jitter.
- A `Retry-After` value has no upper limit.

**Observed (`utilities/exceptions/context_window_exceeding_exception.py`):** a "conversation too long" failure is recognised by phrases in the error text, such as `context_length_exceeded`, `maximum context length` and `input is too long`.

**Observed (`llms/context_window.py`):** 85% of a model's context window is treated as usable. When a conversation is too long, older messages are summarised by further model calls, in parallel chunks.

**Observed (`llms/_finish_reason_utils.py`):** each provider's way of saying why a reply ended is read separately, because they differ.

**Inferred:** summarising keeps a long conversation going, but each summary is another paid call on the person's key. The provider's exact wording of "too long" also isn't a stable contract.

### Compared with what Orchestrator built

| Area | Orchestrator now | Seen elsewhere | Result |
|---|---|---|---|
| Error wording | Fixed codes, worded by the app | n8n shows the provider's text | Keep ours |
| Branches | The server records which version is shown, so every device agrees | n8n leaves it to the browser | Keep ours |
| Message length | 32,000 characters, NUL rejected | n8n has no limit | Keep ours |
| Titles | First line, cut to 60 characters, free | n8n pays for a model call | Keep ours. A model-written title could be an option later |
| Model lists | Cached for 10 minutes, a code per provider, stricter filters | n8n has no cache and one vague message | Keep ours |
| Why a reply ended | Read per provider, `cut_short` when the length limit was hit | CrewAI does the same | Keep ours |
| Leaving the app mid-reply | The connection closes, so the reply stops and is saved as stopped | n8n keeps generating and lets the app catch up by sequence number | **Gap**, closed 2026-12-06 |
| Sending again after a network drop | The server creates the ID, so a resent message is saved twice | In n8n the browser creates the IDs | **Gap**, closed 2026-11-16 |
| Conversation too long for the model | Everything is sent, and the provider's refusal arrives as a general `request_rejected` | n8n trims silently; CrewAI summarises at extra cost | **Gap**, closed 2026-11-16 |
| Provider busy (429) | Shown at once as `rate_limited` | CrewAI waits and retries up to 3 times | Leave as is: the person can tap Retry, and nothing is spent in their name without them |

### Decisions for Orchestrator

| Decision | Reason |
|---|---|
| Keep a reply running when the app disconnects, with a separate Stop request and a way to catch up by sequence number (built 2026-12-06: each reply runs in its own task, events carry `seq`, the app follows again with `GET …/replies/{id}/events?after=N` and stops with `POST …/replies/{id}/stop`) | A phone loses its connection whenever the person switches apps or networks, and today that stops the reply. n8n and LangGraph both number their events for this |
| Let the app send its own message ID, and treat a repeat of the same ID as the same message (built 2026-11-16: the saved result is replayed, and an ID used for a different message is refused with `message_id_in_use`) | Mobile networks drop requests after the server has acted, and a retry must not save the message twice |
| Add a `chat_too_long` code instead of trimming or summarising (built 2026-11-16). Recognise it from each provider's own error code where one exists, and from its text otherwise, only on a refused request | The person is told plainly and can start a new chat or pick a larger model. Nothing is dropped without their knowledge, and nothing is spent on summaries |
| No automatic retry when a provider is busy | Keeps cost and waiting under the person's control; the app offers Retry |
| Phase 4: stream agents in LangGraph `messages` mode, with `tasks` for progress, using the same event numbering | One way of streaming for chats and agents |

## Phase 3: imports and search

Done on 2026-12-06, before any phase 3 code. Sources were read at the commits listed under Targets (n8n at the phase 2 tag), using sparse checkouts of only the folders named below. Nothing was run.

### n8n Chat Hub

Read in `packages/cli/src/modules/chat-hub` and `packages/@n8n/api-types/src/chat-hub.ts`.

**Observed, search:**
- "Semantic search" exists only for files attached to custom agents. PDFs are embedded and stored per agent in a vector store, then retrieved by the agent as a tool (`retrieve-as-tool`, filtered by `agentId` metadata).
- It needs an administrator to set up a vector store (pgvector, Qdrant or Pinecone) and an embedding model credential (`ChatHubSemanticSearchSettings`). Without them, adding a file fails with "No vector store credential configured".
- There is no search over a person's chat history: no title or text filter on the conversation list.
- When a user is deleted, their embeddings are deleted too, but a failure there is only logged, and the deletion goes ahead.

**Observed, imports:** nothing imports chats from another product.

**Inferred:**
- Embedding every message would send all of a person's history to an embedding provider and charge it to someone. n8n avoids that for chats by not searching them at all.
- An embedding store that can fail to delete is a privacy risk on account deletion.

### LangGraph

Read in `libs/checkpoint/langgraph/store` and `libs/checkpoint-postgres/langgraph/store/postgres`.

**Observed:**
- The store's `search` takes a namespace prefix, a JSON filter and an optional text query. The text query is used only when an embedding index is configured (`index_config`). Without one, search is filtering only.
- With an index, vectors live in a separate `store_vectors` table (pgvector, HNSW or IVFFlat). The query asks for `limit × vectors per document × 2 + 1` nearest vectors, then removes duplicates per item.

**Inferred:** LangGraph has no keyword search. If Orchestrator later adds meaning-based search, this two-table layout, with duplicates removed per item, is the shape to copy.

### CrewAI

Read in `lib/crewai/src/crewai/memory`, `knowledge` and `rag`.

**Observed:**
- Recall ranks memories by `semantic × w + recency × w + importance × w`, where recency halves every `recency_half_life_days`.
- Short queries skip the model. Longer ones are analysed by a model, and when confidence is low, the top results are sent back to the model to "explore deeper".
- Saving a memory can trigger more model calls to merge it with similar ones (`consolidation_threshold`).

**Inferred:** every recall and save can cost model calls. That suits agents, not a person searching their own history.

### Chat exports

Not in any of the three products. From general knowledge, to be checked against real exports:
- **ChatGPT:** a zip with `conversations.json`, a list of conversations. Each has a `mapping` of nodes pointing to their parent and children, so edits and regenerations form a tree, and `current_node` marks the version last shown.
- **Claude:** a zip with `conversations.json`, a list of conversations, each with a flat `chat_messages` list whose `sender` is `human` or `assistant`.
- **Gemini:** Google Takeout gives "My Activity" records of single prompts and replies, not threaded conversations.

### Decisions for Orchestrator

| Decision | Reason |
|---|---|
| Search with PostgreSQL full-text search over titles and message text, with prefix matching and highlighted snippets. No embeddings for now | Free, instant and private: nothing is sent to a provider, and nothing costs the person money. Chat text isn't encrypted per message (phase 2 decision), so the database can index it |
| Import ChatGPT and Claude exports, keeping ChatGPT's branches as versions | Our message tree already holds versions, so nothing in the export is lost |
| Leave Gemini imports out until a real Takeout sample is checked | The format is records, not conversations, and differs too much to guess |
| Read uploads defensively: size limits on the upload and on each file inside the zip, only `conversations.json` is opened, and every message is capped and cleaned | Exports are untrusted files from outside |
| Importing the same export again skips chats already imported | People re-export to pick up new chats |
| Imported chats can be continued with the person's own key | "Your whole AI history in one place" includes carrying on an old conversation |
| Treat imported text as untrusted when it is later sent to a model | It can carry prompt injection (capability analysis) |

## Phases 4 and 5: agents and teams

Done on 2026-12-06. Phase 4 was checked in the installed LangGraph 1.2.25 and MCP SDK 2.3.0 packages before its code. This record and the source reading below were added before phase 6. Sources were read in n8n `packages/@n8n/agents/src/runtime` and CrewAI `lib/crewai/src/crewai/tools/agent_tools`.

### LangGraph

**Observed:**
- `interrupt()` pauses a run, and `Command(resume=…)` carries it on. The node that paused runs again from its start.
- Services can be given to a run through `context=`, so they are never written to a checkpoint.
- The official Postgres checkpointer uses psycopg. Its async mode can't run on Windows' default event loop.

**Inferred:** approvals fit `interrupt()` well. The node that asks must do nothing else, or its work repeats on resume.

### n8n agents

**Observed:**
- `budget-guardrail.ts` checks before each model call and stops when a session cap or a monthly budget (per agent, keyed by month) is already spent. The call that crosses the line is still recorded.
- A budget of 0 means no cap.
- Spending is counted in dollars from the model's reported cost. A call with no cost adds nothing.

**Inferred:** this is the design Orchestrator chose independently, except that Orchestrator counts tokens, because a dependable price for every model isn't available.

### CrewAI delegation

**Observed:**
- `DelegateWorkTool` and `AskQuestionTool` are one tool each, taking the co-worker's role as a text argument. Names are matched loosely (case and spaces ignored, quotes removed), because "less-powerful LLMs" produce broken JSON.
- When no co-worker matches, the tool returns the list of valid names as an error.

**Inferred:** passing a name as an argument invites mismatches. One tool per member removes the matching step entirely.

### Decisions for Orchestrator

| Decision | Reason |
|---|---|
| Own SQLAlchemy checkpointer, modelled on `InMemorySaver` | psycopg's async mode fails on Windows, where this is developed |
| The approval node only calls `interrupt()` | It runs again from its start when resumed |
| Monthly token budget per agent, checked before each model call | Same shape as n8n's guardrail, and works without a price list |
| One `ask__<member>` tool per team member, not one delegate tool with a name | No loose name matching, and the model sees each member's purpose |
| A member's work is a run of its own, found again by the lead's step | Durable across restarts with no second copy, and visible to the person |
| Members get no tools that ask first, and no members of their own | A member can't pause for approval inside its lead's step, and teams stay one level deep |

## Phase 6: automations

Done on 2026-12-06, before any phase 6 code. Read in n8n `packages/core/src/execution-engine/scheduled-task-manager.ts`, `packages/nodes-base/nodes/Schedule` and `packages/cli/src/webhooks`, and in the LangGraph SDK's `cron.py`.

### n8n schedules

**Observed:**
- Schedules are cron jobs held in memory and registered only on the leader instance. The time a job was due is used as the key of that firing.
- The Schedule Trigger offers intervals in seconds, minutes, hours, days, weeks and months, or a cron expression. Day and week rules keep the last firing in the workflow's static data, so "every 2 weeks" can be counted.

**Inferred:** a cron job held in memory doesn't fire while the server is down, and nothing catches up afterwards.

### n8n webhooks

**Observed:**
- Webhooks are found by method and path, and static paths are cached.
- Before a workflow sees a request, n8n's own sign-in cookies are stripped from it (`webhook-request-sanitizer.ts`), because browsers send them to `/webhook/*`.
- Responses can be sent at once, when the workflow ends, or from a "respond" node.

**Inferred:** a webhook address is effectively a password. Anything the sender includes must be treated as untrusted input.

### LangGraph

**Observed:** the platform SDK's crons take a cron schedule, an IANA timezone, an optional end time and a `multitask_strategy` (for example, reject a new run while one is working). Crons are a hosted-platform feature, not part of the open-source library.

### Decisions for Orchestrator

| Decision | Reason |
|---|---|
| An automation is an agent, a task and a trigger | One model for agents and automations (capability analysis). Approvals, budgets and tools come with it |
| Schedule: chosen weekdays at a time, in the person's timezone | Covers personal routines and is easy to set on a phone. Cron expressions are left out |
| Due times are kept in the database and checked every 30 seconds, with rows locked as they're taken | Survives restarts. A time missed while the server was down runs once when it's back, unlike an in-memory cron |
| A new run is skipped while the last one is still working or waiting, and the reason is shown | Same idea as LangGraph's reject strategy. Stops a slow run piling up copies |
| Webhook: a secret address, stored only as a hash and shown once, with a size limit and a rate limit | The address is the password. The body is untrusted, so it is added to the task as information, not instructions |
| No code steps or direct integrations yet | Code needs a sandbox (capability analysis). MCP servers already give agents integrations |

## Phase 7: create by conversation

Done on 2026-12-06. Read in n8n `packages/@n8n/instance-ai/src/workflow-loop` and `workflow-builder`, at `n8n@2.46.5`.

### n8n AI builder

**Observed:**
- The builder makes workflows as unpublished drafts. `guidance.ts` tells the model "Do NOT offer to publish it" until the draft is verified.
- Only a verified draft earns the question of whether to publish. `render-claim.ts` keeps what the model says and what the publish approval shows stating the same facts.
- A failed build is tracked (`build-failure-tracker.ts`), and the loop goes round with remediation guidance.

**Inferred:** the builder never turns anything on by itself. The person approves the result after seeing it, which suits a phone, where a canvas editor is poor.

### Decisions for Orchestrator

| Decision | Reason |
|---|---|
| A description becomes a draft that fills the normal edit form. Nothing is saved until the person saves | Same rule as n8n: a person reviews and approves before anything runs |
| The model answers through one `propose_automation` tool with a fixed schema | Gives a structured answer on all three providers through the tool calling built in phase 4 |
| Every field is checked again on the server: agent IDs must be the person's own, days and times are cleaned, and names are cut to length | A model can return anything |
| When the description isn't enough, the model asks one question, which is shown to the person | A short back-and-forth, without building a chat thread for it |
| Drafting uses the person's own key and counts its tokens in usage | Same cost model as chat |
