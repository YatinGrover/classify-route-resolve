package com.crr.engine.debug;

import com.crr.engine.config.ChatConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * "Are the Gemini and Jev keys working?" — answered live, for the debug panel's Check connections
 * button (GET /v1/chat/diagnostics).
 *
 *   Jev:    one tiny classification; costs a few tokens.
 *   Gemini: the model's metadata (GET models/{model}) proves the key and that the model exists,
 *           at no generate quota. Only with {@code generate=true} does it spend one real request,
 *           on the same streaming endpoint the agents use, because the free tier allows 5 a minute.
 *
 * It also reports the last Gemini failure any turn saw, so a quota problem is visible without
 * spending more quota.
 */
@Component
public class Diagnostics {

    private static final String GEMINI = "https://generativelanguage.googleapis.com/v1beta/models/";

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
    private final ObjectMapper json;
    private final String geminiKey;
    private final String geminiModel;
    private final String jevBase;
    private final String jevKey;
    private final String jevModel;
    private final AtomicReference<Map<String, Object>> lastGeminiError = new AtomicReference<>();
    private final ChatConfig config;

    public Diagnostics(ObjectMapper json, ChatConfig config,
                       @Value("${crr.llm.api-key:}") String geminiKey,
                       @Value("${crr.llm.model:gemini-3.8-flash}") String geminiModel,
                       @Value("${crr.classifier.jev.base-url:https://api.typesafe.ai}") String jevBase,
                       @Value("${crr.classifier.jev.api-key:}") String jevKey,
                       @Value("${crr.classifier.jev.model:jev-1.13.0}") String jevModel) {
        this.json = json;
        this.config = config;
        this.geminiKey = geminiKey;
        this.geminiModel = geminiModel;
        this.jevBase = jevBase;
        this.jevKey = jevKey;
        this.jevModel = jevModel;
    }

    /** Called by the chat pipeline whenever a Gemini call fails, so diagnostics can show it. */
    public void recordGeminiFailure(RootCause cause) {
        lastGeminiError.set(Map.of("at", java.time.Instant.now().toString(), "code", cause.code(),
                "summary", cause.summary()));
    }

    public Map<String, Object> check(boolean generate) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("jev", jev());
        report.put("gemini", gemini(generate));
        return report;
    }

    private Map<String, Object> jev() {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("configured", !jevKey.isBlank());
        r.put("model", jevModel);
        if (jevKey.isBlank()) {
            r.put("ok", false);
            r.put("error", "No Jev key configured (crr.classifier.jev.api-key / TYPESAFE_API_KEY)");
            return r;
        }
        var first = config.intents().values().iterator().next();
        String probe = first.examples().get(0);
        String body;
        try {
            body = json.writeValueAsString(Map.of("model", jevModel, "state", Map.of("message", probe),
                    "questions", Map.of("intent", Map.of("type", "choice", "instructions", "Which issue?",
                            "criteria", Map.of(first.key(), first.description(), "other", "Anything else")))));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        long start = System.currentTimeMillis();
        try {
            HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create(jevBase + "/v1/systemone"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Authorization", "Bearer " + jevKey)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            r.put("httpStatus", res.statusCode());
            r.put("latencyMs", System.currentTimeMillis() - start);
            boolean ok = res.statusCode() == 200;
            r.put("ok", ok);
            if (ok) {
                JsonNode intent = json.readTree(res.body()).path("answers").path("intent");
                r.put("probe", "\"" + probe + "\" → " + intent.path("choice").asText()
                        + " (confidence " + intent.path("confidence").asDouble() + ")");
            } else {
                r.put("error", trim(res.body()));
            }
        } catch (Exception e) {
            r.put("ok", false);
            r.put("latencyMs", System.currentTimeMillis() - start);
            r.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        return r;
    }

    private Map<String, Object> gemini(boolean generate) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("configured", !geminiKey.isBlank());
        r.put("model", geminiModel);
        r.put("endpoint", "v1beta streamGenerateContent (SSE) — the non-streaming generateContent answers 404 for 3.x models on this key");
        r.put("freeTierNote", "Free tier: 5 requests/minute on gemini-3.8-flash; one agent turn spends one request per tool hop");
        if (geminiKey.isBlank()) {
            r.put("keyValid", false);
            r.put("error", "No Gemini key configured (crr.llm.api-key / GEMINI_API_KEY)");
            return r;
        }
        long start = System.currentTimeMillis();
        try {
            HttpResponse<String> meta = http.send(HttpRequest.newBuilder(URI.create(GEMINI + geminiModel))
                    .timeout(Duration.ofSeconds(5)).header("x-goog-api-key", geminiKey).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            r.put("metadataStatus", meta.statusCode());
            r.put("metadataLatencyMs", System.currentTimeMillis() - start);
            r.put("keyValid", meta.statusCode() == 200);
            r.put("modelAvailable", meta.statusCode() == 200);
            if (meta.statusCode() != 200) {
                r.put("error", trim(meta.body()));
            }
        } catch (Exception e) {
            r.put("keyValid", false);
            r.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        if (generate) {
            r.put("generateProbe", generateProbe());
        }
        r.put("lastFailureSeen", lastGeminiError.get());
        return r;
    }

    /** One real request on the agents' endpoint. Costs 1 of the 5 free requests per minute. */
    private Map<String, Object> generateProbe() {
        Map<String, Object> r = new LinkedHashMap<>();
        long start = System.currentTimeMillis();
        try {
            HttpResponse<String> res = http.send(HttpRequest.newBuilder(
                            URI.create(GEMINI + geminiModel + ":streamGenerateContent?alt=sse"))
                    .timeout(Duration.ofSeconds(20))
                    .header("x-goog-api-key", geminiKey)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "{\"contents\":[{\"role\":\"user\",\"parts\":[{\"text\":\"Reply with OK\"}]}]}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            r.put("httpStatus", res.statusCode());
            r.put("latencyMs", System.currentTimeMillis() - start);
            r.put("ok", res.statusCode() == 200);
            if (res.statusCode() != 200) {
                r.put("error", trim(res.body()));
                r.put("rootCause", RootCause.of(new RuntimeException(res.statusCode() + " " + res.body())).summary());
            }
        } catch (Exception e) {
            r.put("ok", false);
            r.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        return r;
    }

    private static String trim(String body) {
        return body.length() > 600 ? body.substring(0, 600) + "…" : body;
    }
}
