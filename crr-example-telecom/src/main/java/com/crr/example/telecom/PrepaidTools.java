package com.crr.example.telecom;

import com.crr.engine.spi.RecordDirectory;
import com.crr.engine.tools.ChatTool;
import com.crr.engine.tools.ToolParam;
import com.crr.engine.tools.ToolRegistry;
import com.crr.engine.tools.ToolSupport;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import static com.crr.engine.tools.ToolSupport.map;
import static com.crr.engine.tools.ToolSupport.out;
import static com.crr.engine.tools.ToolSupport.ownRecord;
import static com.crr.engine.tools.Tools.tool;
import static com.crr.example.telecom.TelecomData.label;
import static com.crr.example.telecom.TelecomData.rupees;

/**
 * Prepaid status, the plan catalogue, recharge history and order status. The recharge advisor agent
 * works these together (status for the need, history for the usual spend, catalogue for the options):
 * there is no separate recommendation engine.
 */
@Component
public class PrepaidTools implements ToolRegistry.ToolPack {

    private final TelecomData data;
    private final RecordDirectory records;

    public PrepaidTools(TelecomData data, RecordDirectory records) {
        this.data = data;
        this.records = records;
    }

    @Override
    public List<ChatTool> tools() {
        return List.of(prepaidStatus(), catalog(), planDetails(), listRecharges(), rechargeStatus());
    }

    /** A prepaid number on the account, or the tool's expected failure. */
    private TelecomData.Number prepaid(String accountId, Object arg) {
        TelecomData.Number n = data.number(ownRecord(records, accountId, arg).id()).orElseThrow();
        if (!n.type().equals("PREPAID")) {
            throw new ChatTool.ToolException("Number " + label(n.msisdn()) + " is postpaid; this needs a prepaid number");
        }
        return n;
    }

    private ChatTool prepaidStatus() {
        return tool("get_prepaid_status", "A prepaid number's current plan, balances, expiry and queued plans.",
                Map.of("msisdn", ToolParam.required("string", "A prepaid number on the account")),
                out("state", "ACTIVE, EXPIRING (3 days or fewer left), GRACE (expired) or NO_PLAN (new SIM)",
                        "plan_name", "the active plan", "plan_price_display", "its price",
                        "plan_expires_display", "last day of validity", "days_left", "days left, today included",
                        "expired_on_display", "when the last plan ended (GRACE only)",
                        "data_left_today_display", "e.g. 819 MB of 2 GB", "data_left_today_mb", "today's data left in MB, -1 for unlimited",
                        "data_used_up", "true when today's data is gone",
                        "speed_after_limit", "speed once daily data is used up",
                        "queued_count", "plans waiting to start",
                        "next_queued_plan_name", "the next queued plan, if any",
                        "next_queued_starts_display", "when the next queued plan starts",
                        "queued", "list of {plan_name, starts_display, ends_display}",
                        "talktime_display", "talktime balance", "as_of_display", "when balances were last updated"),
                (accountId, args) -> {
                    TelecomData.Number n = prepaid(accountId, args.get("msisdn"));
                    Map<String, Object> s = data.section(accountId, "prepaid", n.msisdn());
                    List<Map<String, Object>> queued = data.list(accountId, "prepaid", n.msisdn(), "queued");
                    Object expires = s.get("plan_expires");
                    return map("state", s.getOrDefault("state", "NO_PLAN"), "circle", data.circleName(n.circle()),
                            "plan_name", s.get("plan_name"), "plan_price_display", s.get("plan_price_display"),
                            "plan_expires_display", expires == null ? null : ToolSupport.date(LocalDate.parse(String.valueOf(expires))),
                            "days_left", s.get("days_left"), "expired_on_display", s.get("expired_on_display"),
                            "data_left_today_display", s.get("data_left_today_display"),
                            "data_left_today_mb", s.get("data_left_today_mb"),
                            "data_used_up", s.getOrDefault("data_used_up", false),
                            "speed_after_limit", s.get("speed_after_limit"),
                            "queued_count", queued.size(),
                            "next_queued_plan_name", queued.isEmpty() ? null : queued.get(0).get("plan_name"),
                            "next_queued_starts_display", queued.isEmpty() ? null : queued.get(0).get("starts_display"),
                            "queued", queued,
                            "talktime_display", s.get("talktime_display"), "as_of_display", data.asOfDisplay());
                });
    }

    private ChatTool catalog() {
        return tool("get_recharge_catalog", "Recharge plans a prepaid number can buy, best sellers first. Filter by category, price cap or a search phrase.",
                Map.of("msisdn", ToolParam.required("string", "A prepaid number on the account"),
                        "category", ToolParam.optional("string", "POPULAR, UNLIMITED, DATA, TALKTIME, ROAMING or ANNUAL"),
                        "max_price_rupees", ToolParam.optional("integer", "Only plans at or under this price"),
                        "query", ToolParam.optional("string", "Search, e.g. \"299\", \"2GB\" or an OTT name")),
                out("circle", "the number's circle", "total", "plans matching",
                        "plans", "list of {plan_id, name, price_display, validity_label, data_label, voice_label, "
                                + "ott, popular, available, unavailable_reason, start_note}"),
                (accountId, args) -> {
                    TelecomData.Number n = prepaid(accountId, args.get("msisdn"));
                    String category = args.get("category") == null ? null : String.valueOf(args.get("category")).toUpperCase(Locale.ROOT);
                    Long cap = args.get("max_price_rupees") == null ? null : Long.parseLong(String.valueOf(args.get("max_price_rupees")));
                    String query = args.get("query") == null ? null : String.valueOf(args.get("query")).toLowerCase(Locale.ROOT).replace(" ", "");
                    Map<String, Object> status = data.section(accountId, "prepaid", n.msisdn());
                    boolean activePlan = List.of("ACTIVE", "EXPIRING").contains(String.valueOf(status.get("state")));
                    List<Map<String, Object>> plans = data.plans().stream()
                            .filter(p -> category == null || (category.equals("POPULAR") ? Boolean.TRUE.equals(p.get("popular"))
                                    : ((List<?>) p.get("categories")).contains(category)))
                            .filter(p -> cap == null || ((Number) p.get("price_rupees")).longValue() <= cap)
                            .filter(p -> query == null || (p.get("name") + " " + p.get("price_rupees") + " " + p.getOrDefault("ott", ""))
                                    .toLowerCase(Locale.ROOT).replace(" ", "").contains(query))
                            .sorted((a, b) -> Boolean.compare(Boolean.TRUE.equals(b.get("popular")), Boolean.TRUE.equals(a.get("popular"))))
                            .limit(10)
                            .map(p -> planRow(p, activePlan))
                            .toList();
                    return map("circle", data.circleName(n.circle()), "total", plans.size(), "plans", plans);
                });
    }

    private static Map<String, Object> planRow(Map<String, Object> p, boolean activePlan) {
        boolean basePlan = Boolean.TRUE.equals(p.get("base_plan"));
        boolean needsBase = ((List<?>) p.get("categories")).contains("DATA");
        boolean available = !needsBase || activePlan;
        return map("plan_id", p.get("plan_id"), "name", p.get("name"),
                "price_display", rupees(((Number) p.get("price_rupees")).longValue()),
                "validity_label", p.get("validity_label"), "data_label", p.get("data_label"), "voice_label", p.get("voice_label"),
                "ott", p.get("ott"), "popular", p.get("popular"), "available", available,
                "unavailable_reason", available ? null : "Needs an active base plan",
                "start_note", basePlan && activePlan ? "Starts after your current plan ends" : "Starts as soon as it is paid");
    }

    private ChatTool planDetails() {
        return tool("get_plan_details", "Everything about one catalogue plan for one number: benefits, dates if bought now, price split and terms.",
                Map.of("plan_id", ToolParam.required("string", "Plan id from get_recharge_catalog"),
                        "msisdn", ToolParam.required("string", "The number it would be bought for")),
                out("name", "plan name", "price_display", "price including GST",
                        "base_display", "price before GST", "gst_display", "the GST part",
                        "validity_label", "validity", "data_label", "data benefit", "voice_label", "calls benefit",
                        "sms_label", "SMS benefit", "ott", "bundled OTT apps", "speed_after_limit", "speed after daily data",
                        "starts_display", "first day if bought now", "ends_display", "last day if bought now",
                        "queued", "true when it would wait for the current plan", "start_note", "how the start works",
                        "terms", "list of terms"),
                (accountId, args) -> {
                    TelecomData.Number n = prepaid(accountId, args.get("msisdn"));
                    Map<String, Object> p = data.plans().stream().filter(x -> x.get("plan_id").equals(String.valueOf(args.get("plan_id"))))
                            .findFirst().orElseThrow(() -> new ChatTool.ToolException("No plan with that id"));
                    Map<String, Object> status = data.section(accountId, "prepaid", n.msisdn());
                    boolean basePlan = Boolean.TRUE.equals(p.get("base_plan"));
                    Object expires = status.get("plan_expires");
                    boolean queued = basePlan && expires != null;
                    LocalDate start = queued ? LocalDate.parse(String.valueOf(expires)).plusDays(1) : data.today();
                    Integer days = p.get("validity_days") == null ? null : ((Number) p.get("validity_days")).intValue();
                    return map("name", p.get("name"), "price_display", rupees(((Number) p.get("price_rupees")).longValue()),
                            "base_display", p.get("base_display"), "gst_display", p.get("gst_display"),
                            "validity_label", p.get("validity_label"), "data_label", p.get("data_label"),
                            "voice_label", p.get("voice_label"), "sms_label", p.get("sms_label"), "ott", p.get("ott"),
                            "speed_after_limit", p.get("speed_after_limit"),
                            "starts_display", ToolSupport.date(start),
                            "ends_display", days == null ? null : ToolSupport.date(start.plusDays(days - 1)),
                            "queued", queued,
                            "start_note", queued ? "Starts the day after your current plan ends" : "Starts as soon as it is paid",
                            "terms", p.get("terms"));
                });
    }

    private ChatTool listRecharges() {
        return tool("list_recharges", "The account's recharges of the last 12 months, newest first, with the usual recharge price.",
                Map.of("limit", ToolParam.optional("integer", "At most this many rows (default 12)")),
                out("count", "how many recharges", "usual_price_display", "median price of past base-plan recharges",
                        "last_recharge_days_ago", "days since the latest recharge",
                        "recharges", "list of {order_id, date_display, msisdn_label, plan_name, price_display, status}"),
                (accountId, args) -> {
                    int limit = args.get("limit") == null ? 12 : Integer.parseInt(String.valueOf(args.get("limit")));
                    List<Map<String, Object>> all = data.list(accountId, "recharges");
                    List<Long> basePrices = all.stream()
                            .filter(o -> "PREPAID_BASE".equals(o.get("kind")) && !"CREATED".equals(o.get("status")))
                            .map(o -> ((Number) o.get("price_rupees")).longValue()).sorted().toList();
                    return map("count", Math.min(limit, all.size()),
                            "usual_price_display", basePrices.isEmpty() ? null : rupees(basePrices.get(basePrices.size() / 2)),
                            "last_recharge_days_ago", all.isEmpty() ? null : all.get(0).get("days_ago"),
                            "recharges", all.stream().limit(limit).map(o -> map("order_id", o.get("order_id"),
                                    "date_display", o.get("date_display"), "msisdn_label", label(String.valueOf(o.get("msisdn"))),
                                    "plan_name", o.get("plan_name"), "price_display", rupees(((Number) o.get("price_rupees")).longValue()),
                                    "status", o.get("status"))).toList());
                });
    }

    private ChatTool rechargeStatus() {
        return tool("get_recharge_status", "What happened to a recharge: by order id, or the latest one for a number.",
                Map.of("order_id", ToolParam.optional("string", "A specific order, e.g. RC-0003"),
                        "msisdn", ToolParam.optional("string", "Without an order id: the latest recharge for this number")),
                out("found", "false when there is no matching recharge",
                        "order_id", "the order", "plan_name", "what was bought", "price_display", "what was paid",
                        "status", "CREATED (unpaid), EXPIRED, ACTIVE, QUEUED, COMPLETED or REFUNDED",
                        "starts_display", "plan start", "ends_display", "plan end",
                        "paid_on_display", "when it was paid", "refund_id", "set when refunded",
                        "message", "one sentence on where it stands"),
                (accountId, args) -> {
                    List<Map<String, Object>> all = data.list(accountId, "recharges");
                    Optional<Map<String, Object>> found;
                    if (args.get("order_id") != null) {
                        found = all.stream().filter(o -> o.get("order_id").equals(String.valueOf(args.get("order_id")))).findFirst();
                    } else if (args.get("msisdn") != null) {
                        String msisdn = ownRecord(records, accountId, args.get("msisdn")).id();
                        found = all.stream().filter(o -> msisdn.equals(o.get("msisdn"))).findFirst();
                    } else {
                        found = all.stream().findFirst();
                    }
                    return found.<Map<String, Object>>map(o -> map("found", true, "order_id", o.get("order_id"),
                                    "plan_name", o.get("plan_name"), "price_display", rupees(((Number) o.get("price_rupees")).longValue()),
                                    "status", o.get("status"), "starts_display", o.get("starts_display"),
                                    "ends_display", o.get("ends_display"), "paid_on_display", o.get("paid_on_display"),
                                    "refund_id", o.get("refund_id"), "message", o.get("message")))
                            .orElse(map("found", false, "note", "No recharge found"));
                });
    }
}
