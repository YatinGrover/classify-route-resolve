package com.crr.example.commerce;

import com.crr.engine.spi.RecordDirectory;
import com.crr.engine.spi.TargetRecord;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Orders as the engine's records. The classifier sees each as "o1", "o2" with a masked label and
 * facts that break ties — status, the item, how many payment attempts — so "my parcel still
 * hasn't arrived and I was charged twice" lands on the shipped order with two attempts.
 */
@Component
public class CommerceRecords implements RecordDirectory {

    private final CommerceData data;

    public CommerceRecords(CommerceData data) {
        this.data = data;
    }

    @Override
    public String noun() {
        return "order";
    }

    @Override
    public String toolParam() {
        return "order_id";
    }

    @Override
    public List<Kind> kinds() {
        return List.of(new Kind("DOMESTIC", "domestic"), new Kind("INTERNATIONAL", "international"));
    }

    @Override
    public List<TargetRecord> recordsOf(String accountId) {
        return data.orders(accountId).stream().map(o -> {
            String id = String.valueOf(o.get("order_id"));
            String kind = String.valueOf(o.get("kind"));
            String status = String.valueOf(o.get("status"));
            return new TargetRecord(id, kind, status, CommerceData.label(id), id + " (" + o.get("item") + ")",
                    capitalize(kind.toLowerCase(Locale.ROOT)) + " " + CommerceData.label(id) + ": " + o.get("item")
                            + ", " + status.toLowerCase(Locale.ROOT));
        }).toList();
    }

    @Override
    public Map<String, Object> classifierFacts(String accountId, TargetRecord record) {
        Map<String, Object> facts = new LinkedHashMap<>();
        data.order(accountId, record.id()).ifPresent(o -> {
            facts.put("item", o.get("item"));
            facts.put("status", String.valueOf(o.get("status")).toLowerCase(Locale.ROOT));
            facts.put("ordered", o.get("ordered_display"));
            @SuppressWarnings("unchecked")
            Map<String, Object> payment = (Map<String, Object>) o.getOrDefault("payment", Map.of());
            facts.put("payment_attempts", payment.getOrDefault("attempts", 1));
        });
        return facts;
    }

    private static String capitalize(String s) {
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
}
