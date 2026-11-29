package com.crr.engine.builder;

import java.time.Instant;
import java.util.List;

/**
 * A business flow, in the shape business thinks about it — not a tree. The flow builder edits these;
 * FlowCompiler turns one into a decision tree plus its bindings.
 *
 * <pre>
 *   When customers say:  [Track my order] [Return an item]          (issues)
 *   For:                 international orders only                 (records)
 *   Check, in order:     1. The payment failed → reply + "Retry payment"
 *                        2. The carrier reported a problem → reply, ask "Did this help?"
 *   Otherwise:           reply, hand over to a person
 * </pre>
 */
public final class FlowModel {

    private FlowModel() {
    }

    /** "All records" in {@link Content#records()}; otherwise a record kind id, e.g. INTERNATIONAL. */
    public static final String ALL = "ALL";

    /** What happens after the reply. */
    public enum After { DONE, ASK_IF_HELPED, HAND_TO_PERSON }

    /**
     * What business edits: everything about the flow except its lifecycle.
     *
     * @param records {@link #ALL} or one record kind (RecordDirectory.kinds)
     */
    public record Content(String name, String description, List<String> issues, String records,
                          List<Rule> checks, Outcome otherwise) {
    }

    /** "If [check] → [outcome]". {@code days} only for checks that need a number of days. */
    public record Rule(String check, Integer days, Outcome then) {
    }

    /**
     * The bot's answer: a reply (may quote {Details}), an optional button (a vocabulary button id),
     * and what happens next.
     */
    public record Outcome(String message, String button, After after) {
    }

    /** DRAFT: never published. LIVE: answering customers. OFF: was live, taken off. */
    public enum Status { DRAFT, LIVE, OFF }

    /** One published version, kept so it can be restored. */
    public record Version(int version, Instant publishedAt, String publishedBy, Content content) {
    }

    /**
     * A flow as stored: the draft being edited, its lifecycle, and every published version.
     *
     * @param id          "F1", "F2", …; also the compiled tree's id
     * @param liveVersion the version answering customers now (0 when not live)
     */
    public record Flow(String id, Content draft, Status status, int liveVersion, List<Version> versions,
                       Instant updatedAt, String updatedBy) {
    }
}
