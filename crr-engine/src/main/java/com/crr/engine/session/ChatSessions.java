package com.crr.engine.session;

import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The chat sessions. ADK's InMemorySessionService keeps the model-facing transcript; this
 * store keeps everything else about a session: whose it is, the waiting tree, the paused-tree
 * stack, and the turn now being handled. The two share the session id.
 *
 * A waiting tree is dropped after 30 minutes idle. Sessions live for the app run, like every
 * other store here.
 */
@Component
public class ChatSessions {

    public static final Duration TREE_IDLE_DROP = Duration.ofMinutes(30);
    public static final int STACK_DEPTH = 2;
    public static final int HISTORY_TURNS = 4;

    private final Map<String, ChatSession> sessions = new ConcurrentHashMap<>();
    private final Clock clock;
    private int sequence = 0;

    public ChatSessions(Clock clock) {
        this.clock = clock;
    }

    public synchronized ChatSession create(String accountId, String entryIntent, String entryRecord, String entryScreen) {
        String id = String.format("CS-%04d", ++sequence);
        ChatSession session = new ChatSession(id, accountId, clock.instant(), entryIntent, entryRecord, entryScreen);
        sessions.put(id, session);
        return session;
    }

    /** The session, only if it belongs to this account (404 otherwise, as everywhere else). */
    public Optional<ChatSession> find(String accountId, String sessionId) {
        return Optional.ofNullable(sessionId == null ? null : sessions.get(sessionId))
                .filter(s -> s.accountId.equals(accountId));
    }

    public ChatSession get(String sessionId) {
        return sessions.get(sessionId);
    }

    /** What the user sent this turn: free text, an issue chip, or a step option. */
    public record Turn(Kind kind, String value, String label) {
        public enum Kind { TEXT, CHIP, OPTION }
    }

    /** One running tree: which version, for which record, and where it is waiting. */
    public static final class TreeRun {
        public final String treeId;
        public final int version;
        public final String recordId;               // null for account-level trees
        public String waitingStepId;
        public int misses;                          // typed answers that mapped to none, in a row
        public final Map<String, Map<String, Object>> results = new LinkedHashMap<>();   // check step id → tool result
        public final Map<String, Map<String, String>> answers = new LinkedHashMap<>();   // save_as → {id, label}
        public final List<String> findings = new ArrayList<>();                          // for a handoff

        public TreeRun(String treeId, int version, String recordId) {
            this.treeId = treeId;
            this.version = version;
            this.recordId = recordId;
        }
    }

    /** One chat session's working state. Turns are handled one at a time (ChatService synchronizes). */
    public static final class ChatSession {
        public final String id;
        public final String accountId;
        public final Instant createdAt;
        public final String entryIntent;
        public final String entryRecord;
        public final String entryScreen;
        public Instant lastActivity;
        public final List<Map<String, String>> history = new ArrayList<>();   // last 4 turns, {role, text}

        public TreeRun activeTree;
        public final Deque<TreeRun> stack = new ArrayDeque<>();
        public String pendingRecordIntent;          // set while "Which order?" is on screen
        public Map<String, String> refToRecord = Map.of();   // o1 → record id, rebuilt per classified turn

        public Turn turn;                           // the turn being handled right now
        public final List<Map<String, Object>> turnToolResults = new ArrayList<>();   // for the reply validator
        public int turnToolCalls;                   // the 20-call cap
        public String agentRoute;                   // the LLM agent this turn was routed to, if any
        public String agentRecord;                  // and the record it was routed with
        public boolean resolved;                    // a resolve step was answered yes
        public boolean handedOff;

        ChatSession(String id, String accountId, Instant createdAt, String entryIntent, String entryRecord, String entryScreen) {
            this.id = id;
            this.accountId = accountId;
            this.createdAt = createdAt;
            this.lastActivity = createdAt;
            this.entryIntent = entryIntent;
            this.entryRecord = entryRecord;
            this.entryScreen = entryScreen;
        }

        /** Starts a turn: drops a tree idle past 30 minutes, resets the per-turn budgets. */
        public void beginTurn(Turn turn, Instant now) {
            if (activeTree != null && lastActivity.plus(TREE_IDLE_DROP).isBefore(now)) {
                activeTree = null;
                stack.clear();
            }
            this.turn = turn;
            this.lastActivity = now;
            this.turnToolResults.clear();
            this.turnToolCalls = 0;
            this.agentRoute = null;
            this.agentRecord = null;
        }

        public void remember(String role, String text) {
            history.add(Map.of("role", role, "text", text));
            while (history.size() > HISTORY_TURNS) {
                history.remove(0);
            }
        }

        /** Pauses the waiting tree for an interruption (stack depth 2). */
        public void pushTree() {
            if (activeTree != null) {
                if (stack.size() >= STACK_DEPTH) {
                    stack.removeLast();
                }
                stack.push(activeTree);
                activeTree = null;
            }
        }
    }
}
