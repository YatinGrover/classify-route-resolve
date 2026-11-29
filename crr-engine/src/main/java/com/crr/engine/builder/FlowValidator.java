package com.crr.engine.builder;

import com.crr.engine.builder.FlowCatalog.Check;
import com.crr.engine.builder.FlowModel.After;
import com.crr.engine.builder.FlowModel.Content;
import com.crr.engine.builder.FlowModel.Outcome;
import com.crr.engine.builder.FlowModel.Rule;
import com.crr.engine.config.ChatConfig;
import com.crr.engine.config.ChatConfigModel.Binding;
import com.crr.engine.config.TreeValidator;
import com.crr.engine.route.Router;
import com.crr.engine.spi.RecordDirectory;
import com.crr.engine.tools.ToolRegistry;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The flow builder's validation layer. Two passes, both run on every "Check for problems" and again
 * on Publish (a flow with an error never goes live):
 *
 *   1. Product checks, worded for business, each pointing at the part of the form to fix: missing
 *      name or issues, empty replies, unknown {details}, checks that can never be true for the chosen
 *      records, checks that repeat an earlier one (never reached), clashes with another live flow.
 *      Warnings flag what is allowed but worth a second look (replacing a built-in flow, no way to
 *      reach a person).
 *   2. Technical gates: the flow is compiled and the compiled tree goes through the same TreeValidator
 *      the built-in trees pass at startup. A failure here is a builder bug, reported as such.
 */
@Component
public class FlowValidator {

    static final int MAX_MESSAGE = 600;
    static final int MAX_DAYS = 60;

    /**
     * One problem.
     *
     * @param severity ERROR blocks publishing; WARNING does not
     * @param where    "Flow", "Issues", "Check 2", "Otherwise" — where to look in the form
     */
    public record Problem(String severity, String where, String message) {
    }

    private final FlowCatalog catalog;
    private final FlowCompiler compiler;
    private final ChatConfig config;
    private final ToolRegistry registry;
    private final RecordDirectory records;
    private final Set<String> reserved;

    public FlowValidator(FlowCatalog catalog, FlowCompiler compiler, ChatConfig config, ToolRegistry registry,
                         RecordDirectory records, Router router) {
        this.catalog = catalog;
        this.compiler = compiler;
        this.config = config;
        this.registry = registry;
        this.records = records;
        Set<String> reserved = new HashSet<>(router.handoffIntents());
        reserved.add("out_of_scope");
        reserved.add("continue_flow");
        this.reserved = Set.copyOf(reserved);
    }

    /** Issues that are not business-answerable: safety and routing intents stay engineering-owned. */
    public Set<String> reservedIssues() {
        return reserved;
    }

    /**
     * All problems of a flow's content. {@code flowId} is the flow being checked (its own live
     * bindings are not a clash); {@code otherFlows} are the other business flows, for overlap checks.
     */
    public List<Problem> validate(String flowId, Content c, List<FlowModel.Flow> otherFlows) {
        List<Problem> p = new ArrayList<>();
        String forRecords = c.records() == null ? FlowModel.ALL : c.records();

        if (c.name() == null || c.name().isBlank()) {
            p.add(error("Flow", "Give the flow a name, so the team can find it later."));
        }
        if (!FlowModel.ALL.equals(forRecords) && records.kinds().stream().noneMatch(k -> k.id().equals(forRecords))) {
            p.add(error("Flow", "\"" + forRecords + "\" is not a kind of " + records.noun() + "."));
        }
        // Issues
        List<String> issues = c.issues() == null ? List.of() : c.issues();
        if (issues.isEmpty()) {
            p.add(error("Issues", "Pick at least one customer issue this flow should answer."));
        }
        for (String issue : issues) {
            if (!config.intents().containsKey(issue)) {
                p.add(error("Issues", "\"" + issue + "\" is not a known customer issue."));
            } else if (reserved.contains(issue)) {
                p.add(error("Issues", "\"" + issueName(issue) + "\" is handled by fixed safety rules and can't have a flow."));
            }
        }
        // Clash with another live business flow on the same issue for overlapping records.
        for (FlowModel.Flow other : otherFlows) {
            if (other.id().equals(flowId) || other.status() != FlowModel.Status.LIVE) {
                continue;
            }
            Content live = other.versions().stream().filter(v -> v.version() == other.liveVersion())
                    .findFirst().map(FlowModel.Version::content).orElse(other.draft());
            for (String issue : issues) {
                if (live.issues().contains(issue) && overlap(forRecords, live.records())) {
                    p.add(error("Issues", "\"" + issueName(issue) + "\" is already answered by the live flow \""
                            + live.name() + "\"" + forWhich(live.records()) + ". Take that flow off, or pick other "
                            + records.nounPlural() + "."));
                }
            }
        }
        // What customers get today — business should know what they are replacing.
        for (String issue : issues) {
            describeCurrent(issue, forRecords).ifPresent(now -> p.add(warning("Issues",
                    "Publishing replaces " + now + " for \"" + issueName(issue) + "\"" + forWhich(forRecords) + ".")));
        }

        // Checks
        List<Rule> rules = c.checks() == null ? List.of() : c.checks();
        if (rules.isEmpty()) {
            p.add(warning("Checks", "There are no checks, so every customer gets the \"Otherwise\" answer."));
        }
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < rules.size(); i++) {
            String where = "Check " + (i + 1);
            Rule r = rules.get(i);
            Optional<Check> check = catalog.check(r.check());
            if (check.isEmpty()) {
                p.add(error(where, "Choose what to check."));
            } else {
                Check ch = check.get();
                if (ch.needsDays() && (r.days() == null || r.days() < 1 || r.days() > MAX_DAYS)) {
                    p.add(error(where, "Enter the number of days (1 to " + MAX_DAYS + ")."));
                }
                if (neverTrue(ch.applies(), forRecords)) {
                    p.add(error(where, "\"" + ch.label() + "\" only applies to " + kindWords(ch.applies())
                            + ", but this flow is for " + kindWords(forRecords) + ", so it can never match."));
                }
                String key = ch.id() + "|" + (ch.needsDays() ? r.days() : "");
                if (!seen.add(key)) {
                    p.add(warning(where, "This repeats an earlier check, so it will never be reached."));
                } else if (!FlowCatalog.ANY.equals(ch.applies()) && FlowModel.ALL.equals(forRecords)) {
                    p.add(warning(where, "\"" + ch.label() + "\" is skipped for " + otherKinds(ch.applies())
                            + " (it only applies to " + kindWords(ch.applies()) + ")."));
                }
            }
            outcomeProblems(p, where, r.then(), forRecords);
        }
        if (c.otherwise() == null) {
            p.add(error("Otherwise", "Say what happens when none of the checks match."));
        } else {
            outcomeProblems(p, "Otherwise", c.otherwise(), forRecords);
        }
        boolean personReachable = FlowCompiler.allOutcomes(c).stream()
                .anyMatch(o -> o.after() == After.ASK_IF_HELPED || o.after() == After.HAND_TO_PERSON);
        if (!FlowCompiler.allOutcomes(c).isEmpty() && !personReachable) {
            p.add(warning("Flow", "No answer offers \"Did this help?\" or a person, so a customer who is still stuck "
                    + "has nowhere to go."));
        }

        // Technical gates on the compiled tree (only meaningful once the form itself is error-free).
        if (p.stream().noneMatch(x -> x.severity().equals("ERROR"))) {
            try {
                var compiled = compiler.compile(flowId == null ? "F0" : flowId, 1, c);
                TreeValidator.validate(compiled.tree(), registry).forEach(e ->
                        p.add(error("Flow", "Internal check failed — please report this: " + e)));
            } catch (RuntimeException e) {
                p.add(error("Flow", "Internal check failed — please report this: " + e.getMessage()));
            }
        }
        return p;
    }

    private void outcomeProblems(List<Problem> p, String where, Outcome o, String forRecords) {
        if (o == null) {
            p.add(error(where, "Say what the bot should reply."));
            return;
        }
        if (o.message() == null || o.message().isBlank()) {
            p.add(error(where, "Write the reply the customer will see."));
        } else if (o.message().length() > MAX_MESSAGE) {
            p.add(error(where, "The reply is too long (" + o.message().length() + " characters; keep it under "
                    + MAX_MESSAGE + ")."));
        }
        for (String token : FlowCompiler.tokens(o.message())) {
            var detail = catalog.detail(token);
            if (detail.isEmpty()) {
                p.add(error(where, "{" + token + "} is not a detail the bot knows. Use \"Insert detail\" to pick one."));
            } else if (neverTrue(detail.get().applies(), forRecords)) {
                p.add(error(where, "{" + token + "} is only known for " + kindWords(detail.get().applies())
                        + ", but this flow is for " + kindWords(forRecords) + "."));
            } else if (!FlowCatalog.ANY.equals(detail.get().applies()) && FlowModel.ALL.equals(forRecords)) {
                p.add(warning(where, "{" + token + "} is only known for " + kindWords(detail.get().applies())
                        + "; it will be blank for the others."));
            }
        }
        if (o.button() != null && !o.button().isBlank() && catalog.button(o.button()).isEmpty()) {
            p.add(error(where, "Unknown button."));
        }
    }

    /** What answers this issue for these records today, if anything other than the fallback agent. */
    private Optional<String> describeCurrent(String issue, String forRecords) {
        return config.bindings().stream()
                .filter(b -> b.intent().equals(issue))
                .filter(b -> !FlowStore.isFlowId(b.handlerId()))              // other business flows: the clash check
                .filter(b -> overlap(forRecords, conditionKind(b)))
                .findFirst()
                .map(b -> "TREE".equals(b.handlerType())
                        ? "the built-in flow \"" + config.tree(b.handlerId(), b.treeVersion()).map(t -> t.name()).orElse(b.handlerId()) + "\""
                        : "the AI assistant (" + b.handlerId().replace('_', ' ') + ")");
    }

    static String conditionKind(Binding b) {
        String type = b.conditions() == null ? null : b.conditions().get("record_type");
        return type == null ? FlowModel.ALL : type;
    }

    static boolean overlap(String a, String b) {
        String x = a == null ? FlowModel.ALL : a;
        String y = b == null ? FlowModel.ALL : b;
        return x.equals(FlowModel.ALL) || y.equals(FlowModel.ALL) || x.equals(y);
    }

    private static boolean neverTrue(String applies, String forRecords) {
        return !FlowCatalog.ANY.equals(applies) && !FlowModel.ALL.equals(forRecords) && !applies.equals(forRecords);
    }

    /** "prepaid numbers", "all orders". */
    String kindWords(String kind) {
        if (kind == null || FlowModel.ALL.equals(kind) || FlowCatalog.ANY.equals(kind)) {
            return "all " + records.nounPlural();
        }
        return kindLabel(kind) + " " + records.nounPlural();
    }

    /** The kinds other than {@code kind}: "postpaid numbers" with two kinds, "other numbers" with more. */
    private String otherKinds(String kind) {
        var others = records.kinds().stream().filter(k -> !k.id().equals(kind)).toList();
        return others.size() == 1 ? others.get(0).label() + " " + records.nounPlural() : "other " + records.nounPlural();
    }

    private String kindLabel(String kind) {
        return records.kinds().stream().filter(k -> k.id().equals(kind)).findFirst()
                .map(RecordDirectory.Kind::label).orElse(kind.toLowerCase());
    }

    private String forWhich(String kind) {
        return kind == null || FlowModel.ALL.equals(kind) ? "" : " (" + kindWords(kind) + ")";
    }

    /** The customer-facing name of an issue: its chip label, else its description. */
    String issueName(String key) {
        var intent = config.intents().get(key);
        if (intent == null) {
            return key;
        }
        return intent.chipLabel() != null ? intent.chipLabel() : intent.description();
    }

    private static Problem error(String where, String message) {
        return new Problem("ERROR", where, message);
    }

    private static Problem warning(String where, String message) {
        return new Problem("WARNING", where, message);
    }
}
