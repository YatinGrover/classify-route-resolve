package com.crr.engine.route;

import com.crr.engine.classify.IntentClassifier.Classification;
import com.crr.engine.config.ChatConfig;
import com.crr.engine.config.ChatConfigModel.Binding;
import com.crr.engine.config.ChatConfigModel.Tree;
import com.crr.engine.session.ChatSessions.ChatSession;
import com.crr.engine.spi.RecordDirectory;
import com.crr.engine.spi.TargetRecord;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The router: seven ordered rules in plain code plus the bindings lookup; the first rule that
 * matches wins. No LLM anywhere here — every decision is explainable from the classification
 * record and the published config.
 *
 * <pre>
 *   1  escalate ≥ 0.80, or a handoff intent (fraud, "talk to a person")    → human handoff
 *   2  continue_flow while a tree waits for an answer                      → resume that tree
 *   3  confidence &lt; 0.50                                                    → clarify: top 3 intents
 *   4  gap &lt; 0.15 and the top two go to different handlers                → clarify: those 2
 *   5  the handler needs a record and none was resolved                    → "Which order?"
 *   6  a published binding matches the intent, its conditions and rollout  → run that tree / agent
 *   7  no binding                                                          → the fallback agent;
 *                                                                            out_of_scope → redirect
 * </pre>
 * Chips skip rules 3 and 4: a tapped chip names its intent. Thresholds are properties.
 */
@Component
public class Router {

    /** Where one turn goes. Exactly one outcome per turn. */
    public sealed interface Outcome {
        /** Rule 1: human handoff, urgent for the urgent intents (e.g. account security). */
        record Handoff(String reason, boolean urgent) implements Outcome {
        }

        /** Rule 2: the waiting tree consumes the turn. */
        record ResumeTree() implements Outcome {
        }

        /** Rules 3 and 4: ask the user to pick an intent. */
        record Clarify(List<String> intents) implements Outcome {
        }

        /** Rule 5: ask which record, then come back with {@code intent}. */
        record AskRecord(String intent, List<TargetRecord> records) implements Outcome {
        }

        /** Rule 6, TREE binding. */
        record RunTree(Binding binding, Tree tree, String recordId) implements Outcome {
        }

        /** Rule 6 AGENT binding, or rule 7's fallback agent. */
        record RunAgent(String agent, String recordId) implements Outcome {
        }

        /** Rule 7 for out_of_scope: the templated redirect. */
        record Redirect() implements Outcome {
        }
    }

    private final ChatConfig config;
    private final RecordDirectory records;
    private final double minConfidence;
    private final double minGap;
    private final double escalateAt;
    private final Set<String> handoffIntents;
    private final Set<String> urgentIntents;
    private final String fallbackAgent;

    public Router(ChatConfig config, RecordDirectory records,
                  @Value("${crr.router.min-confidence:0.50}") double minConfidence,
                  @Value("${crr.router.min-gap:0.15}") double minGap,
                  @Value("${crr.router.escalate:0.80}") double escalateAt,
                  @Value("${crr.router.handoff-intents:human.request,account.security}") String handoffIntents,
                  @Value("${crr.router.urgent-intents:account.security}") String urgentIntents,
                  @Value("${crr.router.fallback-agent:general_assistant}") String fallbackAgent) {
        this.config = config;
        this.records = records;
        this.minConfidence = minConfidence;
        this.minGap = minGap;
        this.escalateAt = escalateAt;
        this.handoffIntents = csv(handoffIntents);
        this.urgentIntents = csv(urgentIntents);
        this.fallbackAgent = fallbackAgent;
    }

    private static Set<String> csv(String raw) {
        return Arrays.stream(raw.split(",")).map(String::trim).filter(s -> !s.isEmpty()).collect(Collectors.toSet());
    }

    /** The intents rule 1 always hands to a person; the flow builder cannot bind them. */
    public Set<String> handoffIntents() {
        return handoffIntents;
    }

    /** The agent rule 7 falls back to. */
    public String fallbackAgent() {
        return fallbackAgent;
    }

    /**
     * Routes one classified turn. {@code fromChip} skips rules 3 and 4: a chip or entry button
     * names its intent, so its turn starts at rule 5.
     */
    public Outcome route(ChatSession session, Classification c, boolean fromChip) {
        // Rule 1: escalation and safety beat everything.
        if (c.escalate() >= escalateAt || handoffIntents.contains(c.intent())) {
            return new Outcome.Handoff(c.intent(), urgentIntents.contains(c.intent()));
        }
        // Rule 2: an answer for the waiting tree.
        if (c.intent().equals("continue_flow") && session.activeTree != null) {
            return new Outcome.ResumeTree();
        }
        if (!fromChip) {
            // Rule 3: too unsure → the top intents as chips.
            if (c.confidence() < minConfidence) {
                return new Outcome.Clarify(c.top().stream().limit(3).toList());
            }
            // Rule 4: a close call between two different handlers → those two as chips.
            if (c.gap() < minGap && c.runnerUp() != null && differentHandlers(c.intent(), c.runnerUp())) {
                return new Outcome.Clarify(List.of(c.intent(), c.runnerUp()));
            }
        }
        return bind(session, c.intent(), c.targetRef());
    }

    /** Rules 5 to 7 for a known intent: record, binding, fallback. Also the re-entry after AskRecord. */
    public Outcome bind(ChatSession session, String intent, String recordId) {
        if (intent.equals("out_of_scope")) {
            return new Outcome.Redirect();
        }
        List<Binding> candidates = reachable(config.bindings().stream().filter(b -> b.intent().equals(intent)).toList());
        if (candidates.isEmpty()) {
            return new Outcome.RunAgent(fallbackAgent, recordId);          // rule 7
        }
        // Rule 5: a record, when any candidate needs one.
        boolean needsRecord = candidates.stream().anyMatch(this::needsRecord);
        if (needsRecord && recordId == null) {
            List<TargetRecord> eligible = eligibleRecords(session.accountId, candidates);
            if (eligible.isEmpty()) {
                // No record on the account fits (e.g. an international-only flow on a domestic-only
                // account): asking "which one?" with no chips would strand the user.
                return new Outcome.RunAgent(fallbackAgent, null);
            } else if (eligible.size() == 1) {
                recordId = eligible.get(0).id();                           // only one fits: no need to ask
            } else {
                return new Outcome.AskRecord(intent, eligible);
            }
        }
        // Rule 6: the first published binding whose conditions and rollout match.
        for (Binding binding : candidates) {
            if (conditionsMatch(session.accountId, binding, recordId) && inRollout(binding, session.id)) {
                if (binding.handlerType().equals("TREE")) {
                    return new Outcome.RunTree(binding, config.tree(binding.handlerId(), binding.treeVersion()).orElseThrow(), recordId);
                }
                return new Outcome.RunAgent(binding.handlerId(), recordId);
            }
        }
        return new Outcome.RunAgent(fallbackAgent, recordId);              // rule 7
    }

    // ---------------------------------------------------------------- helpers

    /**
     * The bindings that can still win, highest priority first: everything after the first binding
     * without conditions is unreachable (that one matches every record). Without this, a business
     * flow for all records would still ask "Which one?" because a narrower built-in it replaced needs one.
     */
    private static List<Binding> reachable(List<Binding> byPriority) {
        List<Binding> reachable = new ArrayList<>();
        for (Binding b : byPriority) {
            reachable.add(b);
            if (b.conditions() == null || b.conditions().isEmpty()) {
                break;
            }
        }
        return reachable;
    }

    private boolean needsRecord(Binding b) {
        if (b.conditions() != null && !b.conditions().isEmpty()) {
            return true;
        }
        return "TREE".equals(b.handlerType())
                && config.tree(b.handlerId(), b.treeVersion()).map(Tree::needsRecord).orElse(false);
    }

    /** The account's records that could satisfy one of the candidate bindings. */
    private List<TargetRecord> eligibleRecords(String accountId, List<Binding> candidates) {
        List<TargetRecord> all = records.recordsOf(accountId);
        boolean anyUnconditional = candidates.stream().anyMatch(b -> b.conditions() == null || b.conditions().isEmpty());
        if (anyUnconditional) {
            return all;
        }
        return all.stream().filter(r -> candidates.stream().anyMatch(b -> matches(b.conditions(), r))).toList();
    }

    private boolean conditionsMatch(String accountId, Binding b, String recordId) {
        Map<String, String> conditions = Optional.ofNullable(b.conditions()).orElse(Map.of());
        if (conditions.isEmpty()) {
            return true;
        }
        Optional<TargetRecord> record = recordId == null ? Optional.empty() : records.record(accountId, recordId);
        return record.isPresent() && matches(conditions, record.get());
    }

    /** Binding conditions: record_type and record_status, both exact matches. */
    private static boolean matches(Map<String, String> conditions, TargetRecord r) {
        return conditions.entrySet().stream().allMatch(c -> switch (c.getKey()) {
            case "record_type" -> c.getValue().equals(r.kind());
            case "record_status" -> c.getValue().equals(r.status());
            default -> false;
        });
    }

    /** Rollout percentage, hashed on the session id: stable for the whole session. */
    private static boolean inRollout(Binding b, String sessionId) {
        int pct = b.rolloutPct() == null ? 100 : b.rolloutPct();
        return Math.floorMod(sessionId.hashCode(), 100) < pct;
    }

    /** Rule 4 only clarifies when the two top intents would be handled differently. */
    private boolean differentHandlers(String a, String b) {
        return !handler(a).equals(handler(b));
    }

    private String handler(String intent) {
        return config.bindings().stream().filter(x -> x.intent().equals(intent)).findFirst()
                .map(x -> x.handlerType() + ":" + x.handlerId())
                .orElse("none:" + intent);
    }
}
