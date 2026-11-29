package com.crr.engine.web;

import com.crr.engine.ChatEvents;
import com.crr.engine.admin.ChatAnalytics;
import com.crr.engine.agent.ChatAgents;
import com.crr.engine.api.ApiException;
import com.crr.engine.config.ChatConfig;
import com.crr.engine.config.ChatConfigModel.AgentDef;
import com.crr.engine.config.Messages;
import com.crr.engine.debug.ChatTrace;
import com.crr.engine.debug.ChatTrace.Stage;
import com.crr.engine.debug.Diagnostics;
import com.crr.engine.debug.LogTail;
import com.crr.engine.debug.RootCause;
import com.crr.engine.guard.RecordReveal;
import com.crr.engine.guard.ReplyValidator;
import com.crr.engine.session.ChatSessions;
import com.crr.engine.session.ChatSessions.ChatSession;
import com.crr.engine.session.ChatSessions.Turn;
import com.crr.engine.spi.TemplatedAnswers;
import com.google.adk.agents.RunConfig;
import com.google.adk.events.Event;
import com.google.adk.runner.Runner;
import com.google.genai.types.Content;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.schedulers.Schedulers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

/**
 * Drives one chat turn: hands the user's text, chip or option to the ADK runner, turns the event
 * stream into the reply protocol (message / chips / button / handoff / notice / done), and applies
 * the guardrails that sit outside the agents — the reply validator over LLM text, the templated
 * fallback when an agent fails, the record reveal, and the "back to the paused flow" chip.
 */
@Service
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);
    private static final String RESUME = "__resume__";

    /** One streamed reply event, already named for the SSE wire. */
    public record ChatEvent(String name, Map<String, Object> data) {
    }

    private final ChatSessions sessions;
    private final Runner runner;
    private final ChatConfig config;
    private final ReplyValidator validator;
    private final ChatAnalytics analytics;
    private final Clock clock;
    private final ChatTrace trace;
    private final TemplatedAnswers templates;
    private final LogTail logTail;
    private final Diagnostics diagnostics;
    private final RecordReveal reveal;
    private final Messages messages;
    private final boolean debugEnabled;
    private final int maxLlmCalls;
    private final int turnTimeoutSeconds;

    public ChatService(ChatSessions sessions, Runner runner, ChatConfig config,
                       ReplyValidator validator, ChatAnalytics analytics, Clock clock,
                       ChatTrace trace, TemplatedAnswers templates, LogTail logTail, Diagnostics diagnostics,
                       RecordReveal reveal, Messages messages,
                       @Value("${crr.debug.enabled:false}") boolean debugEnabled,
                       @Value("${crr.llm.max-calls-per-turn:4}") int maxLlmCalls,
                       @Value("${crr.llm.turn-timeout-seconds:20}") int turnTimeoutSeconds) {
        this.sessions = sessions;
        this.runner = runner;
        this.config = config;
        this.validator = validator;
        this.analytics = analytics;
        this.clock = clock;
        this.trace = trace;
        this.templates = templates;
        this.logTail = logTail;
        this.diagnostics = diagnostics;
        this.reveal = reveal;
        this.messages = messages;
        this.debugEnabled = debugEnabled;
        this.maxLlmCalls = maxLlmCalls;
        this.turnTimeoutSeconds = turnTimeoutSeconds;
    }

    /** Whether the UI may offer the Debug toggle (crr.debug.enabled). */
    public boolean debugEnabled() {
        return debugEnabled;
    }

    /** The kept traces of a session, for GET /v1/chat/sessions/{id}/trace. */
    public List<Map<String, Object>> traces(ChatSession session) {
        return trace.history(session.id).stream().map(t -> debugPayload(session.id, t)).toList();
    }

    public Map<String, Object> diagnostics(boolean generate) {
        return diagnostics.check(generate);
    }

    // ---------------------------------------------------------------- sessions

    /** POST /v1/chat/sessions: one chat session plus its ADK twin (same id). */
    public ChatSession create(String accountId, String intent, String recordId, String screen) {
        ChatSession session = sessions.create(accountId, intent, recordId, screen);
        runner.sessionService().createSession(ChatAgents.APP_NAME, accountId, Map.of(), session.id).blockingGet();
        return session;
    }

    public ChatSession require(String accountId, String sessionId) {
        return sessions.find(accountId, sessionId)
                .orElseThrow(() -> ApiException.notFound("Chat session"));
    }

    /** The issue chips (GET /v1/chat/issues): the published intents that carry a chip label. */
    public List<Map<String, String>> issues() {
        return config.intents().values().stream()
                .filter(i -> i.chipLabel() != null)
                .map(i -> Map.of("chipId", i.key(), "label", i.chipLabel(), "intent", i.key()))
                .toList();
    }

    // ---------------------------------------------------------------- one turn

    /**
     * Runs one turn and feeds each reply event to {@code emit}. Turns of one session run one at a
     * time; a failure anywhere becomes a named root cause plus a templated answer or the issue
     * chips, never a broken stream. With {@code debug} (and crr.debug.enabled), a final "debug"
     * event carries the turn's trace and its server log lines.
     */
    public void send(ChatSession session, String text, String chipId, String optionId, boolean debug,
                     BiConsumer<String, Map<String, Object>> emit) {
        synchronized (session) {
            Turn turn = turn(text, chipId, optionId);
            session.beginTurn(turn, clock.instant());
            session.remember("user", turn.label() != null ? turn.label() : turn.value());
            trace.begin(session.id, turn.kind() + ": " + (turn.label() != null ? turn.label() : turn.value()));
            List<ChatEvent> reply;
            try {
                reply = resumeTap(session, turn) ? reAskWaitingStep(session) : runTurn(session, turn);
            } catch (Exception e) {
                reply = failed(session, e);
            }
            reply = withResumeChip(session, reply);
            for (ChatEvent event : reply) {
                Map<String, Object> data = event.data();
                if (event.name().equals("message")) {
                    // History (sent to the LLM next turn) keeps the masked label; the user sees the record in full.
                    String said = String.valueOf(data.get("text"));
                    session.remember("assistant", said);
                    data = new LinkedHashMap<>(data);
                    data.put("text", reveal.reveal(session.accountId, said));
                }
                trace.ok(session.id, Stage.REPLY, "→ " + event.name()
                        + (event.name().equals("message") ? ": " + preview(event.data().get("text")) : ""), null, null);
                emit.accept(event.name(), data);
            }
            ChatTrace.Turn finished = trace.end(session.id);
            if (debug && debugEnabled && finished != null) {
                emit.accept("debug", debugPayload(session.id, finished));
            }
            emit.accept("done", Map.of());
        }
    }

    /** A failed turn: the named root cause, then the route's templated answer or the issue chips. */
    private List<ChatEvent> failed(ChatSession session, Exception e) {
        RootCause cause = RootCause.of(e);
        log.error("[{}] Chat turn failed: {}", session.id, cause.summary(), e);
        trace.error(session.id, Stage.ERROR, cause.code() + ": " + cause.summary(), cause);
        if (!cause.code().equals("CLASSIFIER_DOWN")) {
            diagnostics.recordGeminiFailure(cause);
        }
        analytics.turn("error", cause.code());
        var fallback = session.agentRoute == null ? java.util.Optional.<TemplatedAnswers.Answer>empty()
                : templates.answer(session.accountId, session.agentRoute, session.agentRecord);
        if (fallback.isPresent()) {
            trace.ok(session.id, Stage.REPLY, "Templated fallback for " + session.agentRoute, null,
                    ChatTrace.detail("text", fallback.get().text()));
            return List.of(
                    new ChatEvent("message", Map.of("text", fallback.get().text())),
                    new ChatEvent("button", Map.of("label", fallback.get().buttonLabel(),
                            "screen", fallback.get().screen(), "params", Map.of())),
                    new ChatEvent("notice", Map.of("text", Messages.fill(messages.templatedNotice, "code", cause.code()))));
        }
        if (session.agentRoute != null) {
            trace.warn(session.id, Stage.REPLY, "No templated fallback for " + session.agentRoute + " → issue chips", null);
        }
        return List.of(
                new ChatEvent("message", Map.of("text", cause.userMessage())),
                new ChatEvent("chips", Map.of("chips", issueChips())));
    }

    /** The debug event: this turn's steps plus the server log lines it produced. */
    public Map<String, Object> debugPayload(String sessionId, ChatTrace.Turn turn) {
        return Map.of(
                "turn", turn.number(),
                "input", turn.input(),
                "totalMs", turn.endedAt() - turn.startedAt(),
                "steps", turn.steps(),
                "logs", logTail.between(turn.startedAt() - 5, turn.endedAt() + 5, sessionId));
    }

    private static String preview(Object text) {
        String s = String.valueOf(text);
        return s.length() > 90 ? s.substring(0, 90) + "…" : s;
    }

    private List<Map<String, String>> issueChips() {
        return config.intents().values().stream()
                .filter(i -> i.chipLabel() != null)
                .map(i -> Map.of("id", i.key(), "label", i.chipLabel()))
                .toList();
    }

    private Turn turn(String text, String chipId, String optionId) {
        if (chipId != null && !chipId.isBlank()) {
            var intent = config.intents().get(chipId);
            if (intent == null) {
                throw ApiException.validation("chipId", "Unknown issue chip");
            }
            return new Turn(Turn.Kind.CHIP, chipId, intent.chipLabel() == null ? chipId : intent.chipLabel());
        }
        if (optionId != null && !optionId.isBlank()) {
            return new Turn(Turn.Kind.OPTION, optionId, null);
        }
        if (text == null || text.isBlank() || text.length() > 1000) {
            throw ApiException.validation("text", "Send text (at most 1000 characters), a chipId or an optionId");
        }
        return new Turn(Turn.Kind.TEXT, text.strip(), null);
    }

    /** Runs the ADK runner and maps its events onto the reply protocol. */
    private List<ChatEvent> runTurn(ChatSession session, Turn turn) {
        Content content = Content.builder().role("user")
                .parts(List.of(Part.fromText(turn.label() != null ? turn.label() : turn.value()))).build();
        // Streaming stays off here: the agents' model (StreamMergingGemini) streams from Gemini
        // itself and hands ADK one merged response, which keeps ADK's tool loop intact.
        // maxLlmCalls caps one turn's model requests; the turn runs on an IO thread so the
        // timeout below can always fire (the Gemini client blocks its calling thread).
        RunConfig runConfig = RunConfig.builder()
                .streamingMode(RunConfig.StreamingMode.NONE)
                .maxLlmCalls(maxLlmCalls)
                .build();
        Iterable<Event> events = runner
                .runAsync(session.accountId, session.id, content, runConfig)
                .subscribeOn(Schedulers.io())
                .timeout(turnTimeoutSeconds, TimeUnit.SECONDS)
                .blockingIterable();

        List<ChatEvent> reply = new ArrayList<>();
        StringBuilder partials = new StringBuilder();      // streamed chunks of the model's text
        List<String> finals = new ArrayList<>();           // complete (non-partial) text events
        String llmAuthor = null;
        for (Event event : events) {
            Map<String, Object> envelope = ChatEvents.unwrap(event);
            if (envelope != null) {
                String kind = String.valueOf(envelope.get("kind"));
                Map<String, Object> data = new LinkedHashMap<>(envelope);
                data.remove("kind");
                reply.add(new ChatEvent(kind, data));
                continue;
            }
            if (event.errorMessage().isPresent()) {
                throw new IllegalStateException("Model error: " + event.errorMessage().get());
            }
            String text = ChatEvents.text(event);
            if (text == null) {
                continue;
            }
            llmAuthor = event.author();
            if (event.partial().orElse(false)) {
                partials.append(text);
            } else {
                finals.add(text);
                partials.setLength(0);
            }
        }
        if (llmAuthor != null) {
            String text = finals.isEmpty() ? partials.toString() : String.join("\n", finals);
            reply.addAll(llmReply(session, llmAuthor, text.strip()));
        } else if (reply.isEmpty()) {
            throw new IllegalStateException("The agent finished without writing a reply");
        }
        return reply;
    }

    /** The validator gate, plus the agent's deterministic next-step button (agents.json). */
    private List<ChatEvent> llmReply(ChatSession session, String author, String text) {
        List<ChatEvent> reply = new ArrayList<>();
        List<String> unbacked = validator.unbacked(text, session.turnToolResults);
        if (unbacked.isEmpty()) {
            trace.ok(session.id, Stage.VALIDATE, "Reply validator: every figure is backed by a tool result", null,
                    ChatTrace.detail("toolResults", session.turnToolResults.size()));
            reply.add(new ChatEvent("message", Map.of("text", text, "ai", true)));
        } else {
            trace.warn(session.id, Stage.VALIDATE, "Reply validator rejected the reply: " + unbacked.size()
                    + " figure(s) not in any tool result", ChatTrace.detail("unbacked", unbacked, "reply", text));
            analytics.validatorRejected();
            reply.add(new ChatEvent("message", Map.of("text", messages.validatorRejected)));
        }
        AgentDef agent = config.agents().get(author);
        if (agent != null && agent.button() != null) {
            reply.add(new ChatEvent("button", Map.of("label", agent.button().label(), "screen", agent.button().screen(),
                    "params", agent.button().params() == null ? Map.of() : agent.button().params())));
        }
        return reply;
    }

    // ---------------------------------------------------------------- paused trees

    private static boolean resumeTap(ChatSession session, Turn turn) {
        return turn.kind() == Turn.Kind.OPTION && RESUME.equals(turn.value()) && !session.stack.isEmpty();
    }

    /** Pops the paused tree and asks its waiting question again. */
    private List<ChatEvent> reAskWaitingStep(ChatSession session) {
        session.activeTree = session.stack.pop();
        var run = session.activeTree;
        var step = config.tree(run.treeId, run.version).orElseThrow().step(run.waitingStepId);
        List<ChatEvent> reply = new ArrayList<>();
        if (step == null) {
            session.activeTree = null;
            reply.add(new ChatEvent("message", Map.of("text", "That flow has finished — anything else?")));
            return reply;
        }
        boolean resolve = step.type().equals("resolve");
        reply.add(new ChatEvent("message", Map.of("text", resolve ? messages.backToIt : step.text())));
        reply.add(new ChatEvent("chips", Map.of("chips", resolve
                ? List.of(Map.of("id", "__yes", "label", "Yes, sorted"), Map.of("id", "__no", "label", "No, I still need help"))
                : step.options().stream().map(o -> Map.of("id", o.id(), "label", o.label())).toList())));
        return reply;
    }

    /** While a tree sits paused, every reply ends with a chip back to it. */
    private List<ChatEvent> withResumeChip(ChatSession session, List<ChatEvent> reply) {
        if (session.stack.isEmpty() || session.activeTree != null) {
            return reply;
        }
        String name = session.stack.peek() == null ? "" : config.tree(session.stack.peek().treeId, session.stack.peek().version)
                .map(t -> t.name()).orElse("the earlier issue");
        List<ChatEvent> extended = new ArrayList<>(reply);
        extended.add(new ChatEvent("chips", Map.of("chips",
                List.of(Map.of("id", RESUME, "label", "Back to: " + name)))));
        return extended;
    }
}
