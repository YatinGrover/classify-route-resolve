package com.crr.example.commerce;

import com.crr.engine.agent.MockGemini;
import com.crr.engine.testing.ChatTestSupport;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The same engine on a second domain, with nothing in the engine changed: orders as records,
 * dollars in the validator, the article's track_order tree, and a business flow for international
 * orders only. Gemini is the scripted MockGemini; the classifier is the offline one.
 */
@SpringBootTest(properties = {"crr.llm.mode=mock", "crr.llm.api-key=", "crr.classifier.provider=local",
        "crr.classifier.jev.api-key="})
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class CommerceChatTest extends ChatTestSupport {

    @Autowired
    MockGemini.Control mockGemini;

    // ---------------------------------------------------------------- the article's walk-through

    @Test
    void parcelNotArrivedAsksWhichOrderThenFindsTheCarrierProblem() throws Exception {
        String sessionId = session("maya");
        // Classify: the message doesn't say which order, so rule 5 asks with both as chips.
        List<Sse> ask = text("maya", sessionId, "my parcel still hasn't arrived");
        assertThat(texts(ask)).contains("Which order is this about?");
        assertThat(first(ask, "chips").get("chips")).hasSize(2);
        // Re-enter: a tap needs no classification; track_order v3 runs pay → ord → trk.
        List<Sse> reply = option("maya", sessionId, "rec:ORD-104821");
        assertThat(texts(reply)).contains("The carrier reported a delivery problem")
                .contains("could not find the delivery address").contains("Portland hub");
        assertThat(hasButton(reply, "order_help")).isTrue();
    }

    @Test
    void anItemNameInTheMessagePicksTheOrder() throws Exception {
        List<Sse> reply = text("leo", session("leo"), "where is my camera lens");
        assertThat(texts(reply)).contains("on its way with GlobalPost").contains("24 Nov 2026").contains("Did this help?");
    }

    @Test
    void aFailedPaymentStopsTheTrackingLadderFirst() throws Exception {
        String sessionId = session("leo");
        chip("leo", sessionId, "order.where_is_my_order");
        List<Sse> reply = option("leo", sessionId, "rec:ORD-209034");
        assertThat(texts(reply)).contains("$19.00 didn't go through").contains("bank declined");
        assertThat(hasButton(reply, "checkout")).isTrue();
    }

    @Test
    void deliveredButMissingGoesToAPerson() throws Exception {
        String sessionId = session("zara");
        chip("zara", sessionId, "order.where_is_my_order");
        assertThat(hasEvent(option("zara", sessionId, "rec:ORD-301177"), "handoff")).isTrue();
    }

    // ---------------------------------------------------------------- the other trees

    @Test
    void chargedTwiceSaysTheDuplicateIsBeingRefunded() throws Exception {
        List<Sse> reply = text("maya", session("maya"), "I was charged twice for my earbuds");
        assertThat(texts(reply)).contains("charged twice").contains("$79.00").contains("21 Nov 2026");
    }

    @Test
    void aReturnAsksWhyAndATypedAnswerPicksTheBranch() throws Exception {
        String sessionId = session("maya");
        List<Sse> ask = text("maya", sessionId, "I want to return my running shoes");
        assertThat(texts(ask)).contains("What's the reason for the return?");
        List<Sse> damaged = text("maya", sessionId, "they arrived broken");
        assertThat(texts(damaged)).contains("Damaged items get a free pickup").contains("your original card");
        assertThat(hasButton(damaged, "returns")).isTrue();
    }

    @Test
    void aCompletedRefundIsReportedWithItsReference() throws Exception {
        List<Sse> reply = text("zara", session("zara"), "when will I get my money back for the backpack");
        assertThat(texts(reply)).contains("$60.00").contains("12 Nov 2026").contains("RF-1904");
    }

    @Test
    void anOrderThatShippedCannotBeCancelled() throws Exception {
        String sessionId = session("maya");
        chip("maya", sessionId, "order.cancel");
        assertThat(texts(option("maya", sessionId, "rec:ORD-104821"))).contains("already shipped");
    }

    // ---------------------------------------------------------------- agents and guardrails in dollars

    @Test
    void productAdvisorRunsOnTheMockedModelWithItsButton() throws Exception {
        List<Sse> events = chip("leo", session("leo"), "product.advice");
        JsonNode message = first(events, "message");
        assertThat(message.get("text").asText()).startsWith("[mock product_advisor]");
        assertThat(message.get("ai").asBoolean()).isTrue();
        assertThat(hasButton(events, "catalogue")).isTrue();
    }

    @Test
    void anInventedDollarFigureIsCaught() throws Exception {
        mockGemini.answerNext("The 50mm lens is only $199.00 this week.");
        List<Sse> events = chip("leo", session("leo"), "product.advice");
        assertThat(texts(events)).contains("couldn't verify").doesNotContain("$199.00");
    }

    @Test
    void whenTheLlmFailsTheAdvisorFallsBackToTheCatalogue() throws Exception {
        mockGemini.failNext("429 . You exceeded your current quota ... limit: 5, model: gemini-3.8-flash");
        List<Sse> events = chip("leo", session("leo"), "product.advice");
        assertThat(texts(events)).contains("You often buy camera products").contains("50mm prime lens — $249.00");
        assertThat(first(events, "notice").get("text").asText()).contains("QUOTA");
    }

    @Test
    void ordersAreNamedInFullForTheShopperOnly() throws Exception {
        mockGemini.answerNext("Your order ending 4821 is with the carrier; order ending 5512 isn't yours.");
        List<Sse> events = chip("maya", session("maya"), "account.orders");      // no flow yet: the general assistant
        assertThat(texts(events)).contains("ORD-104821 (Wireless earbuds) is with the carrier")
                .contains("order ending 5512");
    }

    // ---------------------------------------------------------------- the flow builder on this domain

    @Test
    void theInternationalSampleIsOnlyForInternationalOrders() throws Exception {
        admin("GET", "/v1/admin/flows/catalog", null)
                .andExpect(jsonPath("$.recordNoun").value("order"))
                .andExpect(jsonPath("$.checks[*].label", hasItem("The parcel is held at customs")))
                .andExpect(jsonPath("$.customers", hasSize(3)));
        JsonNode samples = body(admin("GET", "/v1/admin/flows/samples", null));
        String content = samples.get(0).get("content").toString();
        admin("POST", "/v1/admin/flows", content).andExpect(status().isCreated());
        assertThat(body(admin("POST", "/v1/admin/flows/F1/validate", content)).get("problems").findValuesAsText("severity"))
                .doesNotContain("ERROR");
        admin("POST", "/v1/admin/flows/F1/try", "{\"content\":" + content + ",\"accountId\":\"ACC2002\",\"record\":\"ORD-207781\"}")
                .andExpect(jsonPath("$.matched").value("Check 1"))
                .andExpect(jsonPath("$.lines[?(@.kind=='REPLY')].text", hasItem(containsString("held at customs"))));
        admin("POST", "/v1/admin/flows/F1/try", "{\"content\":" + content + ",\"accountId\":\"ACC2001\",\"record\":\"ORD-104821\"}")
                .andExpect(jsonPath("$.matched").value("Not this flow"));

        admin("POST", "/v1/admin/flows/F1/publish", null).andExpect(jsonPath("$.status").value("LIVE"));
        String sessionId = session("leo");
        chip("leo", sessionId, "order.where_is_my_order");
        assertThat(texts(option("leo", sessionId, "rec:ORD-207781"))).contains("held at customs");
        // A domestic order keeps the built-in track_order tree.
        String other = session("leo");
        chip("leo", other, "order.where_is_my_order");
        assertThat(texts(option("leo", other, "rec:ORD-209034"))).contains("didn't go through");
    }

    @Test
    void theMyOrdersSampleTakesTheQuestionAwayFromTheAi() throws Exception {
        JsonNode samples = body(admin("GET", "/v1/admin/flows/samples", null));
        admin("POST", "/v1/admin/flows", samples.get(1).get("content").toString()).andExpect(status().isCreated());
        admin("POST", "/v1/admin/flows/F1/publish", null).andExpect(jsonPath("$.status").value("LIVE"));
        List<Sse> events = chip("maya", session("maya"), "account.orders");
        assertThat(texts(events)).contains("Your open orders: order ORD-104821 (Wireless earbuds).");
        assertThat(mockGemini.calls()).isZero();
    }
}
