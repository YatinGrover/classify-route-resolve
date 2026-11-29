package com.crr.engine.agent;

import com.crr.engine.debug.ChatTrace;
import com.crr.engine.debug.ChatTrace.Stage;
import com.crr.engine.debug.Diagnostics;
import com.crr.engine.debug.RootCause;
import com.google.adk.agents.Callbacks;
import com.google.adk.models.LlmRequest;
import com.google.genai.types.Part;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * ADK model callbacks that put every Gemini call of a turn on the debug trace: the request
 * (agent, call number, tools offered), the response (function calls asked for, or the text, plus
 * token usage and latency), and any model error with its root cause. They observe only — each
 * returns empty, so ADK carries on exactly as without them.
 *
 * In SSE streaming mode ADK calls the after-callback for every partial chunk; only the final,
 * aggregated response is traced.
 */
final class ModelTraceCallbacks {

    private final ChatTrace trace;
    private final Diagnostics diagnostics;
    private final String agentName;
    private final String model;
    private final Map<String, Long> startedAt = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> callNumber = new ConcurrentHashMap<>();

    ModelTraceCallbacks(ChatTrace trace, Diagnostics diagnostics, String agentName, String model) {
        this.trace = trace;
        this.diagnostics = diagnostics;
        this.agentName = agentName;
        this.model = model;
    }

    Callbacks.BeforeModelCallbackSync before() {
        return (ctx, request) -> {
            String key = ctx.invocationId();
            startedAt.put(key, System.currentTimeMillis());
            int n = callNumber.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
            Map<String, Object> detail = ChatTrace.detail("model", model, "agent", agentName);
            try {
                LlmRequest built = request.build();
                detail.put("contents", built.contents().size());
                detail.put("toolsOffered", List.copyOf(built.tools().keySet()));
            } catch (RuntimeException ignored) {
                // the builder may not be complete yet; the call number and model are enough
            }
            trace.ok(ctx.sessionId(), Stage.LLM, "Gemini call #" + n + " by " + agentName
                    + " → " + model + " (streamGenerateContent, merged)", null, detail);
            return Optional.empty();
        };
    }

    Callbacks.AfterModelCallbackSync after() {
        return (ctx, response) -> {
            if (response.partial().orElse(false)) {
                return Optional.empty();
            }
            Long start = startedAt.remove(ctx.invocationId());
            Long ms = start == null ? null : System.currentTimeMillis() - start;
            List<Part> parts = response.content().flatMap(c -> c.parts()).orElse(List.of());
            List<String> calls = parts.stream()
                    .filter(p -> p.functionCall().isPresent())
                    .map(p -> p.functionCall().get().name().orElse("?")
                            + p.functionCall().get().args().map(Object::toString).orElse("{}"))
                    .toList();
            String text = String.join("", parts.stream().map(p -> p.text().orElse("")).toList()).strip();
            Map<String, Object> detail = ChatTrace.detail(
                    "functionCalls", calls.isEmpty() ? null : calls,
                    "text", text.isEmpty() ? null : text,
                    "usage", response.usageMetadata().map(u -> ChatTrace.detail(
                            "prompt", u.promptTokenCount().orElse(null),
                            "output", u.candidatesTokenCount().orElse(null),
                            "thinking", u.thoughtsTokenCount().orElse(null),
                            "total", u.totalTokenCount().orElse(null))).orElse(null),
                    "error", response.errorMessage().orElse(null));
            if (response.errorCode().isPresent() || response.errorMessage().isPresent()) {
                trace.error(ctx.sessionId(), Stage.LLM, "Gemini answered with an error: "
                        + response.errorMessage().orElse(String.valueOf(response.errorCode().get())), detail);
            } else if (!calls.isEmpty()) {
                trace.ok(ctx.sessionId(), Stage.LLM, "Gemini asks for tools: " + String.join(", ",
                        calls.stream().map(c -> c.substring(0, c.indexOf('{') < 0 ? c.length() : c.indexOf('{'))).toList()),
                        ms, detail);
            } else {
                trace.ok(ctx.sessionId(), Stage.LLM, "Gemini wrote the reply (" + text.length() + " chars)", ms, detail);
            }
            return Optional.empty();
        };
    }

    Callbacks.OnModelErrorCallbackSync onError() {
        return (ctx, request, error) -> {
            Long start = startedAt.remove(ctx.invocationId());
            if (error instanceof InterruptedException || error.getCause() instanceof InterruptedException) {
                // Not a Gemini error: the turn budget ran out and cancelled the wait.
                trace.error(ctx.sessionId(), Stage.LLM, "Gemini sent nothing for "
                        + (start == null ? "the whole turn" : (System.currentTimeMillis() - start) / 1000 + " s")
                        + " — call cancelled by the turn budget (Google-side queueing on this key)", null);
                return Optional.empty();
            }
            RootCause cause = RootCause.of(error);
            diagnostics.recordGeminiFailure(cause);
            trace.error(ctx.sessionId(), Stage.LLM, "Gemini call failed: " + cause.summary(), cause);
            return Optional.empty();
        };
    }
}
