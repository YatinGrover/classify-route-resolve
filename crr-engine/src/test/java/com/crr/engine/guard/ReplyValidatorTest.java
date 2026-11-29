package com.crr.engine.guard;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The reply validator: every amount, data size and date in an LLM reply must appear in a tool
 * result of the same turn. Values are compared, not text.
 */
class ReplyValidatorTest {

    private final ReplyValidator validator = new ReplyValidator();
    private final List<Map<String, Object>> results = List.of(Map.of(
            "amount_due_display", "₹1,237.24",
            "due_date_display", "20 Nov 2026",
            "data_label", "1.5 GB/day"));

    @Test
    void figuresBackedByToolResultsPass() {
        assertThat(validator.valid("You owe ₹1,237.24, due by 20 Nov 2026 — your plan has 1.5 GB a day.", results)).isTrue();
    }

    @Test
    void anInventedAmountFails() {
        assertThat(validator.valid("You owe ₹999.00, due by 20 Nov 2026.", results)).isFalse();
    }

    @Test
    void anInventedDataSizeFails() {
        assertThat(validator.valid("Your plan gives 2 GB a day: 2 GB every single day.", results)).isFalse();
    }

    @Test
    void anInventedDateFails() {
        assertThat(validator.valid("Pay by 21 Nov 2026 please.", results)).isFalse();
    }

    @Test
    void proseWithoutFiguresPasses() {
        assertThat(validator.valid("Your bill went up mostly because of data use.", List.of())).isTrue();
    }

    @Test
    void groupingAndCaseDifferencesStillMatch() {
        assertThat(validator.valid("you owe ₹1237.24 (1.5GB/day plan)", results)).isTrue();
    }

    @Test
    void aFigureThatIsOnlyASubstringOfEvidenceFails() {
        assertThat(validator.unbacked("It costs ₹49.00.", List.of(Map.of("price_display", "₹249.00"))))
                .containsExactly("₹49.00");
        assertThat(validator.valid("You get 5 GB.", results)).isFalse();             // evidence has 1.5 GB
    }

    @Test
    void rupeesWrittenAsRsOrInrAreCheckedToo() {
        assertThat(validator.valid("It costs Rs. 999.", results)).isFalse();
        assertThat(validator.valid("Pay INR 999 now.", results)).isFalse();
        assertThat(validator.valid("You owe Rs 1,237.24.", results)).isTrue();
    }

    @Test
    void sameValueInAnotherFormatPasses() {
        assertThat(validator.valid("₹1237.240 by 20 November 2026; 1536 MB a day.", results)).isTrue();
    }

    // ---------------------------------------------------------------- another market: dollars

    @Test
    void dollarsAreTheSameValueWhateverTheSpelling() {
        List<Map<String, Object>> evidence = List.of(Map.of("price_display", "$249.00"));
        assertThat(validator.valid("It's $249, or USD 249.00 — 249 dollars.", evidence)).isTrue();
        assertThat(validator.unbacked("It's $49.00.", evidence)).containsExactly("$49.00");
    }

    @Test
    void currencyTokensComeFromConfiguration() {
        ReplyValidator dollarsOnly = new ReplyValidator("$,USD", "dollars");
        // ₹ is not a currency for this deployment, so it is not a claimed amount at all.
        assertThat(dollarsOnly.valid("Around ₹999 locally, but you pay $10.", List.of(Map.of("p", "$10.00")))).isTrue();
        assertThat(dollarsOnly.valid("You pay $11.", List.of(Map.of("p", "$10.00")))).isFalse();
    }

    @Test
    void wordTokensNeedWordBoundaries() {
        // "Rs" inside "hours" must not read as rupees.
        assertThat(validator.valid("Delivery takes 48 hours.", List.of())).isTrue();
    }
}
