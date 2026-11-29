package com.crr.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.events.Event;
import com.google.genai.types.Content;
import com.google.genai.types.Part;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The chat reply protocol: a turn streams message, chips, button and handoff events,
 * then done. The orchestrator and the tree runner emit them as one-line JSON envelopes inside ADK
 * events (their author tells ChatService to unwrap); an LLM agent's events carry plain text.
 */
public final class ChatEvents {

    public static final String ORCHESTRATOR = "orchestrator";
    public static final String TREE_RUNNER = "tree_runner";

    private static final ObjectMapper JSON = new ObjectMapper();

    private ChatEvents() {
    }

    // ---------------------------------------------------------------- envelopes

    public static Map<String, Object> message(String text) {
        return Map.of("kind", "message", "text", text);
    }

    /** Option chips. {@code id} is sent back as optionId when tapped. */
    public static Map<String, Object> chips(List<Map<String, String>> chips) {
        return Map.of("kind", "chips", "chips", chips);
    }

    public static Map<String, String> chip(String id, String label) {
        return Map.of("id", id, "label", label);
    }

    /** A button that opens an app screen; the user confirms any action there. */
    public static Map<String, Object> button(String label, String screen, Map<String, String> params) {
        return Map.of("kind", "button", "label", label, "screen", screen, "params", params == null ? Map.of() : params);
    }

    public static Map<String, Object> handoff(String ticketId, String message) {
        return Map.of("kind", "handoff", "ticketId", ticketId, "text", message);
    }

    // ---------------------------------------------------------------- ADK plumbing

    /** Wraps one envelope as an ADK event by the given author. */
    public static Event event(String author, String invocationId, Map<String, Object> envelope) {
        try {
            return Event.builder()
                    .id(UUID.randomUUID().toString())
                    .invocationId(invocationId)
                    .author(author)
                    .content(Content.builder().role("model")
                            .parts(List.of(Part.fromText(JSON.writeValueAsString(envelope)))).build())
                    .build();
        } catch (Exception e) {
            throw new IllegalStateException("Could not build a chat event", e);
        }
    }

    /** Reads an envelope back; null when the event is not an envelope (an LLM agent's event). */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> unwrap(Event event) {
        if (!ORCHESTRATOR.equals(event.author()) && !TREE_RUNNER.equals(event.author())) {
            return null;
        }
        String text = text(event);
        if (text == null || !text.startsWith("{")) {
            return null;
        }
        try {
            return JSON.readValue(text, Map.class);
        } catch (Exception e) {
            return null;
        }
    }

    /** The concatenated text parts of an event (model thoughts excluded), or null if it has none. */
    public static String text(Event event) {
        return event.content()
                .map(c -> String.join("", c.parts().orElse(List.of()).stream()
                        .filter(p -> !p.thought().orElse(false))
                        .map(p -> p.text().orElse("")).toList()))
                .filter(t -> !t.isBlank())
                .orElse(null);
    }
}
