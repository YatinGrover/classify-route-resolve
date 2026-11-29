package com.crr.engine.agent;

import com.google.adk.models.LlmResponse;
import com.google.genai.types.Content;
import com.google.genai.types.FinishReason;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.Part;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The merge that keeps ADK's tool loop intact on Gemini's streaming endpoint: parallel function
 * calls arriving in separate chunks come back as one response; streamed text fragments join once.
 */
class StreamMergingGeminiTest {

    private static LlmResponse chunk(boolean partial, Part... parts) {
        return LlmResponse.builder().partial(partial)
                .content(Content.builder().role("model").parts(List.of(parts)).build()).build();
    }

    private static Part call(String name) {
        return Part.builder().functionCall(FunctionCall.builder().name(name).args(Map.of()).build()).build();
    }

    @Test
    void parallelFunctionCallsInSeparateChunksBecomeOneResponse() {
        LlmResponse merged = StreamMergingGemini.merge(List.of(
                chunk(false, call("get_numbers")),
                chunk(false, call("list_bills")),
                LlmResponse.builder().finishReason(new FinishReason(FinishReason.Known.STOP)).build()));
        List<Part> parts = merged.content().orElseThrow().parts().orElseThrow();
        assertThat(parts).extracting(p -> p.functionCall().orElseThrow().name().orElseThrow())
                .containsExactly("get_numbers", "list_bills");
        assertThat(merged.partial()).contains(false);
        assertThat(merged.finishReason()).isPresent();
    }

    @Test
    void streamedTextFragmentsJoinAndTheAggregateIsNotDoubled() {
        LlmResponse merged = StreamMergingGemini.merge(List.of(
                chunk(true, Part.fromText("Your bill ")),
                chunk(true, Part.fromText("went up.")),
                chunk(false, Part.fromText("Your bill went up."))));
        assertThat(merged.content().orElseThrow().parts().orElseThrow())
                .extracting(p -> p.text().orElseThrow()).containsExactly("Your bill went up.");
    }

    @Test
    void anErrorChunkWins() {
        LlmResponse error = LlmResponse.builder().errorMessage("quota").build();
        assertThat(StreamMergingGemini.merge(List.of(chunk(true, Part.fromText("hi")), error)).errorMessage())
                .contains("quota");
    }
}
