package com.crr.engine.spi;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The domain's records, as the engine needs them. This is the one domain interface every
 * deployment implements: the engine knows records only through it.
 *
 *   classify  the records go to the classifier as short refs ({@link #refPrefix()} + 1, 2, …) with
 *             a few {@link #classifierFacts facts} that help break ties; full ids never leave the server
 *   route     rule 5 asks "Which {@link #noun()} is this about?" with the eligible records as chips
 *   resolve   a tree or agent tool with a parameter named {@link #toolParam()} gets the record's id
 */
public interface RecordDirectory {

    /** What a record is called in replies: "number", "order", "card". */
    String noun();

    /** The plural, for the flow builder: "numbers", "orders". */
    default String nounPlural() {
        return noun() + "s";
    }

    /** Ref prefix the classifier sees: "n" gives n1, n2; "o" gives o1, o2. */
    default String refPrefix() {
        return noun().substring(0, 1).toLowerCase();
    }

    /** The tool parameter that carries a record id, e.g. "msisdn" or "order_id". */
    String toolParam();

    /**
     * The kinds of record, for binding conditions and the flow builder's "For which records?",
     * e.g. PREPAID → "prepaid". Empty when records are all alike.
     */
    List<Kind> kinds();

    /** The account's records, in a stable order. */
    List<TargetRecord> recordsOf(String accountId);

    /** One record by id, only if it is on this account. */
    default Optional<TargetRecord> record(String accountId, String id) {
        return recordsOf(accountId).stream().filter(r -> r.id().equals(id)).findFirst();
    }

    /**
     * Extra facts per record for the classifier state, e.g. {@code data_left_today_mb} or
     * {@code days_since_order}. The orchestrator caches them for 60 seconds per account.
     */
    default Map<String, Object> classifierFacts(String accountId, TargetRecord record) {
        return Map.of();
    }

    /** One record kind: its id (as in conditions) and its word in sentences. */
    record Kind(String id, String label) {
    }
}
