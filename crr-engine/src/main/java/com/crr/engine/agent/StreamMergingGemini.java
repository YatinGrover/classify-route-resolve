package com.crr.engine.agent;

import com.google.adk.models.BaseLlm;
import com.google.adk.models.BaseLlmConnection;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.genai.types.Content;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Flowable;

import java.util.ArrayList;
import java.util.List;

/**
 * The Gemini model the agents use: it always calls Gemini's streaming endpoint, then merges the
 * stream into one complete response before ADK sees it.
 *
 * Why (root cause of the "busy" replies, 11 Nov 2026; docs/steps/13-debug-mode.md):
 *   1. For every Gemini 3.x model our key answers the non-streaming
 *      {@code v1beta …:generateContent} with a bare 404, while
 *      {@code …:streamGenerateContent} works — so ADK's default (non-streaming) call always failed.
 *   2. Turning on ADK's own SSE mode reaches the working endpoint, but ADK then acts on each
 *      streamed chunk: parallel function calls arriving in separate chunks were run one by one and
 *      the trailing empty chunk ended the turn before Gemini saw the tool results (empty reply).
 * Merging here gives ADK exactly what a non-streaming call would have returned — every part in
 * order, thought signatures included (Gemini 3 needs them echoed back) — so ADK runs with
 * streaming off and its normal tool loop works.
 */
final class StreamMergingGemini extends BaseLlm {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(StreamMergingGemini.class);

    private final BaseLlm delegate;

    StreamMergingGemini(BaseLlm delegate) {
        super(delegate.model());
        this.delegate = delegate;
    }

    /**
     * Collects the stream up to and including the chunk that ends the response (a finish reason,
     * turnComplete, or an error), then merges. ADK's streaming Flowable does not complete on its
     * own after the last chunk, so waiting for onComplete would hang the turn; the stream is
     * cancelled once the final chunk is in.
     */
    @Override
    public Flowable<LlmResponse> generateContent(LlmRequest request, boolean stream) {
        long start = System.currentTimeMillis();
        return delegate.generateContent(request, true)
                .doOnSubscribe(x -> log.info("Gemini stream subscribed ({})", model()))
                .doOnNext(c -> log.info("Gemini chunk +{} ms: partial={} finish={} turnComplete={} parts={} error={}",
                        System.currentTimeMillis() - start, c.partial().orElse(null), c.finishReason().orElse(null),
                        c.turnComplete().orElse(null),
                        c.content().flatMap(Content::parts).map(List::size).orElse(0), c.errorMessage().orElse(null)))
                .doOnError(e -> log.warn("Gemini stream error +{} ms: {}", System.currentTimeMillis() - start, e.toString()))
                .doOnCancel(() -> log.info("Gemini stream cancelled +{} ms", System.currentTimeMillis() - start))
                .takeUntil(StreamMergingGemini::isLast)
                .toList()
                .map(StreamMergingGemini::merge)
                .toFlowable();
    }

    private static boolean isLast(LlmResponse chunk) {
        return chunk.finishReason().isPresent() || chunk.turnComplete().orElse(false)
                || chunk.errorCode().isPresent() || chunk.errorMessage().isPresent();
    }

    @Override
    public BaseLlmConnection connect(LlmRequest request) {
        return delegate.connect(request);
    }

    /**
     * One response from the stream's chunks: all parts in order (adjacent plain-text fragments
     * joined), the last usage, finish reason and error. ADK's Gemini stream already emits an
     * aggregated text response at the end; a part repeated by it is not added twice.
     */
    static LlmResponse merge(List<LlmResponse> chunks) {
        if (chunks.isEmpty()) {
            return LlmResponse.builder().build();
        }
        List<Part> parts = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        LlmResponse last = chunks.get(chunks.size() - 1);
        for (LlmResponse chunk : chunks) {
            if (chunk.errorMessage().isPresent() || chunk.errorCode().isPresent()) {
                return chunk;                                     // the error decides the response
            }
            boolean partial = chunk.partial().orElse(false);
            for (Part part : chunk.content().flatMap(Content::parts).orElse(List.of())) {
                boolean plainText = part.text().isPresent() && !part.thought().orElse(false)
                        && part.functionCall().isEmpty() && part.thoughtSignature().isEmpty();
                if (plainText) {
                    if (partial) {
                        text.append(part.text().get());
                    } else {
                        text.setLength(0);                        // ADK's aggregate of the text so far
                        text.append(part.text().get());
                    }
                } else {
                    parts.add(part);
                }
            }
        }
        if (!text.isEmpty()) {
            parts.add(Part.fromText(text.toString()));
        }
        LlmResponse.Builder merged = LlmResponse.builder()
                .content(Content.builder().role("model").parts(parts).build())
                .partial(false)
                .turnComplete(true);
        last.usageMetadata().or(() -> chunks.stream().flatMap(c -> c.usageMetadata().stream()).reduce((a, b) -> b))
                .ifPresent(merged::usageMetadata);
        last.finishReason().or(() -> chunks.stream().flatMap(c -> c.finishReason().stream()).reduce((a, b) -> b))
                .ifPresent(merged::finishReason);
        return merged.build();
    }
}
