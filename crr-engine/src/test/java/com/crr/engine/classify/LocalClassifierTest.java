package com.crr.engine.classify;

import com.crr.engine.classify.IntentClassifier.ChatState;
import com.crr.engine.classify.IntentClassifier.Classification;
import com.crr.engine.classify.IntentClassifier.RecordInfo;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The offline classifier: a real distribution for the router, the target record, and option mapping. */
class LocalClassifierTest {

    private static final Map<String, List<String>> EXAMPLES = Map.of(
            "order.where_is_my_order", List.of("Where is my package?", "My order still hasn't arrived"),
            "order.return", List.of("I want to return my shoes", "How do I send this back?"),
            "refund.status", List.of("When will I get my money back?", "Where is my refund?"),
            "out_of_scope", List.of("Write me a poem", "Tell me a joke"),
            "continue_flow", List.of("yes"));

    private final LocalClassifier classifier = new LocalClassifier(EXAMPLES);

    private static Map<String, String> criteria() {
        Map<String, String> c = new LinkedHashMap<>();
        c.put("order.where_is_my_order", "Asks where an order is");
        c.put("order.return", "Wants to return an item");
        c.put("refund.status", "Asks where a refund is");
        c.put("out_of_scope", "Not about shopping");
        c.put("continue_flow", "Answers the question in active_flow");
        return c;
    }

    private static final List<RecordInfo> ORDERS = List.of(
            new RecordInfo("o1", "order ending 4821", "DOMESTIC", "SHIPPED", "Domestic order ending 4821: Wireless earbuds, shipped", Map.of()),
            new RecordInfo("o2", "order ending 7730", "DOMESTIC", "DELIVERED", "Domestic order ending 7730: Running shoes, delivered", Map.of()));

    private Classification classify(String message, Map<String, Object> activeFlow) {
        return classifier.classify(new ChatState(message, List.of(), activeFlow, Map.of(), ORDERS), criteria());
    }

    @Test
    void scoresTheIntentAndKeepsADistribution() {
        Classification c = classify("my order hasn't arrived yet", null);
        assertThat(c.intent()).isEqualTo("order.where_is_my_order");
        assertThat(c.confidence()).isGreaterThan(0.5);
        assertThat(c.top()).hasSizeGreaterThan(1);
        assertThat(c.exchange()).isNotNull();
    }

    @Test
    void itemWordsPickTheRecordAndDoNotSkewTheIntent() {
        Classification c = classify("I want to return my running shoes", null);
        assertThat(c.intent()).isEqualTo("order.return");
        assertThat(c.targetRef()).isEqualTo("o2");
        assertThat(classify("where is my earbuds order", null).targetRef()).isEqualTo("o1");
    }

    @Test
    void lastFourCharactersPickTheRecord() {
        assertThat(classify("where is order 4821", null).targetRef()).isEqualTo("o1");
    }

    @Test
    void nothingSpecificIsUnclear() {
        assertThat(classify("where is my package", null).targetRef()).isEqualTo("unclear");
    }

    @Test
    void unrelatedTextIsOutOfScope() {
        assertThat(classify("what's the capital of peru", null).intent()).isEqualTo("out_of_scope");
    }

    @Test
    void anAnswerToTheWaitingQuestionIsContinueFlow() {
        Map<String, Object> flow = Map.of("question", "Where are you travelling?", "options", List.of("UAE", "USA", "Somewhere else"));
        assertThat(classify("flying to the USA next week", flow).intent()).isEqualTo("continue_flow");
    }

    @Test
    void distressRaisesEscalate() {
        assertThat(classify("this is ridiculous, where is my order", null).escalate()).isGreaterThanOrEqualTo(0.8);
    }

    @Test
    void mapsATypedAnswerOntoOptions() {
        Map<String, String> options = Map.of("uae", "UAE", "usa", "USA", "other", "Somewhere else", "none", "None of these");
        assertThat(classifier.mapOption("Where are you travelling?", "going to the usa", options)).isEqualTo("usa");
        assertThat(classifier.mapOption("Where are you travelling?", "no idea", options)).isEqualTo("none");
    }
}
