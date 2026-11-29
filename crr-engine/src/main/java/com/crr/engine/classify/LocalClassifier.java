package com.crr.engine.classify;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * An offline classifier for keyless demos and tests: it scores a message against each intent's
 * description and example phrases by word overlap, and turns the scores into a probability
 * distribution, so the router's confidence and gap rules work exactly as with a real model.
 *
 * It is deliberately simple — a stand-in that keeps the pipeline runnable, not a replacement for a
 * trained classifier. Accuracy grows with the examples in intents.json, which is the same lever a
 * real classifier has. What it does:
 *
 *   intent   cosine overlap of the message's words with each example (best one wins per intent);
 *            nothing overlapping enough → out_of_scope. Words that name one of the user's records
 *            ("camera lens") say which record, not what is wanted, so they count as the one word
 *            "item" here — write examples like "Where is my item?" to match them
 *   resume   with a tree waiting, a message naming one of its options → continue_flow
 *   target   a record whose last 4 characters, distinctive words (from its description) or kind
 *            word appear in the message, when exactly one record fits
 *   escalate distress words ("furious", "fed up", …) score high; wants_action stays 0
 */
public class LocalClassifier implements IntentClassifier {

    private static final Pattern WORD = Pattern.compile("[a-z0-9]+");
    private static final Set<String> STOP = Set.of("a", "an", "the", "i", "my", "me", "is", "it", "to", "of", "and",
            "or", "in", "on", "for", "so", "do", "does", "did", "be", "am", "are", "was", "this", "that", "with",
            "what", "why", "how", "can", "you", "your", "please", "has", "have", "just", "still", "but",
            "at", "from", "will", "there", "any", "some", "its", "im", "ive", "we", "our", "us", "hi", "hello");
    private static final Set<String> DISTRESS = java.util.stream.Stream.of("furious", "angry", "ridiculous", "worst",
            "unacceptable", "scam", "disgusting", "useless", "fed").map(LocalClassifier::stem).collect(Collectors.toSet());
    private static final double SHARPNESS = 9.0;
    /** What words naming one of the user's records count as when scoring intents. */
    static final String ITEM = "item";
    private static final double MIN_SCORE = 0.2;

    private final Map<String, List<String>> examples;

    /** @param examples intent key → its example phrases (from intents.json) */
    public LocalClassifier(Map<String, List<String>> examples) {
        this.examples = examples;
    }

    @Override
    public Classification classify(ChatState state, Map<String, String> intentCriteria) {
        long start = System.currentTimeMillis();
        Set<String> words = words(state.message());
        Map<String, Set<String>> recordWords = distinctiveWords(state.records());
        Set<String> intentWords = new HashSet<>(words);
        recordWords.values().forEach(intentWords::removeAll);
        if (intentWords.size() < words.size()) {
            intentWords.add(ITEM);                                 // "where is my camera lens" → "where … item"
        }

        Map<String, Double> scores = new LinkedHashMap<>();
        for (String key : intentCriteria.keySet()) {
            if (key.equals("continue_flow")) {
                continue;
            }
            double best = similarity(intentWords, words(intentCriteria.get(key))) * 0.8;
            for (String example : examples.getOrDefault(key, List.of())) {
                best = Math.max(best, similarity(intentWords, words(example)));
            }
            scores.put(key, best);
        }
        if (state.activeFlow() != null && answersActiveFlow(words, state.activeFlow())) {
            scores.put("continue_flow", 1.0);
        }

        List<Map.Entry<String, Double>> ranked = new ArrayList<>(scores.entrySet());
        ranked.sort(Comparator.comparingDouble((Map.Entry<String, Double> e) -> e.getValue()).reversed());
        Map<String, Double> probabilities = softmax(ranked);
        String top = ranked.isEmpty() ? "out_of_scope" : ranked.get(0).getKey();
        double confidence = probabilities.getOrDefault(top, 0.0);
        boolean nothingFits = ranked.isEmpty() || ranked.get(0).getValue() < MIN_SCORE;
        if (nothingFits && intentCriteria.containsKey("out_of_scope")) {
            top = "out_of_scope";
            confidence = 0.75;
        }
        List<String> order = ranked.stream().map(Map.Entry::getKey).toList();
        String runnerUp = order.stream().filter(k -> !k.equals(order.isEmpty() ? null : order.get(0))).findFirst().orElse(null);
        double gap = ranked.size() < 2 || nothingFits ? 1.0
                : probabilities.get(ranked.get(0).getKey()) - probabilities.get(ranked.get(1).getKey());

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("provider", "local");
        response.put("scores", rounded(ranked));
        return new Classification(top, round(confidence), runnerUp, round(gap), target(state, words, recordWords),
                0.0, escalate(words), order.stream().limit(3).toList(),
                new Exchange(Map.of("message", state.message()), response, System.currentTimeMillis() - start, 1));
    }

    @Override
    public String mapOption(String question, String reply, Map<String, String> optionCriteria) {
        Set<String> words = words(reply);
        String best = "none";
        double bestScore = 0;
        for (Map.Entry<String, String> option : optionCriteria.entrySet()) {
            if (option.getKey().equals("none")) {
                continue;
            }
            double score = similarity(words, words(option.getValue()));
            if (score > bestScore) {
                bestScore = score;
                best = option.getKey();
            }
        }
        return bestScore > 0 ? best : "none";
    }

    // ---------------------------------------------------------------- scoring

    /** Lower-case words without stop words, with a light plural / -ing / -ed strip. */
    static Set<String> words(String text) {
        Set<String> out = new HashSet<>();
        var m = WORD.matcher(text == null ? "" : text.toLowerCase(Locale.ROOT).replace("'", ""));
        while (m.find()) {
            String w = m.group();
            if (STOP.contains(w)) {
                continue;
            }
            out.add(stem(w));
        }
        return out;
    }

    private static String stem(String w) {
        if (w.length() > 5 && w.endsWith("ing")) {
            return w.substring(0, w.length() - 3);
        }
        if (w.length() > 4 && w.endsWith("ed")) {
            return w.substring(0, w.length() - 2);
        }
        if (w.length() > 3 && w.endsWith("s") && !w.endsWith("ss")) {
            return w.substring(0, w.length() - 1);
        }
        return w;
    }

    /** Set cosine: shared words over the geometric mean of the two sizes. */
    private static double similarity(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) {
            return 0;
        }
        long shared = a.stream().filter(b::contains).count();
        return shared / Math.sqrt((double) a.size() * b.size());
    }

    private static Map<String, Double> softmax(List<Map.Entry<String, Double>> ranked) {
        double sum = ranked.stream().mapToDouble(e -> Math.exp(SHARPNESS * e.getValue())).sum();
        Map<String, Double> p = new LinkedHashMap<>();
        ranked.forEach(e -> p.put(e.getKey(), Math.exp(SHARPNESS * e.getValue()) / sum));
        return p;
    }

    @SuppressWarnings("unchecked")
    private static boolean answersActiveFlow(Set<String> words, Map<String, Object> activeFlow) {
        Object options = activeFlow.get("options");
        if (!(options instanceof List<?> list)) {
            return false;
        }
        return ((List<Object>) list).stream().anyMatch(o -> similarity(words, words(String.valueOf(o))) > 0);
    }

    /**
     * The record the message names: by its last characters, then by its distinctive words, then by
     * a kind word — each only when exactly one record fits.
     */
    private static String target(ChatState state, Set<String> words, Map<String, Set<String>> recordWords) {
        String text = state.message().toLowerCase(Locale.ROOT);
        for (RecordInfo r : state.records()) {
            String label = r.label() == null ? "" : r.label().replaceAll("[^0-9A-Za-z]", "");
            String tail = label.length() >= 4 ? label.substring(label.length() - 4).toLowerCase(Locale.ROOT) : null;
            if (tail != null && text.contains(tail)) {
                return r.ref();
            }
        }
        List<String> byWords = recordWords.entrySet().stream()
                .filter(e -> e.getValue().stream().anyMatch(words::contains)).map(Map.Entry::getKey).toList();
        if (byWords.size() == 1) {
            return byWords.get(0);
        }
        List<RecordInfo> byKind = state.records().stream()
                .filter(r -> r.kind() != null && words.contains(stem(r.kind().toLowerCase(Locale.ROOT)))).toList();
        return byKind.size() == 1 ? byKind.get(0).ref() : "unclear";
    }

    /**
     * Per record ref, the words of its description that set it apart: not in its label, kind or
     * status, and not shared by every record ("order", "number"). "Domestic order ending 4821:
     * Wireless earbuds, shipped" → {wireless, earbud}.
     */
    private static Map<String, Set<String>> distinctiveWords(List<RecordInfo> records) {
        Map<String, Set<String>> byRef = new LinkedHashMap<>();
        for (RecordInfo r : records) {
            Set<String> w = words(r.description());
            w.removeAll(words(r.label()));
            w.removeAll(words(r.kind()));
            w.removeAll(words(r.status()));
            w.removeIf(t -> t.chars().allMatch(Character::isDigit));
            byRef.put(r.ref(), w);
        }
        if (byRef.size() > 1) {
            Set<String> common = new HashSet<>(byRef.values().iterator().next());
            byRef.values().forEach(common::retainAll);
            byRef.values().forEach(w -> w.removeAll(common));
        }
        return byRef;
    }

    private static double escalate(Set<String> words) {
        return words.stream().anyMatch(DISTRESS::contains) ? 0.85 : 0.0;
    }

    private static Map<String, Double> rounded(List<Map.Entry<String, Double>> ranked) {
        Map<String, Double> m = new LinkedHashMap<>();
        ranked.stream().limit(5).forEach(e -> m.put(e.getKey(), round(e.getValue())));
        return m;
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }

    /** Exposed for tests: the words the scorer compares. */
    static List<String> tokens(String text) {
        return Arrays.asList(words(text).toArray(String[]::new));
    }
}
