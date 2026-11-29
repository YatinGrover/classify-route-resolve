package com.crr.engine.builder;

import com.crr.engine.spi.RecordDirectory;
import com.crr.engine.tools.ChatTool;
import com.crr.engine.tools.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The flow builder's vocabulary (crr/vocabulary.json): what business can pick, in product words,
 * and what each pick means technically. Business never sees a tool name, a field or an operator:
 *
 *   checks   "The payment failed"            → get_payment_status, status eq FAILED
 *   details  "{Expected delivery}" in a reply → get_shipment_tracking.eta_display
 *   buttons  "Retry payment"                 → opens the checkout screen
 *
 * Adding a check or a detail is an engineering change (a tool output plus a vocabulary entry).
 * Every entry is verified against the tools' documented outputs at startup, so the builder can
 * never offer something the tools cannot deliver. A file without the vocabulary leaves the builder
 * with nothing to offer, which is allowed.
 */
@Component
public class FlowCatalog {

    /** "Applies to every kind of record"; otherwise a record kind id. */
    public static final String ANY = "ANY";

    /**
     * One yes/no question business can ask about the customer, in product words.
     *
     * @param condition the tree condition; a value "$days" stands for the number business types in
     * @param daysLabel set when business must give a number of days ("days or fewer left")
     */
    public record Check(String id, String label, String group, String appliesTo, String tool, JsonNode condition,
                        String daysLabel) {

        public boolean needsDays() {
            return daysLabel != null && !daysLabel.isBlank();
        }

        public String applies() {
            return appliesTo == null ? ANY : appliesTo;
        }
    }

    /** A piece of customer data a reply can quote, e.g. {Amount due}. */
    public record Detail(String label, String group, String appliesTo, String tool, String field) {

        public String applies() {
            return appliesTo == null ? ANY : appliesTo;
        }
    }

    /** A button the bot can show; it only opens an app screen, the customer acts there. */
    public record Button(String id, String label, String screen, Map<String, String> params) {
    }

    /** The vocabulary file. */
    record Vocabulary(List<Check> checks, List<Detail> details, List<Button> buttons) {
    }

    private final List<Check> checks;
    private final List<Detail> details;
    private final List<Button> buttons;
    private final Map<String, Check> checksById = new LinkedHashMap<>();
    private final Map<String, Detail> detailsByLabel = new LinkedHashMap<>();
    private final Map<String, Button> buttonsById = new LinkedHashMap<>();
    private final Set<String> recordTools;
    private final ObjectMapper json;

    public FlowCatalog(ToolRegistry registry, RecordDirectory records, ObjectMapper json) {
        this.json = json;
        Vocabulary v = load(json);
        this.checks = v.checks() == null ? List.of() : List.copyOf(v.checks());
        this.details = v.details() == null ? List.of() : List.copyOf(v.details());
        this.buttons = v.buttons() == null ? List.of() : List.copyOf(v.buttons());
        Set<String> kinds = records.kinds().stream().map(RecordDirectory.Kind::id).collect(Collectors.toSet());
        for (Check c : checks) {
            ChatTool tool = tool(registry, c.tool(), "Check " + c.id());
            c.condition().findValuesAsText("field").forEach(f -> {
                if (!f.startsWith("record.") && !tool.outputFields().containsKey(f.split("\\.")[0])) {
                    throw new IllegalStateException("Check " + c.id() + ": " + f + " is not in " + c.tool() + "'s output");
                }
            });
            checkKind(c.applies(), kinds, "Check " + c.id());
            checksById.put(c.id(), c);
        }
        for (Detail d : details) {
            if (!tool(registry, d.tool(), "Detail " + d.label()).outputFields().containsKey(d.field())) {
                throw new IllegalStateException("Detail " + d.label() + ": " + d.field() + " is not in " + d.tool() + "'s output");
            }
            checkKind(d.applies(), kinds, "Detail " + d.label());
            detailsByLabel.put(d.label().toLowerCase(Locale.ROOT), d);
        }
        buttons.forEach(b -> buttonsById.put(b.id(), b));
        // A tool "needs a record" when it takes the record parameter (e.g. msisdn, order_id).
        this.recordTools = registry.all().values().stream()
                .filter(t -> t.params().containsKey(records.toolParam()))
                .map(ChatTool::name)
                .collect(Collectors.toSet());
    }

    private static Vocabulary load(ObjectMapper json) {
        ClassPathResource file = new ClassPathResource("crr/vocabulary.json");
        if (!file.exists()) {
            return new Vocabulary(List.of(), List.of(), List.of());
        }
        try {
            return json.readValue(file.getInputStream(), Vocabulary.class);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read crr/vocabulary.json", e);
        }
    }

    private static ChatTool tool(ToolRegistry registry, String name, String what) {
        ChatTool tool = registry.all().get(name);
        if (tool == null) {
            throw new IllegalStateException(what + ": tool " + name + " is not in the registry");
        }
        return tool;
    }

    private static void checkKind(String applies, Set<String> kinds, String what) {
        if (!ANY.equals(applies) && !kinds.contains(applies)) {
            throw new IllegalStateException(what + ": appliesTo " + applies + " is not a record kind " + kinds);
        }
    }

    public List<Check> checks() {
        return checks;
    }

    public List<Detail> details() {
        return details;
    }

    public List<Button> buttons() {
        return buttons;
    }

    public Optional<Check> check(String id) {
        return Optional.ofNullable(id == null ? null : checksById.get(id));
    }

    /** Details are matched case-insensitively: "{plan name}" works like "{Plan name}". */
    public Optional<Detail> detail(String label) {
        return Optional.ofNullable(label == null ? null : detailsByLabel.get(label.trim().toLowerCase(Locale.ROOT)));
    }

    public Optional<Button> button(String id) {
        return Optional.ofNullable(id == null ? null : buttonsById.get(id));
    }

    /** Whether a tool needs the record (it takes the record parameter). */
    public boolean needsRecord(String tool) {
        return recordTools.contains(tool);
    }

    /** The check's tree condition, with business's number of days filled in for "$days". */
    JsonNode condition(Check check, int days) {
        try {
            return json.readTree(json.writeValueAsString(check.condition()).replace("\"$days\"", Integer.toString(days)));
        } catch (IOException e) {
            throw new IllegalStateException("Check " + check.id() + " has a broken condition", e);
        }
    }
}
