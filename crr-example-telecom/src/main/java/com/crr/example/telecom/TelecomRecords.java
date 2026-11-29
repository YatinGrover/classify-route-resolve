package com.crr.example.telecom;

import com.crr.engine.spi.RecordDirectory;
import com.crr.engine.spi.TargetRecord;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Phone numbers as the engine's records. The classifier sees each as "n1", "n2" with a masked
 * label and a few facts (data left today, plan expiry, bill overdue), which is usually enough to
 * tell "my internet is slow" on the prepaid number from a question about the postpaid one.
 */
@Component
public class TelecomRecords implements RecordDirectory {

    private final TelecomData data;

    public TelecomRecords(TelecomData data) {
        this.data = data;
    }

    @Override
    public String noun() {
        return "number";
    }

    @Override
    public String toolParam() {
        return "msisdn";
    }

    @Override
    public List<Kind> kinds() {
        return List.of(new Kind("PREPAID", "prepaid"), new Kind("POSTPAID", "postpaid"));
    }

    @Override
    public List<TargetRecord> recordsOf(String accountId) {
        return data.numbersOf(accountId).stream().map(n -> new TargetRecord(n.msisdn(), n.type(), n.status(),
                TelecomData.label(n.msisdn()), TelecomData.display(n.msisdn()),
                (n.type().equals("PREPAID") ? "Prepaid" : "Postpaid") + " number " + TelecomData.label(n.msisdn())))
                .toList();
    }

    @Override
    public Map<String, Object> classifierFacts(String accountId, TargetRecord record) {
        Map<String, Object> facts = new LinkedHashMap<>();
        if (record.kind().equals("PREPAID")) {
            Map<String, Object> status = data.section(accountId, "prepaid", record.id());
            facts.put("state", String.valueOf(status.getOrDefault("state", "NO_PLAN")).toLowerCase(Locale.ROOT));
            facts.put("data_left_today_mb", status.getOrDefault("data_left_today_mb", 0));
            facts.put("plan_expires_in_days", status.getOrDefault("days_left", 0));
            facts.put("queued_plans", ((List<?>) status.getOrDefault("queued", List.of())).size());
        } else {
            facts.put("bill_overdue", Boolean.TRUE.equals(data.section(accountId, "balance").get("overdue")));
        }
        return facts;
    }
}
