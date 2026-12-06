# Phase 7: create by conversation

## Goal

You describe an automation in your own words and get a complete draft: name, task, agent, and schedule or webhook. You check and change the draft in the normal form, then save it. If the description isn't enough, the app shows the model's question.

The study is in [reverse-engineering-log.md](reverse-engineering-log.md#phase-7-create-by-conversation).

## Design

- **Endpoint:** `POST /v1/automations/draft` takes `{description, provider, model}` and returns `{draft, question}`. It saves nothing, needs the person's key for that provider, and is rate limited with the other agent actions.
- **What the model sees:** the person's agents (ID, name and the start of their instructions), today's date, and one tool, `propose_automation`, with a JSON schema.
- **Checking the answer:** the server checks every field again.
  - An agent that isn't the person's own becomes empty.
  - Days outside 0 to 6 are dropped.
  - A missing or bad time becomes 08:00.
  - A schedule with no days gets weekdays.
  - A webhook draft has no days.
- **No tool call:** with no usable tool call, the model's text comes back as `question`.
- **Usage:** tokens are recorded as usage.
- **App:** a new automation starts with a "Describe it" card. "Draft it" uses the first provider with a key and its default model, and the draft fills the form below with a short explanation. Starting an automation from a chat puts the chat's title into the description box.
- **No key:** without a key the card says so, and the form still works by hand.

## Checks

- Backend: 470 tests pass, 4 of them new in `tests/test_automation_drafts.py`. They cover the draft, cleaning, questions, a missing key, provider errors and limits.
- App: 116 unit tests pass, and the debug build compiles.

## To check by hand

On an emulator, try the preview: New automation, type "Every weekend, summarise the week's solar news", then Draft it. Check that the form fills in. A two-word description gets a question back.
