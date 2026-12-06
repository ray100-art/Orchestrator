# Phase 4 plan: agents

Date: 2026-12-06
Status: built on 2026-12-06. Checking with real provider keys and a real MCP server is still needed (see the end).

Based on [capability-analysis.md](capability-analysis.md) (build order item 4) and [phase-3-plan.md](phase-3-plan.md).

## Goal

A person can set up an agent with their own key, give it tools from MCP servers, hand it a task, and approve each important step from their phone. It can't spend more than they allow.

Phase 4 is complete when all of this works on an emulator against a local backend:

1. Add an MCP server by its address and see the tools it offers.
2. Create an agent: a name, instructions, a provider and model, which tool servers it may use, and a monthly token budget.
3. Give the agent a task and watch its steps appear: what it thought, which tools it used and what came back, and its answer.
4. When the agent wants to use a tool from a server marked "ask first", the run pauses. The person sees exactly what will be sent, then approves or declines it. A declined step is reported to the agent, which carries on without it.
5. Stop a run at any point.
6. A run survives a server restart. It carries on from its last saved step, without repeating finished tool calls.
7. A run stops with a clear message when the agent's monthly budget, the run's step limit or its time limit is reached.
8. One user can't see, start, approve or stop another user's agents, runs or tool servers, proven by automated tests.
9. Backend and Android tests all pass.

**Not included:** push notifications (they need a Firebase project the person must create; the app shows waiting approvals with a badge instead), teams of agents (phase 5), schedules and webhooks (phase 6), rewinding a run to an earlier step, MCP servers that need OAuth sign-in, and budgets in money rather than tokens (that needs a dependable price list for every model).

## Study

Checked in the installed packages on 2026-12-06.

- **LangGraph 1.2.25.** `StateGraph` with `interrupt()` and `Command(resume=…)` does what approvals need. A node that calls `interrupt()` runs again from its start when resumed, so the approval node does nothing else. Runs are given their services through `context=`, so nothing secret is saved in a checkpoint.
- **Checkpoints.** The official Postgres saver uses psycopg, whose async mode can't run on Windows' default event loop, where this project is developed. Orchestrator has its own saver on the existing SQLAlchemy and asyncpg stack instead. It follows `InMemorySaver`: checkpoints, channel values by version, and pending writes, in three tables created by an Alembic migration. Each row belongs to a run and goes when the run is deleted.
- **MCP Python SDK 2.3.0.** `mcp.Client` over `streamable_http_client`, with an `httpx2` client for the timeout and an optional bearer token. Redirects are followed only within the server's own origin. Tests use the SDK's in-process `MCPServer`.
- **Provider tool calling**, non-streaming. Anthropic Messages (`tool_use` and `tool_result` blocks), OpenAI Responses (`function_call` and `function_call_output` items, with `reasoning.encrypted_content` included because nothing is stored at OpenAI), and Google `generateContent` (`functionCall` and `functionResponse` parts, with `parametersJsonSchema`). Each provider's own record of a model turn is kept and sent back unchanged, so reasoning items and Gemini's thought signatures survive between steps.

## API

| Method and path | Purpose |
|---|---|
| `GET, POST /v1/tool-servers` | List, or add an MCP server: name, `https` address, optional token, and whether to ask first. Adding connects and lists its tools |
| `PATCH, DELETE /v1/tool-servers/{id}` and `POST …/{id}/refresh` | Rename, change "ask first", remove, or list the tools again |
| `GET, POST /v1/agents` and `GET, PATCH, DELETE /v1/agents/{id}` | Agents, each with its tokens used this month |
| `POST /v1/agents/{id}/runs` | Start a run with a task |
| `GET /v1/runs?agent_id=` and `GET /v1/runs/{id}` | Runs, newest first, and one run with its steps |
| `POST /v1/runs/{id}/approval` | Approve or decline the waiting tool calls, then carry on |
| `POST /v1/runs/{id}/stop` and `DELETE /v1/runs/{id}` | Stop a run, or delete a finished one |
| `GET /v1/approvals` | Every run waiting for the person |

The app checks a running run every two seconds rather than streaming it: steps take seconds to minutes, and checking survives the app being closed and reopened.

## Data

- **tool_servers:** name, address, an optional token encrypted with the vault, "ask first" (on by default), and the tools last listed.
- **agents** and **agent_tool_servers:** instructions, provider and model, monthly token budget, whether it may search the person's chats, and its tool servers.
- **runs** and **run_steps:** status (`running`, `waiting`, `done`, `failed`, `stopped`), why it ended, the answer, the tool calls waiting for approval, tokens used; and each step as the app shows it.
- **usage_events:** now also records the agent and run, so the monthly budget can be counted.
- **agent_checkpoints**, **agent_checkpoint_blobs**, **agent_checkpoint_writes:** the saved LangGraph state.

## Safety

- Tool results, web pages and imported chats are untrusted. The agent's instructions say so, and every result is marked as data in the conversation.
- Tools on a server marked "ask first" never run without approval, and the person sees the exact arguments. The built-in chat search only reads, so it doesn't ask.
- In production, a tool server's address must be `https` and must not resolve to a private, loopback or link-local address, so the server can't be pointed at itself or its network. A name that changes what it resolves to between the check and the connection isn't caught; hosting should also block private ranges at the network level.
- Limits: 25 model calls and 30 minutes of work per run, 3 runs at a time per person, 20 tool servers per person, 50 KB per tool result, and the agent's monthly token budget.
- Keys and tokens are decrypted only for the call that needs them and are never put in a checkpoint or a log.

## How the app uses it

- **Agents tab:** agents and recent runs, with a bell showing how many runs are waiting.
- **Agent:** start a run, see its runs and its budget, edit or delete it.
- **Run:** steps as they happen, an approval card when it waits, and Stop.
- **Approvals:** every waiting run, approved or declined in place.
- **Settings, Tool servers:** add, check and remove MCP servers.

## Checks

- Backend: unit tests for each provider's tool-calling format, the checkpoint saver, and address checks; API tests with a scripted model and an in-process MCP server, including approval, decline, stop, budget, restart and ownership.
- Android: controller and gateway tests against fakes; the sample-mode flows in the instrumented tests.

## Still to check by hand

- A run with a real key for each provider, including a tool call, because the tool-calling formats were written from the providers' documentation.
- A real remote MCP server.
- The screens on an emulator.
