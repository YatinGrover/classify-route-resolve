package com.crr.example.commerce;

import com.crr.engine.tools.ChatTool;
import com.crr.engine.tools.ToolParam;
import com.crr.engine.tools.ToolRegistry;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.crr.engine.tools.ToolSupport.map;
import static com.crr.engine.tools.ToolSupport.out;
import static com.crr.engine.tools.Tools.tool;

/**
 * The shop side: what the shopper bought before, and the catalogue. The product advisor agent works
 * these together (history for taste and budget, catalogue for options); there is no separate
 * recommendation engine.
 */
@Component
public class ShopTools implements ToolRegistry.ToolPack {

    private final CommerceData data;

    public ShopTools(CommerceData data) {
        this.data = data;
    }

    @Override
    public List<ChatTool> tools() {
        return List.of(purchaseHistory(), catalogue(), productDetails());
    }

    private ChatTool purchaseHistory() {
        return tool("get_purchase_history", "What the shopper bought before, newest first, with their favourite categories.",
                Map.of(),
                out("count", "how many purchases", "purchases", "list of {item, category, price_display, ordered_display}",
                        "top_categories", "categories they buy most, most first"),
                (accountId, args) -> {
                    List<Map<String, Object>> history = data.history(accountId);
                    Map<Object, Long> byCategory = history.stream()
                            .collect(Collectors.groupingBy(h -> h.get("category"), LinkedHashMap::new, Collectors.counting()));
                    List<Object> top = byCategory.entrySet().stream()
                            .sorted(Map.Entry.<Object, Long>comparingByValue().reversed()).map(Map.Entry::getKey).toList();
                    return map("count", history.size(), "purchases", history, "top_categories", top);
                });
    }

    private ChatTool catalogue() {
        return tool("get_catalogue", "Products in the shop, best rated first. Filter by category, price cap or a search phrase.",
                Map.of("category", ToolParam.optional("string", "AUDIO, CAMERA, SPORTS, WEARABLES or HOME"),
                        "max_price", ToolParam.optional("integer", "Only products at or under this price, in dollars"),
                        "query", ToolParam.optional("string", "Search words, e.g. \"noise cancelling\"")),
                out("total", "products matching",
                        "products", "list of {product_id, name, category, price_display, rating, highlights, in_stock}"),
                (accountId, args) -> {
                    String category = args.get("category") == null ? null : String.valueOf(args.get("category")).toUpperCase(Locale.ROOT);
                    Integer cap = args.get("max_price") == null ? null : Integer.parseInt(String.valueOf(args.get("max_price")));
                    String query = args.get("query") == null ? null : String.valueOf(args.get("query")).toLowerCase(Locale.ROOT);
                    Function<Map<String, Object>, Map<String, Object>> row = p -> map("product_id", p.get("product_id"),
                            "name", p.get("name"), "category", p.get("category"), "price_display", p.get("price_display"),
                            "rating", p.get("rating"), "highlights", p.get("highlights"), "in_stock", p.get("in_stock"));
                    List<Map<String, Object>> products = data.products().stream()
                            .filter(p -> category == null || category.equals(p.get("category")))
                            .filter(p -> cap == null || ((Number) p.get("price")).intValue() <= cap)
                            .filter(p -> query == null || (p.get("name") + " " + p.get("highlights")).toLowerCase(Locale.ROOT).contains(query))
                            .sorted(Comparator.comparingDouble((Map<String, Object> p) -> ((Number) p.get("rating")).doubleValue()).reversed())
                            .limit(8)
                            .map(row)
                            .toList();
                    return map("total", products.size(), "products", products);
                });
    }

    private ChatTool productDetails() {
        return tool("get_product_details", "Everything about one product: price, rating, specs, warranty and delivery estimate.",
                Map.of("product_id", ToolParam.required("string", "Product id from get_catalogue")),
                out("name", "product name", "price_display", "price", "rating", "average rating out of 5",
                        "highlights", "one line of highlights", "specs", "list of specs", "warranty", "warranty",
                        "in_stock", "true when it can ship now", "delivery_estimate_display", "delivery date if ordered today"),
                (accountId, args) -> {
                    Map<String, Object> p = data.products().stream()
                            .filter(x -> x.get("product_id").equals(String.valueOf(args.get("product_id"))))
                            .findFirst().orElseThrow(() -> new ChatTool.ToolException("No product with that id"));
                    Map<String, Object> result = new LinkedHashMap<>(p);
                    result.remove("price");
                    result.remove("product_id");
                    return result;
                });
    }
}
