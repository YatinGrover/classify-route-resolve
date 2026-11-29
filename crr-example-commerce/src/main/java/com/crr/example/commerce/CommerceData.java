package com.crr.example.commerce;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The shop's systems of record, as a fixture snapshot (resources/data/commerce.json): each
 * shopper's orders with their payment, shipment, return and refund state, purchase history, and the
 * product catalogue. A real deployment replaces this class with calls to the order, payment and
 * carrier systems; the tools and the engine stay the same.
 */
@Component
public class CommerceData {

    private final ObjectMapper json;
    private final JsonNode root;
    private final Map<String, JsonNode> accounts = new LinkedHashMap<>();

    public CommerceData(ObjectMapper json) {
        this.json = json;
        try {
            this.root = json.readTree(new ClassPathResource("data/commerce.json").getInputStream());
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read data/commerce.json", e);
        }
        root.path("accounts").forEach(a -> accounts.put(a.path("accountId").asText(), a));
    }

    /** The account's orders, newest first (file order). */
    public List<Map<String, Object>> orders(String accountId) {
        List<Map<String, Object>> out = new ArrayList<>();
        account(accountId).path("orders").forEach(o -> out.add(asMap(o)));
        return out;
    }

    public Optional<Map<String, Object>> order(String accountId, String orderId) {
        return orders(accountId).stream().filter(o -> orderId.equals(o.get("order_id"))).findFirst();
    }

    public List<Map<String, Object>> history(String accountId) {
        List<Map<String, Object>> out = new ArrayList<>();
        account(accountId).path("history").forEach(h -> out.add(asMap(h)));
        return out;
    }

    public List<Map<String, Object>> products() {
        List<Map<String, Object>> out = new ArrayList<>();
        root.path("products").forEach(p -> out.add(asMap(p)));
        return out;
    }

    private JsonNode account(String accountId) {
        return accounts.getOrDefault(accountId, json.createObjectNode());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(JsonNode node) {
        return json.convertValue(node, LinkedHashMap.class);
    }

    /** "ORD-104821" → "order ending 4821": how the chat names an order without printing it in full. */
    public static String label(String orderId) {
        return "order ending " + orderId.substring(orderId.length() - 4);
    }
}
