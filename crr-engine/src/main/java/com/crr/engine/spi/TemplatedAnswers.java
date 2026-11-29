package com.crr.engine.spi;

import java.util.Optional;

/**
 * The "LLM failed → templated answer where one exists" rule: when an agent errors or runs past its
 * budget, its route can still get a deterministic answer built from the same read-only tools.
 * Optional; without a domain implementation the user gets the issue chips.
 */
public interface TemplatedAnswers {

    /** A templated answer: its text, and the button that opens the matching screen. */
    record Answer(String text, String buttonLabel, String screen) {
    }

    /**
     * The answer for an agent route, or empty when this agent has none.
     *
     * @param recordId the record the turn was routed with, or null
     */
    Optional<Answer> answer(String accountId, String agent, String recordId);

    /** No templates at all: every agent failure shows the issue chips. */
    TemplatedAnswers NONE = (accountId, agent, recordId) -> Optional.empty();
}
