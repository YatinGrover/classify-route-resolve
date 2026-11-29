package com.crr.engine.agent;

import com.crr.engine.ChatEvents;
import com.crr.engine.admin.ChatAnalytics;
import com.crr.engine.admin.Handoffs;
import com.crr.engine.classify.IntentClassifier;
import com.crr.engine.classify.IntentClassifier.ChatState;
import com.crr.engine.classify.IntentClassifier.Classification;
import com.crr.engine.classify.IntentClassifier.ClassifierUnavailableException;
import com.crr.engine.classify.IntentClassifier.RecordInfo;
import com.crr.engine.config.ChatConfig;
import com.crr.engine.config.Messages;
import com.crr.engine.debug.ChatTrace;
import com.crr.engine.debug.RootCause;
import com.crr.engine.route.Router;
import com.crr.engine.route.Router.Outcome;
import com.crr.engine.session.ChatSessions;
import com.crr.engine.session.ChatSessions.ChatSession;
import com.crr.engine.session.ChatSessions.TreeRun;
import com.crr.engine.session.ChatSessions.Turn;
import com.crr.engine.spi.RecordDirectory;
import com.crr.engine.spi.TargetRecord;
import com.crr.engine.spi.TemplatedAnswers;
import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.InvocationContext;
import com.google.adk.events.Event;
import io.reactivex.rxjava3.core.Flowable;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The root agent: no LLM. For typed text it builds the classifier state, classifies once, and lets
 * the router decide; chips and option taps skip classification. It then answers in envelopes
 * itself (clarify, which-record, redirect, handoff) or hands the turn to exactly one sub-agent:
 * the tree runner or an LLM specialist.
 *
 * Records reach the classifier as short refs (o1, o2…) with a few cached facts; the reads behind
 * them are cached for 60 seconds per account.
 */
public class OrchestratorAgent extends BaseAgent {

    /** Rule 5 chips carry "rec:&lt;id&gt;" so the next turn knows which record was picked. */
    public static final String RECORD_PICK = "rec:";

    private final ChatSessions sessions;
    private final ChatConfig config;
    private final IntentClassifier classifier;
    private final Router router;
    private final TreeRunnerAgent treeRunner;
    private final Map<String, BaseAgent> llmAgents;
    private final Handoffs handoffs;
    private final ChatAnalytics analytics;
    private final Clock clock;
    private final RecordDirectory records;
    private final ChatTrace trace;
    private final TemplatedAnswers templates;
    private final Messages messages;
    private final Map<String, CachedRecords> recordCache = new ConcurrentHashMap<>();

    public OrchestratorAgent(ChatSessions sessions, ChatConfig config, IntentClassifier classifier,
                             Router router, TreeRunnerAgent treeRunner, Map<String, BaseAgent> llmAgents,
                             Handoffs handoffs, ChatAnalytics analytics, Clock clock, RecordDirectory records,
                             ChatTrace trace, TemplatedAnswers templates, Messages messages) {
        super(ChatEvents.ORCHESTRATOR, "Classifies each turn and routes it in code; never answers from a model.",
                buildSubAgents(treeRunner, llmAgents), null, null);
        this.sessions = sessions;
        this.config = config;
        this.classifier = classifier;
        this.router = router;
        this.treeRunner = treeRunner;
        this.llmAgents = llmAgents;
        this.handoffs = handoffs;
        this.analytics = analytics;
        this.clock = clock;
        this.records = records;
        this.trace = trace;
        this.templates = templates;
        this.messages = messages;
    }

    private static List<BaseAgent> buildSubAgents(TreeRunnerAgent treeRunner, Map<String, BaseAgent> llmAgents) {
        List<BaseAgent> subAgents = new ArrayList<>();
        subAgents.add(treeRunner);
        subAgents.addAll(llmAgents.values());
        return subAgents;
    }

    @Override
    protected Flowable<Event> runAsyncImpl(InvocationContext ctx) {
        return Flowable.defer(() -> {
            ChatSession session = sessions.get(ctx.session().id());
            Turn turn = session.turn;
            try {
                return handle(ctx, session, turn);
            } catch (ClassifierUnavailableException e) {
                // Classifier down (after its one retry) → the issue chips; chips and trees need no model.
                trace.error(session.id, ChatTrace.Stage.CLASSIFY, "Classifier unavailable → issue chips fallback",
                        RootCause.of(e));
                analytics.turn("unclassified", "chips_fallback");
                return Flowable.fromIterable(envelopes(ctx, List.of(
                        ChatEvents.message(messages.chipsFallback),
                        issueChips())));
            }
        });
    }

    @Override
    protected Flowable<Event> runLiveImpl(InvocationContext ctx) {
        return runAsyncImpl(ctx);
    }

    // ---------------------------------------------------------------- one turn

    private Flowable<Event> handle(InvocationContext ctx, ChatSession session, Turn turn) {
        // A tapped option while a tree waits never needs classification.
        if (turn.kind() == Turn.Kind.OPTION && session.activeTree != null) {
            trace.ok(session.id, ChatTrace.Stage.ROUTE, "Option tap → resume tree " + session.activeTree.treeId
                    + " at step " + session.activeTree.waitingStepId + " (no classification)", null,
                    ChatTrace.detail("optionId", turn.value()));
            return treeRunner.runAsync(ctx);
        }
        // "Which order?" answered: route the remembered intent with the picked record.
        if (turn.kind() == Turn.Kind.OPTION && turn.value().startsWith(RECORD_PICK) && session.pendingRecordIntent != null) {
            String intent = session.pendingRecordIntent;
            String recordId = turn.value().substring(RECORD_PICK.length());
            session.pendingRecordIntent = null;
            trace.ok(session.id, ChatTrace.Stage.ROUTE, records.noun() + " picked for " + intent
                    + " → rules 6–7 (binding lookup)", null, ChatTrace.detail("record", label(session.accountId, recordId)));
            return dispatch(ctx, session, router.bind(session, intent, recordId), intent);
        }
        // An option tap with nothing waiting (stale chips): fall through as text.

        Classification classification;
        boolean fromChip = turn.kind() == Turn.Kind.CHIP;
        if (fromChip) {
            classification = Classification.certain(turn.value(), null);
            trace.ok(session.id, ChatTrace.Stage.CLASSIFY, "Chip tap → intent " + turn.value()
                    + " (no classifier call; router starts at rule 5)", null, null);
        } else {
            ChatState state = classifierState(session);
            classification = classifier.classify(state, config.intentCriteria());
            var x = classification.exchange();
            trace.ok(session.id, ChatTrace.Stage.CLASSIFY, String.format(
                            "Classifier → %s (confidence %.2f, gap %.2f, target %s, escalate %.2f)%s",
                            classification.intent(), classification.confidence(), classification.gap(),
                            classification.targetRef(), classification.escalate(),
                            x != null && x.attempts() > 1 ? " after a retry" : ""),
                    x == null ? null : x.millis(),
                    x == null ? null : ChatTrace.detail("request", x.request(), "response", x.response(),
                            "refs", session.refToRecord.keySet()));
        }
        String recordId = classification.targetRef() == null ? null : session.refToRecord.get(classification.targetRef());
        if (recordId == null && session.entryRecord != null) {
            recordId = session.entryRecord;                         // the screen the chat was opened from
        }
        Classification resolved = classification.withTarget(recordId);
        return dispatch(ctx, session, router.route(session, resolved, fromChip), resolved.intent());
    }

    /** Turns a router outcome into envelopes or a delegation. */
    private Flowable<Event> dispatch(InvocationContext ctx, ChatSession session, Outcome outcome, String intent) {
        analytics.turn(intent, outcome.getClass().getSimpleName());
        trace.ok(session.id, ChatTrace.Stage.ROUTE, "Router → " + describe(session, outcome), null, null);
        return switch (outcome) {
            case Outcome.Handoff h -> {
                String ticket = handoffs.create(session, h.urgent(), "Router: " + h.reason(), List.of());
                yield Flowable.fromIterable(envelopes(ctx, List.of(ChatEvents.handoff(ticket,
                        Messages.fill(h.urgent() ? messages.handoffUrgent : messages.handoff, "ticket", ticket)))));
            }
            case Outcome.ResumeTree r -> treeRunner.runAsync(ctx);
            case Outcome.Clarify c -> {
                if (session.turn.kind() == Turn.Kind.TEXT) {
                    analytics.unmatched(session.accountId, session.turn.value());
                }
                yield Flowable.fromIterable(envelopes(ctx, List.of(
                        ChatEvents.message(messages.clarify),
                        ChatEvents.chips(c.intents().stream()
                                .map(key -> ChatEvents.chip(key, chipLabel(key)))
                                .toList()))));
            }
            case Outcome.AskRecord a -> {
                session.pendingRecordIntent = a.intent();
                yield Flowable.fromIterable(envelopes(ctx, List.of(
                        ChatEvents.message(Messages.fill(messages.askRecord, "noun", records.noun())),
                        ChatEvents.chips(a.records().stream()
                                .map(r -> ChatEvents.chip(RECORD_PICK + r.id(), r.display()))
                                .toList()))));
            }
            case Outcome.RunTree t -> {
                session.pushTree();                                   // an interruption pauses the waiting tree
                session.activeTree = new TreeRun(t.tree().id(), t.tree().version(), t.recordId());
                yield treeRunner.runAsync(ctx);
            }
            case Outcome.RunAgent a -> {
                BaseAgent agent = llmAgents.get(a.agent());
                session.agentRoute = a.agent();                       // for the templated fallback, if the LLM fails
                session.agentRecord = a.recordId();
                if (agent == null) {
                    var fallback = templates.answer(session.accountId, a.agent(), a.recordId());
                    trace.add(session.id, ChatTrace.Stage.REPLY, fallback.isPresent()
                                    ? "No LLM agent built (no key) → templated answer for " + a.agent()
                                    : "No LLM agent built (no key) and no template for " + a.agent() + " → issue chips",
                            fallback.isPresent() ? "ok" : "warn", null, null);
                    if (fallback.isPresent()) {
                        yield Flowable.fromIterable(envelopes(ctx, List.of(
                                ChatEvents.message(fallback.get().text()),
                                ChatEvents.button(fallback.get().buttonLabel(), fallback.get().screen(), Map.of()))));
                    }
                    yield Flowable.fromIterable(envelopes(ctx, List.of(
                            ChatEvents.message(messages.agentUnavailable),
                            issueChips())));
                }
                session.pushTree();
                yield agent.runAsync(ctx);
            }
            case Outcome.Redirect r -> {
                if (session.turn.kind() == Turn.Kind.TEXT) {
                    analytics.unmatched(session.accountId, session.turn.value());
                }
                yield Flowable.fromIterable(envelopes(ctx, List.of(
                        ChatEvents.message(messages.redirect),
                        issueChips())));
            }
        };
    }

    /** The router outcome in words: which rule fired and where the turn goes. */
    private String describe(ChatSession session, Outcome outcome) {
        return switch (outcome) {
            case Outcome.Handoff h -> "rule 1: human handoff (" + h.reason() + (h.urgent() ? ", urgent" : "") + ")";
            case Outcome.ResumeTree r -> "rule 2: continue_flow resumes the waiting tree";
            case Outcome.Clarify c -> "rule 3/4: unsure, clarify between " + c.intents();
            case Outcome.AskRecord a -> "rule 5: " + a.intent() + " needs a " + records.noun() + ", asking which of "
                    + a.records().size();
            case Outcome.RunTree t -> "rule 6: binding " + t.binding().intent() + " → tree " + t.tree().id()
                    + " v" + t.tree().version() + (t.recordId() == null ? "" : " for " + label(session.accountId, t.recordId()));
            case Outcome.RunAgent a -> "rule 6/7: agent " + a.agent()
                    + (a.recordId() == null ? "" : " for " + label(session.accountId, a.recordId()));
            case Outcome.Redirect r -> "rule 7: out_of_scope → templated redirect";
        };
    }

    private String label(String accountId, String recordId) {
        return records.record(accountId, recordId).map(TargetRecord::label).orElse(records.noun());
    }

    // ---------------------------------------------------------------- classifier state

    private ChatState classifierState(ChatSession session) {
        CachedRecords cached = cached(session.accountId);
        Map<String, String> refs = new LinkedHashMap<>();
        List<RecordInfo> infos = new ArrayList<>();
        int i = 1;
        for (TargetRecord r : cached.records()) {
            String ref = records.refPrefix() + i++;
            refs.put(ref, r.id());
            infos.add(new RecordInfo(ref, r.label(), r.kind(), r.status(), r.description(),
                    cached.facts().getOrDefault(r.id(), Map.of())));
        }
        session.refToRecord = refs;

        Map<String, Object> activeFlow = null;
        if (session.activeTree != null && session.activeTree.waitingStepId != null) {
            TreeRun run = session.activeTree;
            var step = config.tree(run.treeId, run.version).orElseThrow().step(run.waitingStepId);
            activeFlow = Map.of("tree", run.treeId, "step", run.waitingStepId,
                    "question", step.text() == null ? "Did this help?" : step.text(),
                    "options", step.options() == null ? List.of("yes", "no")
                            : step.options().stream().map(o -> o.label()).toList());
        }
        return new ChatState(session.turn.value(), List.copyOf(session.history), activeFlow,
                Map.of("screen", session.entryScreen == null ? "chat" : session.entryScreen,
                        "target_ref", refs.entrySet().stream()
                                .filter(e -> e.getValue().equals(session.entryRecord))
                                .map(Map.Entry::getKey).findFirst().orElse("")),
                infos);
    }

    /** Records and their classifier facts, cached for 60 seconds per account. */
    private CachedRecords cached(String accountId) {
        CachedRecords cached = recordCache.get(accountId);
        long now = clock.millis();
        if (cached != null && now - cached.at() < 60_000) {
            return cached;
        }
        List<TargetRecord> list = records.recordsOf(accountId);
        Map<String, Map<String, Object>> facts = new LinkedHashMap<>();
        list.forEach(r -> facts.put(r.id(), records.classifierFacts(accountId, r)));
        CachedRecords fresh = new CachedRecords(now, list, facts);
        recordCache.put(accountId, fresh);
        return fresh;
    }

    // ---------------------------------------------------------------- shared envelopes

    private Map<String, Object> issueChips() {
        return ChatEvents.chips(config.intents().values().stream()
                .filter(intent -> intent.chipLabel() != null)
                .map(intent -> ChatEvents.chip(intent.key(), intent.chipLabel()))
                .toList());
    }

    private String chipLabel(String intentKey) {
        var intent = config.intents().get(intentKey);
        return intent != null && intent.chipLabel() != null ? intent.chipLabel() : intentKey;
    }

    private List<Event> envelopes(InvocationContext ctx, List<Map<String, Object>> list) {
        return list.stream().map(e -> ChatEvents.event(ChatEvents.ORCHESTRATOR, ctx.invocationId(), e)).toList();
    }

    private record CachedRecords(long at, List<TargetRecord> records, Map<String, Map<String, Object>> facts) {
    }
}
