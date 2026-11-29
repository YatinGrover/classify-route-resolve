package com.crr.engine.tools;

import com.crr.engine.spi.RecordDirectory;
import com.crr.engine.spi.TargetRecord;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Shared helpers for tool packs. Tool results carry display fields ("$249.00", "17 Nov 2026")
 * next to raw ones, because tree templates and the reply validator work on exactly what the user
 * will read.
 */
public final class ToolSupport {

    public static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);

    private ToolSupport() {
    }

    /** "17 Nov 2026" — the date form the reply validator recognises. */
    public static String date(LocalDate d) {
        return d == null ? null : DATE.format(d);
    }

    /**
     * The guardrail every tool with a record argument runs first: the record must be on the
     * caller's account. Accepts the full id, or its last characters ("4821", "ending 4821") when
     * they pick exactly one of the account's records — the model only ever sees records masked,
     * so that is what it passes back. Characters that match none, or several, are refused.
     */
    public static TargetRecord ownRecord(RecordDirectory records, String accountId, Object arg) {
        String raw = arg == null ? "" : String.valueOf(arg).trim();
        List<TargetRecord> own = records.recordsOf(accountId);
        for (TargetRecord r : own) {
            if (r.id().equalsIgnoreCase(raw)) {
                return r;
            }
        }
        String suffix = raw.replaceFirst("(?i)^.*ending\\s+(in\\s+)?", "").replaceAll("[^A-Za-z0-9]", "");
        String noun = records.noun();
        if (suffix.length() >= 4) {
            String given = suffix.toLowerCase(Locale.ROOT);
            List<TargetRecord> matches = own.stream()
                    .filter(r -> {
                        String id = r.id().replaceAll("[^A-Za-z0-9]", "").toLowerCase(Locale.ROOT);
                        return id.endsWith(given) || given.endsWith(id);       // "4821", or "+91 98765 00012"
                    })
                    .toList();
            if (matches.size() == 1) {
                return matches.get(0);
            }
            if (matches.size() > 1) {
                throw new ChatTool.ToolException("More than one " + noun + " on this account ends in " + suffix
                        + "; give more characters");
            }
        }
        throw new ChatTool.ToolException("That " + noun + " is not on this account; pass its last 4 characters");
    }

    /** "a", "a and b", "a, b and c"; "none" when empty. */
    public static String joined(List<String> items) {
        if (items.isEmpty()) {
            return "none";
        }
        return items.size() == 1 ? items.get(0)
                : String.join(", ", items.subList(0, items.size() - 1)) + " and " + items.get(items.size() - 1);
    }

    /** Output-field documentation: name → one-line description, in order. */
    public static Map<String, String> out(String... pairs) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            m.put(pairs[i], pairs[i + 1]);
        }
        return m;
    }

    /** An insertion-ordered map that allows null values (dropped), unlike Map.of. */
    public static Map<String, Object> map(Object... pairs) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            if (pairs[i + 1] != null) {
                m.put((String) pairs[i], pairs[i + 1]);
            }
        }
        return m;
    }
}
