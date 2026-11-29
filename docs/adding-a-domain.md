# Adding a domain

The two examples are the template: copy `crr-example-commerce`, rename the package, and replace its
data, tools and config. Nothing in `crr-engine` changes.

## 1. List the requests

Take your top requests from support tickets or chat logs and mark each as a **checklist** (a tree) or
**needs reasoning** (an agent). Most are checklists.

## 2. Describe your records

Implement `RecordDirectory` — the one interface the engine needs:

```java
@Component
public class CardRecords implements RecordDirectory {
    public String noun()      { return "card"; }          // "Which card is this about?"
    public String toolParam() { return "card_id"; }       // tools with this param get the record id
    public List<Kind> kinds() { return List.of(new Kind("CREDIT", "credit"), new Kind("DEBIT", "debit")); }

    public List<TargetRecord> recordsOf(String accountId) {
        return cards.of(accountId).stream().map(c -> new TargetRecord(
                c.id(), c.type(), c.status(),
                "card ending " + c.last4(),                   // what the LLM sees
                c.network() + " •••• " + c.last4(),           // what the user sees
                c.type() + " card ending " + c.last4())).toList();   // classifier criteria
    }

    public Map<String, Object> classifierFacts(String accountId, TargetRecord r) {
        return Map.of("frozen", cards.isFrozen(r.id()));      // tie-breakers for the classifier
    }
}
```

Keep the masked label in the form "… ending 1234": `RecordReveal` expands exactly that pattern for
the user's own records.

## 3. Build read-only tools

One or more `ToolRegistry.ToolPack` beans. Each tool has typed parameters and **documents every output
field** — trees, the flow builder and the validator all check against that contract. Return display
fields ready to quote (`"$249.00"`, `"17 Nov 2026"`), and call `ToolSupport.ownRecord(...)` first in
any tool that takes a record.

```java
tool("get_card_status", "Whether a card is active, frozen or blocked, and its limits.",
     Map.of("card_id", ToolParam.required("string", "The card, e.g. its last 4 digits")),
     out("status", "ACTIVE, FROZEN or BLOCKED", "limit_left_display", "spending left this month", …),
     (accountId, args) -> { var card = ownRecord(records, accountId, args.get("card_id")); … });
```

## 4. Write the config (`src/main/resources/crr/`)

| File | Content |
| --- | --- |
| `intents.json` | `key`, one-line `description` (sent to the classifier as the criteria), `examples`, optional `chipLabel`. Include `out_of_scope`, `continue_flow` and a human-handoff intent. More examples make the offline classifier better too. |
| `trees/*.json` | Hand-written trees for the top checklist requests (see the examples) |
| `bindings.json` | intent → `TREE` (+ `tree_version`) or `AGENT`, optional `conditions` (`record_type`, `record_status`), `priority`, `rollout_pct`, `status` |
| `agents.json` + `agents/*.md` | Specialists only where reasoning pays, each with a short tool list and an optional next-step `button`; a `general_assistant` with `"tools": []` catches the rest |
| `vocabulary.json` | The flow builder's checks, details and buttons, in product words (optional) |
| `flow-samples.json` | Ready-made flows for demos (optional) |
| `users.json` | Demo users for `DemoIdentity` — or provide your own `Identity` bean |

Startup validates all of it: a tree that fails its gates, a binding to an unknown tree or agent, a
vocabulary entry naming a missing tool field — the app refuses to start and says why.

## 5. Set the properties

At least `crr.app.title`, `crr.app.domain-hint`, `crr.guard.currency-prefixes`/`-suffixes`, and the
`crr.messages.*` you want in your own voice. See [configuration.md](configuration.md).

## 6. Optional extras

- `TemplatedAnswers` — deterministic answers per agent when the LLM is down or keyless.
- `ToolDocs` — titles, example arguments and a guide for MCP clients.
- Your own `IntentClassifier` bean replaces the built-in providers.

## 7. Test it

Extend `com.crr.engine.testing.ChatTestSupport` (from the engine's test-jar) with
`@SpringBootTest(properties = {"crr.llm.mode=mock", "crr.llm.api-key=", "crr.classifier.provider=local"})`
and drive conversations with `chip(...)`, `text(...)`, `option(...)`. `MockGemini.Control` scripts the
model: `failNext("429 …")`, `answerNext("text with an invented $9.99")`.

Then ship the guardrails, open the flow builder once the vocabulary covers what business asks for, and
let analytics (`unmatchedMessages`, per-step counts) show which agent-handled requests should become
flows next.
