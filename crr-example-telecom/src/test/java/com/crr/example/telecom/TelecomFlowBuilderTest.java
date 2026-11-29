package com.crr.example.telecom;

import com.crr.engine.builder.FlowStore;
import com.crr.engine.testing.ChatTestSupport;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The flow builder on the telecom domain: access (business only), the product-language validation
 * layer, Try it, and the live lifecycle — publish without a restart, conversations finishing on
 * their version, unpublish back to the built-in tree, restore — and both samples end to end.
 */
@SpringBootTest(properties = {"crr.llm.mode=mock", "crr.llm.api-key=", "crr.classifier.provider=local",
        "crr.classifier.jev.api-key="})
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class TelecomFlowBuilderTest extends ChatTestSupport {

    /** Plan & balance for prepaid numbers: an expired plan gets its own answer. */
    private static final String PLAN_FLOW = """
            {"name":"Plan help","description":"Prepaid plan questions","issues":["plan.balance_validity"],
             "records":"PREPAID",
             "checks":[{"check":"plan_expired","then":{"message":"Your plan ended on {Plan expired on}. Recharge to get going again.",
                         "button":"RECHARGE","after":"DONE"}}],
             "otherwise":{"message":"You're on {Plan name} until {Plan end date}.","after":"ASK_IF_HELPED"}}""";

    /** Chip in a fresh session (or an option in an existing one); returns "sessionId\n" + the reply text. */
    private String chat(String user, String chipOrOption, boolean isOption, String sessionId) throws Exception {
        String sid = sessionId == null ? session(user) : sessionId;
        List<Sse> reply = isOption ? option(user, sid, chipOrOption) : chip(user, sid, chipOrOption);
        return sid + "\n" + reply;
    }

    // ---------------------------------------------------------------- access

    @Test
    void onlyBusinessUsersReachTheBuilderAndTheyCannotActAsCustomers() throws Exception {
        mvc.perform(post("/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"1234\"}"))
                .andExpect(jsonPath("$.role").value("BUSINESS"))
                .andExpect(jsonPath("$.token").value("token-admin"));
        getAs("yatin", "/v1/admin/flows").andExpect(status().isForbidden());
        admin("GET", "/v1/me", null).andExpect(status().isForbidden());
        admin("GET", "/v1/chat/issues", null).andExpect(status().isForbidden());
        mvc.perform(post("/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"admin\",\"password\":\"wrong\"}")).andExpect(status().isUnauthorized());
    }

    @Test
    void theCatalogSpeaksProductLanguage() throws Exception {
        admin("GET", "/v1/admin/flows/catalog", null)
                .andExpect(jsonPath("$.issues", hasSize(10)))                   // 14 minus the 4 reserved ones
                .andExpect(jsonPath("$.issues[?(@.key=='network.data_slow')].name").value("Slow internet"))
                .andExpect(jsonPath("$.issues[?(@.key=='network.data_slow')].answeredBy[0].by")
                        .value("Built-in flow \"Slow internet\""))
                .andExpect(jsonPath("$.checks[*].label", hasItem("The prepaid plan has expired")))
                .andExpect(jsonPath("$.details[*].label", hasItem("Plan name")))
                .andExpect(jsonPath("$.recordKinds[*].id", hasItem("PREPAID")))
                .andExpect(jsonPath("$.customers", hasSize(4)));
    }

    // ---------------------------------------------------------------- validation layer

    @Test
    void anEmptyFlowListsWhatIsMissing() throws Exception {
        admin("POST", "/v1/admin/flows/F1/validate", "{}")
                .andExpect(jsonPath("$.problems[?(@.severity=='ERROR')].message", hasItem(
                        "Give the flow a name, so the team can find it later.")))
                .andExpect(jsonPath("$.problems[?(@.severity=='ERROR')].message", hasItem(
                        "Pick at least one customer issue this flow should answer.")))
                .andExpect(jsonPath("$.problems[?(@.severity=='ERROR')].message", hasItem(
                        "Say what happens when none of the checks match.")));
    }

    @Test
    void productMistakesAreExplainedInPlainWords() throws Exception {
        String bad = """
                {"name":"Mixed up","issues":["network.data_slow","human.request"],"records":"POSTPAID",
                 "checks":[{"check":"data_used_up","then":{"message":"Data gone","after":"DONE"}},
                           {"check":"outage","then":{"message":"Outage: {Outage details} {Favourite colour}","after":"DONE"}},
                           {"check":"outage","then":{"message":"again","after":"DONE"}},
                           {"check":"plan_expiring","then":{"message":"soon","after":"DONE"}}],
                 "otherwise":{"message":"Bill: {Plan name}","after":"DONE"}}""";
        JsonNode problems = body(admin("POST", "/v1/admin/flows/F1/validate", bad)).get("problems");
        List<String> all = new ArrayList<>();
        problems.forEach(p -> all.add(p.get("severity").asText() + " " + p.get("where").asText() + ": " + p.get("message").asText()));
        assertThat(all).anyMatch(m -> m.startsWith("ERROR Issues") && m.contains("fixed safety rules"));
        assertThat(all).anyMatch(m -> m.startsWith("ERROR Check 1") && m.contains("only applies to prepaid numbers")
                && m.contains("can never match"));
        assertThat(all).anyMatch(m -> m.startsWith("ERROR Check 2") && m.contains("{Favourite colour} is not a detail"));
        assertThat(all).anyMatch(m -> m.startsWith("WARNING Check 3") && m.contains("never be reached"));
        assertThat(all).anyMatch(m -> m.startsWith("ERROR Check 4") && m.contains("number of days"));
        assertThat(all).anyMatch(m -> m.startsWith("ERROR Otherwise") && m.contains("{Plan name} is only known for prepaid numbers"));
        assertThat(all).anyMatch(m -> m.startsWith("WARNING Issues") && m.contains("replaces the built-in flow \"Slow internet\""));
        assertThat(all).anyMatch(m -> m.startsWith("WARNING Flow") && m.contains("nowhere to go"));
    }

    @Test
    void tryItRunsTheDraftOnARealDemoCustomer() throws Exception {
        admin("POST", "/v1/admin/flows", PLAN_FLOW).andExpect(status().isCreated());
        admin("POST", "/v1/admin/flows/F1/try",
                "{\"content\":" + PLAN_FLOW + ",\"accountId\":\"ACC1002\",\"record\":\"9876500012\"}")
                .andExpect(jsonPath("$.matched").value("Check 1"))
                .andExpect(jsonPath("$.lines[0].text").value("Check 1: The prepaid plan has expired"))
                .andExpect(jsonPath("$.lines[0].result").value("yes"))
                .andExpect(jsonPath("$.lines[1].text").value("Your plan ended on 9 Nov 2026. Recharge to get going again."))
                .andExpect(jsonPath("$.lines[2].kind").value("BUTTON"));
    }

    @Test
    void tryItOnARecordTheFlowIsNotForSaysSo() throws Exception {
        admin("POST", "/v1/admin/flows", PLAN_FLOW);
        admin("POST", "/v1/admin/flows/F1/try",
                "{\"content\":" + PLAN_FLOW + ",\"accountId\":\"ACC1002\",\"record\":\"9876500011\"}")
                .andExpect(jsonPath("$.matched").value("Not this flow"))
                .andExpect(jsonPath("$.lines[0].text").value(containsString("keeps today's answer")));
    }

    // ---------------------------------------------------------------- live lifecycle, no restart

    @Test
    void publishingIsLiveForTheNextConversationAndUnpublishRestoresTheBuiltIn() throws Exception {
        assertThat(chat("ravi", "plan.balance_validity", false, null)).contains("Your plan expired on 9 Nov 2026");
        admin("POST", "/v1/admin/flows", PLAN_FLOW).andExpect(status().isCreated());
        admin("POST", "/v1/admin/flows/F1/publish", null)
                .andExpect(jsonPath("$.status").value("LIVE")).andExpect(jsonPath("$.liveVersion").value(1));
        assertThat(chat("ravi", "plan.balance_validity", false, null))
                .contains("Your plan ended on 9 Nov 2026. Recharge to get going again.");
        admin("POST", "/v1/admin/flows/F1/unpublish", null).andExpect(jsonPath("$.status").value("OFF"));
        assertThat(chat("ravi", "plan.balance_validity", false, null)).contains("Your plan expired on 9 Nov 2026");
    }

    @Test
    void answeredByShowsOnlyWhoReallyAnswers() throws Exception {
        admin("POST", "/v1/admin/flows", PLAN_FLOW);
        admin("POST", "/v1/admin/flows/F1/publish", null);
        admin("GET", "/v1/admin/flows/catalog", null)
                .andExpect(jsonPath("$.issues[?(@.key=='plan.balance_validity')].answeredBy[*].by",
                        org.hamcrest.Matchers.contains("Flow \"Plan help\" (v1)")));
    }

    @Test
    void aConversationFinishesOnTheVersionItStartedWith() throws Exception {
        String waiting = """
                {"name":"Slow net","issues":["network.data_slow"],"records":"ALL","checks":[],
                 "otherwise":{"message":"Version one: restart your phone.","after":"ASK_IF_HELPED"}}""";
        admin("POST", "/v1/admin/flows", waiting);
        admin("POST", "/v1/admin/flows/F1/publish", null);
        String first = chat("yatin", "network.data_slow", false, null);       // no record needed: answers at once
        String sid = first.substring(0, first.indexOf('\n'));
        assertThat(first).contains("Version one").contains("Did this help?");

        admin("PUT", "/v1/admin/flows/F1", waiting.replace("Version one: restart", "Version two: check"));
        admin("POST", "/v1/admin/flows/F1/publish", null).andExpect(jsonPath("$.liveVersion").value(2));
        assertThat(chat("yatin", "network.data_slow", false, null)).contains("Version two");
        assertThat(chat("yatin", "__no", true, sid)).contains("handoff");                    // the old one finishes on v1
    }

    @Test
    void twoLiveFlowsCannotAnswerTheSameIssueForTheSameRecords() throws Exception {
        admin("POST", "/v1/admin/flows", PLAN_FLOW);
        admin("POST", "/v1/admin/flows/F1/publish", null).andExpect(status().isOk());
        admin("POST", "/v1/admin/flows", PLAN_FLOW.replace("Plan help", "Plan help 2"));
        admin("POST", "/v1/admin/flows/F2/publish", null)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("FLOW_HAS_PROBLEMS"))
                .andExpect(jsonPath("$.details.problems[0].message").value(containsString(
                        "already answered by the live flow \"Plan help\"")));
    }

    @Test
    void restoreBringsBackAnEarlierVersion() throws Exception {
        admin("POST", "/v1/admin/flows", PLAN_FLOW);
        admin("POST", "/v1/admin/flows/F1/publish", null);
        admin("PUT", "/v1/admin/flows/F1", PLAN_FLOW.replace("Recharge to get going again.", "Version two."));
        admin("POST", "/v1/admin/flows/F1/publish", null).andExpect(jsonPath("$.liveVersion").value(2));
        admin("POST", "/v1/admin/flows/F1/restore", "{\"version\":1}").andExpect(jsonPath("$.liveVersion").value(1));
        assertThat(chat("ravi", "plan.balance_validity", false, null)).contains("Recharge to get going again.");
    }

    @Test
    void flowsAreKeptInMemoryOnly() {
        assertThat(new FlowStore().all()).isEmpty();
    }

    // ---------------------------------------------------------------- the samples, end to end

    @Test
    void thePrepaidSampleCoversEveryBranch() throws Exception {
        JsonNode samples = body(admin("GET", "/v1/admin/flows/samples", null));
        assertThat(samples.get(0).get("title").asText()).isEqualTo("Prepaid plan help");
        String content = samples.get(0).get("content").toString();
        admin("POST", "/v1/admin/flows", content).andExpect(status().isCreated());
        assertThat(body(admin("POST", "/v1/admin/flows/F1/validate", content)).get("problems").findValuesAsText("severity"))
                .doesNotContain("ERROR");

        tryOn(content, "ACC1002", "9876500012", "Check 1", "Your plan ended on 9 Nov 2026");     // expired
        tryOn(content, "ACC1003", "9876500023", "Check 2", "doesn't have a plan yet");            // new SIM
        tryOn(content, "ACC1004", "9876500032", "Check 3", "ends on 12 Nov 2026");                // expiring
        tryOn(content, "ACC1004", "9876500031", "Check 4", "speed is 64 Kbps");                   // data used up

        admin("POST", "/v1/admin/flows/F1/publish", null).andExpect(jsonPath("$.status").value("LIVE"));
        String neha = chat("neha", "plan.balance_validity", false, null);                       // two prepaid numbers
        assertThat(neha).contains("Which number");
        assertThat(chat("neha", "rec:9876500023", true, neha.substring(0, neha.indexOf('\n'))))
                .contains("This number doesn't have a plan yet");
    }

    @Test
    void theMyNumbersSampleAnswersWithoutTheAi() throws Exception {
        assertThat(admin("GET", "/v1/admin/flows/catalog", null).andReturn().getResponse().getContentAsString())
                .contains("\"name\":\"My numbers\"").contains("AI assistant (no flow yet)");
        JsonNode samples = body(admin("GET", "/v1/admin/flows/samples", null));
        String content = samples.get(1).get("content").toString();
        admin("POST", "/v1/admin/flows", content).andExpect(status().isCreated());

        tryOn(content, "ACC1001", "9876500001", "Otherwise", "Postpaid: ending 0001 and ending 0002. Prepaid: ending 0003.");
        tryOn(content, "ACC1004", "9876500031", "Check 1", "There's no postpaid number on this account");

        admin("POST", "/v1/admin/flows/F1/publish", null).andExpect(jsonPath("$.status").value("LIVE"));
        assertThat(chat("yatin", "account.numbers", false, null))
                .contains("Postpaid: +91 98765 00001 and +91 98765 00002. Prepaid: +91 98765 00003.")
                .doesNotContain("Which number").doesNotContain("ending 000");
    }

    private void tryOn(String content, String account, String record, String matched, String reply) throws Exception {
        admin("POST", "/v1/admin/flows/F1/try",
                "{\"content\":" + content + ",\"accountId\":\"" + account + "\",\"record\":\"" + record + "\"}")
                .andExpect(jsonPath("$.matched").value(matched))
                .andExpect(jsonPath("$.lines[?(@.kind=='REPLY')].text", hasItem(containsString(reply))));
    }
}
