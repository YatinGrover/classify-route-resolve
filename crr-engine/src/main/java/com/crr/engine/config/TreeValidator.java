package com.crr.engine.config;

import com.crr.engine.config.ChatConfigModel.Condition;
import com.crr.engine.config.ChatConfigModel.Step;
import com.crr.engine.config.ChatConfigModel.Tree;
import com.crr.engine.config.ChatConfigModel.When;
import com.crr.engine.tools.ChatTool;
import com.crr.engine.tools.ToolRegistry;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The tree publish gates, run at startup on every loaded tree and by the flow builder before every
 * publish. A violation is a hard error: a tree that cannot run safely never serves.
 *
 *   - schema: every step has a known type and the fields that type needs;
 *   - every goto names a step (or "fallback");
 *   - no loops, and every path ends at an end step or a handoff;
 *   - every tool is in the registry, and every condition field and {{template}} placeholder
 *     exists in that tool's documented output (or is a saved answer, or record.*).
 */
public final class TreeValidator {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([a-z0-9_]+)\\.([a-z0-9_.]+)\\s*}}");
    private static final Set<String> TYPES = Set.of("check", "ask", "inform", "action", "handoff", "resolve");
    private static final Set<String> OPS = Set.of("eq", "ne", "gt", "gte", "lt", "lte", "in", "exists");

    private TreeValidator() {
    }

    /** Validates one tree; returns the violations (empty = publishable). */
    public static List<String> validate(Tree tree, ToolRegistry registry) {
        List<String> errors = new ArrayList<>();
        if (tree.steps() == null || tree.steps().isEmpty()) {
            return List.of(tree.id() + ": a tree needs at least one step");
        }
        Map<String, Step> byId = new HashMap<>();
        for (Step step : tree.steps()) {
            if (byId.put(step.id(), step) != null) {
                errors.add(at(tree, step) + "duplicate step id");
            }
        }
        Map<String, String> stepTools = new HashMap<>();   // step id → tool, for template checks
        Set<String> savedAnswers = new HashSet<>();        // save_as names
        for (Step step : tree.steps()) {
            if (step.tool() != null) {
                stepTools.put(step.id(), step.tool());
            }
            if (step.saveAs() != null) {
                savedAnswers.add(step.saveAs());
            }
        }

        for (Step step : tree.steps()) {
            errors.addAll(validateStep(tree, step, byId, stepTools, savedAnswers, registry));
        }
        errors.addAll(validateReachability(tree, byId));
        if (tree.fallback() == null || !"handoff".equals(tree.fallback().type())) {
            errors.add(tree.id() + ": fallback must be a handoff");
        }
        return errors;
    }

    // ---------------------------------------------------------------- per step

    private static List<String> validateStep(Tree tree, Step step, Map<String, Step> byId,
                                             Map<String, String> stepTools, Set<String> savedAnswers,
                                             ToolRegistry registry) {
        List<String> errors = new ArrayList<>();
        String at = at(tree, step);
        if (step.type() == null || !TYPES.contains(step.type())) {
            errors.add(at + "unknown type " + step.type());
            return errors;
        }
        switch (step.type()) {
            case "check" -> {
                if (step.tool() == null) {
                    errors.add(at + "a check names a tool");
                    break;
                }
                ChatTool tool = tool(step.tool(), registry);
                if (tool == null) {
                    errors.add(at + "tool " + step.tool() + " is not in the catalogue");
                    break;
                }
                for (When when : step.when() == null ? List.<When>of() : step.when()) {
                    checkGoto(tree, when.gotoStep(), byId, errors, at);
                    errors.addAll(validateCondition(when.condition(), tool, at));
                }
            }
            case "ask" -> {
                if (step.text() == null || step.options() == null || step.options().isEmpty()) {
                    errors.add(at + "an ask needs text and options");
                    break;
                }
                step.options().forEach(o -> checkGoto(tree, o.gotoStep(), byId, errors, at));
            }
            case "inform" -> {
                if (step.text() == null) {
                    errors.add(at + "an inform needs text");
                }
            }
            case "action" -> {
                if (step.text() == null || step.button() == null || step.button().screen() == null) {
                    errors.add(at + "an action needs text and a button with a screen");
                }
            }
            case "handoff" -> {
                if (step.target() == null) {
                    errors.add(at + "a handoff names its target");
                }
            }
            case "resolve" -> checkGoto(tree, step.onNo(), byId, errors, at);
            default -> {
            }
        }
        if (step.onlyIf() != null) {
            errors.addAll(validateCondition(step.onlyIf(), null, at));   // record.* fields only
        }
        checkGoto(tree, step.gotoStep(), byId, errors, at);
        if (step.onError() != null) {
            checkGoto(tree, step.onError(), byId, errors, at);
        }
        if (step.text() != null) {
            errors.addAll(validateTemplates(step.text(), stepTools, savedAnswers, registry, at));
        }
        if (step.button() != null && step.button().params() != null) {
            for (String value : step.button().params().values()) {
                errors.addAll(validateTemplates(value, stepTools, savedAnswers, registry, at));
            }
        }
        return errors;
    }

    private static void checkGoto(Tree tree, String target, Map<String, Step> byId, List<String> errors, String at) {
        if (target != null && !target.equals("fallback") && !byId.containsKey(target)) {
            errors.add(at + "goto " + target + " does not exist");
        }
    }

    /** A condition's fields must exist: on the step's tool output, or record.* (the session's record). */
    private static List<String> validateCondition(Condition c, ChatTool tool, String at) {
        List<String> errors = new ArrayList<>();
        if (c == null) {
            return List.of(at + "a when needs an if");
        }
        if (c.all() != null || c.any() != null) {
            (c.all() != null ? c.all() : c.any()).forEach(sub -> errors.addAll(validateCondition(sub, tool, at)));
            return errors;
        }
        if (c.field() == null || c.op() == null || !OPS.contains(c.op())) {
            errors.add(at + "a condition needs field and a known op, got " + c.field() + " " + c.op());
            return errors;
        }
        if (!c.op().equals("exists") && c.value() == null) {
            errors.add(at + c.field() + " " + c.op() + " needs a value");
        }
        if (!c.field().startsWith("record.") && tool != null && !fieldKnown(tool, c.field())) {
            errors.add(at + "field " + c.field() + " is not in " + tool.name() + "'s output");
        }
        return errors;
    }

    /** Every {{step.field}} must come from a prior tool result or a saved answer. */
    private static List<String> validateTemplates(String text, Map<String, String> stepTools,
                                                  Set<String> savedAnswers, ToolRegistry registry, String at) {
        List<String> errors = new ArrayList<>();
        Matcher m = PLACEHOLDER.matcher(text);
        while (m.find()) {
            String source = m.group(1);
            String field = m.group(2);
            if (savedAnswers.contains(source)) {
                if (!field.equals("id") && !field.equals("label")) {
                    errors.add(at + "a saved answer has only id and label, not " + field);
                }
            } else if (stepTools.containsKey(source)) {
                ChatTool tool = tool(stepTools.get(source), registry);
                if (tool != null && !fieldKnown(tool, field)) {
                    errors.add(at + "{{" + source + "." + field + "}} is not in " + tool.name() + "'s output");
                }
            } else {
                errors.add(at + "{{" + source + "." + field + "}} references no check step or saved answer");
            }
        }
        return errors;
    }

    private static boolean fieldKnown(ChatTool tool, String field) {
        String root = field.split("\\.")[0];
        return tool.outputFields().containsKey(field) || tool.outputFields().containsKey(root);
    }

    private static ChatTool tool(String name, ToolRegistry registry) {
        try {
            return registry.get(name);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- shape of the whole tree

    /** DFS from the first step: no cycles, everything reachable, and every leaf actually ends. */
    private static List<String> validateReachability(Tree tree, Map<String, Step> byId) {
        List<String> errors = new ArrayList<>();
        Set<String> visited = new LinkedHashSet<>();
        Set<String> inStack = new HashSet<>();
        dfs(tree, tree.steps().get(0), byId, visited, inStack, errors);
        for (Step step : tree.steps()) {
            if (!visited.contains(step.id())) {
                errors.add(at(tree, step) + "unreachable");
            }
        }
        return errors;
    }

    private static void dfs(Tree tree, Step step, Map<String, Step> byId,
                            Set<String> visited, Set<String> inStack, List<String> errors) {
        if (step == null || !visited.add(step.id())) {
            return;
        }
        inStack.add(step.id());
        List<String> next = successors(tree, step);
        if (next.isEmpty() && !terminal(step)) {
            errors.add(at(tree, step) + "a path ends here without end: true or a handoff");
        }
        for (String id : next) {
            if (inStack.contains(id)) {
                errors.add(at(tree, step) + "loops back to " + id);
            } else {
                dfs(tree, byId.get(id), byId, visited, inStack, errors);
            }
        }
        inStack.remove(step.id());
    }

    /** Where a step can go: its branches, its goto, or the next step unless it ends the tree. */
    private static List<String> successors(Tree tree, Step step) {
        if (terminal(step)) {
            return List.of();
        }
        List<String> next = new ArrayList<>();
        if (step.when() != null) {
            step.when().forEach(w -> add(next, w.gotoStep()));
        }
        if (step.options() != null) {
            step.options().forEach(o -> add(next, o.gotoStep()));
        }
        add(next, step.gotoStep());
        add(next, step.onNo());
        add(next, step.onError());
        boolean fallsThrough = step.gotoStep() == null
                && (step.options() == null || step.options().stream().anyMatch(o -> o.gotoStep() == null));
        if (fallsThrough) {
            int i = tree.steps().indexOf(step);
            if (i + 1 < tree.steps().size()) {
                next.add(tree.steps().get(i + 1).id());
            }
        }
        return next;
    }

    private static void add(List<String> next, String target) {
        if (target != null && !target.equals("fallback")) {
            next.add(target);
        }
    }

    private static boolean terminal(Step step) {
        return step.end() || step.type().equals("handoff");
    }

    private static String at(Tree tree, Step step) {
        return tree.id() + "." + step.id() + ": ";
    }
}
