package com.crr.engine.admin;

import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The step log and counters behind GET /v1/admin/analytics, in memory like every other store.
 * Containment = sessions a resolve step closed, against sessions handed to a human. Unmatched
 * keeps the recent messages that ended in a clarify or out_of_scope, the raw material for new
 * intents and trees.
 */
@Component
public class ChatAnalytics {

    private final Map<String, AtomicInteger> intents = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> outcomes = new ConcurrentHashMap<>();
    private final Map<String, Map<String, AtomicInteger>> treeSteps = new ConcurrentHashMap<>();
    /** Recent unmatched messages with their account, so a caller only ever sees their own. */
    private record Unmatched(String accountId, String message) {
    }

    private final Deque<Unmatched> unmatched = new ArrayDeque<>();
    private final AtomicInteger turns = new AtomicInteger();
    private final AtomicInteger resolved = new AtomicInteger();
    private final AtomicInteger handoffs = new AtomicInteger();
    private final AtomicInteger validatorRejections = new AtomicInteger();

    public void turn(String intent, String outcome) {
        turns.incrementAndGet();
        intents.computeIfAbsent(intent, k -> new AtomicInteger()).incrementAndGet();
        outcomes.computeIfAbsent(outcome, k -> new AtomicInteger()).incrementAndGet();
    }

    /** One tree step ran (tree, step, outcome — kept aggregated per step). */
    public void step(String treeId, String stepId, String outcome) {
        treeSteps.computeIfAbsent(treeId, k -> new ConcurrentHashMap<>())
                .computeIfAbsent(stepId + ":" + outcome, k -> new AtomicInteger()).incrementAndGet();
    }

    public void resolved(String treeId) {
        resolved.incrementAndGet();
    }

    public void fellBack(String treeId) {
        // counted through handoff(); kept as a hook for per-tree fallback rates
    }

    public void handoff() {
        handoffs.incrementAndGet();
    }

    public void validatorRejected() {
        validatorRejections.incrementAndGet();
    }

    /** A message nothing matched: the raw material for the next intent or tree. */
    public synchronized void unmatched(String accountId, String message) {
        unmatched.addFirst(new Unmatched(accountId, message));
        while (unmatched.size() > 200) {
            unmatched.removeLast();
        }
    }

    /**
     * The GET /v1/admin/analytics snapshot. Counters are aggregates (no personal data); the
     * unmatched messages and the tickets — which carry message text and transcripts — are limited
     * to {@code accountId}, the caller's own account, so no endpoint shows one account another
     * account's words.
     */
    public synchronized Map<String, Object> snapshot(String accountId, List<Map<String, Object>> tickets) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("turns", turns.get());
        view.put("resolved", resolved.get());
        view.put("handoffs", handoffs.get());
        view.put("containmentPercent", resolved.get() + handoffs.get() == 0 ? null
                : Math.round(100.0 * resolved.get() / (resolved.get() + handoffs.get())));
        view.put("validatorRejections", validatorRejections.get());
        view.put("intents", counts(intents));
        view.put("outcomes", counts(outcomes));
        view.put("treeSteps", treeSteps.entrySet().stream().collect(
                LinkedHashMap::new, (m, e) -> m.put(e.getKey(), counts(e.getValue())), Map::putAll));
        view.put("unmatchedMessages", unmatched.stream()
                .filter(u -> u.accountId().equals(accountId)).map(Unmatched::message).limit(20).toList());
        view.put("tickets", tickets);
        return view;
    }

    private static Map<String, Integer> counts(Map<String, AtomicInteger> source) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        source.forEach((k, v) -> counts.put(k, v.get()));
        return counts;
    }
}
