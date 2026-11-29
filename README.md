# Classify, Route, Resolve

A configurable architecture for intent-driven assistants. A classifier scores every message, plain
code routes it, decision trees resolve the predictable requests, and LLM agents take only the
open-ended ones. The business layer — which request gets which answer — is configuration, so it
changes without a deploy.

This repository is the reference implementation of the article
[*Classify, Route, Resolve: A Configurable Architecture for Intent-Driven Assistants*](https://medium.com/@yatinadd/classify-route-resolve-a-configurable-architecture-for-intent-driven-assistants-e6017c64e092).
It was extracted from the Assistant tab of the DTDL case study and made domain-agnostic: one engine,
two example domains (telecom and e-commerce), no domain code in the engine.

```mermaid
flowchart LR
  M["Message"] --> C["1 · Classify<br/>one scoring call:<br/>intent, target record,<br/>wants_action, escalate"]
  T["Chip / option tap"] --> R
  C --> R["2 · Route<br/>7 ordered rules in code<br/>+ bindings table"]
  R --> TR["3 · Resolve, fixed<br/>decision tree (JSON)<br/>no LLM"]
  R --> AG["4 · Resolve, open<br/>LLM specialist<br/>with its own tools"]
  R --> H["Clarify · Which record? · Handoff · Redirect"]
  TR --> REG[("Read-only tool registry<br/>(also served over MCP)")]
  AG --> REG
```

Only box 4 calls an LLM. Chips and trees keep working with no model at all.

## Modules

| Module | What it is |
| --- | --- |
| [`crr-engine`](crr-engine) | The generic engine, as a Spring Boot auto-configured library: classifier (Jev, or an offline scorer), router, tree runner, LLM agents on Google ADK, reply validator and other guardrails, flow builder, debug trace, MCP server, and the bundled chat + flow builder UI. It imports no domain code — the Maven module boundary enforces that. |
| [`crr-example-telecom`](crr-example-telecom) | Telecom self-care: phone numbers as records, 14 tools (bills, prepaid plans, recharges, roaming, network), trees T1–T6, three agents. The DTDL Assistant, ported. Port 8080. |
| [`crr-example-commerce`](crr-example-commerce) | Online-shop support: orders as records, 9 tools (orders, payments, tracking, returns, refunds, catalogue), the article's `track_order` tree and four more, a product advisor. Port 8081. |

A domain supplies a `RecordDirectory`, its tool packs and JSON config under `resources/crr/`.
Everything else is the engine. See [docs/adding-a-domain.md](docs/adding-a-domain.md).

## Quick start

Requirements: Java 21+ and Maven 3.9+.

```bash
mvn test                      # 86 tests; no test calls a real LLM or classifier
mvn -DskipTests package
java -jar crr-example-telecom/target/crr-example-telecom-0.1.0-SNAPSHOT.jar     # http://localhost:8080
java -jar crr-example-commerce/target/crr-example-commerce-0.1.0-SNAPSHOT.jar   # http://localhost:8081
```

Sign in with a demo user (password `1234`):

| App | Customers | Business user |
| --- | --- | --- |
| Telecom | `yatin`, `ravi`, `neha`, `asha` | `admin` (flow builder) |
| Commerce | `maya`, `leo`, `zara` | `admin` (flow builder) |

**No keys needed.** Without a Jev key the offline `LocalClassifier` scores typed messages; without
a Gemini key the agent routes answer with templated replies built from the same tools. To use the
real services, put the keys in a `secrets.properties` at the repository root (it is gitignored) or
in the environment:

```properties
crr.classifier.jev.api-key=...      # or TYPESAFE_API_KEY
crr.llm.api-key=...                 # or GEMINI_API_KEY
```

## Try it

**Commerce — the article's walk-through.** Sign in as `maya` and type *my parcel still hasn't
arrived*. The classifier picks `order.where_is_my_order` but the target is unclear, so rule 5 asks
"Which order?". Tap the earbuds order: `track_order` v3 checks payment → order → tracking, finds the
carrier exception and answers with a *Report a problem* button. No LLM call. Turn on **Debug** to see
every step.

More: `leo` → *where is my camera lens* (the item name picks the order); `maya` → *I want to return
my running shoes*, then *they arrived broken* (a typed answer inside a tree); `zara` → *when will I
get my money back for the backpack*.

**Telecom.** `ravi` → *my internet is super slow since morning* → pick the postpaid number → the
Mumbai outage. `asha` → chip *Recharge not showing* → the queued plan. `ravi` → chip *Activate
roaming* → type *flying to the USA next week*.

**Flow builder — from AI to a fixed flow, no deploy.** Sign in as `admin`, *Start from a sample* →
*My numbers* (telecom) or *My orders* (commerce), try it on a demo customer, publish. That question
was answered by the general AI agent; from the next conversation it is a tree, answered in
milliseconds. *Take off* hands it back.

## API

| Endpoint | Purpose |
| --- | --- |
| `POST /v1/auth/login`, `GET /v1/me`, `GET /v1/app` | Sign-in, who am I, app branding |
| `GET /v1/chat/issues` | The issue chips |
| `POST /v1/chat/sessions` | New session `{intent?, record?, screen?}` |
| `POST /v1/chat/sessions/{id}/messages` | One turn `{text \| chipId \| optionId, debug?}` → SSE: `message`, `chips`, `button`, `handoff`, `notice`, `debug`, `done` |
| `GET /v1/chat/diagnostics`, `GET /v1/chat/sessions/{id}/trace` | Debug mode |
| `GET /v1/admin/tools`, `/config`, `/analytics` | Read-only views |
| `/v1/admin/flows/**` | Flow builder (business users only) |
| `POST /mcp` | The tool registry over MCP (streamable HTTP), bearer token per request |

## Documentation

- [docs/architecture.md](docs/architecture.md) — the four layers, one turn end to end, guardrails, failure modes, and where each lives in the code
- [docs/adding-a-domain.md](docs/adding-a-domain.md) — bring the pattern to your own domain
- [docs/configuration.md](docs/configuration.md) — every property and every JSON file
- [docs/debug-mode.md](docs/debug-mode.md) — the per-turn trace and the failures it names

## Origin

Extracted from the DTDL case study (`dtdl-case-study`), whose Assistant tab first implemented
this design for one telecom domain. The extraction generalised the telecom-only pieces — phone
numbers became *records*, prepaid/postpaid became *record kinds*, the flow builder's vocabulary,
agents, messages and currency became configuration — and added the offline classifier and the
e-commerce domain to prove the engine has no domain left in it.
