package com.crr.example.telecom;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The telecom systems of record, as a fixture snapshot (resources/data/telecom.json): accounts and
 * their numbers, balances, uploaded bills and insights, usage, payments, prepaid status, recharges,
 * and the plan catalogue. "Today" is the snapshot's {@code asOf} date.
 *
 * A real deployment replaces this class with calls to billing, provisioning and payment systems;
 * the tools above it, and everything in the engine, stay the same.
 */
@Component
public class TelecomData {

    /** One phone number on an account. */
    public record Number(String msisdn, String type, String status, String circle, String accountId) {
    }

    private final JsonNode root;
    private final ObjectMapper json;
    private final Map<String, JsonNode> accounts = new LinkedHashMap<>();
    private final Map<String, Number> numbers = new LinkedHashMap<>();

    public TelecomData(ObjectMapper json) {
        this.json = json;
        try {
            this.root = json.readTree(new ClassPathResource("data/telecom.json").getInputStream());
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read data/telecom.json", e);
        }
        for (JsonNode account : root.path("accounts")) {
            String id = account.path("accountId").asText();
            accounts.put(id, account);
            for (JsonNode n : account.path("numbers")) {
                numbers.put(n.path("msisdn").asText(), new Number(n.path("msisdn").asText(), n.path("type").asText(),
                        n.path("status").asText(), n.path("circle").asText(), id));
            }
        }
    }

    /** The snapshot's "today". */
    public LocalDate today() {
        return LocalDate.parse(root.path("asOf").asText());
    }

    public String asOfDisplay() {
        return root.path("asOfDisplay").asText();
    }

    public String circleName(String circle) {
        return root.path("circles").path(circle).asText(circle);
    }

    /** The account's numbers, sorted. */
    public List<Number> numbersOf(String accountId) {
        return numbers.values().stream().filter(n -> n.accountId().equals(accountId))
                .sorted(Comparator.comparing(Number::msisdn)).toList();
    }

    public Optional<Number> number(String msisdn) {
        return Optional.ofNullable(numbers.get(msisdn));
    }

    /** A section of an account ("balance", "lastPayment", "prepaid", …) as a plain map; empty when absent. */
    public Map<String, Object> section(String accountId, String... path) {
        JsonNode node = account(accountId);
        for (String p : path) {
            node = node.path(p);
        }
        return node.isObject() ? asMap(node) : Map.of();
    }

    /** A list section of an account ("recharges", "uploadedBills/&lt;msisdn&gt;") as plain maps. */
    public List<Map<String, Object>> list(String accountId, String... path) {
        JsonNode node = account(accountId);
        for (String p : path) {
            node = node.path(p);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        node.forEach(n -> out.add(asMap(n)));
        return out;
    }

    /** The plan catalogue, in catalogue order. */
    public List<Map<String, Object>> plans() {
        List<Map<String, Object>> out = new ArrayList<>();
        root.path("plans").forEach(n -> out.add(asMap(n)));
        return out;
    }

    private JsonNode account(String accountId) {
        return accounts.getOrDefault(accountId, json.createObjectNode());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(JsonNode node) {
        return json.convertValue(node, LinkedHashMap.class);
    }

    /** "9876500001" → "ending 0001": how the chat names a number without printing it in full. */
    public static String label(String msisdn) {
        return "ending " + msisdn.substring(msisdn.length() - 4);
    }

    /** "9876500001" → "+91 98765 00001", how the app shows a customer their own number. */
    public static String display(String msisdn) {
        return msisdn.length() == 10 ? "+91 " + msisdn.substring(0, 5) + " " + msisdn.substring(5) : msisdn;
    }

    /** 249 → "₹249.00"; 2999 → "₹2,999.00". */
    public static String rupees(long rupees) {
        return "₹" + String.format(java.util.Locale.ENGLISH, "%,d.00", rupees);
    }
}
