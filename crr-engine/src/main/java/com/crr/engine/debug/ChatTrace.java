package com.crr.engine.debug;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The per-turn trace behind the chat's debug mode: every step the backend takes for one
 * turn — the classifier call, the router rule, each tree step, each tool call, each LLM request and
 * response, the validator's verdict, and any error with its root cause.
 *
 * Steps are keyed by chat session id, not by thread: a turn hops between the request thread, an
 * RxJava IO thread and the Gemini client's threads, and every one of them knows its session id.
 * Each step is also written to the server log (logger "com.crr.engine.trace", prefixed with the
 * session id), so what the debug panel shows and what the log says are the same record.
 *
 * The last {@link #KEEP_TURNS} traces per session are kept for GET /v1/chat/sessions/{id}/trace.
 */
@Component
public class ChatTrace {

    private static final Logger log = LoggerFactory.getLogger("com.crr.engine.trace");
    private static final ObjectMapper JSON = new ObjectMapper();
    static final int KEEP_TURNS = 10;
    private static final int MAX_DETAIL_CHARS = 6000;

    /** Where in the pipeline a step happened; the UI colours by it. */
    public enum Stage { TURN, CLASSIFY, ROUTE, TREE, TOOL, LLM, VALIDATE, REPLY, ERROR }

    /**
     * One step.
     *
     * @param atMs    milliseconds since the turn started
     * @param status  ok, warn or error
     * @param ms      how long the step took, when it is a call; null otherwise
     * @param detail  the payload worth inspecting (request, response, args, result), already trimmed
     */
    public record Step(long atMs, Stage stage, String title, String status, Long ms, Object detail) {
    }

    /** One finished turn: its steps, and the window used to pick its log lines. */
    public record Turn(int number, long startedAt, long endedAt, String input, List<Step> steps) {
    }

    private static final class Live {
        final int number;
        final long startedAt = System.currentTimeMillis();
        final String input;
        final List<Step> steps = new ArrayList<>();

        Live(int number, String input) {
            this.number = number;
            this.input = input;
        }
    }

    private final Map<String, Live> live = new ConcurrentHashMap<>();
    private final Map<String, Deque<Turn>> done = new ConcurrentHashMap<>();

    /** Starts the trace of a session's next turn. */
    public void begin(String sessionId, String input) {
        int number = done.getOrDefault(sessionId, new ArrayDeque<>()).size() + 1;
        live.put(sessionId, new Live(number, input));
        log.info("[{}] TURN {} begins: {}", sessionId, number, input);
    }

    public void ok(String sessionId, Stage stage, String title, Long ms, Object detail) {
        add(sessionId, stage, title, "ok", ms, detail);
    }

    public void warn(String sessionId, Stage stage, String title, Object detail) {
        add(sessionId, stage, title, "warn", null, detail);
    }

    public void error(String sessionId, Stage stage, String title, Object detail) {
        add(sessionId, stage, title, "error", null, detail);
    }

    /** Records one step; a no-op outside a turn (e.g. tests calling tools directly). */
    public void add(String sessionId, Stage stage, String title, String status, Long ms, Object detail) {
        Live turn = sessionId == null ? null : live.get(sessionId);
        if (turn == null) {
            return;
        }
        long at = System.currentTimeMillis() - turn.startedAt;
        synchronized (turn) {
            turn.steps.add(new Step(at, stage, title, status, ms, trim(detail)));
        }
        String line = "[{}] {} {}{}";
        String timing = ms == null ? "" : " (" + ms + " ms)";
        switch (status) {
            case "error" -> log.error(line, sessionId, stage, title, timing);
            case "warn" -> log.warn(line, sessionId, stage, title, timing);
            default -> log.info(line, sessionId, stage, title, timing);
        }
    }

    /** Closes the turn and returns it; keeps the last few per session. */
    public Turn end(String sessionId) {
        Live turn = live.remove(sessionId);
        if (turn == null) {
            return null;
        }
        Turn finished;
        synchronized (turn) {
            finished = new Turn(turn.number, turn.startedAt, System.currentTimeMillis(), turn.input,
                    List.copyOf(turn.steps));
        }
        Deque<Turn> history = done.computeIfAbsent(sessionId, k -> new ArrayDeque<>());
        synchronized (history) {
            history.addLast(finished);
            while (history.size() > KEEP_TURNS) {
                history.removeFirst();
            }
        }
        log.info("[{}] TURN {} ends after {} ms, {} steps", sessionId, finished.number(),
                finished.endedAt() - finished.startedAt(), finished.steps().size());
        return finished;
    }

    /** The finished turns of a session, oldest first. */
    public List<Turn> history(String sessionId) {
        Deque<Turn> history = done.get(sessionId);
        if (history == null) {
            return List.of();
        }
        synchronized (history) {
            return List.copyOf(history);
        }
    }

    // ---------------------------------------------------------------- helpers

    /** Keeps a detail inspectable but bounded: big payloads are cut, with a note. */
    private static Object trim(Object detail) {
        if (detail == null) {
            return null;
        }
        try {
            String text = detail instanceof String s ? s : JSON.writeValueAsString(detail);
            if (text.length() <= MAX_DETAIL_CHARS) {
                return detail instanceof String ? text : JSON.readValue(text, Object.class);
            }
            return text.substring(0, MAX_DETAIL_CHARS) + " … [" + (text.length() - MAX_DETAIL_CHARS) + " more chars]";
        } catch (Exception e) {
            return String.valueOf(detail);
        }
    }

    /** A small ordered map, for building details inline. */
    public static Map<String, Object> detail(Object... pairs) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            if (pairs[i + 1] != null) {
                m.put(String.valueOf(pairs[i]), pairs[i + 1]);
            }
        }
        return m;
    }
}
