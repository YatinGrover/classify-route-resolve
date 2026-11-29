package com.crr.example.telecom;

import com.crr.engine.spi.RecordDirectory;
import com.crr.engine.tools.ChatTool;
import com.crr.engine.tools.ToolParam;
import com.crr.engine.tools.ToolRegistry;
import com.crr.engine.tools.ToolSupport;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.crr.engine.tools.ToolSupport.map;
import static com.crr.engine.tools.ToolSupport.out;
import static com.crr.engine.tools.ToolSupport.ownRecord;
import static com.crr.engine.tools.Tools.tool;

/**
 * Two tools over a mock network service: outage by area and roaming state. Deterministic and
 * property-driven, so a demo can stage them:
 *
 *   telecom.outage-circles=MB    circles with an outage today, fixed by 6 PM (default MB, Mumbai)
 *   telecom.roaming-numbers=     numbers currently abroad (default none)
 */
@Component
public class NetworkTools implements ToolRegistry.ToolPack {

    private final TelecomData data;
    private final RecordDirectory records;
    private final Set<String> outageCircles;
    private final Set<String> roamingNumbers;

    public NetworkTools(TelecomData data, RecordDirectory records,
                        @Value("${telecom.outage-circles:MB}") String outageCircles,
                        @Value("${telecom.roaming-numbers:}") String roamingNumbers) {
        this.data = data;
        this.records = records;
        this.outageCircles = csv(outageCircles);
        this.roamingNumbers = csv(roamingNumbers);
    }

    private static Set<String> csv(String raw) {
        return Set.copyOf(Arrays.stream(raw.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList());
    }

    @Override
    public List<ChatTool> tools() {
        return List.of(networkStatus(), roamingStatus());
    }

    private ChatTool networkStatus() {
        return tool("get_network_status", "Whether the number's area has a network outage right now, and when it should be fixed.",
                Map.of("msisdn", ToolParam.required("string", "A number on the account")),
                out("outage", "true when the area has a known outage",
                        "area", "the area checked, e.g. Delhi",
                        "fix_by_display", "when the outage should be fixed",
                        "message", "one sentence to show the user"),
                (accountId, args) -> {
                    TelecomData.Number n = data.number(ownRecord(records, accountId, args.get("msisdn")).id()).orElseThrow();
                    String area = data.circleName(n.circle());
                    boolean outage = outageCircles.contains(n.circle());
                    String fixBy = ToolSupport.date(data.today()) + ", 6:00 PM";
                    return map("outage", outage, "area", area,
                            "fix_by_display", outage ? fixBy : null,
                            "message", outage
                                    ? "There is a network outage in parts of " + area + "; it should be fixed by " + fixBy + "."
                                    : "No outage is reported in " + area + " right now.");
                });
    }

    private ChatTool roamingStatus() {
        return tool("get_roaming_status", "Whether the number is roaming abroad and whether a roaming pack is active.",
                Map.of("msisdn", ToolParam.required("string", "A number on the account")),
                out("currently_roaming", "true when the number is abroad right now",
                        "country", "where it is roaming, when abroad",
                        "pack_active", "true when a roaming pack is running",
                        "pack_name", "the active pack", "valid_until_display", "the pack's last day",
                        "message", "one sentence to show the user"),
                (accountId, args) -> {
                    TelecomData.Number n = data.number(ownRecord(records, accountId, args.get("msisdn")).id()).orElseThrow();
                    boolean roaming = roamingNumbers.contains(n.msisdn());
                    return map("currently_roaming", roaming, "country", roaming ? "UAE" : null,
                            "pack_active", false, "message", "No roaming pack is active on this number.");
                });
    }
}
