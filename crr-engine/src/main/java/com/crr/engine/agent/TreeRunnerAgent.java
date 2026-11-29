package com.crr.engine.agent;

import com.crr.engine.ChatEvents;
import com.crr.engine.admin.ChatAnalytics;
import com.crr.engine.admin.Handoffs;
import com.crr.engine.classify.IntentClassifier;
import com.crr.engine.config.ChatConfig;
import com.crr.engine.config.ChatConfigModel.Condition;
import com.crr.engine.config.ChatConfigModel.Option;
import com.crr.engine.config.ChatConfigModel.Step;
import com.crr.engine.config.ChatConfigModel.Tree;
import com.crr.engine.config.ChatConfigModel.When;
import com.crr.engine.debug.ChatTrace;
import com.crr.engine.debug.ChatTrace.Stage;
import com.crr.engine.session.ChatSessions;
import com.crr.engine.session.ChatSessions.ChatSession;
import com.crr.engine.session.ChatSessions.TreeRun;
import com.crr.engine.session.ChatSessions.Turn;
import com.crr.engine.config.Messages;
import com.crr.engine.spi.RecordDirectory;
import com.crr.engine.tools.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.InvocationContext;
import com.google.adk.events.Event;
import io.reactivex.rxjava3.core.Flowable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The tree runner: a custom ADK agent with no LLM. One generic runner executes every published
 * decision tree, knowing nothing about the domain: checks and informs run back to back, the turn stops at the first
 * ask, action or resolve, and the collected envelopes go out as one reply.
 *
 * The one LLM-shaped thing it does is mapping a *typed* answer onto a waiting step's options, and
 * that goes to the classifier, falling back to a plain label match when it is unreachable.
 */
public class TreeRunnerAgent extends BaseAgent {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([a-z0-9_]+)\\.([a-z0-9_.]+)\\s*}}");
    private static final int MAX_STEPS_PER_TURN = 30;
    public static final String YES = "__yes";
    public static final String NO = "__no";

    private final ChatConfig config;
    private final ToolRegistry registry;
    private final ChatSessions sessions;
    private final IntentClassifier classifier;
    private final RecordDirectory records;
    private final Messages messages;
    private final Handoffs handoffs;
    private final ChatAnalytics analytics;
    private final ChatTrace trace;

    public TreeRunnerAgent(ChatConfig config, ToolRegistry registry, ChatSessions sessions,
                           IntentClassifier classifier, RecordDirectory records, Messages messages, Handoffs handoffs,
                           ChatAnalytics analytics, ChatTrace trace) {
        super(ChatEvents.TREE_RUNNER, "Runs the business-approved decision trees, without an LLM.",
                List.of(), null, null);
        this.config = config;
        this.registry = registry;
        this.sessions = sessions;
        this.classifier = classifier;
        this.records = records;
        this.messages = messages;
        this.handoffs = handoffs;
        this.analytics = analytics;
        this.trace = trace;
    }

    @Override
    protected Flowable<Event> runAsyncImpl(InvocationContext ctx) {
        return Flowable.defer(() -> {
            ChatSession session = sessions.get(ctx.session().id());
            List<Map<String, Object>> out = new ArrayList<>();
            runTurn(session, out);
            return Flowable.fromIterable(out.stream()
                    .map(envelope -> ChatEvents.event(ChatEvents.TREE_RUNNER, ctx.invocationId(), envelope))
                    .toList());
        });
    }

    @Override
    protected Flowable<Event> runLiveImpl(InvocationContext ctx) {
        return runAsyncImpl(ctx);
    }

    // ---------------------------------------------------------------- one turn

    /** Starts the tree the orchestrator picked, or feeds the turn to the waiting step. */
    private void runTurn(ChatSession session, List<Map<String, Object>> out) {
        TreeRun run = session.activeTree;
        Tree tree = config.tree(run.treeId, run.version).orElseThrow();   // the version this conversation started on
        if (run.waitingStepId == null) {
            trace.ok(session.id, Stage.TREE, "Start " + tree.id() + " \"" + tree.name() + "\" v" + run.version
                    + (run.recordId == null ? "" : " for " + records.record(session.accountId, run.recordId).map(r -> r.label()).orElse(run.recordId)), null, null);
            execute(session, tree, run, tree.steps().get(0).id(), out);
            return;
        }
        Step waiting = tree.step(run.waitingStepId);
        long mapStart = System.currentTimeMillis();
        String answer = answerFor(session, waiting);
        String how = session.turn.kind() == Turn.Kind.OPTION ? "tapped" : "typed → classifier option mapping";
        if (answer == null) {
            trace.warn(session.id, Stage.TREE, "Answer to " + waiting.id() + " (" + how + ") matched no option",
                    ChatTrace.detail("reply", session.turn.value(), "misses", run.misses + 1));
        } else {
            trace.ok(session.id, Stage.TREE, "Answer to " + waiting.id() + " (" + how + ") → " + answer,
                    session.turn.kind() == Turn.Kind.OPTION ? null : System.currentTimeMillis() - mapStart,
                    ChatTrace.detail("reply", session.turn.value()));
        }
        analytics.step(tree.id(), waiting.id(), "answer:" + answer);
        if (answer == null) {                                       // twice in a row → fallback
            run.misses++;
            if (run.misses >= 2) {
                fallback(session, tree, run, out);
                return;
            }
            out.add(ChatEvents.message(messages.retry));
            ask(waiting, run, out);
            return;
        }
        run.misses = 0;
        run.waitingStepId = null;
        if (waiting.type().equals("resolve")) {
            if (answer.equals(YES)) {
                session.resolved = true;
                session.activeTree = null;
                analytics.resolved(tree.id());
                out.add(ChatEvents.message(messages.resolvedYes));
            } else if (waiting.onNo() == null) {
                execute(session, tree, run, after(tree, waiting), out);
            } else if (waiting.onNo().equals("fallback")) {
                fallback(session, tree, run, out);
            } else {
                execute(session, tree, run, waiting.onNo(), out);
            }
            return;
        }
        Option picked = waiting.options().stream().filter(o -> o.id().equals(answer)).findFirst().orElseThrow();
        if (waiting.saveAs() != null) {
            run.answers.put(waiting.saveAs(), Map.of("id", picked.id(), "label", picked.label()));
        }
        execute(session, tree, run, picked.gotoStep() != null ? picked.gotoStep() : after(tree, waiting), out);
    }

    /** The option id the turn picks: a tapped chip directly, a typed answer through the classifier. */
    private String answerFor(ChatSession session, Step waiting) {
        Turn turn = session.turn;
        List<Option> options = waiting.type().equals("resolve")
                ? List.of(new Option(YES, "Yes, sorted", null), new Option(NO, "No, I still need help", null))
                : waiting.options();
        if (turn.kind() == Turn.Kind.OPTION) {
            return options.stream().map(Option::id).filter(id -> id.equals(turn.value())).findFirst().orElse(null);
        }
        Map<String, String> criteria = new LinkedHashMap<>();
        options.forEach(o -> criteria.put(o.id(), o.label()));
        criteria.put("none", "None of these");
        try {
            String mapped = classifier.mapOption(waiting.type().equals("resolve") ? "Did this help?" : waiting.text(),
                    turn.value(), criteria);
            return mapped.equals("none") ? null : mapped;
        } catch (IntentClassifier.ClassifierUnavailableException e) {
            return options.stream()                                  // classifier down: a plain label match still works
                    .filter(o -> turn.value().toLowerCase().contains(o.label().toLowerCase()))
                    .map(Option::id).findFirst().orElse(null);
        }
    }

    // ---------------------------------------------------------------- the ladder

    /** Runs from a step until the tree needs input or ends, collecting envelopes. */
    private void execute(ChatSession session, Tree tree, TreeRun run, String stepId, List<Map<String, Object>> out) {
        String cursor = stepId;
        for (int budget = 0; budget < MAX_STEPS_PER_TURN && cursor != null; budget++) {
            if (cursor.equals("fallback")) {
                fallback(session, tree, run, out);
                return;
            }
            Step step = tree.step(cursor);
            analytics.step(tree.id(), step.id(), step.type());
            if (step.onlyIf() != null && !matches(step.onlyIf(), Map.of(), recordContext(session, run))) {
                trace.ok(session.id, Stage.TREE, "Skip " + step.id() + " (only_if " + step.onlyIf().field() + " "
                        + step.onlyIf().op() + " " + step.onlyIf().value() + " is false)", null, null);
                cursor = after(tree, step);
                continue;
            }
            switch (step.type()) {
                case "check" -> {
                    Map<String, Object> args = toolArgs(step, run, records.toolParam(), registry);
                    long start = System.currentTimeMillis();
                    Map<String, Object> result = registry.run(session.accountId, step.tool(), args);
                    long ms = System.currentTimeMillis() - start;
                    run.results.put(step.id(), result);
                    run.findings.add(step.tool() + " → " + compact(result));
                    if (result.containsKey("error")) {
                        cursor = step.onError() != null ? step.onError() : "fallback";
                        trace.error(session.id, Stage.TOOL, "Check " + step.id() + ": " + step.tool()
                                + " failed → " + cursor, ChatTrace.detail("args", args, "result", result));
                        continue;
                    }
                    cursor = branch(session, step, result, run, tree);
                    trace.ok(session.id, Stage.TOOL, "Check " + step.id() + ": " + step.tool() + " → "
                            + (cursor == null ? "end" : "next " + cursor), ms,
                            ChatTrace.detail("args", args, "result", result, "branchTaken", takenBranch(session, step, result, run)));
                }
                case "inform" -> {
                    trace.ok(session.id, Stage.TREE, "Inform " + step.id(), null,
                            ChatTrace.detail("template", step.text(), "rendered", render(step.text(), run)));
                    out.add(ChatEvents.message(render(step.text(), run)));
                    cursor = step.gotoStep() != null ? step.gotoStep() : after(tree, step);
                }
                case "action" -> {
                    trace.ok(session.id, Stage.TREE, "Action " + step.id() + " → button \"" + step.button().label()
                            + "\" opens " + step.button().screen() + (step.end() ? " (tree ends)" : ""), null,
                            ChatTrace.detail("template", step.text(), "rendered", render(step.text(), run)));
                    out.add(ChatEvents.message(render(step.text(), run)));
                    out.add(ChatEvents.button(step.button().label(), step.button().screen(),
                            renderParams(step.button().params(), run)));
                    if (step.end()) {
                        session.activeTree = null;
                        return;
                    }
                    cursor = step.gotoStep() != null ? step.gotoStep() : after(tree, step);
                }
                case "ask" -> {
                    trace.ok(session.id, Stage.TREE, "Ask " + step.id() + ": waits for the user", null,
                            ChatTrace.detail("question", step.text(), "options", step.options()));
                    out.add(ChatEvents.message(render(step.text(), run)));
                    ask(step, run, out);
                    return;
                }
                case "resolve" -> {
                    trace.ok(session.id, Stage.TREE, "Resolve " + step.id() + ": asks \"Did this help?\"", null, null);
                    out.add(ChatEvents.message("Did this help?"));
                    out.add(ChatEvents.chips(List.of(ChatEvents.chip(YES, "Yes, sorted"),
                            ChatEvents.chip(NO, "No, I still need help"))));
                    run.waitingStepId = step.id();
                    return;
                }
                case "handoff" -> {
                    handoff(session, tree, run, out);
                    return;
                }
                default -> cursor = after(tree, step);
            }
            if (cursor == null || (tree.step(cursor) == null && !cursor.equals("fallback"))) {
                session.activeTree = null;                           // ran off the ladder: the tree is done
                return;
            }
            if (step.end() && !step.type().equals("check")) {
                session.activeTree = null;
                return;
            }
        }
        if (cursor != null) {
            fallback(session, tree, run, out);                       // 30 steps without a stop
        }
    }

    private void ask(Step step, TreeRun run, List<Map<String, Object>> out) {
        out.add(ChatEvents.chips(step.options().stream()
                .map(o -> ChatEvents.chip(o.id(), o.label())).toList()));
        run.waitingStepId = step.id();
    }

    /** Which branch of a check matched, in words, for the trace. */
    private String takenBranch(ChatSession session, Step step, Map<String, Object> result, TreeRun run) {
        for (When when : step.when() == null ? List.<When>of() : step.when()) {
            if (matches(when.condition(), result, recordContext(session, run))) {
                Condition c = when.condition();
                return (c.field() != null ? c.field() + " " + c.op() + " " + c.value() : (c.all() != null ? "all(…)" : "any(…)"))
                        + " → goto " + when.gotoStep();
            }
        }
        return "no branch matched → next step";
    }

    /** A check's first matching branch, else fall through. */
    private String branch(ChatSession session, Step step, Map<String, Object> result, TreeRun run, Tree tree) {
        for (When when : step.when() == null ? List.<When>of() : step.when()) {
            if (matches(when.condition(), result, recordContext(session, run))) {
                return when.gotoStep();
            }
        }
        return after(tree, step);
    }

    private void fallback(ChatSession session, Tree tree, TreeRun run, List<Map<String, Object>> out) {
        trace.warn(session.id, Stage.TREE, "Tree " + tree.id() + " fell back → " + tree.fallback().target(),
                ChatTrace.detail("findings", run.findings));
        analytics.fellBack(tree.id());
        handoff(session, tree, run, out);
    }

    /** The human handoff: a ticket carrying the findings, so nothing is re-checked. */
    private void handoff(ChatSession session, Tree tree, TreeRun run, List<Map<String, Object>> out) {
        session.activeTree = null;
        session.handedOff = true;
        String ticket = handoffs.create(session, false, "Tree " + tree.id() + " v" + run.version, run.findings);
        trace.warn(session.id, Stage.TREE, "Handoff → ticket " + ticket, ChatTrace.detail("findings", run.findings));
        out.add(ChatEvents.handoff(ticket, Messages.fill(messages.treeHandoff, "ticket", ticket)));
    }

    // ---------------------------------------------------------------- conditions, templates, args

    /** record.* context for only_if and when conditions: the session record's type and status. */
    private Map<String, Object> recordContext(ChatSession session, TreeRun run) {
        return recordContext(records, session.accountId, run.recordId);
    }

    /** record.type and record.status of one record; public so the flow builder's "Try it" matches the same way. */
    public static Map<String, Object> recordContext(RecordDirectory records, String accountId, String recordId) {
        if (recordId == null) {
            return Map.of();
        }
        return records.record(accountId, recordId)
                .<Map<String, Object>>map(r -> Map.of("type", r.kind() == null ? "" : r.kind(),
                        "status", r.status() == null ? "" : r.status()))
                .orElse(Map.of());
    }

    /** Evaluates one tree condition; public so the flow builder's "Try it" uses the very same rules. */
    public static boolean matches(Condition c, Map<String, Object> result, Map<String, Object> record) {
        if (c.all() != null) {
            return c.all().stream().allMatch(sub -> matches(sub, result, record));
        }
        if (c.any() != null) {
            return c.any().stream().anyMatch(sub -> matches(sub, result, record));
        }
        Object actual = c.field().startsWith("record.")
                ? record.get(c.field().substring("record.".length()))
                : dig(result, c.field());
        JsonNode expected = c.value();
        return switch (c.op()) {
            case "exists" -> actual != null;
            case "eq" -> same(actual, expected);
            case "ne" -> !same(actual, expected);
            case "gt" -> compare(actual, expected) > 0;
            case "gte" -> compare(actual, expected) >= 0;
            case "lt" -> compare(actual, expected) < 0;
            case "lte" -> compare(actual, expected) <= 0;
            case "in" -> {
                for (JsonNode item : expected) {
                    if (same(actual, item)) {
                        yield true;
                    }
                }
                yield false;
            }
            default -> false;
        };
    }

    private static boolean same(Object actual, JsonNode expected) {
        if (actual == null || expected == null) {
            return false;
        }
        if (expected.isNumber() && actual instanceof Number n) {
            return n.doubleValue() == expected.asDouble();
        }
        if (expected.isBoolean() && actual instanceof Boolean b) {
            return b == expected.asBoolean();
        }
        return Objects.equals(String.valueOf(actual), expected.asText());
    }

    private static int compare(Object actual, JsonNode expected) {
        if (!(actual instanceof Number n) || expected == null || !expected.isNumber()) {
            return Integer.MIN_VALUE;                               // a non-numeric comparison never matches
        }
        return Double.compare(n.doubleValue(), expected.asDouble());
    }

    /** {{step.field}} placeholders, filled only from tool results and saved answers. */
    public static String render(String text, TreeRun run) {
        Matcher m = PLACEHOLDER.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            Object value = run.answers.containsKey(m.group(1))
                    ? run.answers.get(m.group(1)).get(m.group(2))
                    : dig(run.results.getOrDefault(m.group(1), Map.of()), m.group(2));
            m.appendReplacement(sb, Matcher.quoteReplacement(value == null ? "" : String.valueOf(value)));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private Map<String, String> renderParams(Map<String, String> params, TreeRun run) {
        if (params == null) {
            return Map.of();
        }
        Map<String, String> rendered = new LinkedHashMap<>();
        params.forEach((k, v) -> rendered.put(k, render(v, run)));
        return rendered;
    }

    /** A tool with the record parameter gets the session's record; declared args render over saved answers. */
    public static Map<String, Object> toolArgs(Step step, TreeRun run, String recordParam, ToolRegistry registry) {
        Map<String, Object> args = new LinkedHashMap<>();
        if (run.recordId != null && registry.get(step.tool()).params().containsKey(recordParam)) {
            args.put(recordParam, run.recordId);
        }
        if (step.args() != null) {
            step.args().forEach((k, v) -> args.put(k, render(v, run)));
        }
        return args;
    }

    @SuppressWarnings("unchecked")
    private static Object dig(Map<String, Object> map, String path) {
        Object current = map;
        for (String part : path.split("\\.")) {
            if (!(current instanceof Map<?, ?> m)) {
                return null;
            }
            current = ((Map<String, Object>) m).get(part);
        }
        return current;
    }

    private static String after(Tree tree, Step step) {
        int i = tree.steps().indexOf(step);
        return i + 1 < tree.steps().size() ? tree.steps().get(i + 1).id() : null;
    }

    private static String compact(Map<String, Object> result) {
        String s = String.valueOf(result);
        return s.length() > 220 ? s.substring(0, 220) + "…" : s;
    }
}
