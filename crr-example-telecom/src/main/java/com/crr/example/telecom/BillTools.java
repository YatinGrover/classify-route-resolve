package com.crr.example.telecom;

import com.crr.engine.spi.RecordDirectory;
import com.crr.engine.tools.ChatTool;
import com.crr.engine.tools.ToolParam;
import com.crr.engine.tools.ToolRegistry;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.crr.engine.tools.ToolSupport.joined;
import static com.crr.engine.tools.ToolSupport.map;
import static com.crr.engine.tools.ToolSupport.out;
import static com.crr.engine.tools.ToolSupport.ownRecord;
import static com.crr.engine.tools.Tools.tool;
import static com.crr.example.telecom.TelecomData.label;

/**
 * Bills, dues, payments, usage and the account's numbers. Every result carries display fields
 * ("₹882.63", "20 Nov 2026") because trees quote them and the reply validator checks them.
 */
@Component
public class BillTools implements ToolRegistry.ToolPack {

    private final TelecomData data;
    private final RecordDirectory records;

    public BillTools(TelecomData data, RecordDirectory records) {
        this.data = data;
        this.records = records;
    }

    @Override
    public List<ChatTool> tools() {
        return List.of(getNumbers(), getBalance(), listBills(), getBill(), getInsights(), getUsageSummary(), getLastPayment());
    }

    private ChatTool getNumbers() {
        return tool("get_numbers", "The account's phone numbers with type (prepaid or postpaid), status and circle.",
                Map.of(),
                out("count", "how many numbers",
                        "numbers", "list of {msisdn_label, last4, type, status, circle}; pass last4 as msisdn to other tools",
                        "postpaid_count", "how many postpaid numbers",
                        "postpaid_display", "the postpaid numbers, e.g. \"ending 0001 and ending 0002\", or \"none\"",
                        "prepaid_count", "how many prepaid numbers",
                        "prepaid_display", "the prepaid numbers, e.g. \"ending 0003\", or \"none\""),
                (accountId, args) -> {
                    List<TelecomData.Number> own = data.numbersOf(accountId);
                    List<Map<String, Object>> numbers = own.stream()
                            .map(n -> map("msisdn_label", label(n.msisdn()), "last4", n.msisdn().substring(6),
                                    "type", n.type(), "status", n.status(), "circle", data.circleName(n.circle())))
                            .toList();
                    List<String> postpaid = own.stream().filter(n -> n.type().equals("POSTPAID")).map(n -> label(n.msisdn())).toList();
                    List<String> prepaid = own.stream().filter(n -> n.type().equals("PREPAID")).map(n -> label(n.msisdn())).toList();
                    return map("count", numbers.size(), "numbers", numbers,
                            "postpaid_count", postpaid.size(), "postpaid_display", joined(postpaid),
                            "prepaid_count", prepaid.size(), "prepaid_display", joined(prepaid));
                });
    }

    private ChatTool getBalance() {
        return tool("get_balance", "Postpaid amount due across the account's bills: how much, by when, overdue or not.",
                Map.of(),
                out("state", "NO_BILLS, ALL_PAID, DUE, DUE_TODAY or OVERDUE",
                        "overdue", "true when past the due date",
                        "amount_due_display", "amount due, e.g. ₹882.63",
                        "due_date_display", "earliest due date, e.g. 15 Nov 2026",
                        "days_left", "days until the due date", "days_overdue", "days past the due date",
                        "bills", "per number: {msisdn_label, period_label, total_display, status}",
                        "unbilled_display", "estimated unbilled usage so far"),
                (accountId, args) -> {
                    Map<String, Object> b = data.section(accountId, "balance");
                    List<Map<String, Object>> bills = data.list(accountId, "balance", "bills").stream()
                            .map(x -> map("msisdn_label", label(String.valueOf(x.get("msisdn"))),
                                    "period_label", x.get("period_label"), "total_display", x.get("total_display"),
                                    "status", x.get("status")))
                            .toList();
                    return map("state", b.get("state"), "overdue", b.get("overdue"),
                            "amount_due_display", b.get("amount_due_display"), "due_date_display", b.get("due_date_display"),
                            "days_left", b.get("days_left"), "days_overdue", b.get("days_overdue"),
                            "bills", bills, "unbilled_display", b.get("unbilled_display"));
                });
    }

    private ChatTool listBills() {
        return tool("list_bills", "The uploaded monthly bills, newest first: one row per number and month.",
                Map.of("msisdn", ToolParam.optional("string", "Only this number's bills")),
                out("count", "how many bills", "bills", "list of {msisdn_label, period, period_label, total_display}"),
                (accountId, args) -> {
                    String only = args.get("msisdn") == null ? null : ownRecord(records, accountId, args.get("msisdn")).id();
                    List<Map<String, Object>> bills = new ArrayList<>();
                    for (TelecomData.Number n : data.numbersOf(accountId)) {
                        if (only != null && !n.msisdn().equals(only)) {
                            continue;
                        }
                        data.list(accountId, "uploadedBills", n.msisdn()).forEach(m -> bills.add(map(
                                "msisdn_label", label(n.msisdn()), "period", m.get("period"),
                                "period_label", m.get("period_label"), "total_display", m.get("total_display"))));
                    }
                    return map("count", bills.size(), "bills", bills.reversed());
                });
    }

    private ChatTool getBill() {
        return tool("get_bill", "One uploaded bill in full: period, components (calls, SMS, data), tax and total. Without a period, the number's latest bill.",
                Map.of("msisdn", ToolParam.required("string", "The number the bill is for"),
                        "period", ToolParam.optional("string", "Month as YYYY-MM; latest when left out")),
                out("found", "false when nothing is uploaded for the number",
                        "period_label", "e.g. Oct 2026", "plan_name", "plan printed on the bill",
                        "bill_date_display", "bill date", "due_date_display", "due date",
                        "calls_minutes", "minutes called", "calls_amount_display", "calls charge",
                        "sms_count", "messages sent", "sms_amount_display", "SMS charge",
                        "data_display", "data used, e.g. 19.8 GB", "data_amount_display", "data charge",
                        "subtotal_display", "before tax", "tax_display", "CGST + SGST", "total_display", "amount due"),
                (accountId, args) -> {
                    String msisdn = ownRecord(records, accountId, args.get("msisdn")).id();
                    Object period = args.get("period");
                    return data.list(accountId, "uploadedBills", msisdn).stream()
                            .filter(m -> period == null || String.valueOf(period).equals(m.get("period")))
                            .reduce((a, b) -> b)
                            .<Map<String, Object>>map(m -> {
                                Map<String, Object> bill = map("found", true);
                                bill.putAll(m);
                                bill.remove("period");
                                return bill;
                            })
                            .orElse(map("found", false, "note", "No uploaded bill for that number and month"));
                });
    }

    private ChatTool getInsights() {
        return tool("get_insights", "Why a number's latest bill changed against the month before: the headline and one sentence per component.",
                Map.of("msisdn", ToolParam.required("string", "The number to explain")),
                out("available", "false with fewer than two uploaded months",
                        "title", "headline, e.g. Your bill went up", "message", "one-paragraph summary",
                        "change_display", "signed change, e.g. +₹101.99", "change_percent", "signed percent",
                        "components", "per component: {label, sentence, share_percent}"),
                (accountId, args) -> {
                    String msisdn = ownRecord(records, accountId, args.get("msisdn")).id();
                    Map<String, Object> insights = data.section(accountId, "insights", msisdn);
                    return insights.isEmpty()
                            ? map("available", false, "message", "Fewer than two months of bills are uploaded for this number")
                            : insights;
                });
    }

    private ChatTool getUsageSummary() {
        return tool("get_usage_summary", "A postpaid number's metered usage for one billing month: data, minutes, SMS and roaming days.",
                Map.of("msisdn", ToolParam.required("string", "A postpaid number on the account"),
                        "period", ToolParam.optional("string", "Month as YYYY-MM; the latest closed cycle when left out")),
                out("period_label", "the month", "data_display", "data used", "voice_minutes", "minutes called",
                        "sms_count", "messages sent", "roaming", "list of {country, days} if any"),
                (accountId, args) -> {
                    TelecomData.Number n = data.number(ownRecord(records, accountId, args.get("msisdn")).id()).orElseThrow();
                    if (!n.type().equals("POSTPAID")) {
                        throw new ChatTool.ToolException("Usage summaries cover postpaid numbers; use get_prepaid_status for prepaid");
                    }
                    String period = args.get("period") == null ? "2026-10" : String.valueOf(args.get("period"));
                    Map<String, Object> usage = data.section(accountId, "usage", n.msisdn(), period);
                    if (usage.isEmpty()) {
                        throw new ChatTool.ToolException("No usage recorded for that month");
                    }
                    return usage;
                });
    }

    private ChatTool getLastPayment() {
        return tool("get_last_payment", "The account's most recent bill payment attempt: amount, when, how, and whether it went through.",
                Map.of(),
                out("found", "false when no payment was ever attempted",
                        "status", "PENDING (not finished in checkout), SUCCEEDED, FAILED or REFUNDED",
                        "amount_display", "amount paid",
                        "paid_on_display", "when", "method", "UPI, CARD or NETBANKING",
                        "transaction_ref", "gateway payment id", "failure_reason", "why it failed or was refunded",
                        "refund_id", "gateway refund id, when refunded",
                        "bills_covered", "list of {msisdn_label, period_label} the payment covered"),
                (accountId, args) -> {
                    Map<String, Object> p = data.section(accountId, "lastPayment");
                    if (p.isEmpty()) {
                        return map("found", false, "note", "No bill payment has been made");
                    }
                    Map<String, Object> result = map();
                    result.putAll(p);
                    result.put("bills_covered", data.list(accountId, "lastPayment", "bills_covered").stream()
                            .map(b -> map("msisdn_label", label(String.valueOf(b.get("msisdn"))), "period_label", b.get("period_label")))
                            .toList());
                    return result;
                });
    }
}
