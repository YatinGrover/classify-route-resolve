package com.crr.engine.config;

import com.crr.engine.config.ChatConfigModel.AgentDef;
import com.crr.engine.config.ChatConfigModel.Binding;
import com.crr.engine.config.ChatConfigModel.IntentDef;
import com.crr.engine.config.ChatConfigModel.Tree;
import com.crr.engine.tools.ToolRegistry;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;

/**
 * The config store, file-backed: intents, bindings, trees and agents load from resources/crr/ at
 * startup and run through the publish gates. A violation stops the app, so a broken tree never
 * serves users.
 *
 * <pre>
 *   crr/intents.json     the intent catalogue (key, description, examples, chip label)
 *   crr/bindings.json    intent → handler (TREE or AGENT), conditions, priority, rollout
 *   crr/trees/*.json     the decision trees
 *   crr/agents.json      the LLM specialists: instruction file, tool list, next-step button
 * </pre>
 *
 * Live config (flow builder): business publishes trees at runtime, without a restart.
 *   - Trees are versioned: every published version is kept, so a conversation that started on v2
 *     finishes on v2 even after v3 goes live. Callers look trees up by id AND version.
 *   - Bindings are one immutable list swapped atomically on publish / unpublish / rollback, so a
 *     router reading it never sees a half-applied change.
 *   - Every publish runs the same gates as startup (TreeValidator); a failing tree never goes live.
 */
@Component
public class ChatConfig {

    private final Map<String, IntentDef> intents;
    private final Map<String, AgentDef> agents;
    private volatile List<Binding> bindings;
    /** tree id → version → tree; every published version stays, for conversations still on it. */
    private final Map<String, NavigableMap<Integer, Tree>> trees = new ConcurrentHashMap<>();
    private final ToolRegistry registry;

    public ChatConfig(ObjectMapper json, ToolRegistry registry) {
        this.registry = registry;
        try {
            var resolver = new PathMatchingResourcePatternResolver();
            this.intents = loadIntents(json, resolver);
            this.agents = loadAgents(json, resolver, registry);
            loadTrees(json, resolver, registry).forEach((id, tree) -> versions(id).put(tree.version(), tree));
            this.bindings = loadBindings(json, resolver);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read the crr/ config", e);
        }
    }

    private NavigableMap<Integer, Tree> versions(String treeId) {
        return trees.computeIfAbsent(treeId, k -> new ConcurrentSkipListMap<>());
    }

    // ---------------------------------------------------------------- runtime publishing (flow builder)

    /**
     * Puts a tree version live for its bindings, replacing whatever bindings that tree had.
     * Runs the publish gates first; returns the violations instead of publishing when there are any.
     */
    public synchronized List<String> publish(Tree tree, List<Binding> treeBindings) {
        List<String> errors = TreeValidator.validate(tree, registry);
        for (Binding b : treeBindings) {
            if (!intents.containsKey(b.intent())) {
                errors.add("Unknown issue " + b.intent());
            }
            if (!"TREE".equals(b.handlerType()) || !tree.id().equals(b.handlerId()) || b.treeVersion() != tree.version()) {
                errors.add("Binding for " + b.intent() + " does not point at " + tree.id() + " v" + tree.version());
            }
        }
        List<Binding> others = bindings.stream().filter(b -> !tree.id().equals(b.handlerId())).toList();
        for (Binding b : treeBindings) {
            if (others.stream().anyMatch(o -> sameSlot(o, b))) {
                errors.add("Another flow already answers " + b.intent() + " with the same records and priority");
            }
        }
        if (!errors.isEmpty()) {
            return errors;
        }
        versions(tree.id()).put(tree.version(), tree);
        List<Binding> next = new ArrayList<>(others);
        next.addAll(treeBindings);
        next.sort(Comparator.comparingInt(Binding::priority).reversed());
        bindings = List.copyOf(next);
        return List.of();
    }

    /** Takes a tree off every issue it answers (its versions stay, for conversations still on them). */
    public synchronized void unpublish(String treeId) {
        bindings = bindings.stream().filter(b -> !treeId.equals(b.handlerId())).toList();
    }

    /** Which tree versions are kept for a tree id, oldest first. */
    public Set<Integer> versionsOf(String treeId) {
        return Optional.ofNullable(trees.get(treeId)).map(m -> (Set<Integer>) m.keySet()).orElse(Set.of());
    }

    private static boolean sameSlot(Binding a, Binding b) {
        return a.intent().equals(b.intent()) && a.priority() == b.priority()
                && Optional.ofNullable(a.conditions()).orElse(Map.of())
                .equals(Optional.ofNullable(b.conditions()).orElse(Map.of()));
    }

    // ---------------------------------------------------------------- loading and startup gates

    private static Map<String, IntentDef> loadIntents(ObjectMapper json, PathMatchingResourcePatternResolver r)
            throws IOException {
        List<IntentDef> list = json.readValue(r.getResource("classpath:crr/intents.json").getInputStream(),
                new TypeReference<>() {
                });
        Map<String, IntentDef> intents = new LinkedHashMap<>();
        for (IntentDef intent : list) {
            if (intent.key() == null || intent.description() == null || intent.description().isBlank()
                    || intent.examples() == null || intent.examples().isEmpty()) {
                throw new IllegalStateException("Intent " + intent.key() + ": needs a key, a description and examples");
            }
            if (intents.put(intent.key(), intent) != null) {
                throw new IllegalStateException("Intent " + intent.key() + " is defined twice");
            }
        }
        for (String required : List.of("out_of_scope", "continue_flow")) {
            if (!intents.containsKey(required)) {
                throw new IllegalStateException("The intent catalogue needs a " + required + " intent");
            }
        }
        return intents;
    }

    private static Map<String, AgentDef> loadAgents(ObjectMapper json, PathMatchingResourcePatternResolver r,
                                                    ToolRegistry registry) throws IOException {
        Resource file = r.getResource("classpath:crr/agents.json");
        Map<String, AgentDef> agents = new LinkedHashMap<>();
        if (!file.exists()) {
            return agents;
        }
        List<AgentDef> list = json.readValue(file.getInputStream(), new TypeReference<>() {
        });
        for (AgentDef agent : list) {
            if (agent.name() == null || agent.instruction() == null) {
                throw new IllegalStateException("Agent " + agent.name() + ": needs a name and an instruction file");
            }
            if (!r.getResource("classpath:crr/" + agent.instruction()).exists()) {
                throw new IllegalStateException("Agent " + agent.name() + ": missing crr/" + agent.instruction());
            }
            for (String tool : agent.tools() == null ? List.<String>of() : agent.tools()) {
                if (!registry.all().containsKey(tool)) {
                    throw new IllegalStateException("Agent " + agent.name() + ": tool " + tool + " is not in the registry");
                }
            }
            agents.put(agent.name(), agent);
        }
        return agents;
    }

    private Map<String, Tree> loadTrees(ObjectMapper json, PathMatchingResourcePatternResolver r,
                                        ToolRegistry registry) throws IOException {
        Map<String, Tree> trees = new LinkedHashMap<>();
        for (Resource resource : r.getResources("classpath:crr/trees/*.json")) {
            Tree tree = json.readValue(resource.getInputStream(), Tree.class);
            List<String> errors = TreeValidator.validate(tree, registry);
            if (!errors.isEmpty()) {
                throw new IllegalStateException("Tree " + tree.id() + " fails its gates:\n  " + String.join("\n  ", errors));
            }
            trees.put(tree.id(), tree);
        }
        return trees;
    }

    private List<Binding> loadBindings(ObjectMapper json, PathMatchingResourcePatternResolver r) throws IOException {
        List<Binding> list = json.readValue(r.getResource("classpath:crr/bindings.json").getInputStream(),
                new TypeReference<>() {
                });
        List<Binding> published = new ArrayList<>();
        for (Binding b : list) {
            if (!intents.containsKey(b.intent())) {
                throw new IllegalStateException("Binding for unknown intent " + b.intent());
            }
            if ("TREE".equals(b.handlerType())) {
                if (b.treeVersion() == null || tree(b.handlerId(), b.treeVersion()).isEmpty()) {
                    throw new IllegalStateException("Binding " + b.intent() + ": tree " + b.handlerId()
                            + " v" + b.treeVersion() + " is not published");
                }
            } else if ("AGENT".equals(b.handlerType())) {
                if (!agents.containsKey(b.handlerId())) {
                    throw new IllegalStateException("Binding " + b.intent() + ": agent " + b.handlerId()
                            + " is not in agents.json");
                }
            } else {
                throw new IllegalStateException("Binding " + b.intent() + ": handler_type must be TREE or AGENT");
            }
            if (published.stream().anyMatch(o -> sameSlot(o, b))) {
                throw new IllegalStateException("Binding " + b.intent() + ": two bindings share intent, conditions and priority");
            }
            if (b.published()) {
                published.add(b);
            }
        }
        published.sort(Comparator.comparingInt(Binding::priority).reversed());
        return List.copyOf(published);
    }

    // ---------------------------------------------------------------- reads

    /** The catalogue, in file order. */
    public Map<String, IntentDef> intents() {
        return intents;
    }

    /** Intent key → description, as the classifier receives it. */
    public Map<String, String> intentCriteria() {
        Map<String, String> criteria = new LinkedHashMap<>();
        intents.forEach((key, intent) -> criteria.put(key, intent.description()));
        return criteria;
    }

    /** The LLM specialists, by name, in file order. */
    public Map<String, AgentDef> agents() {
        return agents;
    }

    /** The published bindings, highest priority first. */
    public List<Binding> bindings() {
        return bindings;
    }

    /** The exact version a binding or a running conversation names. */
    public Optional<Tree> tree(String id, int version) {
        return Optional.ofNullable(trees.get(id)).map(m -> m.get(version));
    }

    /** The newest version of each tree (for listings, not for running a conversation). */
    public Map<String, Tree> trees() {
        Map<String, Tree> latest = new LinkedHashMap<>();
        trees.forEach((id, versions) -> latest.put(id, versions.lastEntry().getValue()));
        return latest;
    }
}
