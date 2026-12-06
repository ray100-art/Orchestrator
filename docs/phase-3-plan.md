# Phase 3 plan: imports and search

Date: 2026-12-06
Status: built on 2026-12-06 from the decisions in the phase 3 study ([reverse-engineering-log.md](reverse-engineering-log.md#phase-3-imports-and-search)). Checking against real export files is still needed (see the end).

Based on [capability-analysis.md](capability-analysis.md) (build order item 3) and [phase-2-plan.md](phase-2-plan.md).

## Goal

A person can bring their ChatGPT and Claude history into Orchestrator, find anything they've said to any provider, and carry on an old conversation with their own key.

Phase 3 is complete when all of this works on an emulator against a local backend:

1. Choose a ChatGPT or Claude export file on the phone and see how many chats were added.
2. Import the same export again and see that nothing is added twice.
3. Find a chat by a word in its title or in any message, imported or started here, with the matching words highlighted.
4. Open an imported chat, see every version ChatGPT kept, and carry on with the person's own key.
5. Get a clear message for a file that isn't an export, is too large, or is damaged.
6. One user can't search or import into another user's chats, proven by automated tests.
7. Deleting the account deletes imported chats too.
8. Backend and Android tests all pass.

**Not included:** Gemini imports (the Takeout format needs a real sample first), meaning-based search with embeddings, and attachments inside exports.

## API

| Method and path | Purpose |
|---|---|
| `POST /v1/imports?source=chatgpt\|claude` | Upload an export (the zip, or its `conversations.json`) as the request body. Returns how many chats were added and skipped |
| `GET /v1/search?q=…` | The best-matching message or title in each chat, newest first among equals, with a highlighted snippet |
| `GET /v1/chats?origin=here\|imported` | The chats list, filtered by where each chat started. Each chat now says `imported_from` |

The body is sent raw rather than as a form upload, so no extra parsing library is needed and the size limit is checked while reading.

## Data

- **chats:** add `imported_from` (`chatgpt` or `claude`, or empty for chats started here) and `source_id`, the conversation's ID in the export. A person can't hold the same `source_id` twice, which is how a repeated import is recognised.
- **messages:** a full-text index over `to_tsvector('simple', content)`. The `simple` dictionary doesn't stem words, so it works the same for every language.

## Search

- Words are taken from the query (letters and digits only, at most 8), and each matches as a prefix: `gard` finds "garden". All words must appear.
- Titles and messages are both searched. Each chat appears once, with its best match.
- Snippets come from PostgreSQL's `ts_headline`, with the matched words marked for the app to show in bold.
- Nothing is sent to a provider, and nothing costs the person money.

## Imports

- The upload is limited to 100 MB. Inside a zip, only `conversations.json` is read, and only if it unpacks to at most 300 MB.
- ChatGPT conversations keep their tree: edited and regenerated messages become versions, and the version ChatGPT last showed is shown here. System, tool and hidden messages are left out, and so are non-text parts such as images.
- Claude conversations are a single path.
- Every message is cleaned of NUL characters and capped at 100,000 characters. Conversations with no text are skipped.
- An imported chat keeps its original times, and is continued with the provider's default model for the person's key.
- Imported text is never logged, the same as other chat text.

## How the app uses it

- **Chats tab:** only chats started here (`origin=here`), so a large import doesn't bury them.
- **Library tab:** imported chats (`origin=imported`), and search over every chat. Search waits for typing to pause, then shows each chat once with the matched words in bold. Opening any result opens the chat itself, ready to carry on.
- **Import screen:** pick ChatGPT or Claude, then the export file with the phone's file picker. The file streams to the server without being held in memory, and one larger than 100 MB is refused before uploading. The result says how many chats were added and how many were already there.
- Limits: 10 imports an hour and 60 searches a minute per person.

## Checks

- Backend: parser tests with sample exports (versions, hidden messages, cycles, zip bombs, damaged and oversized files), and API tests for importing, repeating an import, carrying on an imported chat, search, ownership, account deletion and the rate limit.
- Android: gateway tests against a mock server (origin filter, highlights, streaming upload, size refusal, server codes) and controller tests (search timing, import states, ended sessions).

## Needed from you

- A real ChatGPT export and a real Claude export, to confirm the formats. Keep them on your computer and run the importer locally; don't paste them into a chat.
- A Gemini Takeout sample, if Gemini imports are wanted.
