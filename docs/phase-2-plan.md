# Phase 2 plan: unified chat

Date: 2026-11-11
Status: approved on 2026-11-11, with both recommended decisions below. Steps 1 to 6 are built (2026-12-06). Step 7 needs real test keys on an emulator.

Based on [capability-analysis.md](capability-analysis.md) (build order item 2) and [phase-1-plan.md](phase-1-plan.md).

## Goal

A signed-in person can chat with Claude, ChatGPT or Gemini in one app, using the keys they saved in phase 1, with replies appearing word by word.

Phase 2 is complete when all of this works on an emulator against a local backend:

1. Start a chat, pick a provider and model, and see the reply stream in.
2. Stop a reply part-way. The partial reply is kept and marked as stopped.
3. Regenerate a reply, and edit an earlier message, then move between the versions.
4. Close and reopen the app and find every chat, in order, with the right title.
5. Rename and delete a chat. Deleting it removes all its messages.
6. Clear messages for a missing or rejected key, a provider outage, a rate limit, going offline mid-reply, and a reply blocked by the provider.
7. One user can't read, change or continue another user's chats, proven by automated tests.
8. Backend and Android tests all pass.

**Not included:** imports and search (phase 3), agents and tools (phase 4), file and image attachments, voice, and sharing chats.

## How a message flows

```text
App ──POST /v1/chats/{id}/messages──▶ Backend ──decrypt key (vault)──▶ Provider API
 ◀──── server-sent events: text, then done or error ────  ◀──── streamed reply ────
```

1. The app sends the message. The backend saves it, loads the conversation path, and decrypts the user's key in the vault module only.
2. The backend calls the provider with streaming on and forwards each piece of text to the app as a server-sent event.
3. When the reply ends, the backend saves it with its token counts. If the app disconnects, the reply carries on and the app can follow it again. Stopping cancels the provider call and saves what arrived, marked as stopped.

The key never reaches the phone, and replies are never logged.

## Recommended technical choices

| Area | Choice | Why |
|---|---|---|
| Streaming to the app | Server-sent events on the send request | One-way text streaming is all chat needs. Simpler than WebSockets, and works through proxies |
| Provider calls | Our own thin adapter per provider over `httpx` | The official SDKs are large and change often. Three small adapters behind one interface are easy to test with fake streams. Each is checked against current provider docs at build time |
| Android streaming | OkHttp's `okhttp-sse` | Same client as phase 1, so token refresh keeps working |
| Message history | A tree: each message points to its parent | Regenerate and edit create siblings instead of overwriting, so no version is lost |
| Reply rendering | A Markdown renderer for Compose | Replies use headings, lists and code blocks. The library gets picked and checked at step 5 |
| Chat titles | First line of the first message, shortened | Free and instant. An AI-written title can come later as an option, since it costs the user tokens |

## API

| Method and path | Purpose |
|---|---|
| `GET /v1/models` | Models available for each saved key, with a default per provider |
| `GET /v1/chats` | List chats, newest first, paged |
| `POST /v1/chats` | Create a chat with a provider and model |
| `PATCH /v1/chats/{id}` | Rename, or change provider or model |
| `DELETE /v1/chats/{id}` | Delete a chat and its messages |
| `GET /v1/chats/{id}/messages` | The current path through the chat, plus sibling counts |
| `POST /v1/chats/{id}/messages` | Send a message and stream the reply |
| `POST /v1/chats/{id}/messages/{mid}/regenerate` | Stream a new reply alongside an existing one |
| `POST /v1/chats/{id}/messages/{mid}/edit` | Send an edited copy of a message and stream its reply |
| `PUT /v1/chats/{id}/active/{mid}` | Switch to another version |
| `GET /v1/chats/{id}/replies/{rid}/events?after=N` | Follow a reply again from event N, after a dropped connection |
| `POST /v1/chats/{id}/replies/{rid}/stop` | Stop a reply and keep its text so far |

Changed after the phase 2 study (see [reverse-engineering-log.md](reverse-engineering-log.md)): a reply runs in its own task on the server, so it carries on when the phone disconnects. Closing the stream no longer stops it; the stop request does. Every event carries the reply ID and a number, `seq`, so an app that reconnects picks up where it left off. Each message also lists `sibling_ids`, so the app can move between versions.

## Data

- **chats:** ID, user ID, title, provider, model, created and updated times, active leaf message.
- **messages:** ID, chat ID, parent message ID, role, text, provider, model, status (complete, stopped, failed), error code, input and output tokens, created time.
- **usage_events:** user ID, provider, model, tokens, time. This feeds the usage screen later, and costs nothing to record now.

All queries filter by the signed-in user. Deleting the account (phase 1, step 7) must also delete these tables' rows, with a test that nothing remains.

## Security requirements

- Check chat ownership on every request, including regenerate, edit and switching versions, with tests that try another user's IDs.
- Decrypt a key only inside the vault module, only for the call being made, and never put it in an error or log.
- Never log message text or replies. Extend the phase 1 marker test to chat content.
- Cap message length and the number of active streams per user, and rate-limit sending.
- Pass provider errors to the app as fixed codes with our own wording, never as the provider's raw response, which can echo request details.
- Time out a provider call that goes silent, and always save or fail the reply so nothing is left "in progress".

## Build steps

Each step ends with passing tests. Provider tests use recorded fake streams, never real keys.

1. **Data:** chats, messages and usage tables, migration, and account-deletion coverage.
2. **Provider adapters:** one streaming interface with Anthropic, OpenAI and Google adapters. Covers text pieces, end of reply, token counts, cancellation, and each error type. Each adapter is checked against the provider's current API docs.
3. **Chat API:** the endpoints above, streaming, stop handling, the message tree, titles, and ownership tests.
4. **Models list:** per-provider defaults and the models each key can use, cached briefly.
5. **Android chat:** the chats list and chat screen use the backend, with streaming text, a stop button, regenerate, edit, version arrows, Markdown, copy, and loading, empty, error and offline states. This replaces `MockStore` for chats.
6. **Compare:** send one prompt to several providers side by side, built on the same streaming endpoint.
7. **Full check:** the completion list above on an emulator with real test keys, then a `/security-review` and a UI/UX review of the changes.

## Needed from you

**Before step 1**
- Merge PRs #4 to #7, so phase 2 starts from one up-to-date `main`. Chat depends on both the key vault in #4 and #5, and the app's networking in #7.

**Decisions** (made on 2026-11-11)
- Chat text at rest: **rely on encrypted database storage from the hosting provider for now**, rather than encrypting each message like API keys. Per-message encryption would protect more if the database leaked, but would make the search planned for phase 3 much harder and slower. Revisit when hosting is chosen.
- Default models: **the newest mid-priced model of each provider**, so a first chat is good without being expensive. People can change the model per chat.

**Before step 7**
- The same test API keys as phase 1, step 10. Enter them only in the app or a local `.env` file, not in this chat.
