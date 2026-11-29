package com.crr.engine.classify;

import java.util.List;
import java.util.Map;

/**
 * Classifies one free-text turn. Implementations: Jev ({@link JevClassifier}), a scoring decision
 * model, and {@link LocalClassifier}, an offline example-overlap scorer for keyless demos. The
 * interface exists so the classifier can be swapped (another model, a stub in tests) without
 * touching the orchestrator or router.
 */
public interface IntentClassifier {

    /**
     * One call per free-text turn: the intent, the record meant (the target), and two yes/no signals.
     * {@code intentCriteria} is the published intent catalogue (key → description sent as criteria).
     *
     * @throws ClassifierUnavailableException when the classifier cannot answer (down, timed out, no key);
     *         the orchestrator then falls back to the issue chips
     */
    Classification classify(ChatState state, Map<String, String> intentCriteria);

    /**
     * Maps a typed answer to one of a waiting tree step's options.
     * Returns the option id, or "none" when the reply matches none of them.
     */
    String mapOption(String question, String reply, Map<String, String> optionCriteria);

    /** What the orchestrator sends: the state block of the classifier request. */
    record ChatState(
            String message,
            List<Map<String, String>> history,
            Map<String, Object> activeFlow,
            Map<String, Object> entryContext,
            List<RecordInfo> records) {
    }

    /**
     * One record as the classifier sees it: a short ref and a masked label, never the full id.
     * {@code facts} carries the domain's tie-breaking fields (RecordDirectory.classifierFacts).
     */
    record RecordInfo(String ref, String label, String kind, String status, String description,
                      Map<String, Object> facts) {
    }

    /**
     * What the orchestrator keeps of the answer.
     * {@code top} is the intents by probability, best first, for the clarify chips.
     * {@code exchange} is the raw call, for the debug trace; null when no call was made.
     */
    record Classification(
            String intent,
            double confidence,
            String runnerUp,
            double gap,
            String targetRef,
            double wantsAction,
            double escalate,
            List<String> top,
            Exchange exchange) {

        /** A certain classification, as a chip or entry button supplies it. */
        public static Classification certain(String intent, String targetRef) {
            return new Classification(intent, 1.0, null, 1.0, targetRef, 0, 0, List.of(intent), null);
        }

        /** The same classification with the target resolved to a real record id (server-side only). */
        public Classification withTarget(String recordId) {
            return new Classification(intent, confidence, runnerUp, gap, recordId, wantsAction, escalate, top, exchange);
        }
    }

    /** One raw classifier call, for the debug trace: what was sent, what came back, how long. */
    record Exchange(Object request, Object response, long millis, int attempts) {
    }

    /** The classifier is unreachable, misconfigured or over its timeout. */
    class ClassifierUnavailableException extends RuntimeException {
        public ClassifierUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
