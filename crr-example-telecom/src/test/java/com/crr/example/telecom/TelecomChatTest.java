package com.crr.example.telecom;

import com.crr.engine.agent.MockGemini;
import com.crr.engine.session.ChatSessions;
import com.crr.engine.testing.ChatTestSupport;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The telecom assistant end to end: chips and typed text through the offline classifier, the
 * router's rules, the trees, the LLM agents on the scripted MockGemini (never the real model), the
 * guardrails, debug mode and the admin views. Every key is blank, so nothing reaches a live API.
 */
@SpringBootTest(properties = {"crr.llm.mode=mock", "crr.llm.api-key=", "crr.classifier.provider=local",
        "crr.classifier.jev.api-key="})
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class TelecomChatTest extends ChatTestSupport {

    @Autowired
    ChatSessions sessions;

    @Autowired
    MockGemini.Control mockGemini;

    // ---------------------------------------------------------------- chips and sessions

    @Test
    void issuesListsThePublishedChips() throws Exception {
        getAs("yatin", "/v1/chat/issues")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.issues", hasSize(10)))
                .andExpect(jsonPath("$.issues[0].intent").value("bill.explain"))
                .andExpect(jsonPath("$.issues[0].label").value("Explain my bill"));
    }

    @Test
    void anotherAccountsSessionIs404() throws Exception {
        String sessionId = session("yatin");
        mvc.perform(post("/v1/chat/sessions/" + sessionId + "/messages")
                        .header("Authorization", "Bearer token-ravi")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"hi\"}"))
                .andExpect(status().isNotFound());
    }

    // ---------------------------------------------------------------- trees (no LLM anywhere)

    @Test
    void amountDueChipAnswersWithTheRealFiguresAndAPayButton() throws Exception {
        List<Sse> events = chip("yatin", session("yatin"), "bill.amount_due");
        assertThat(texts(events)).contains("₹1,237.24").contains("20 Nov 2026");
        assertThat(hasButton(events, "pay")).isTrue();
        assertThat(events.get(events.size() - 1).event()).isEqualTo("done");
    }

    @Test
    void planBalanceAutoPicksTheOnlyPrepaidNumber() throws Exception {
        List<Sse> events = chip("yatin", session("yatin"), "plan.balance_validity");   // one prepaid: no question
        assertThat(texts(events)).contains("expired on 9 Nov 2026");
        assertThat(hasButton(events, "recharge")).isTrue();
    }

    @Test
    void roamingAsksWhichNumberThenAcceptsATypedAnswer() throws Exception {
        String sessionId = session("ravi");
        List<Sse> ask = chip("ravi", sessionId, "roaming.activate");
        assertThat(texts(ask)).contains("Which number");
        assertThat(first(ask, "chips").get("chips")).hasSize(2);
        List<Sse> destination = option("ravi", sessionId, "rec:9876500011");
        assertThat(texts(destination)).contains("Where are you travelling?");
        // Rule 2: a typed answer to the waiting question resumes the tree; option mapping picks USA.
        List<Sse> packs = text("ravi", sessionId, "flying to the USA next week");
        assertThat(texts(packs)).contains("cover USA").contains("Did this help?");
    }

    @Test
    void slowInternetOnAPrepaidNumberWithNoDataLeft() throws Exception {
        String sessionId = session("asha");
        assertThat(texts(text("asha", sessionId, "my internet is super slow on 0031")))
                .contains("used today's data").contains("64 Kbps");
    }

    @Test
    void anOutageIsReportedThenANoHandsOff() throws Exception {
        String sessionId = session("ravi");
        chip("ravi", sessionId, "network.data_slow");
        List<Sse> outage = option("ravi", sessionId, "rec:9876500011");
        assertThat(texts(outage)).contains("outage in parts of Mumbai").contains("Did this help?");
        List<Sse> after = option("ravi", sessionId, "__no");
        assertThat(first(after, "handoff").get("ticketId").asText()).isEqualTo("TK-0001");
        getAs("ravi", "/v1/admin/analytics").andExpect(jsonPath("$.handoffs").value(1));
    }

    @Test
    void queuedRechargeThenResolveYesEndsTheTree() throws Exception {
        String sessionId = session("asha");
        chip("asha", sessionId, "recharge.not_reflected");
        List<Sse> queued = option("asha", sessionId, "rec:9876500032");
        assertThat(texts(queued)).contains("paid and queued").contains("13 Nov 2026");
        assertThat(texts(option("asha", sessionId, "__yes"))).contains("anything else");
        getAs("asha", "/v1/admin/analytics")
                .andExpect(jsonPath("$.resolved").value(1))
                .andExpect(jsonPath("$.containmentPercent").value(100));
    }

    @Test
    void failedPaymentTellsWhyAndOffersToPayAgain() throws Exception {
        List<Sse> events = chip("neha", session("neha"), "bill.payment_not_reflected");
        assertThat(texts(events)).contains("The bank declined the payment.");
        assertThat(hasButton(events, "pay")).isTrue();
    }

    @Test
    void noPaymentFoundHandsOffWithATicket() throws Exception {
        List<Sse> events = chip("yatin", session("yatin"), "bill.payment_not_reflected");
        assertThat(first(events, "handoff").get("ticketId").asText()).isEqualTo("TK-0001");
    }

    // ---------------------------------------------------------------- rule 1 and rule 7

    @Test
    void humanRequestAndDistressAreRule1Handoffs() throws Exception {
        assertThat(hasEvent(chip("ravi", session("ravi"), "human.request"), "handoff")).isTrue();
        List<Sse> fraud = text("neha", session("neha"), "someone recharged from my account, not me");
        assertThat(first(fraud, "handoff").get("text").asText()).contains("urgent");
    }

    @Test
    void offTopicTextGetsTheRedirectAndTheChips() throws Exception {
        List<Sse> events = text("yatin", session("yatin"), "write me a poem about cats");
        assertThat(texts(events)).contains("I can only help with this account");
        assertThat(first(events, "chips").get("chips")).hasSize(10);
    }

    // ---------------------------------------------------------------- agents (mocked Gemini)

    @Test
    void billExplainerRunsTheRealToolLoopOnTheMockedModel() throws Exception {
        List<Sse> events = send("yatin", session("yatin"), "{\"chipId\":\"bill.explain\",\"debug\":true}");
        JsonNode message = first(events, "message");
        assertThat(message.get("text").asText()).startsWith("[mock bill_explainer]").contains("₹1,237.24");
        assertThat(message.get("ai").asBoolean()).isTrue();
        assertThat(hasButton(events, "bills")).isTrue();
        String trace = first(events, "debug").toString();
        assertThat(trace).contains("Gemini call #1 by bill_explainer").contains("Agent tool get_balance")
                .contains("Gemini call #2").contains("Reply validator: every figure is backed");
        assertThat(mockGemini.calls()).isEqualTo(2);
    }

    @Test
    void anLlmQuotaErrorFallsBackToTheTemplatedAnswer() throws Exception {
        mockGemini.failNext("429 . You exceeded your current quota ... limit: 5, model: gemini-3.8-flash");
        List<Sse> events = send("ravi", session("ravi"), "{\"chipId\":\"bill.explain\",\"debug\":true}");
        assertThat(texts(events)).contains("Your bill went up").contains("Amount due now: ₹751.30");
        assertThat(first(events, "notice").get("text").asText()).contains("QUOTA");
        assertThat(first(events, "debug").toString()).contains("5 requests/minute on gemini-3.8-flash")
                .contains("Templated fallback for bill_explainer");
    }

    @Test
    void rechargeAdvisorFailureListsPopularPlansFromTheTools() throws Exception {
        mockGemini.failNext("404 . model not found");
        List<Sse> events = chip("ravi", session("ravi"), "recharge.suggest");
        assertThat(texts(events)).contains("+91 98765 00012").contains("expired on 9 Nov 2026")
                .contains("Most-bought plans").contains("Unlimited 1.5 GB/day — ₹249.00");
        assertThat(hasButton(events, "recharge")).isTrue();
    }

    @Test
    void theCustomerSeesTheirOwnNumbersInFullButTheModelNeverDoes() throws Exception {
        mockGemini.answerNext("Your postpaid numbers are ending 0001 and ending 0002. Ravi's ending 0012 is not yours.");
        String sessionId = session("yatin");
        List<Sse> events = chip("yatin", sessionId, "account.numbers");      // no flow: the general assistant answers
        assertThat(texts(events))
                .contains("Your postpaid numbers are +91 98765 00001 and +91 98765 00002.")
                .contains("ending 0012");                                     // not on this account: left as written
        assertThat(sessions.find("ACC1001", sessionId).orElseThrow().history.toString())
                .contains("ending 0001 and ending 0002").doesNotContain("98765 00001");
    }

    @Test
    void anInventedFigureIsCaughtByTheReplyValidator() throws Exception {
        mockGemini.answerNext("You owe ₹999.00, due tomorrow.");
        List<Sse> events = send("yatin", session("yatin"), "{\"chipId\":\"bill.explain\",\"debug\":true}");
        assertThat(texts(events)).contains("couldn't verify").doesNotContain("₹999.00");
        assertThat(first(events, "debug").toString()).contains("Reply validator rejected").contains("999.00");
    }

    // ---------------------------------------------------------------- debug mode

    @Test
    void debugTurnStreamsItsTraceAndLogLines() throws Exception {
        String sessionId = session("yatin");
        List<Sse> events = send("yatin", sessionId, "{\"chipId\":\"bill.amount_due\",\"debug\":true}");
        JsonNode debug = first(events, "debug");
        List<String> stages = new ArrayList<>();
        debug.get("steps").forEach(step -> stages.add(step.get("stage").asText()));
        assertThat(stages).contains("CLASSIFY", "ROUTE", "TREE", "TOOL", "REPLY");
        assertThat(debug.get("steps").toString()).contains("rule 6: binding bill.amount_due").contains("get_balance");
        assertThat(debug.get("logs").toString()).contains("[" + sessionId + "]");
        assertThat(events.get(events.size() - 1).event()).isEqualTo("done");
    }

    @Test
    void typedTextShowsTheClassifierCallInTheTrace() throws Exception {
        List<Sse> events = send("yatin", session("yatin"), "{\"text\":\"how much do I owe and by when?\",\"debug\":true}");
        assertThat(texts(events)).contains("₹1,237.24");
        assertThat(first(events, "debug").toString()).contains("Classifier → bill.amount_due").contains("\"provider\":\"local\"");
    }

    @Test
    void diagnosticsReportsUnconfiguredKeys() throws Exception {
        getAs("yatin", "/v1/chat/issues").andExpect(jsonPath("$.debugAvailable").value(true));
        getAs("yatin", "/v1/chat/diagnostics")
                .andExpect(jsonPath("$.jev.configured").value(false))
                .andExpect(jsonPath("$.gemini.configured").value(false));
    }

    @Test
    void traceEndpointKeepsPastTurnsForTheOwnerOnly() throws Exception {
        String sessionId = session("yatin");
        chip("yatin", sessionId, "bill.amount_due");
        getAs("yatin", "/v1/chat/sessions/" + sessionId + "/trace").andExpect(jsonPath("$.turns", hasSize(1)));
        getAs("ravi", "/v1/chat/sessions/" + sessionId + "/trace").andExpect(status().isNotFound());
    }

    // ---------------------------------------------------------------- admin views

    @Test
    void anotherAccountNeverSeesYourTicketsOrMessages() throws Exception {
        chip("yatin", session("yatin"), "human.request");
        getAs("yatin", "/v1/admin/analytics")
                .andExpect(jsonPath("$.tickets", hasSize(1)))
                .andExpect(jsonPath("$.tickets[0].accountId").value("ACC1001"));
        getAs("ravi", "/v1/admin/analytics")
                .andExpect(jsonPath("$.handoffs").value(1))
                .andExpect(jsonPath("$.tickets", hasSize(0)));
    }

    @Test
    void adminListsTheToolCatalogueAndConfig() throws Exception {
        getAs("yatin", "/v1/admin/tools")
                .andExpect(jsonPath("$", hasSize(14)))
                .andExpect(jsonPath("$[?(@.name == 'get_prepaid_status')].outputFields.state").exists());
        getAs("yatin", "/v1/admin/config")
                .andExpect(jsonPath("$.trees", hasSize(6)))
                .andExpect(jsonPath("$.bindings", hasSize(9)))
                .andExpect(jsonPath("$.intents", hasSize(14)))
                .andExpect(jsonPath("$.agents", hasSize(3)));
    }
}
