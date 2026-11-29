package com.crr.example.commerce;

import com.crr.engine.spi.RecordDirectory;
import com.crr.engine.tools.ChatTool;
import com.crr.engine.tools.ToolParam;
import com.crr.engine.tools.ToolRegistry;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.crr.engine.tools.ToolSupport.joined;
import static com.crr.engine.tools.ToolSupport.map;
import static com.crr.engine.tools.ToolSupport.out;
import static com.crr.engine.tools.ToolSupport.ownRecord;
import static com.crr.engine.tools.Tools.tool;
import static com.crr.example.commerce.CommerceData.label;

/**
 * Orders and everything that happens to them: payment, shipment, returns and refunds. Every tool
 * is read-only and checks the order is on the caller's account first (ownRecord).
 */
@Component
public class OrderTools implements ToolRegistry.ToolPack {

    private static final ToolParam ORDER = ToolParam.required("string", "The order, e.g. its last 4 characters \"4821\"");

    private final CommerceData data;
    private final RecordDirectory records;

    public OrderTools(CommerceData data, RecordDirectory records) {
        this.data = data;
        this.records = records;
    }

    @Override
    public List<ChatTool> tools() {
        return List.of(getOrders(), getOrder(), paymentStatus(), shipmentTracking(), returnEligibility(), refundStatus());
    }

    /** The order the argument names, on the caller's account. */
    private Map<String, Object> order(String accountId, Map<String, Object> args) {
        String id = ownRecord(records, accountId, args.get("order_id")).id();
        return data.order(accountId, id).orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> part(Map<String, Object> order, String name) {
        return (Map<String, Object>) order.getOrDefault(name, Map.of());
    }

    private ChatTool getOrders() {
        return tool("get_orders", "The shopper's orders, newest first, with item, status and total.",
                Map.of(),
                out("count", "how many orders",
                        "orders", "list of {order_label, last4, item, status, kind, total_display, ordered_display}",
                        "open_count", "orders not yet delivered or cancelled",
                        "open_display", "the open orders, e.g. \"order ending 4821 and order ending 5512\", or \"none\"",
                        "delivered_count", "delivered orders"),
                (accountId, args) -> {
                    List<Map<String, Object>> orders = data.orders(accountId);
                    List<Map<String, Object>> open = orders.stream()
                            .filter(o -> !List.of("DELIVERED", "CANCELLED").contains(String.valueOf(o.get("status")))).toList();
                    return map("count", orders.size(),
                            "orders", orders.stream().map(o -> map("order_label", label(String.valueOf(o.get("order_id"))),
                                    "last4", String.valueOf(o.get("order_id")).substring(String.valueOf(o.get("order_id")).length() - 4),
                                    "item", o.get("item"), "status", o.get("status"), "kind", o.get("kind"),
                                    "total_display", o.get("total_display"), "ordered_display", o.get("ordered_display"))).toList(),
                            "open_count", open.size(),
                            "open_display", joined(open.stream().map(o -> label(String.valueOf(o.get("order_id")))).toList()),
                            "delivered_count", orders.stream().filter(o -> "DELIVERED".equals(o.get("status"))).count());
                });
    }

    private ChatTool getOrder() {
        return tool("get_order", "One order: what was bought, its status, when it was ordered and when it ships or arrived.",
                Map.of("order_id", ORDER),
                out("status", "PLACED, PACKED, SHIPPED, DELIVERED or CANCELLED",
                        "kind", "DOMESTIC or INTERNATIONAL", "item", "what was bought", "quantity", "how many",
                        "total_display", "order total, e.g. $79.00", "ordered_display", "order date",
                        "ships_by_display", "when it leaves the warehouse (not shipped yet)",
                        "ships_in_days", "days until it ships (0 once shipped)",
                        "delivered_display", "delivery date, when delivered", "cancel_reason", "why it was cancelled"),
                (accountId, args) -> {
                    Map<String, Object> o = order(accountId, args);
                    return map("status", o.get("status"), "kind", o.get("kind"), "item", o.get("item"),
                            "quantity", o.get("quantity"), "total_display", o.get("total_display"),
                            "ordered_display", o.get("ordered_display"), "ships_by_display", o.get("ships_by_display"),
                            "ships_in_days", o.getOrDefault("ships_in_days", 0), "delivered_display", o.get("delivered_display"),
                            "cancel_reason", o.get("cancel_reason"));
                });
    }

    private ChatTool paymentStatus() {
        return tool("get_payment_status", "How an order was paid: whether it went through, how many attempts, and any duplicate charge.",
                Map.of("order_id", ORDER),
                out("status", "SUCCEEDED, FAILED, PENDING (not finished) or REFUNDED",
                        "amount_display", "amount charged", "paid_on_display", "when", "method", "CARD, PAYPAL or WALLET",
                        "attempts", "payment attempts", "failure_reason", "why it failed",
                        "charged_twice", "true when the shopper was charged twice",
                        "duplicate_refund_status", "PROCESSING or COMPLETED, for a duplicate charge",
                        "duplicate_refund_display", "the duplicate amount being refunded",
                        "duplicate_refund_by_display", "when the duplicate refund should arrive"),
                (accountId, args) -> new LinkedHashMap<>(part(order(accountId, args), "payment")));
    }

    private ChatTool shipmentTracking() {
        return tool("get_shipment_tracking", "Where a shipped order is: carrier, status, any delivery problem, and the expected delivery date.",
                Map.of("order_id", ORDER),
                out("shipped", "false before it leaves the warehouse", "carrier", "the carrier",
                        "tracking_number", "the carrier's tracking number",
                        "status", "NOT_SHIPPED, IN_TRANSIT, OUT_FOR_DELIVERY or DELIVERED",
                        "exception", "true when the carrier reported a delivery problem",
                        "exception_reason", "what the carrier reported",
                        "eta_display", "expected delivery date", "last_scan_display", "the last tracking scan",
                        "last_location", "where it was last scanned", "delivered_display", "delivery date",
                        "customs", "CLEARED or HELD (international orders)"),
                (accountId, args) -> new LinkedHashMap<>(part(order(accountId, args), "shipment")));
    }

    private ChatTool returnEligibility() {
        return tool("get_return_eligibility", "Whether an order can be returned, until when, and where the refund goes.",
                Map.of("order_id", ORDER),
                out("eligible", "true when it can be returned now", "reason", "why not, when not eligible",
                        "return_by_display", "last day to start a return", "refund_method", "where the refund goes",
                        "return_window_days", "days allowed after delivery"),
                (accountId, args) -> new LinkedHashMap<>(part(order(accountId, args), "return")));
    }

    private ChatTool refundStatus() {
        return tool("get_refund_status", "Any refund on an order: how much, where it stands, and when it arrives.",
                Map.of("order_id", ORDER),
                out("found", "false when there is no refund on the order",
                        "status", "PROCESSING or COMPLETED", "amount_display", "amount refunded",
                        "refund_id", "the refund reference", "completed_display", "when it completed",
                        "expected_by_display", "when it should arrive", "message", "one sentence on where it stands"),
                (accountId, args) -> {
                    Map<String, Object> r = part(order(accountId, args), "refund");
                    if (r.isEmpty() || "NONE".equals(r.get("status"))) {
                        return map("found", false, "note", "No refund on this order");
                    }
                    Map<String, Object> result = map("found", true);
                    result.putAll(r);
                    return result;
                });
    }
}
