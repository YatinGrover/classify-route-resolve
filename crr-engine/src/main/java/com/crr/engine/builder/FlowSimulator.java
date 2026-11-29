package com.crr.engine.builder;

import com.crr.engine.agent.TreeRunnerAgent;
import com.crr.engine.config.ChatConfigModel.Step;
import com.crr.engine.config.ChatConfigModel.Tree;
import com.crr.engine.config.ChatConfigModel.When;
import com.crr.engine.session.ChatSessions.TreeRun;
import com.crr.engine.spi.RecordDirectory;
import com.crr.engine.tools.ToolRegistry;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * "Try it": runs a draft against a real demo customer's data, without a chat session, a ticket or
 * any side effect. Tools are the same read-only tools the bot uses; tool arguments, conditions and
 * templates go through the tree runner's own code, so the result is what a customer would get.
 *
 * It walks the compiled ladder like the runner does and reports each step in product words:
 * "Check 1: The payment failed → no", "Reply: …", "Button: Retry payment", "Asks: Did this help?".
 */
@Component
public class FlowSimulator {

    /** One line of the trace, e.g. {kind: CHECK, text: "Check 1: The payment failed", result: "no"}. */
    public record Line(String kind, String text, String result) {
    }

    /** What the customer would see, and how the flow got there. */
    public record Result(String matched, List<Line> lines) {
    }

    private final ToolRegistry tools;
    private final RecordDirectory records;

    public FlowSimulator(ToolRegistry tools, RecordDirectory records) {
        this.tools = tools;
        this.records = records;
    }

    public Result run(FlowCompiler.Compiled compiled, String accountId, String recordId) {
        Tree tree = compiled.tree();
        Map<String, String> labels = compiled.stepLabels();
        TreeRun run = new TreeRun(tree.id(), tree.version(), recordId);
        Map<String, Object> record = TreeRunnerAgent.recordContext(records, accountId, recordId);
        List<Line> lines = new ArrayList<>();
        String matched = "Otherwise";
        String cursor = tree.steps().get(0).id();
        for (int guard = 0; guard < 60 && cursor != null; guard++) {
            Step step = tree.step(cursor);
            String label = labels.getOrDefault(step.id(), step.id());
            if (step.onlyIf() != null && !TreeRunnerAgent.matches(step.onlyIf(), Map.of(), record)) {
                if (!step.id().startsWith("d_")) {
                    lines.add(new Line("SKIP", label, "skipped for this kind of " + records.noun()));
                }
                cursor = next(tree, step);
                continue;
            }
            switch (step.type()) {
                case "check" -> {
                    Map<String, Object> args = TreeRunnerAgent.toolArgs(step, run, records.toolParam(), tools);
                    Map<String, Object> result = tools.run(accountId, step.tool(), args);
                    run.results.put(step.id(), result);
                    if (step.id().startsWith("d_")) {
                        cursor = next(tree, step);
                        continue;
                    }
                    if (result.containsKey("error")) {
                        lines.add(new Line("CHECK", label, "couldn't check (" + result.get("error") + ") → skipped"));
                        cursor = step.onError();
                        continue;
                    }
                    String to = null;
                    for (When w : step.when() == null ? List.<When>of() : step.when()) {
                        if (TreeRunnerAgent.matches(w.condition(), result, record)) {
                            to = w.gotoStep();
                            break;
                        }
                    }
                    lines.add(new Line("CHECK", label, to == null ? "no" : "yes"));
                    if (to != null) {
                        matched = label.substring(0, label.indexOf(':') < 0 ? label.length() : label.indexOf(':'));
                    }
                    cursor = to != null ? to : next(tree, step);
                }
                case "inform", "action" -> {
                    lines.add(new Line("REPLY", TreeRunnerAgent.render(step.text(), run), null));
                    if (step.button() != null) {
                        lines.add(new Line("BUTTON", step.button().label(), "opens " + step.button().screen()));
                    }
                    cursor = step.end() ? null : step.gotoStep() != null ? step.gotoStep() : next(tree, step);
                }
                case "resolve" -> {
                    lines.add(new Line("ASK", "Did this help?", "Yes ends the chat; No hands over to a person"));
                    cursor = null;
                }
                case "handoff" -> {
                    lines.add(new Line("HANDOFF", "Hands over to a person, with what was checked", null));
                    cursor = null;
                }
                default -> cursor = next(tree, step);
            }
        }
        return new Result(matched, lines);
    }

    private static String next(Tree tree, Step step) {
        int i = tree.steps().indexOf(step);
        return i + 1 < tree.steps().size() ? tree.steps().get(i + 1).id() : null;
    }
}
