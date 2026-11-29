package com.crr.engine.guard;

import com.crr.engine.spi.RecordDirectory;
import com.crr.engine.spi.TargetRecord;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shows the signed-in user their own records in full in the chat ("ending 0001" →
 * "+91 98765 00001", "order ending 4821" → "order ORD-104821"), the way the rest of the app shows them.
 *
 * Privacy is kept where it matters: the model, its tools and the conversation history it is given
 * only ever see the masked label, so a full identifier never reaches the LLM. The expansion happens
 * on the way out to the browser, only for records on the session's own account, and only when the
 * last four characters pick exactly one of them; anything else is left as written.
 */
@Component
public class RecordReveal {

    /** "ending 0001", "ending in 4821", "Ending 0001". */
    private static final Pattern ENDING = Pattern.compile("(?i)\\bending (?:in )?([A-Za-z0-9]{4})\\b");

    private final RecordDirectory records;

    public RecordReveal(RecordDirectory records) {
        this.records = records;
    }

    /** The text with each "ending xxxx" of the account's own records written out in full. */
    public String reveal(String accountId, String text) {
        if (text == null || accountId == null || !ENDING.matcher(text).find()) {
            return text;
        }
        List<TargetRecord> own = records.recordsOf(accountId);
        Matcher m = ENDING.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String tail = m.group(1).toLowerCase(Locale.ROOT);
            List<TargetRecord> hits = own.stream()
                    .filter(r -> r.id().replaceAll("[^A-Za-z0-9]", "").toLowerCase(Locale.ROOT).endsWith(tail))
                    .toList();
            m.appendReplacement(out, Matcher.quoteReplacement(hits.size() == 1 ? hits.get(0).display() : m.group()));
        }
        m.appendTail(out);
        return out.toString();
    }
}
