package com.crr.engine.guard;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.Arrays;
import java.util.stream.Collectors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The reply validator: every money amount, data size and date in an LLM reply must appear in a
 * tool result of the same turn, otherwise the reply is replaced by a safe message. Tree replies
 * skip it: they are templates over tool results by construction.
 *
 * Figures are compared as whole values, not as text: the evidence (every tool result of the turn)
 * is reduced to a set of amounts, a set of data sizes and a set of dates, and each figure the reply
 * claims must be a member. A substring check (the first version) let "$49.00" pass on the evidence
 * "$249.00" and "5 GB" on "1.5 GB"; comparing values fixed it.
 *
 *   amounts: the currency tokens are properties, so one validator serves any market. With the
 *            defaults, $249, USD 249, 249 dollars, ₹249.00, Rs. 249 and 249 rupees are all the
 *            value 249 (commas and trailing zeros ignored)
 *   data:    1.5 GB, 1.5GB, 1536 MB → 1.5 GB (MB converted, so either unit matches)
 *   dates:   "20 Nov 2026" and "20 November 2026" → the same day
 */
@Component
public class ReplyValidator {

    private static final String NUM = "(\\d[\\d,]*(?:\\.\\d+)?)";
    static final String DEFAULT_PREFIXES = "₹,Rs.,Rs,INR,$,US$,USD,€,EUR,£,GBP";
    static final String DEFAULT_SUFFIXES = "rupees,/-,dollars,euros,pounds,USD,EUR,GBP,INR";
    private final Pattern money;
    private static final Pattern DATA = Pattern.compile(NUM + "\\s?(GB|MB)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern DATE = Pattern.compile(
            "\\b(\\d{1,2})\\s(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[a-z]*\\.?\\s(\\d{4})\\b",
            Pattern.CASE_INSENSITIVE);

    @Autowired
    public ReplyValidator(@Value("${crr.guard.currency-prefixes:" + DEFAULT_PREFIXES + "}") String prefixes,
                          @Value("${crr.guard.currency-suffixes:" + DEFAULT_SUFFIXES + "}") String suffixes) {
        this.money = Pattern.compile("(?:" + alternatives(prefixes) + ")\\s?" + NUM
                + "|" + NUM + "\\s?(?:" + alternatives(suffixes) + ")", Pattern.CASE_INSENSITIVE);
    }

    /** The default currency tokens (tests, and any caller outside Spring). */
    public ReplyValidator() {
        this(DEFAULT_PREFIXES, DEFAULT_SUFFIXES);
    }

    /** "₹,Rs.,USD" → a regex alternation; word tokens get a word boundary so "Rs" never matches "hours". */
    private static String alternatives(String csv) {
        return Arrays.stream(csv.split(",")).map(String::trim).filter(t -> !t.isEmpty())
                .sorted((a, b) -> b.length() - a.length())             // longest first: "Rs." before "Rs"
                .map(t -> (Character.isLetter(t.charAt(0)) ? "\\b" : "") + Pattern.quote(t)
                        + (Character.isLetter(t.charAt(t.length() - 1)) ? "\\b" : ""))
                .collect(Collectors.joining("|"));
    }

    /** True when every figure in {@code reply} is backed by the turn's tool results. */
    public boolean valid(String reply, List<Map<String, Object>> toolResults) {
        return unbacked(reply, toolResults).isEmpty();
    }

    /** The figures in {@code reply} that no tool result of the turn backs (for the debug trace). */
    public List<String> unbacked(String reply, List<Map<String, Object>> toolResults) {
        String evidence = String.valueOf(toolResults);
        Set<BigDecimal> amounts = amounts(money, evidence);
        Set<BigDecimal> data = dataSizes(evidence);
        Set<String> dates = dates(evidence);

        List<String> missing = new ArrayList<>();
        Matcher m = money.matcher(reply);
        while (m.find()) {
            if (!amounts.contains(number(m.group(1) != null ? m.group(1) : m.group(2)))) {
                missing.add(m.group().trim());
            }
        }
        Matcher d = DATA.matcher(reply);
        while (d.find()) {
            if (!data.contains(gigabytes(d.group(1), d.group(2)))) {
                missing.add(d.group().trim());
            }
        }
        Matcher t = DATE.matcher(reply);
        while (t.find()) {
            if (!dates.contains(date(t))) {
                missing.add(t.group().trim());
            }
        }
        return missing;
    }

    // ---------------------------------------------------------------- evidence as value sets

    /** Every money amount in the evidence: a claimed amount must match money, not a count. */
    private static Set<BigDecimal> amounts(Pattern money, String text) {
        Set<BigDecimal> values = new HashSet<>();
        Matcher m = money.matcher(text);
        while (m.find()) {
            values.add(number(m.group(1) != null ? m.group(1) : m.group(2)));
        }
        return values;
    }

    private static Set<BigDecimal> dataSizes(String text) {
        Set<BigDecimal> values = new HashSet<>();
        Matcher m = DATA.matcher(text);
        while (m.find()) {
            values.add(gigabytes(m.group(1), m.group(2)));
        }
        return values;
    }

    private static Set<String> dates(String text) {
        Set<String> values = new HashSet<>();
        Matcher m = DATE.matcher(text);
        while (m.find()) {
            values.add(date(m));
        }
        return values;
    }

    // ---------------------------------------------------------------- normalisation

    /** "1,237.240" → 1237.24; "249.00" → 249: the value, whatever the formatting. */
    private static BigDecimal number(String raw) {
        BigDecimal v = new BigDecimal(raw.replace(",", ""));
        return v.signum() == 0 ? BigDecimal.ZERO : v.stripTrailingZeros();
    }

    /** Data in GB, so "1536 MB" and "1.5 GB" are the same figure. Rounded to 0.01 GB. */
    private static BigDecimal gigabytes(String raw, String unit) {
        BigDecimal v = new BigDecimal(raw.replace(",", ""));
        if (unit.equalsIgnoreCase("MB")) {
            v = v.divide(BigDecimal.valueOf(1024), 2, RoundingMode.HALF_UP);
        }
        v = v.setScale(2, RoundingMode.HALF_UP);
        return v.signum() == 0 ? BigDecimal.ZERO : v.stripTrailingZeros();
    }

    private static String date(Matcher m) {
        return Integer.parseInt(m.group(1)) + " " + m.group(2).toLowerCase(Locale.ROOT).substring(0, 3) + " " + m.group(3);
    }
}
