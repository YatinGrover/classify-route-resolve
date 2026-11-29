package com.crr.engine.builder;

import com.crr.engine.builder.FlowModel.Flow;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Business flows: the draft being edited, the lifecycle, and every published version.
 *
 * In memory only, like every other store in this app (chat sessions, tickets): flows
 * live for the app's run and are gone after a restart, when the built-in trees answer
 * again. A published flow is active from the next conversation.
 * Persisting flows later means replacing only this class — files or a database — and re-publishing
 * the LIVE ones at startup.
 */
@Component
public class FlowStore {

    private final Map<String, Flow> flows = new LinkedHashMap<>();
    private int sequence = 0;

    public synchronized List<Flow> all() {
        return flows.values().stream()
                .sorted(Comparator.comparingInt((Flow f) -> Integer.parseInt(f.id().substring(1))))
                .toList();
    }

    public synchronized Optional<Flow> get(String id) {
        return Optional.ofNullable(flows.get(id));
    }

    /** The next id: F1, F2, … (never reused while the app runs, even after a delete). */
    public synchronized String nextId() {
        return "F" + (++sequence);
    }

    public synchronized void save(Flow flow) {
        flows.put(flow.id(), flow);
    }

    public synchronized void delete(String id) {
        flows.remove(id);
    }

    /** True for a business flow's id (F1, F2, …) as opposed to a hand-written tree's. */
    public static boolean isFlowId(String id) {
        return id != null && id.matches("F\\d+");
    }
}
