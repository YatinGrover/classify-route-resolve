package com.crr.engine.builder;

import com.crr.engine.builder.FlowCatalog.Check;
import com.crr.engine.builder.FlowCatalog.Detail;
import com.crr.engine.builder.FlowModel.After;
import com.crr.engine.builder.FlowModel.Content;
import com.crr.engine.builder.FlowModel.Outcome;
import com.crr.engine.builder.FlowModel.Rule;
import com.crr.engine.config.ChatConfigModel.Binding;
import com.crr.engine.config.ChatConfigModel.Button;
import com.crr.engine.config.ChatConfigModel.Condition;
import com.crr.engine.config.ChatConfigModel.Fallback;
import com.crr.engine.config.ChatConfigModel.Step;
import com.crr.engine.config.ChatConfigModel.Tree;
import com.crr.engine.config.ChatConfigModel.When;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns a business flow into the same decision tree JSON engineers write by hand, plus the bindings
 * that point its issues at it. The tree runner cannot tell a business flow from a built-in tree.
 *
 * Shape of the compiled tree (a ladder, the default tree shape):
 * <pre>
 *   d_&lt;tool&gt;   fetch steps for every tool a reply quotes a {Detail} from (no branches)
 *   c1 … cN     one check step per rule, in business's order; the first that matches jumps to its outcome
 *   o_else …    the "Otherwise" outcome, reached by falling through every check
 *   o1 … oN     each rule's outcome block
 * </pre>
 * A check or detail that only makes sense for one kind of record carries
 * {@code only_if record.type = …} when the flow is for all records, so it is skipped for the other
 * kinds. A tool error skips to the next check.
 *
 * Each outcome block: the reply (an action step when it has a button), then "Did this help?" (a
 * resolve step whose "no" hands over), or a handoff to a person, or the end.
 */
@Component
public class FlowCompiler {

    /** Business flows outrank the built-in bindings (priority 100), so publishing one replaces them. */
    static final int PRIORITY = 200;
    private static final Pattern DETAIL = Pattern.compile("\\{([^{}]+)}");

    private final FlowCatalog catalog;
    private final ObjectMapper json = new ObjectMapper();

    public FlowCompiler(FlowCatalog catalog) {
        this.catalog = catalog;
    }

    /** The compiled tree, and which step means what in product words (for Try it). */
    public record Compiled(Tree tree, List<Binding> bindings, Map<String, String> stepLabels) {
    }

    /**
     * Compiles content that already passed FlowValidator's product checks; anything it cannot place
     * (an unknown check or detail) throws, which the validator turns into an error.
     */
    public Compiled compile(String treeId, int version, Content c) {
        List<Step> steps = new ArrayList<>();
        Map<String, String> labels = new LinkedHashMap<>();
        String records = c.records() == null ? FlowModel.ALL : c.records();

        // 1. Fetch every tool a reply quotes, once, up front (results are read by step id).
        Set<String> detailTools = new LinkedHashSet<>();
        allOutcomes(c).forEach(o -> details(o.message()).forEach(d -> detailTools.add(d.tool())));
        for (String tool : detailTools) {
            String applies = catalog.details().stream().filter(d -> d.tool().equals(tool)).findFirst()
                    .map(Detail::applies).orElse(FlowCatalog.ANY);
            steps.add(step("d_" + tool, "check", tool, null, onlyIf(applies, records), "next", null, null, null, false));
            labels.put("d_" + tool, "Look up details for the reply");
        }

        // 2. The checks, in business's order.
        List<Rule> rules = c.checks() == null ? List.of() : c.checks();
        for (int i = 0; i < rules.size(); i++) {
            Rule r = rules.get(i);
            Check check = catalog.check(r.check()).orElseThrow(() -> new IllegalArgumentException("Unknown check " + r.check()));
            Condition condition = json.convertValue(catalog.condition(check, r.days() == null ? 0 : r.days()), Condition.class);
            String id = "c" + (i + 1);
            steps.add(step(id, "check", check.tool(), List.of(new When(condition, "o" + (i + 1))),
                    onlyIf(check.applies(), records), "next", null, null, null, false));
            labels.put(id, "Check " + (i + 1) + ": " + label(check, r.days()));
        }

        // 3. Otherwise (falls through from the last check), then each rule's outcome.
        outcome(steps, labels, "o_else", c.otherwise(), "Otherwise");
        for (int i = 0; i < rules.size(); i++) {
            outcome(steps, labels, "o" + (i + 1), rules.get(i).then(), "Check " + (i + 1));
        }

        // "next" placeholders → the following step (on_error skips a check that could not run).
        List<Step> linked = new ArrayList<>();
        for (int i = 0; i < steps.size(); i++) {
            Step s = steps.get(i);
            String next = i + 1 < steps.size() ? steps.get(i + 1).id() : null;
            linked.add("next".equals(s.onError())
                    ? step(s.id(), s.type(), s.tool(), s.when(), s.onlyIf(), next, s.text(), s.button(), s.gotoStep(), s.end())
                    : s);
        }

        boolean needsRecord = !FlowModel.ALL.equals(records)
                || linked.stream().anyMatch(s -> s.tool() != null && catalog.needsRecord(s.tool()))
                || linked.stream().anyMatch(s -> s.onlyIf() != null);
        Tree tree = new Tree(treeId, c.name(), version, needsRecord ? List.of("record") : List.of(),
                new Fallback("handoff", "human"), linked);
        List<Binding> bindings = c.issues().stream()
                .map(issue -> new Binding(issue, "TREE", treeId, version,
                        FlowModel.ALL.equals(records) ? null : Map.of("record_type", records),
                        PRIORITY, 100, "PUBLISHED"))
                .toList();
        return new Compiled(tree, bindings, labels);
    }

    /** One outcome block: reply (+ button), then help question / handoff / end. */
    private void outcome(List<Step> steps, Map<String, String> labels, String id, Outcome o, String where) {
        After after = o.after() == null ? After.DONE : o.after();
        String text = templates(o.message());
        String nextId = switch (after) {
            case ASK_IF_HELPED -> id + "_help";
            case HAND_TO_PERSON -> id + "_person";
            case DONE -> null;
        };
        var button = o.button() == null || o.button().isBlank() ? null
                : catalog.button(o.button()).orElseThrow(() -> new IllegalArgumentException("Unknown button " + o.button()));
        if (button != null) {
            steps.add(step(id, "action", null, null, null, null, text,
                    new Button(button.label(), button.screen(), button.params()), nextId, nextId == null));
        } else {
            steps.add(step(id, "inform", null, null, null, null, text, null, nextId, nextId == null));
        }
        labels.put(id, where + " → reply");
        if (after == After.ASK_IF_HELPED) {
            steps.add(new Step(id + "_help", "resolve", null, null, null, null, null, null, null, null, null, null,
                    null, "fallback", true));
            labels.put(id + "_help", where + " → ask \"Did this help?\"");
        } else if (after == After.HAND_TO_PERSON) {
            steps.add(new Step(id + "_person", "handoff", null, null, null, null, null, null, null, null, null,
                    "human", null, null, false));
            labels.put(id + "_person", where + " → hand over to a person");
        }
    }

    private static Step step(String id, String type, String tool, List<When> when, Condition onlyIf, String onError,
                             String text, Button button, String gotoStep, boolean end) {
        return new Step(id, type, tool, null, when, onlyIf, onError, text, null, null, button, null, gotoStep, null, end);
    }

    /** Skips a step that only applies to one kind of record on the other kinds, when the flow is for all. */
    private static Condition onlyIf(String applies, String records) {
        if (FlowCatalog.ANY.equals(applies) || !FlowModel.ALL.equals(records)) {
            return null;
        }
        return new Condition("record.type", "eq", TextNode.valueOf(applies), null, null);
    }

    /** "{Plan name}" → "{{d_get_plan.plan_name}}". */
    String templates(String message) {
        Matcher m = DETAIL.matcher(message == null ? "" : message);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            Detail d = catalog.detail(m.group(1)).orElseThrow(() -> new IllegalArgumentException("Unknown detail " + m.group()));
            m.appendReplacement(sb, Matcher.quoteReplacement("{{d_" + d.tool() + "." + d.field() + "}}"));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** The {Details} a message quotes, in order; unknown ones are left out (the validator reports them). */
    List<Detail> details(String message) {
        List<Detail> found = new ArrayList<>();
        Matcher m = DETAIL.matcher(message == null ? "" : message);
        while (m.find()) {
            catalog.detail(m.group(1)).ifPresent(found::add);
        }
        return found;
    }

    /** Every {…} token in a message, known or not. */
    static List<String> tokens(String message) {
        List<String> found = new ArrayList<>();
        Matcher m = DETAIL.matcher(message == null ? "" : message);
        while (m.find()) {
            found.add(m.group(1));
        }
        return found;
    }

    static List<Outcome> allOutcomes(Content c) {
        List<Outcome> all = new ArrayList<>();
        if (c.checks() != null) {
            c.checks().forEach(r -> {
                if (r.then() != null) {
                    all.add(r.then());
                }
            });
        }
        if (c.otherwise() != null) {
            all.add(c.otherwise());
        }
        return all;
    }

    /** "The plan ends within a few days" + 3 → "The plan ends within 3 days". */
    static String label(Check check, Integer days) {
        return check.needsDays() && days != null
                ? check.label().replace("a few days", days + (days == 1 ? " day" : " days"))
                : check.label();
    }
}
