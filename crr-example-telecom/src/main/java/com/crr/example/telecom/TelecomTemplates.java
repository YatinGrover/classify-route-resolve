package com.crr.example.telecom;

import com.crr.engine.spi.TemplatedAnswers;
import com.crr.engine.tools.ToolRegistry;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * "LLM failed → templated answer where one exists": when an agent errors or has no key, its route
 * still gets a deterministic answer built from the same read-only tools the agent would have called.
 *
 *   bill_explainer    → get_insights for each postpaid number with two months of bills, plus the amount due
 *   recharge_advisor  → get_prepaid_status, list_recharges and the top 3 popular catalogue plans
 *   general_assistant → no template (the engine shows the issue chips)
 *
 * Every figure comes from a tool display field, so these replies are as safe as a tree's.
 */
@Component
public class TelecomTemplates implements TemplatedAnswers {

    private final ToolRegistry tools;
    private final TelecomData data;

    public TelecomTemplates(ToolRegistry tools, TelecomData data) {
        this.tools = tools;
        this.data = data;
    }

    @Override
    public Optional<Answer> answer(String accountId, String agent, String recordId) {
        return switch (agent == null ? "" : agent) {
            case "bill_explainer" -> Optional.of(bill(accountId, recordId));
            case "recharge_advisor" -> Optional.of(recharge(accountId, recordId));
            default -> Optional.empty();
        };
    }

    @SuppressWarnings("unchecked")
    private Answer bill(String accountId, String msisdn) {
        List<String> paragraphs = new ArrayList<>();
        for (TelecomData.Number n : data.numbersOf(accountId)) {
            if (!n.type().equals("POSTPAID") || (msisdn != null && !n.msisdn().equals(msisdn))) {
                continue;
            }
            Map<String, Object> insights = tools.run(accountId, "get_insights", Map.of("msisdn", n.msisdn()));
            if (!Boolean.TRUE.equals(insights.get("available"))) {
                continue;
            }
            StringBuilder p = new StringBuilder("Number " + TelecomData.label(n.msisdn()) + ": "
                    + insights.get("title") + ". " + insights.get("message"));
            List<Map<String, Object>> components = (List<Map<String, Object>>) insights.getOrDefault("components", List.of());
            components.stream().limit(2).forEach(c -> p.append(" ").append(c.get("sentence")).append("."));
            paragraphs.add(p.toString().replace("..", "."));
        }
        if (paragraphs.isEmpty()) {
            paragraphs.add("I need at least two months of uploaded bills to explain a change, and this account doesn't have them yet.");
        }
        Map<String, Object> balance = tools.run(accountId, "get_balance", Map.of());
        if (List.of("DUE", "DUE_TODAY", "OVERDUE").contains(String.valueOf(balance.get("state")))) {
            paragraphs.add("Amount due now: " + balance.get("amount_due_display") + ", by " + balance.get("due_date_display") + ".");
        }
        return new Answer(String.join("\n\n", paragraphs), "Open My bills", "bills");
    }

    @SuppressWarnings("unchecked")
    private Answer recharge(String accountId, String msisdn) {
        Optional<TelecomData.Number> number = data.numbersOf(accountId).stream()
                .filter(n -> n.type().equals("PREPAID"))
                .filter(n -> msisdn == null || n.msisdn().equals(msisdn))
                .findFirst();
        if (number.isEmpty()) {
            return new Answer("There's no prepaid number on this account to recharge.", "Open Recharge", "recharge");
        }
        String m = number.get().msisdn();
        Map<String, Object> status = tools.run(accountId, "get_prepaid_status", Map.of("msisdn", m));
        Map<String, Object> history = tools.run(accountId, "list_recharges", Map.of("limit", 12));
        Map<String, Object> catalog = tools.run(accountId, "get_recharge_catalog", Map.of("msisdn", m, "category", "POPULAR"));

        StringBuilder text = new StringBuilder("For your number " + TelecomData.label(m) + ": ");
        text.append(switch (String.valueOf(status.get("state"))) {
            case "GRACE" -> "your plan expired on " + status.get("expired_on_display") + ", so you're on incoming calls only.";
            case "NO_PLAN" -> "it has no plan yet.";
            case "EXPIRING" -> status.get("plan_name") + " ends on " + status.get("plan_expires_display") + ".";
            default -> "you're on " + status.get("plan_name") + " until " + status.get("plan_expires_display") + ".";
        });
        if (status.get("next_queued_plan_name") != null) {
            text.append(" ").append(status.get("next_queued_plan_name")).append(" is already queued from ")
                    .append(status.get("next_queued_starts_display")).append(", so you may not need to recharge yet.");
        }
        if (history.get("usual_price_display") != null) {
            text.append(" You usually recharge around ").append(history.get("usual_price_display")).append(".");
        }
        List<Map<String, Object>> plans = (List<Map<String, Object>>) catalog.getOrDefault("plans", List.of());
        List<Map<String, Object>> buyable = plans.stream().filter(p -> Boolean.TRUE.equals(p.get("available"))).limit(3).toList();
        if (!buyable.isEmpty()) {
            text.append("\n\nMost-bought plans for you:");
            int i = 1;
            for (Map<String, Object> p : buyable) {
                text.append("\n").append(i++).append(". ").append(p.get("name")).append(" — ")
                        .append(p.get("price_display")).append(", ").append(p.get("validity_label"))
                        .append(p.get("data_label") == null ? "" : ", " + p.get("data_label"));
            }
        }
        return new Answer(text.toString(), "Open Recharge", "recharge");
    }
}
