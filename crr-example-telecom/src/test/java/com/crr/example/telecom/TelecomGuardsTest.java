package com.crr.example.telecom;

import com.crr.engine.config.ChatConfigModel.Tree;
import com.crr.engine.config.TreeValidator;
import com.crr.engine.testing.ChatTestSupport;
import com.crr.engine.tools.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Guardrails at the edges: the tree publish gates reject broken trees, the tool layer only ever
 * answers about the caller's own numbers, and a missing classifier falls back to the issue chips.
 */
@SpringBootTest(properties = {"crr.llm.mode=mock", "crr.llm.api-key=", "crr.classifier.provider=none",
        "crr.classifier.jev.api-key="})
@AutoConfigureMockMvc
class TelecomGuardsTest extends ChatTestSupport {

    @Autowired
    ToolRegistry registry;

    private final ObjectMapper mapper = new ObjectMapper();

    private static final String FRAME = """
            {"id": "TX", "name": "Test", "version": 1, "needs": [],
             "fallback": {"type": "handoff", "target": "human"},
             "steps": [%s]}""";

    private List<String> validate(String steps) throws Exception {
        return TreeValidator.validate(mapper.readValue(FRAME.formatted(steps), Tree.class), registry);
    }

    // ---------------------------------------------------------------- tree publish gates

    @Test
    void aGotoMustNameAStep() throws Exception {
        assertThat(validate("""
                {"id": "a", "type": "check", "tool": "get_balance",
                 "when": [{"if": {"field": "overdue", "op": "eq", "value": true}, "goto": "nowhere"}]},
                {"id": "b", "type": "inform", "text": "hi", "end": true}"""))
                .anyMatch(e -> e.contains("goto nowhere does not exist"));
    }

    @Test
    void aToolMustBeInTheCatalogue() throws Exception {
        assertThat(validate("""
                {"id": "a", "type": "check", "tool": "write_balance", "when": []},
                {"id": "b", "type": "inform", "text": "hi", "end": true}"""))
                .anyMatch(e -> e.contains("write_balance is not in the catalogue"));
    }

    @Test
    void aTemplateMustComeFromAToolResultOrASavedAnswer() throws Exception {
        assertThat(validate("""
                {"id": "a", "type": "check", "tool": "get_balance", "when": []},
                {"id": "b", "type": "inform", "text": "You owe {{a.grand_total}}", "end": true}"""))
                .anyMatch(e -> e.contains("{{a.grand_total}}"));
        assertThat(validate("""
                {"id": "a", "type": "check", "tool": "get_balance", "when": []},
                {"id": "b", "type": "inform", "text": "You owe {{a.amount_due_display}}", "end": true}""")).isEmpty();
    }

    @Test
    void aConditionFieldMustExistOnTheToolOutput() throws Exception {
        assertThat(validate("""
                {"id": "a", "type": "check", "tool": "get_balance",
                 "when": [{"if": {"field": "overdue_maybe", "op": "eq", "value": true}, "goto": "b"}]},
                {"id": "b", "type": "inform", "text": "hi", "end": true}"""))
                .anyMatch(e -> e.contains("overdue_maybe is not in get_balance's output"));
    }

    @Test
    void loopsAndDeadEndsAreRejected() throws Exception {
        assertThat(validate("""
                {"id": "a", "type": "inform", "text": "one", "goto": "b"},
                {"id": "b", "type": "inform", "text": "two", "goto": "a"}"""))
                .anyMatch(e -> e.contains("loops back"));
        assertThat(validate("""
                {"id": "a", "type": "inform", "text": "dangling"}"""))
                .anyMatch(e -> e.contains("without end"));
    }

    // ---------------------------------------------------------------- tool scoping

    private Map<String, Object> status(String account, String msisdn) {
        return registry.run(account, "get_prepaid_status", Map.of("msisdn", msisdn));
    }

    @Test
    void fullNumberAndLastFourDigitsBothResolve() {
        assertThat(status("ACC1002", "9876500012")).containsEntry("state", "GRACE");
        assertThat(status("ACC1002", "0012")).containsEntry("state", "GRACE");
        assertThat(status("ACC1002", "ending 0012")).containsEntry("state", "GRACE");
        assertThat(status("ACC1002", "+91 98765 00012")).containsEntry("state", "GRACE");
    }

    @Test
    void anotherAccountsNumberIsRefusedInAnyForm() {
        assertThat(status("ACC1002", "9876500003")).containsKey("error");   // Yatin's prepaid number
        assertThat(status("ACC1002", "0003")).containsKey("error");
        assertThat(status("ACC1002", "12")).containsKey("error");           // too few digits
        assertThat(status("ACC1002", "9876500011")).containsKey("error");   // own, but postpaid
    }

    // ---------------------------------------------------------------- classifier down

    @Test
    void withoutAClassifierTypedTextGetsTheIssueChipsAndChipsStillWork() throws Exception {
        String sessionId = session("yatin");
        List<Sse> typed = text("yatin", sessionId, "my net is slow");
        assertThat(texts(typed)).contains("What do you need help with?");
        assertThat(first(typed, "chips").get("chips")).hasSize(10);
        assertThat(texts(chip("yatin", sessionId, "bill.amount_due"))).contains("₹1,237.24");
    }
}
