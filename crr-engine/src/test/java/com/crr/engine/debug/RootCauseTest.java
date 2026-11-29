package com.crr.engine.debug;

import com.crr.engine.classify.IntentClassifier.ClassifierUnavailableException;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;

/** RootCause names the failures actually seen against the live Gemini and Jev APIs. */
class RootCauseTest {

    @Test
    void quotaErrorIsNamedWithItsLimit() {
        RootCause c = RootCause.of(new RuntimeException(new RuntimeException(
                "429 . You exceeded your current quota ... Quota exceeded for metric: "
                        + "generativelanguage.googleapis.com/generate_content_free_tier_requests, limit: 5, "
                        + "model: gemini-3.8-flash ... Please retry in 41.2s.")));
        assertThat(c.code()).isEqualTo("QUOTA");
        assertThat(c.summary()).contains("5 requests/minute on gemini-3.8-flash").contains("Retry in about 41 s");
        assertThat(c.userMessage()).contains("usage limit");
    }

    @Test
    void retiredModelIsNamed() {
        RootCause c = RootCause.of(new RuntimeException("404 . This model models/gemini-2.5-flash is no longer "
                + "available to new users. Please update your code to use models/gemini-3.8-flash"));
        assertThat(c.code()).isEqualTo("MODEL_RETIRED");
    }

    @Test
    void timeoutAndClassifierAreNamed() {
        assertThat(RootCause.of(new RuntimeException(new TimeoutException("no event for 20 seconds"))).code())
                .isEqualTo("TIMEOUT");
        assertThat(RootCause.of(new ClassifierUnavailableException("Jev failed twice", null)).code())
                .isEqualTo("CLASSIFIER_DOWN");
    }

    @Test
    void chainIsKeptOutermostFirst() {
        RootCause c = RootCause.of(new IllegalStateException("outer", new IllegalArgumentException("inner")));
        assertThat(c.chain()).containsExactly("IllegalStateException: outer", "IllegalArgumentException: inner");
    }
}
