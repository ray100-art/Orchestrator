# Phase 6: automations

## Goal

An agent does a task on its own:
- on a schedule, such as "weekdays at 07:00"
- or when another service calls a secret webhook address

You can see each automation's runs, turn it off, run it now, and change it.

The study is in [reverse-engineering-log.md](reverse-engineering-log.md#phase-6-automations).

## Design

- **What it is:** an automation is an agent, a task and a trigger. Everything from phase 4 comes with it: tools, approvals, budgets, teams and durable runs.
- **Schedules:** chosen weekdays at a time, in the phone's timezone (IANA name, checked on the server with `zoneinfo`; the `tzdata` package supplies the database on Windows).
- **Scheduler:**
  - The next due time is stored in `automations.next_run_at`.
  - Every 30 seconds the server takes due rows with `FOR UPDATE SKIP LOCKED`, moves each to its next time and starts the run.
  - A time missed while the server was down runs once when it's back.
- **Webhooks:**
  - `POST /v1/hooks/{secret}` needs no sign-in. The secret is 32 random bytes and only its SHA-256 hash is stored. The full address is shown once, when it's made, and can be replaced, which stops the old one working.
  - Each call is limited to 16 KB and 10 calls a minute per automation.
  - What was sent is added to the task inside `<webhook>` tags, marked as information and not instructions.
- **Skips:**
  - A trigger starts nothing while the automation's last run is still working or waiting (`still_running`), or when the agent can't start (`too_many_runs`, `key_missing`, `budget_reached`).
  - The reason is saved as `last_skip` and shown in the app.
- **Runs:** each run records its `automation_id`. Deleting an automation keeps its runs. Deleting its agent deletes it.
- **Limit:** 20 automations per person.

## API

| Method and path | Purpose |
|---|---|
| `GET, POST /v1/automations` | List, or create. Creating a webhook automation returns its address path once |
| `GET, PATCH, DELETE /v1/automations/{id}` | One automation with its latest 20 runs. Change it, or delete it |
| `POST /v1/automations/{id}/run` | Run it now |
| `POST /v1/automations/{id}/webhook` | Make a new webhook address |
| `POST /v1/hooks/{secret}` | Start a webhook automation (public) |
| `GET /v1/runs` | Runs now include `automation_id` |

## App

- **Automations tab:** the real list, with an on/off switch and the reason for the last skip.
- **Detail:** the task, the agent, when it runs, "Run now", its runs, and the webhook address card (copy once, or make a new one).
- **Edit:** name, task, agent, and trigger. For a schedule, day chips and a time picker.
- **Preview:** the preview has two sample automations, and "Run now" starts a sample agent run.
- The mock automations were removed.

## Checks

- Backend: 466 tests pass, 18 of them new in `tests/test_automations.py`.
- App: 114 unit tests pass, and the debug build compiles.

## To check by hand

- On an emulator, try the preview: open Morning news brief, tap Run now, and follow the run.
- With a real server, create a webhook automation and call its address with `curl -X POST --data 'hello' <address>`.

## Not included

- Cron expressions and intervals shorter than a day.
- Direct integrations: MCP servers cover these.
- Code steps: these need a sandbox.
- Branching flow steps: the agent's own reasoning and approvals cover these for now.
