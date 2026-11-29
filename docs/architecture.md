# Architecture

Every turn passes through four layers, and only the last may call an LLM.

| Layer | What it does | LLM? | Who changes it | Code |
| --- | --- | --- | --- | --- |
| 1. Classify | Scores the message against the intent catalogue; picks the record it is about; flags *wants action* and *escalate* | A classification model, one call per typed message | Product adds intents (description + examples) | `classify/` — `IntentClassifier`, `JevClassifier`, `LocalClassifier` |
| 2. Route | Seven ordered rules turn the scores into one outcome; a bindings table maps intent → handler | No | Business edits bindings; engineering owns the rules | `route/Router` |
| 3. Resolve, fixed | Decision trees: JSON ladders of checks and replies over read-only tools | No | Business, through the flow builder | `agent/TreeRunnerAgent`, `builder/` |
| 4. Resolve, open | Specialist LLM agents, each with a filtered set of tools | Yes | Engineering (instruction files, tool lists) | `agent/ChatAgents`, `agents.json` |

All four read data through one `ToolRegistry`: read-only tools scoped to the signed-in user. The
same registry is served over MCP (`mcp/McpServerConfig`), so an external agent sees exactly what the
internal agents see.

## The domain seam

The engine knows a domain only through these:

| Piece | Kind | What it gives the engine |
| --- | --- | --- |
| `RecordDirectory` | Java interface (required) | The user's records (numbers, orders, cards…): id, kind, status, masked label, full display, classifier facts; the record noun; the tool parameter that carries a record id |
| `ToolRegistry.ToolPack` | Java beans (required) | The read-only tools, each with typed params and documented output fields |
| `resources/crr/*.json` | Config (required) | `intents.json`, `bindings.json`, `trees/*.json`, `agents.json` + `agents/*.md`, `vocabulary.json`, `flow-samples.json`, `users.json` |
| `TemplatedAnswers` | Java interface (optional) | Deterministic answers for agent routes when the LLM fails or has no key |
| `ToolDocs` | Java interface (optional) | Titles, examples and a guide for MCP clients |
| `Identity` | Java interface (optional) | Token → user; the default reads `users.json` |
| `crr.*` properties | Config | Thresholds, wording, currency tokens, LLM and classifier settings |

## One turn

```mermaid
sequenceDiagram
  participant UI
  participant API as ChatService
  participant O as Orchestrator (no LLM)
  participant C as Classifier
  participant R as Router
  participant T as Tree runner (no LLM)
  participant A as LLM agent
  participant G as Guardrails
  UI->>API: POST /messages {text}
  API->>O: ADK Runner, one invocation
  O->>C: state: message, history, waiting question, records as o1/o2 + facts
  C-->>O: intent + confidence + runner-up + gap + target + escalate
  O->>R: route(classification)
  R-->>O: Handoff | ResumeTree | Clarify | AskRecord | RunTree | RunAgent | Redirect
  alt RunTree
    O->>T: tree id + pinned version + record
    T-->>API: envelopes (message, button, chips…)
  else RunAgent
    O->>A: instruction + filtered tools
    A-->>API: text
    API->>G: reply validator (every figure backed by a tool result)
  end
  API->>G: reveal the user's own records in full
  API-->>UI: SSE events, then done
```

Taps skip the classifier: a chip names its intent (the router starts at rule 5), an option answers
the waiting tree step, a record chip (`rec:<id>`) answers "Which order?".

## Layer 1 — classify

One call answers four questions: `intent` (a choice with a full probability distribution),
`target` (which of the user's records, or *unclear*), `wants_action` and `escalate` (yes/no scores).
Records never leave the server raw: each becomes a short ref (`n1`, `o1`) with a masked label and a
few tie-breaking facts from `RecordDirectory.classifierFacts`, cached 60 s per account.

`crr.classifier.provider` picks the implementation:

- `jev` — TypeSafe Jev, a decision model. Under a second, one retry, then the issue chips.
- `local` — `LocalClassifier`, an offline word-overlap scorer over the intent examples. It returns a
  real distribution so the router's rules behave the same; words naming one of the user's records
  pick the target and count as the single word `item` for intent scoring. A stand-in for keyless
  demos and tests, not a replacement for a trained model.
- `auto` (default) — Jev when a key is set, otherwise local. `none` — always the chips.

The same model maps typed answers inside a tree onto the waiting step's options (`mapOption`).

## Layer 2 — route

| # | Rule | Outcome |
| --- | --- | --- |
| 1 | escalate ≥ 0.80, or a handoff intent (`crr.router.handoff-intents`) | Human handoff; urgent for `crr.router.urgent-intents` |
| 2 | `continue_flow` and a tree is waiting | Resume that tree |
| 3 | confidence < 0.50 | Clarify: top 3 intents as chips |
| 4 | gap < 0.15 and the top two go to different handlers | Clarify: those two |
| 5 | a candidate binding needs a record and none was resolved | "Which order?" with only the eligible records; one eligible → picked without asking; none → fallback agent |
| 6 | a published binding matches intent, conditions (`record_type`, `record_status`) and rollout | Run that tree or agent |
| 7 | no binding | `crr.router.fallback-agent`; `out_of_scope` → templated redirect |

Rollout is hashed on the session id. A higher-priority binding with no conditions hides everything
below it, so a business flow for all records never triggers "Which one?" just because the narrower
built-in it replaced needed a record.

## Layer 3 — decision trees

A tree is a header (`id`, `version`, `needs: ["record"]`, `fallback`) plus an ordered list of steps.
Steps run top to bottom unless one says `goto` or `end`.

| Role | Step | Does |
| --- | --- | --- |
| Routing | `check` | Calls a tool; the first `when` condition that matches jumps; no match falls through |
| Routing | `ask` | Question + option chips; each option may jump; `save_as` keeps the answer |
| Acting | `inform` | Templated message, then carries on |
| Acting | `action` | Message + a button that opens an app screen; the user confirms there |
| Acting | `resolve` | "Did this help?"; *no* → `on_no` (usually the fallback) |
| Acting | `handoff` | Ends the tree; the ticket carries every finding |

Conditions are `{field, op, value}` with `all`/`any`; ops `eq ne gt gte lt lte in exists`; fields
come from the step's tool output or `record.type` / `record.status`. Templates `{{step.field}}` fill
only from tool results and saved answers. The runner stops at the first ask/action/resolve/end (max
30 steps a turn), pins the tree version per conversation, keeps an interrupted tree on a stack of
two, falls back after two unmatched typed answers, and drops a waiting tree after 30 minutes idle.

**Publish gates** (`config/TreeValidator`), at startup and on every publish: schema, every goto
exists, no loops, every path ends, every tool is in the registry, every condition field and template
placeholder exists in that tool's documented output. A failing tree stops startup.

## Layer 4 — LLM agents

The whole assistant is one ADK agent tree: the orchestrator (custom agent, no LLM) at the root, the
tree runner and the `agents.json` specialists under it, one Runner. Routing never depends on an LLM.
Each specialist gets its own instruction file and only its listed tools (`[]` = all). The
`AdkToolAdapter` takes the user from the session (never from the model), injects the routed record
when the model omits it, caps a reply at 20 tool calls, and records every result for the validator.
Without an LLM key the agents are not built; their routes use `TemplatedAnswers` or the chips.

## Guardrails (in code, not prompts)

- **Every figure needs evidence.** `guard/ReplyValidator` extracts money, data sizes and dates from an
  LLM reply and checks each *value* against the turn's tool results (`$249`, `USD 249` and `249 dollars`
  are one value; `1536 MB` is `1.5 GB`). Currency tokens are properties. Unbacked → a safe message.
- **No derived numbers** — agents are told to compare in words; computed figures fail the validator.
- **Read-only, user-scoped tools**; identity from the token; `ToolSupport.ownRecord` refuses records
  not on the account.
- **The bot never acts** — buttons only name a screen.
- **Identifiers stay masked for the model** — the model sees "order ending 4821"; `guard/RecordReveal`
  expands it only on the way to the user's own screen; history keeps the masked form.
- **Budgets** — 20 tool calls a reply, `crr.llm.max-calls-per-turn`, `crr.llm.turn-timeout-seconds`.

| Failure | What the user gets |
| --- | --- |
| Classifier down (after one retry) | Issue chips |
| Classifier down while mapping a typed answer | Plain label match, else the options again |
| LLM error or over budget | The route's templated answer + a notice, else the chips |
| A tool fails inside a tree | The step's `on_error`, else the tree's fallback |
| Config fails validation | The app does not start |

## The flow builder

Business composes flows in product words — *which requests, which records, check in order, reply,
otherwise* — from `vocabulary.json` (checks → tool + condition, details → tool field, buttons →
screen), each entry verified against tool outputs at startup. `builder/FlowCompiler` turns a flow
into ordinary tree JSON plus bindings at priority 200; `FlowValidator` reports problems in plain
words and then runs the same tree gates; *Try it* (`FlowSimulator`) runs the draft read-only against
a demo customer with the runner's own matching and rendering; *Publish* adds an immutable version and
swaps the bindings atomically (`ChatConfig.publish`). Running conversations finish on their version.
Flows are in memory (`FlowStore`); persisting them means replacing that one class.

## Package map (`com.crr.engine`)

| Package | Contents |
| --- | --- |
| `spi` | `RecordDirectory`, `TargetRecord`, `TemplatedAnswers`, `ToolDocs` |
| `tools` | `ChatTool`, `ToolParam`, `ToolRegistry`, `Tools`, `ToolSupport` |
| `classify` | `IntentClassifier`, `JevClassifier`, `LocalClassifier`, `ClassifierConfig` |
| `config` | `ChatConfig` (live config store), `ChatConfigModel`, `TreeValidator`, `Messages` |
| `route` | `Router` |
| `session` | `ChatSessions` |
| `agent` | `OrchestratorAgent`, `TreeRunnerAgent`, `ChatAgents`, `AdkToolAdapter`, `StreamMergingGemini`, `MockGemini`, `ModelTraceCallbacks` |
| `guard` | `ReplyValidator`, `RecordReveal` |
| `builder` | `FlowCatalog`, `FlowCompiler`, `FlowValidator`, `FlowSimulator`, `FlowService`, `FlowStore`, `FlowSamples` |
| `admin`, `debug` | `ChatAnalytics`, `Handoffs`; `ChatTrace`, `LogTail`, `RootCause`, `Diagnostics` |
| `auth`, `api`, `web`, `mcp` | `Identity`/`DemoIdentity`/`AuthInterceptor`; errors; controllers; MCP server |
