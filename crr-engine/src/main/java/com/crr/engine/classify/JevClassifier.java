package com.crr.engine.classify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The Jev client (TypeSafe System One), a decision model rather than a chat model: you send a
 * state (what you know) and questions (what you want decided), and it returns a choice per
 * question with a probability for every option. One POST per typed message answers four questions
 * at once — intent, target record, wants_action, escalate — and one smaller POST maps a typed
 * answer onto a waiting tree step's options.
 *
 * Failure handling: one retry after a timeout or error, then ClassifierUnavailable, which the
 * orchestrator answers with the issue chips. A blank API key fails fast the same way, so tests
 * and offline demos never touch the network. Built by ClassifierConfig (crr.classifier.provider).
 */
public class JevClassifier implements IntentClassifier {

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final ObjectMapper json;
    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final int timeoutMs;
    private final String domainHint;

    /**
     * @param domainHint what the assistant is for, e.g. "telecom self-care"; folded into the intent
     *                   question so the classifier knows the setting
     */
    public JevClassifier(ObjectMapper json, String baseUrl, String apiKey, String model, int timeoutMs, String domainHint) {
        this.json = json;
        this.baseUrl = baseUrl;
        this.apiKey = apiKey;
        this.model = model;
        this.timeoutMs = timeoutMs;
        this.domainHint = domainHint;
    }

    @Override
    public Classification classify(ChatState state, Map<String, String> intentCriteria) {
        ObjectNode request = json.createObjectNode();
        request.put("model", model);
        request.set("state", json.valueToTree(stateJson(state)));
        ObjectNode questions = request.putObject("questions");
        choice(questions, "intent",
                "Which one issue is the user's latest message to a " + domainHint + " assistant mainly about? "
                        + "Use the records in the state to break ties. "
                        + "If active_flow is set and the message answers its question, choose continue_flow.",
                intentCriteria);
        choice(questions, "target", "Which of the user's records is the message about?", targetCriteria(state));
        noul(questions, "wants_action",
                "The user wants something done on their account now, rather than an explanation or instructions.");
        noul(questions, "escalate", "The user asks for a human agent, or is angry or distressed.");

        long start = System.currentTimeMillis();
        Call call = call(request);
        JsonNode answers = call.response().path("answers");
        JsonNode intent = answers.path("intent");
        List<Map.Entry<String, Double>> ranked = ranked(intent.path("probabilities"));
        return new Classification(
                intent.path("choice").asText(),
                intent.path("confidence").asDouble(),
                ranked.size() < 2 ? null : ranked.get(1).getKey(),
                ranked.size() < 2 ? 1.0 : ranked.get(0).getValue() - ranked.get(1).getValue(),
                answers.path("target").path("choice").asText("unclear"),
                answers.path("wants_action").path("noul").asDouble(),
                answers.path("escalate").path("noul").asDouble(),
                ranked.stream().map(Map.Entry::getKey).limit(3).toList(),
                new Exchange(request, call.response(), System.currentTimeMillis() - start, call.attempts()));
    }

    @Override
    public String mapOption(String question, String reply, Map<String, String> optionCriteria) {
        ObjectNode request = json.createObjectNode();
        request.put("model", model);
        ObjectNode state = request.putObject("state");
        state.put("question", question);
        state.put("reply", reply);
        choice(request.putObject("questions"), "option",
                "Which option is the user's reply picking? Choose none if it picks none of them.", optionCriteria);
        return call(request).response().path("answers").path("option").path("choice").asText("none");
    }

    /** True when an API key is configured (diagnostics). */
    public boolean configured() {
        return !apiKey.isBlank();
    }

    // ---------------------------------------------------------------- request plumbing

    private Map<String, Object> stateJson(ChatState state) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("message", state.message());
        s.put("history", state.history());
        s.put("active_flow", state.activeFlow() == null ? Map.of() : state.activeFlow());
        s.put("entry_context", state.entryContext());
        s.put("records", state.records().stream().map(r -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ref", r.ref());
            m.put("label", r.label());
            m.put("kind", r.kind() == null ? null : r.kind().toLowerCase(Locale.ROOT));
            m.put("status", r.status());
            m.putAll(r.facts());
            return m;
        }).toList());
        return s;
    }

    private static Map<String, String> targetCriteria(ChatState state) {
        Map<String, String> criteria = new LinkedHashMap<>();
        state.records().forEach(r -> criteria.put(r.ref(), r.description()));
        criteria.put("unclear", "Cannot tell from the message and state");
        return criteria;
    }

    private static void choice(ObjectNode questions, String name, String instructions, Map<String, String> criteria) {
        ObjectNode q = questions.putObject(name);
        q.put("type", "choice");
        q.put("instructions", instructions);
        ObjectNode c = q.putObject("criteria");
        criteria.forEach(c::put);
    }

    private static void noul(ObjectNode questions, String name, String instructions) {
        ObjectNode q = questions.putObject(name);
        q.put("type", "noul");
        q.put("instructions", instructions);
    }

    /** A Jev answer and how many attempts it took (1, or 2 after one retry). */
    private record Call(JsonNode response, int attempts) {
    }

    /** POSTs to Jev with the configured timeout; one retry, then ClassifierUnavailable. */
    private Call call(ObjectNode request) {
        if (apiKey.isBlank()) {
            throw new ClassifierUnavailableException("No Jev API key configured", null);
        }
        Exception last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                HttpRequest httpRequest = HttpRequest.newBuilder(URI.create(baseUrl + "/v1/systemone"))
                        .timeout(Duration.ofMillis(timeoutMs))
                        .header("Authorization", "Bearer " + apiKey)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(request.toString()))
                        .build();
                HttpResponse<String> response = http.send(httpRequest, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200) {
                    String body = response.body();
                    throw new IllegalStateException("Jev answered " + response.statusCode() + ": "
                            + (body.length() > 300 ? body.substring(0, 300) : body));
                }
                return new Call(json.readTree(response.body()), attempt + 1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ClassifierUnavailableException("Interrupted while calling Jev", e);
            } catch (Exception e) {
                last = e;
            }
        }
        throw new ClassifierUnavailableException("Jev failed twice (timeout " + timeoutMs + " ms): "
                + (last == null ? "unknown" : last.getClass().getSimpleName() + ": " + last.getMessage()), last);
    }

    /** The intent probabilities, highest first, for the runner-up, the gap and the clarify chips. */
    private static List<Map.Entry<String, Double>> ranked(JsonNode probabilities) {
        List<Map.Entry<String, Double>> sorted = new ArrayList<>();
        probabilities.properties().forEach(e -> sorted.add(Map.entry(e.getKey(), e.getValue().asDouble())));
        sorted.sort(Comparator.comparingDouble((Map.Entry<String, Double> e) -> e.getValue()).reversed());
        return sorted;
    }
}
