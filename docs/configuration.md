# Configuration

## Properties (`crr.*`)

| Property | Default | Meaning |
| --- | --- | --- |
| `crr.app.title`, `crr.app.tagline`, `crr.app.login-hint` | `Assistant`, … | Shown by the bundled UI (`GET /v1/app`) |
| `crr.app.domain-hint` | `self-service` | Folded into the classifier's intent question ("a telecom self-care assistant") |
| `crr.auth.password` | `1234` | Shared demo password (`DemoIdentity`) |
| `crr.classifier.provider` | `auto` | `auto` (Jev with a key, else local), `jev`, `local`, `none` |
| `crr.classifier.jev.base-url` / `api-key` / `model` / `timeout-ms` | `https://api.typesafe.ai`, blank, `jev-1.13.0`, `800` | Jev client |
| `crr.router.min-confidence` / `min-gap` / `escalate` | `0.50`, `0.15`, `0.80` | Rules 3, 4 and 1 — calibrate on labelled messages |
| `crr.router.handoff-intents` | `human.request,account.security` | Always rule 1; the flow builder cannot bind them |
| `crr.router.urgent-intents` | `account.security` | Handoffs raised as urgent |
| `crr.router.fallback-agent` | `general_assistant` | Rule 7 |
| `crr.llm.mode` | `live` | `live` (Gemini) or `mock` (scripted; tests) |
| `crr.llm.api-key` / `model` | blank, `gemini-3.8-flash` | Gemini via ADK; blank key → no agents built |
| `crr.llm.max-calls-per-turn` / `turn-timeout-seconds` | `4`, `20` | Budgets |
| `crr.guard.currency-prefixes` / `currency-suffixes` | `₹,Rs.,Rs,INR,$,US$,USD,€,EUR,£,GBP` / `rupees,/-,dollars,…` | What the reply validator reads as money |
| `crr.messages.*` | see `config/Messages.java` | The pipeline's own wording: `chips-fallback`, `clarify`, `ask-record` (`{noun}`), `redirect`, `handoff`, `handoff-urgent`, `tree-handoff` (`{ticket}`), `agent-unavailable`, `validator-rejected`, `templated-notice` (`{code}`), `retry`, `resolved-yes`, `back-to-it` |
| `crr.debug.enabled` | `false` | Debug toggle, `/diagnostics`, `/trace`, the in-memory log tail |
| `crr.mcp.server-name` / `instructions` | `crr-assistant`, … | What MCP clients see |

The examples map the familiar environment variables onto these (`GEMINI_API_KEY`, `TYPESAFE_API_KEY`,
`GEMINI_MODEL`, `CLASSIFIER_PROVIDER`, `CRR_DEBUG`, …) and import an optional `secrets.properties`.

## JSON files (`resources/crr/`)

### intents.json
```json
{"key": "order.where_is_my_order", "description": "Asks where an order is, or says it has not arrived",
 "chipLabel": "Track my order", "examples": ["Where is my package?", "My order still hasn't arrived"]}
```
`out_of_scope` and `continue_flow` are required. Intents with a `chipLabel` are the issue chips.

### bindings.json
```json
{"intent": "card.declined", "handler_type": "TREE", "handler_id": "card_declined", "tree_version": 1,
 "conditions": {"record_type": "CREDIT"}, "priority": 100, "rollout_pct": 50, "status": "PUBLISHED"}
```
Business flows publish at priority 200, so they outrank these.

### trees/*.json
See [architecture.md](architecture.md#layer-3--decision-trees) and the examples.

### agents.json
```json
{"name": "product_advisor", "description": "…", "instruction": "agents/product_advisor.md",
 "tools": ["get_purchase_history", "get_catalogue"], "button": {"label": "Browse the shop", "screen": "catalogue"}}
```

### vocabulary.json
```json
{"checks":  [{"id": "ships_late", "label": "The order ships in more than a few days", "group": "Order",
              "appliesTo": "ANY", "tool": "get_order",
              "condition": {"field": "ships_in_days", "op": "gt", "value": "$days"},
              "daysLabel": "days or more until it ships"}],
 "details": [{"label": "Expected delivery", "group": "Shipping", "appliesTo": "ANY",
              "tool": "get_shipment_tracking", "field": "eta_display"}],
 "buttons": [{"id": "RETRY_PAYMENT", "label": "Retry payment", "screen": "checkout", "params": {}}]}
```
`appliesTo` is `ANY` or a record kind; `"$days"` is replaced by the number business types; a label
containing "a few days" reads "5 days" once filled.

### flow-samples.json
`[{id, title, summary, content: {name, description, issues, records, checks, otherwise}}]` — the flow
builder's form content.

### users.json
`[{"username": "maya", "name": "Maya", "accountId": "ACC2001"}, {"username": "admin", "name": "…", "role": "BUSINESS"}]`
— tokens are `token-<username>`.
