# Orchestrator capability analysis

Date: 2026-11-04

## Scope and limits

| Product | Commit analysed | Commit date | License |
|---|---|---|---|
| LangGraph | `ec72ddf3c28f` | 2026-11-03 | MIT |
| CrewAI | `45e141a45e6e` | 2026-11-04 | MIT |
| n8n (cli 2.47.0) | `273025907066` | 2026-11-04 | Sustainable Use License, plus Enterprise License for `.ee` files |

- **Method:** static reading of public source: file layout, public APIs, schemas, routes and package manifests.
- **Not run:** none of the products were executed, so capabilities below are what the code contains, not behaviour that was tested.
- **REA:** not used for this overview. Shipped-package findings, gathered phase by phase, are in [reverse-engineering-log.md](reverse-engineering-log.md).
- **Maturity:** a feature being in the source does not mean it is stable or on by default. n8n 2.46.5 does ship `chat-hub`, `agents`, `instance-ai` and `engine-v2`, but whether they are on by default is unconfirmed.
- **n8n `.ee` files:** only their filenames were seen. Their contents were not opened.
- **Depth:** large subsystems were sampled, not read line by line.

## Summary

Each product is strongest at a different layer:

- **LangGraph:** the engine. It keeps long-running work reliable and resumable.
- **CrewAI:** the team model. It makes groups of agents simple to define and direct.
- **n8n:** the product. It connects to outside services and gives people a visual way to use them.

None of the three contains an Android app or a chat-export importer (checked by file and string search). Those are the openings for Orchestrator, alongside a design that treats agents and automation as one thing.

n8n already overlaps with the idea more than expected. Its source has a Chat Hub (multi-provider chat) and an agent system that connects to messaging channels. Orchestrator's edge therefore has to be mobile-first, personal use and imported history, not simply "chat plus automation".

## What each product does

### LangGraph: reliable execution

| Capability | Evidence |
|---|---|
| Graph of nodes, edges, conditional routing and entry points | `StateGraph` in `graph/state.py` |
| Step-based execution engine modelled on Pregel | `pregel/main.py`, `pregel/_loop.py` |
| Saved checkpoints, with `sync`, `async` and `exit` durability modes | `types.py:98`, `BaseCheckpointSaver` |
| Pause for a person, then resume | `interrupt()`, `Command(resume=...)` |
| View history and edit past state | `get_state_history`, `update_state` |
| Thread copy, pruning and deletion | `copy_thread`, `prune`, `delete_thread` |
| Run the same node in parallel, map-reduce style | `Send`, `types.py:738` |
| A node chooses what runs next, including in a parent graph | `Command(goto, graph=PARENT)`, `types.py:833` |
| Seven stream modes, including token-by-token messages | `StreamMode`, `types.py:131` |
| Per-node retry, timeout and cache policies | `RetryPolicy`, `TimeoutPolicy`, `CachePolicy` |
| Long-term memory store with namespaces, search and TTL | `store/base`: `SearchOp`, `IndexConfig`, `TTLConfig` |
| Postgres and SQLite persistence, plus a conformance test suite | `libs/checkpoint-*` |

Gaps:
- No visual builder, end-user chat app or library of business integrations.
- No MCP or A2A references in the core or prebuilt packages. Integration has to be added around it.
- The deployment server is not in this repo. The CLI builds on a separate `langgraph-api` image and references a license module, so its terms need checking before relying on it. The MIT library can be used with our own API.

### CrewAI: agent teamwork

| Capability | Evidence |
|---|---|
| Agents defined by role, goal and backstory | README, `crew.py` |
| Sequential and hierarchical processes, with a manager agent | `process.py`, `manager_agent`, `manager_llm` |
| Agents delegate work and ask each other questions | `DelegateWorkTool`, `AskQuestionTool` |
| Planning step, plus planner/observer and step executor | `planning`, `agents/planner_observer.py` |
| Event-driven Flows: start, listen, router, and/or conditions | `flow/dsl/` |
| Flows that call code, tools, agents, crews, scripts and loops | `flow_definition.py` |
| Flows as serializable definitions, independent of Python authoring | `flow_definition.py` |
| Human feedback that can pause, resume and distil lessons | `human_feedback.py`, `async_feedback/` |
| Unified memory with scopes, recall, forget and categories | `memory/unified_memory.py` |
| Knowledge sources and RAG (Chroma, Qdrant) | `knowledge/`, `rag/` |
| Checkpoint, resume and fork (JSON and SQLite providers) | `state/provider/`, `Crew.from_checkpoint`, `Crew.fork` |
| MCP, A2A, skills, LLM and tool hooks, about 20 event type modules | `mcp/`, `a2a/`, `skills/`, `hooks/`, `events/types/` |
| Adapters for LangGraph and OpenAI Agents | `agents/agent_adapters/` |
| Task guardrails, conditional tasks, rate limits, usage metrics | `tasks/`, `max_rpm`, `usage_metrics` |
| Tool library of 84 directories (some are shared helpers or vendor variants) | `crewai-tools` |

Gaps:
- The consensus process is only a `TODO` in `process.py`.
- Its commercial control plane (AMP) sits outside the open-source framework.
- It collects anonymous telemetry unless `OTEL_SDK_DISABLED=true` is set. Any public product using it must disclose or disable this.
- Heavy dependencies, including Chroma, LanceDB, Qdrant and an exactly bounded LiteLLM range, are large for a service that only needs the team model.

### n8n: automation product

| Capability | Evidence |
|---|---|
| Visual workflow editor | `packages/frontend/editor-ui` |
| Large integration catalogue: 308 node directories, 412 credential files, 105 trigger nodes | `packages/nodes-base`; README claims 1500+ integrations |
| Triggers: webhook, schedule, form, chat, error, MCP | `nodes-base/nodes`, `nodes-langchain/nodes/trigger` |
| Flow control: If, Switch, Merge, batches, Wait, sub-workflows | `nodes-base/nodes` |
| Wait by time, specific date, webhook or form | `Wait.node.ts` |
| JavaScript and Python code steps in task runners | `Code`, `@n8n/task-runner-python` |
| Queue mode with workers, concurrency limits, execution pruning | `cli/src/scaling`, `cli/src/concurrency`, `executions.config.ts` |
| A newer step-based engine with queues and resume tokens | `@n8n/engine`, `modules/engine-v2` |
| **Chat Hub:** at least 14 LLM providers, plus workflow agents and custom agents | `api-types/src/chat-hub.ts:23,75` |
| Chat actions: send, edit, regenerate, stop, reconnect, attachments, agent files, semantic search | `chat-hub.controller.ts` |
| Message history that keeps retries and revisions | `retryOfMessageId`, `revisionOfMessageId` |
| **Agents:** sub-agents, scheduled tasks, workflows as tools | `modules/agents` |
| Agent channels: Discord, Linear, Slack, Teams, Telegram, WhatsApp, n8n chat | `agents/integrations/platforms` |
| Episodic and observation memory | `@n8n/agents/src/runtime/memory` |
| Budget guardrails, redaction, sandboxed workspaces (Daytona) | `runtime/guardrails`, `workspace/sandbox` |
| Agent evaluations: correctness, tool-call accuracy and others | `@n8n/agents/src/evals` |
| AI assistant for building and repairing workflows | `@n8n/instance-ai`: `workflow-builder`, `self-healing` |
| MCP as both client and server | `nodes-langchain/nodes/mcp`, `modules/mcp` |
| Real-time collaboration foundations | `@n8n/crdt` |

Gaps:
- No Android project in the repo.
- Licensing prevents reuse in a commercial product (next section).
- The workflow-first, instance-based setup looks aimed at teams and self-hosters, not consumers. This is an inference from the structure, not something stated in the code.

## Licensing

This is an engineering reading, not legal advice. Have a lawyer confirm before public launch.

- **LangGraph and CrewAI (MIT):** code can be used and modified commercially if the copyright and license notice is kept.
- **n8n Sustainable Use License:** use or modification is limited to "your own internal business purposes or for non-commercial or personal use", and distribution only "free of charge for non-commercial purposes". This also applies to the `@n8n/*` packages checked: `agents`, `instance-ai`, `chat-hub`, `workflow-sdk`, `engine`, `scheduler`, `crdt` and `app-sdk`.
- **n8n `.ee` files:** production use needs an n8n Enterprise license.

Rules for this project:
1. Do not copy, port or depend on n8n code, including nodes and `@n8n/*` packages.
2. Use n8n only as a reference for which capabilities users expect. Write the design and code independently.
3. Don't use n8n, LangGraph or CrewAI names as product branding.
4. Consider having people who haven't read n8n source write the workflow engine, if a lawyer advises a stricter clean-room process.
5. Keep third-party license notices for all MIT code.

## Best of each

| Layer | Take the idea from | Orchestrator approach |
|---|---|---|
| Durable execution, pause and resume | LangGraph | Use the library |
| Streaming, time travel | LangGraph | Use the library; expose as "rewind" in the app |
| Team model: roles, manager, delegation | CrewAI | Build a small layer on LangGraph, borrowing MIT patterns |
| Flow definition format | CrewAI, n8n | Own JSON format |
| Scoped memory | CrewAI, LangGraph | Build on the LangGraph store |
| Triggers and flow-control concepts | n8n | Independent implementation |
| Integrations | n8n's breadth | MCP first, then a small set of direct integrations |
| Unified chat, message branching | n8n Chat Hub | Independent, mobile-first implementation |
| Agents in messaging channels | n8n | Later phase |
| Budgets, redaction, sandboxing | n8n | Independent implementation, from the first release where relevant |
| Build workflows by asking in chat | n8n | Independent implementation, phone-friendly |

## Where Orchestrator can win

1. **One model for chats, agents and automations.** A chat can become a saved automation, and an automation can pause and ask a question in chat.
2. **Mobile-first control.** Approve a step, see progress and rewind from a phone. Canvas editors are poor on small screens, so workflows should be created through conversation and shown as a simple step list.
3. **Your whole AI history in one place.** Imported chats become searchable and usable as context for any provider.
4. **Compare and hand off between providers.** Send one prompt to several models, or move a conversation between them.
5. **Cost control per person.** Budget limits are essential when people use their own API keys.

## Recommended architecture

Android cannot host this alone. LangGraph and CrewAI are Python, n8n is Node.js, and long-running work and webhooks need an always-on server. Android also restricts background work.

```text
Android app (Kotlin, Compose)
  Chats, approvals, run status, push notifications
        |  HTTPS and streaming
Backend API (Python)
  Accounts, encrypted key vault, chat storage, importers
        |
Orchestration layer
  Own flow format -> compiled to LangGraph graphs
  Node types: LLM, agent, team, tool, condition, human approval
  Triggers: webhook, schedule, chat
        |
Provider layer: Claude, ChatGPT, Gemini and others
Tool layer: MCP servers and direct integrations
Storage: Postgres (checkpoints, chats, memory, vectors)
```

Key recommendations:
- **Python backend with LangGraph as the engine.** It is the strongest reusable piece and is MIT licensed.
- **Don't depend on the CrewAI package at first.** Its team model is small enough to build on LangGraph, avoiding two overlapping runtimes and a heavy dependency set. Revisit if we need its tool library.
- **API keys never go in the Android app.** Store them encrypted on the server.
- **Treat imported chats, web pages and tool results as untrusted.** They can carry prompt injection.
- **Run user code only in an isolated sandbox.** Leave code steps out of the first release.

## Chat import limits

Provider APIs generally don't expose a person's consumer chat history (for example, their ChatGPT app conversations). This comes from general knowledge, not this source analysis, and should be confirmed per provider.

So live sync of existing app chats shouldn't be promised. Import depends on each person's data export, and those formats can change. We need real export samples from each provider before designing importers.

## Suggested build order

1. **Foundation:** backend, sign-in, encrypted key vault, Android connection.
2. **Unified chat:** Claude, ChatGPT and Gemini, with streaming, stop, regenerate and edit.
3. **Imports and search:** first importers and search across history.
4. **Durable agents:** LangGraph runs, tools through MCP, approvals by push notification, budgets.
5. **Teams:** roles, manager, delegation and shared memory.
6. **Automations:** schedule and webhook triggers, flow control, core integrations.
7. **Create by conversation:** describe an automation, review it as steps, then turn it on.
8. **Later:** messaging channels, evaluations, code steps, marketplace.

## Decisions

Made on 2026-11-04:

- **Backend:** Python.
- **First audience:** individuals.
- **Model usage:** people bring their own API keys first.

## Open questions

- What are the final product name and Android app ID? The current ID, `com.orchestrator.app`, is a placeholder and can't change after publishing.
- Should this analysis be confirmed by running the products? REA or a local n8n instance could check runtime behaviour and which features are actually released.
