package com.crr.example.commerce;

import com.crr.engine.spi.TemplatedAnswers;
import com.crr.engine.tools.ToolRegistry;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * When the product advisor's LLM is unavailable, its route still answers: the best-rated products
 * in the shopper's favourite category, straight from the same tools. The general assistant has no
 * template (the engine shows the issue chips).
 */
@Component
public class CommerceTemplates implements TemplatedAnswers {

    private final ToolRegistry tools;

    public CommerceTemplates(ToolRegistry tools) {
        this.tools = tools;
    }

    @Override
    @SuppressWarnings("unchecked")
    public Optional<Answer> answer(String accountId, String agent, String recordId) {
        if (!"product_advisor".equals(agent)) {
            return Optional.empty();
        }
        Map<String, Object> history = tools.run(accountId, "get_purchase_history", Map.of());
        List<Object> top = (List<Object>) history.getOrDefault("top_categories", List.of());
        String category = top.isEmpty() ? null : String.valueOf(top.get(0));
        Map<String, Object> catalogue = tools.run(accountId, "get_catalogue",
                category == null ? Map.of() : Map.of("category", category));
        List<Map<String, Object>> products = ((List<Map<String, Object>>) catalogue.getOrDefault("products", List.of()))
                .stream().filter(p -> Boolean.TRUE.equals(p.get("in_stock"))).limit(3).toList();
        StringBuilder text = new StringBuilder(category == null
                ? "Here are our best-rated products right now:"
                : "You often buy " + category.toLowerCase() + " products, so here are the best-rated ones in stock:");
        int i = 1;
        for (Map<String, Object> p : products) {
            text.append("\n").append(i++).append(". ").append(p.get("name")).append(" — ").append(p.get("price_display"))
                    .append(", rated ").append(p.get("rating")).append(": ").append(p.get("highlights"));
        }
        return Optional.of(new Answer(text.toString(), "Browse the shop", "catalogue"));
    }
}
