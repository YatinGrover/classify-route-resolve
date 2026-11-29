package com.crr.engine.agent;

import com.google.adk.models.BaseLlm;
import com.google.adk.models.BaseLlmConnection;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.genai.types.Content;
import com.google.genai.types.FinishReason;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Flowable;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * A scripted stand-in for Gemini (crr.llm.mode=mock), used by every test so the suite
 * never calls the real model. The live key is for the running app only (UI and manual testing).
 *
 * It drives ADK's real tool loop, so tests still cover the agents, the tool adapter, the trace
 * and the reply validator:
 *   1. First call of a turn: asks for up to two of the agent's tools at once (parallel function
 *      calls). Only account-level tools (no required parameter), since a script cannot know the
 *      user's records.
 *   2. Once the tool results are in: writes a reply built only from their *_display fields, so
 *      the validator accepts it.
 *
 * Tests steer the next call through {@link Control}: fail it (e.g. a real 429 message) or make it
 * invent a figure (the validator must reject it).
 */
public final class MockGemini extends BaseLlm {

    private final String agent;
    private final List<String> firstCalls;
    private final Control control;

    /** @param firstCalls the tools this agent asks for on its first call of a turn */
    MockGemini(String agent, List<String> firstCalls, Control control) {
        super("mock-gemini");
        this.agent = agent;
        this.firstCalls = firstCalls;
        this.control = control;
    }

    /** What the next mocked Gemini call should do instead of the script. Thread-safe; one-shot per entry. */
    @Component
    public static class Control {

        sealed interface Next {
            record Fail(String message) implements Next {
            }

            record Invent(String text) implements Next {
            }
        }

        private final ConcurrentLinkedQueue<Next> next = new ConcurrentLinkedQueue<>();
        private volatile int calls;

        /** The next call throws, as the Gemini client would (e.g. a 429 quota message). */
        public void failNext(String message) {
            next.add(new Next.Fail(message));
        }

        /** The next call answers with this text, figures and all (to test the validator). */
        public void answerNext(String text) {
            next.add(new Next.Invent(text));
        }

        /** How many mocked Gemini calls were made since startup. */
        public int calls() {
            return calls;
        }

        public void reset() {
            next.clear();
        }

        Optional<Next> poll() {
            calls++;
            return Optional.ofNullable(next.poll());
        }
    }

    @Override
    public Flowable<LlmResponse> generateContent(LlmRequest request, boolean stream) {
        return Flowable.fromCallable(() -> {
            Optional<Control.Next> scripted = control.poll();
            if (scripted.isPresent() && scripted.get() instanceof Control.Next.Fail fail) {
                throw new RuntimeException(fail.message());
            }
            if (scripted.isPresent() && scripted.get() instanceof Control.Next.Invent invent) {
                return text(invent.text());
            }
            List<FunctionResponse> results = latestFunctionResponses(request.contents());
            if (results.isEmpty()) {
                if (firstCalls.isEmpty()) {
                    return text("[mock " + agent + "] I have no account-level tool to look at, so I can't say more.");
                }
                List<Part> calls = firstCalls.stream()
                        .map(name -> Part.builder().functionCall(
                                FunctionCall.builder().name(name).args(Map.of()).build()).build())
                        .toList();
                return LlmResponse.builder()
                        .content(Content.builder().role("model").parts(calls).build())
                        .finishReason(new FinishReason(FinishReason.Known.STOP))
                        .build();
            }
            return text(summary(results));
        });
    }

    @Override
    public BaseLlmConnection connect(LlmRequest request) {
        throw new UnsupportedOperationException("Live connections are not mocked");
    }

    /** The function responses in the most recent content, i.e. the results of our last calls. */
    private static List<FunctionResponse> latestFunctionResponses(List<Content> contents) {
        if (contents.isEmpty()) {
            return List.of();
        }
        return contents.get(contents.size() - 1).parts().orElse(List.of()).stream()
                .flatMap(p -> p.functionResponse().stream())
                .toList();
    }

    /** "[mock statement_explainer] get_balance: amount due $49.00; due date 20 Nov 2026." — tool fields only. */
    private String summary(List<FunctionResponse> results) {
        List<String> lines = new ArrayList<>();
        for (FunctionResponse r : results) {
            Map<String, Object> body = r.response().orElse(Map.of());
            List<String> fields = body.entrySet().stream()
                    .filter(e -> e.getKey().endsWith("_display") && e.getValue() != null)
                    .map(e -> e.getKey().replace("_display", "").replace('_', ' ') + " " + e.getValue())
                    .toList();
            lines.add(r.name().orElse("?") + (fields.isEmpty() ? " answered" : ": " + String.join("; ", fields)));
        }
        return "[mock " + agent + "] " + String.join(". ", lines) + ".";
    }

    private static LlmResponse text(String text) {
        return LlmResponse.builder()
                .content(Content.builder().role("model").parts(List.of(Part.fromText(text))).build())
                .finishReason(new FinishReason(FinishReason.Known.STOP))
                .build();
    }
}
