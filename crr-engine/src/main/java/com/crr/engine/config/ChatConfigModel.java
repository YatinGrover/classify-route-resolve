package com.crr.engine.config;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

/**
 * The config records: the intent catalogue, the bindings table, the decision trees and the agents.
 * They are JSON files under resources/crr/, loaded and gated at startup by {@link ChatConfig}; the
 * flow builder compiles business flows into the same shapes.
 */
public final class ChatConfigModel {

    private ChatConfigModel() {
    }

    /**
     * One intent of the catalogue. {@code description} is what the classifier gets as the
     * intent's criteria; {@code chipLabel} is set on the intents offered as issue chips.
     */
    public record IntentDef(
            String key,
            String description,
            List<String> examples,
            String chipLabel) {
    }

    /** One row of the bindings table: which handler serves an intent, for which records, for what share of sessions. */
    public record Binding(
            String intent,
            @JsonProperty("handler_type") String handlerType,   // TREE or AGENT
            @JsonProperty("handler_id") String handlerId,
            @JsonProperty("tree_version") Integer treeVersion,
            Map<String, String> conditions,                     // record_type / record_status
            int priority,
            @JsonProperty("rollout_pct") Integer rolloutPct,
            String status) {                                    // DRAFT, PUBLISHED, RETIRED

        public boolean published() {
            return "PUBLISHED".equals(status);
        }
    }

    /** A decision tree: a header plus an ordered ladder of steps. */
    public record Tree(
            String id,
            String name,
            int version,
            List<String> needs,
            Fallback fallback,
            List<Step> steps) {

        public Step step(String id) {
            return steps.stream().filter(s -> s.id().equals(id)).findFirst().orElse(null);
        }

        public boolean needsRecord() {
            return needs != null && needs.contains("record");
        }
    }

    /** Where a tree goes when it gives up: a handoff to an agent or a human. */
    public record Fallback(String type, String target) {
    }

    /**
     * One step. The {@code type} decides which fields apply; the validator enforces it.
     * {@code args} maps tool arguments to literals or saved answers; a tool wanting the record
     * parameter (RecordDirectory.toolParam) gets the session's record without being asked.
     */
    public record Step(
            String id,
            String type,                                        // check, ask, inform, action, handoff, resolve
            String tool,
            Map<String, String> args,
            List<When> when,
            @JsonProperty("only_if") Condition onlyIf,
            @JsonProperty("on_error") String onError,
            String text,
            List<Option> options,
            @JsonProperty("save_as") String saveAs,
            Button button,
            String target,                                      // handoff: agent name or "human"
            @JsonProperty("goto") String gotoStep,
            @JsonProperty("on_no") String onNo,
            boolean end) {
    }

    /** One branch of a check: the first condition that matches decides where to go. */
    public record When(@JsonProperty("if") Condition condition, @JsonProperty("goto") String gotoStep) {
    }

    /**
     * A condition: one {field, op, value}, or a combination via {@code all} / {@code any}.
     * Operators: eq, ne, gt, gte, lt, lte, in, exists. No free code.
     */
    public record Condition(
            String field,
            String op,
            JsonNode value,
            List<Condition> all,
            List<Condition> any) {
    }

    /** One chip of an ask step. Without a goto, the tree continues at the next step. */
    public record Option(String id, String label, @JsonProperty("goto") String gotoStep) {
    }

    /** An action step's button: opens an app screen; the user confirms there (the bot never writes). */
    public record Button(String label, String screen, Map<String, String> params) {
    }

    /**
     * One LLM specialist (agents.json). Each gets its own instruction file and only its own tools.
     *
     * @param instruction classpath file under crr/, e.g. "agents/statement_explainer.md"
     * @param tools       the tools it may call; empty = every read-only tool (the general assistant)
     * @param button      the deterministic next-step button appended after its reply, or null
     */
    public record AgentDef(String name, String description, String instruction, List<String> tools, Button button) {
    }
}
