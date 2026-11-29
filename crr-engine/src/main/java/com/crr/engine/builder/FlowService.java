package com.crr.engine.builder;

import com.crr.engine.api.ApiException;
import com.crr.engine.auth.Identity;
import com.crr.engine.builder.FlowModel.Content;
import com.crr.engine.builder.FlowModel.Flow;
import com.crr.engine.builder.FlowModel.Status;
import com.crr.engine.builder.FlowModel.Version;
import com.crr.engine.builder.FlowValidator.Problem;
import com.crr.engine.config.ChatConfig;
import com.crr.engine.spi.RecordDirectory;
import com.crr.engine.spi.TargetRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The flow builder's lifecycle — what the admin screens call. No restart is ever needed:
 *
 *   save      the draft is stored; nothing changes for customers
 *   validate  product checks + technical gates (FlowValidator); nothing is stored
 *   try       the draft runs against a demo customer (FlowSimulator); nothing changes
 *   publish   validate → compile to the next version → ChatConfig.publish swaps the bindings live.
 *             New conversations use it at once; conversations already inside an older version of
 *             this flow (or the built-in it replaces) finish on what they started with.
 *   unpublish the flow's bindings are removed; its issues fall back to the built-in flow or the AI
 *   restore  an earlier published version becomes live again (rollback)
 *
 * Flows are kept in memory for the app's run (FlowStore); after a restart the built-in trees answer.
 */
@Service
public class FlowService {

    private static final Logger log = LoggerFactory.getLogger(FlowService.class);

    private final FlowStore store;
    private final FlowCompiler compiler;
    private final FlowValidator validator;
    private final FlowSimulator simulator;
    private final FlowCatalog catalog;
    private final ChatConfig config;
    private final Identity identity;
    private final RecordDirectory records;
    private final Clock clock;

    public FlowService(FlowStore store, FlowCompiler compiler, FlowValidator validator, FlowSimulator simulator,
                       FlowCatalog catalog, ChatConfig config, Identity identity, RecordDirectory records, Clock clock) {
        this.store = store;
        this.compiler = compiler;
        this.validator = validator;
        this.simulator = simulator;
        this.catalog = catalog;
        this.config = config;
        this.identity = identity;
        this.records = records;
        this.clock = clock;
    }

    // ---------------------------------------------------------------- reads

    public List<Flow> list() {
        return store.all();
    }

    public Flow get(String id) {
        return store.get(id).orElseThrow(() -> ApiException.notFound("Flow"));
    }

    /** Everything the builder form offers, in product words. */
    public Map<String, Object> catalog() {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("issues", config.intents().values().stream()
                .filter(i -> !validator.reservedIssues().contains(i.key()))
                .map(i -> {
                    Map<String, Object> issue = new LinkedHashMap<>();
                    issue.put("key", i.key());
                    issue.put("name", validator.issueName(i.key()));
                    issue.put("meaning", i.description());
                    issue.put("examples", i.examples());
                    issue.put("answeredBy", answeredBy(i.key()));
                    return issue;
                }).toList());
        c.put("checks", catalog.checks().stream().map(ch -> Map.of("id", ch.id(), "label", ch.label(),
                "group", ch.group(), "appliesTo", ch.applies(), "daysLabel", ch.needsDays() ? ch.daysLabel() : ""))
                .toList());
        c.put("details", catalog.details().stream().map(d -> Map.of("label", d.label(), "group", d.group(),
                "appliesTo", d.applies())).toList());
        c.put("buttons", catalog.buttons().stream().map(b -> Map.of("id", b.id(), "label", b.label())).toList());
        c.put("recordNoun", records.noun());
        c.put("recordNounPlural", records.nounPlural());
        c.put("recordKinds", records.kinds());
        c.put("customers", identity.customers().stream().map(p -> Map.of(
                "accountId", p.accountId(), "name", p.name(),
                "records", records.recordsOf(p.accountId()).stream()
                        .map(r -> Map.of("id", r.id(), "kind", r.kind() == null ? "" : r.kind(), "display", r.display()))
                        .toList())).toList());
        return c;
    }

    /** Who answers an issue right now, per kind of record, in product words. */
    private List<Map<String, String>> answeredBy(String issue) {
        List<Map<String, String>> who = new ArrayList<>();
        Set<String> covered = new HashSet<>();                              // record kinds already answered
        for (var b : config.bindings()) {                                   // highest priority first
            if (!b.intent().equals(issue)) {
                continue;
            }
            String kind = FlowValidator.conditionKind(b);
            if (covered.contains(FlowModel.ALL) || covered.contains(kind)) {
                continue;                                                   // outranked: never answers anyone
            }
            covered.add(kind);
            String forWhich = FlowModel.ALL.equals(kind) ? capitalize(validator.kindWords(kind))
                    : capitalize(validator.kindWords(kind));
            String by;
            if ("AGENT".equals(b.handlerType())) {
                by = "AI assistant";
            } else if (FlowStore.isFlowId(b.handlerId())) {
                by = "Flow \"" + store.get(b.handlerId()).map(f -> version(f, f.liveVersion()).content().name())
                        .orElse(b.handlerId()) + "\" (v" + b.treeVersion() + ")";
            } else {
                by = "Built-in flow \"" + config.tree(b.handlerId(), b.treeVersion()).map(t -> t.name()).orElse(b.handlerId()) + "\"";
            }
            who.add(Map.of("records", forWhich, "by", by));
        }
        if (who.isEmpty()) {
            who.add(Map.of("records", capitalize(validator.kindWords(FlowModel.ALL)), "by", "AI assistant (no flow yet)"));
        }
        return who;
    }

    private static String capitalize(String s) {
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    // ---------------------------------------------------------------- edits

    public synchronized Flow create(Content content, String actor) {
        Flow flow = new Flow(store.nextId(), clean(content), Status.DRAFT, 0, List.of(), clock.instant(), actor);
        store.save(flow);
        return flow;
    }

    public synchronized Flow saveDraft(String id, Content content, String actor) {
        Flow f = get(id);
        Flow saved = new Flow(f.id(), clean(content), f.status(), f.liveVersion(), f.versions(), clock.instant(), actor);
        store.save(saved);
        return saved;
    }

    public synchronized void delete(String id) {
        Flow f = get(id);
        if (f.status() == Status.LIVE) {
            throw ApiException.conflict("FLOW_LIVE", "Take the flow off before deleting it", null);
        }
        store.delete(id);
    }

    // ---------------------------------------------------------------- check, try, publish

    public List<Problem> validate(String id, Content content) {
        return validator.validate(id, clean(content), store.all());
    }

    public FlowSimulator.Result tryIt(String id, Content content, String accountId, String recordId) {
        Content c = clean(content);
        boolean known = identity.customers().stream().anyMatch(p -> p.accountId().equals(accountId));
        Optional<TargetRecord> record = known ? records.record(accountId, recordId) : Optional.empty();
        if (record.isEmpty()) {
            throw ApiException.validation("record", "Pick one of the demo customer's " + records.nounPlural());
        }
        List<Problem> errors = validate(id, c).stream().filter(p -> p.severity().equals("ERROR")).toList();
        if (!errors.isEmpty()) {
            throw ApiException.unprocessable("FLOW_HAS_PROBLEMS", "Fix the problems first", Map.of("problems", errors));
        }
        String kind = record.get().kind() == null ? "" : record.get().kind();
        if (!FlowModel.ALL.equals(c.records()) && !c.records().equals(kind)) {
            // Exactly what the router does: this record never reaches the flow.
            return new FlowSimulator.Result("Not this flow", List.of(new FlowSimulator.Line("SKIP",
                    "This flow is for " + validator.kindWords(c.records()) + " only; this " + records.noun()
                            + " keeps today's answer", null)));
        }
        return simulator.run(compiler.compile(id, 0, c), accountId, recordId);
    }

    /** Validates, compiles the next version and puts it live. 422 with the problems if there are errors. */
    public synchronized Flow publish(String id, String actor) {
        Flow f = get(id);
        List<Problem> problems = validator.validate(id, f.draft(), store.all());
        List<Problem> errors = problems.stream().filter(p -> p.severity().equals("ERROR")).toList();
        if (!errors.isEmpty()) {
            throw ApiException.unprocessable("FLOW_HAS_PROBLEMS", "This flow has problems to fix before it can go live",
                    Map.of("problems", errors));
        }
        int version = f.versions().stream().mapToInt(Version::version).max().orElse(0) + 1;
        var compiled = compiler.compile(f.id(), version, f.draft());
        List<String> gate = config.publish(compiled.tree(), compiled.bindings());
        if (!gate.isEmpty()) {
            throw ApiException.unprocessable("FLOW_HAS_PROBLEMS", "The flow did not pass the publish checks",
                    Map.of("problems", gate.stream().map(g -> new Problem("ERROR", "Flow", g)).toList()));
        }
        List<Version> versions = new ArrayList<>(f.versions());
        versions.add(new Version(version, clock.instant(), actor, f.draft()));
        Flow live = new Flow(f.id(), f.draft(), Status.LIVE, version, versions, clock.instant(), actor);
        store.save(live);
        log.info("Flow {} \"{}\" v{} published by {}", f.id(), f.draft().name(), version, actor);
        return live;
    }

    public synchronized Flow unpublish(String id, String actor) {
        Flow f = get(id);
        config.unpublish(f.id());
        Flow off = new Flow(f.id(), f.draft(), f.versions().isEmpty() ? Status.DRAFT : Status.OFF, 0, f.versions(),
                clock.instant(), actor);
        store.save(off);
        log.info("Flow {} taken off by {}", f.id(), actor);
        return off;
    }

    /** Makes an earlier published version live again (its tree version is still loaded). */
    public synchronized Flow restore(String id, int version, String actor) {
        Flow f = get(id);
        Version v = version(f, version);
        List<Problem> errors = validator.validate(id, v.content(), store.all()).stream()
                .filter(p -> p.severity().equals("ERROR")).toList();
        if (!errors.isEmpty()) {
            throw ApiException.unprocessable("FLOW_HAS_PROBLEMS", "That version no longer passes the checks",
                    Map.of("problems", errors));
        }
        var compiled = compiler.compile(f.id(), v.version(), v.content());
        List<String> gate = config.publish(compiled.tree(), compiled.bindings());
        if (!gate.isEmpty()) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "FLOW_HAS_PROBLEMS", String.join("; ", gate), null);
        }
        Flow live = new Flow(f.id(), v.content(), Status.LIVE, v.version(), f.versions(), clock.instant(), actor);
        store.save(live);
        return live;
    }

    private static Version version(Flow f, int version) {
        return f.versions().stream().filter(v -> v.version() == version).findFirst()
                .orElseThrow(() -> ApiException.notFound("Flow version"));
    }

    /** Trims text and defaults missing parts, so the form never has to send everything. */
    private static Content clean(Content c) {
        if (c == null) {
            throw ApiException.validation("body", "Send the flow");
        }
        return new Content(c.name() == null ? "" : c.name().trim(), c.description() == null ? "" : c.description().trim(),
                c.issues() == null ? List.of() : List.copyOf(c.issues()),
                c.records() == null || c.records().isBlank() ? FlowModel.ALL : c.records(),
                c.checks() == null ? List.of() : List.copyOf(c.checks()), c.otherwise());
    }
}
