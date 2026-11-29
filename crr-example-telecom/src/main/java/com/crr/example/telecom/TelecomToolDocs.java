package com.crr.example.telecom;

import com.crr.engine.spi.ToolDocs;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * What an MCP client (e.g. the MCP Inspector) shows for each telecom tool beyond what the tool
 * declares: a title, an area, and arguments that work for the demo user Yatin (token-yatin).
 * Documentation only; it changes no behaviour.
 */
@Component
public class TelecomToolDocs implements ToolDocs {

    private static final Map<String, Doc> DOCS = new LinkedHashMap<>();

    static {
        DOCS.put("get_numbers", new Doc("Numbers on the account", "Account", Map.of()));
        DOCS.put("get_balance", new Doc("Amount due and balance", "Bills", Map.of()));
        DOCS.put("list_bills", new Doc("Bills, newest first", "Bills", Map.of("msisdn", "9876500001")));
        DOCS.put("get_bill", new Doc("One bill with line items", "Bills", Map.of("msisdn", "9876500011", "period", "2026-10")));
        DOCS.put("get_insights", new Doc("Why the bill changed", "Bills", Map.of("msisdn", "9876500011")));
        DOCS.put("get_usage_summary", new Doc("Usage for a month (postpaid)", "Bills", Map.of("msisdn", "9876500001", "period", "2026-10")));
        DOCS.put("get_last_payment", new Doc("Latest bill payment", "Bills", Map.of()));
        DOCS.put("get_prepaid_status", new Doc("Prepaid plan, data left, expiry", "Recharge", Map.of("msisdn", "9876500003")));
        DOCS.put("get_recharge_catalog", new Doc("Recharge plans for a number", "Recharge",
                Map.of("msisdn", "9876500003", "category", "UNLIMITED", "max_price_rupees", 300)));
        DOCS.put("get_plan_details", new Doc("One plan, if bought now", "Recharge", Map.of("msisdn", "9876500003", "plan_id", "P249")));
        DOCS.put("list_recharges", new Doc("Recharge history", "Recharge", Map.of("limit", 5)));
        DOCS.put("get_recharge_status", new Doc("Status of a recharge order", "Recharge", Map.of("order_id", "RC-0011")));
        DOCS.put("get_network_status", new Doc("Network outage in the number's area", "Network & roaming", Map.of("msisdn", "9876500001")));
        DOCS.put("get_roaming_status", new Doc("Roaming on/off and packs", "Network & roaming", Map.of("msisdn", "9876500001")));
    }

    @Override
    public Optional<Doc> doc(String toolName) {
        return Optional.ofNullable(DOCS.get(toolName));
    }

    @Override
    public String guide() {
        StringBuilder md = new StringBuilder("""
                # Telecom self-care MCP server

                The example's tools, served over MCP (streamable HTTP) at http://localhost:8080/mcp. These are
                the same tools the in-app assistant's agents and trees call.

                ## Rules
                - **Read-only.** No tool changes anything.
                - **One account per caller.** Every request carries `Authorization: Bearer <token>`; each call
                  runs as that token's account. A number not on the caller's account → an error result.

                ## Demo users (password 1234; the data is a snapshot as of 10 Nov 2026)
                | Token | Account | Numbers |
                | --- | --- | --- |
                | token-yatin | ACC1001 | 9876500001, 9876500002 postpaid · 9876500003 prepaid (expired) |
                | token-ravi | ACC1002 | 9876500011 postpaid (two months of bills) · 9876500012 prepaid (expired); Mumbai outage |
                | token-neha | ACC1003 | 9876500021 postpaid (overdue, failed payment) · 9876500022 prepaid (expired) · 9876500023 (new SIM) |
                | token-asha | ACC1004 | 9876500031 prepaid (data used up) · 9876500032 prepaid (expiring, next plan queued) |

                ## Tools and arguments that work with token-yatin (bills: token-ravi)
                | Tool | Area | Example arguments |
                | --- | --- | --- |
                """);
        DOCS.forEach((name, d) -> md.append("| ").append(name).append(" | ").append(d.area()).append(" | `")
                .append(d.example()).append("` |\n"));
        return md.toString();
    }
}
