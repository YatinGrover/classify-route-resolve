package com.crr.engine.web;

import com.crr.engine.api.ApiException;
import com.crr.engine.auth.AuthInterceptor;
import com.crr.engine.session.ChatSessions.ChatSession;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * The Chat API: issue chips, sessions, and the message endpoint streaming the reply as server-sent
 * events (message, chips, button, handoff, notice, debug, done). The account always comes from the
 * bearer token through AuthInterceptor.
 */
@RestController
@RequestMapping("/v1/chat")
public class ChatController {

    /**
     * What POST /sessions takes: the entry point's context, all optional — the intent and record of
     * the screen the chat was opened from (e.g. an "Explain this invoice" button).
     */
    public record CreateSession(String intent, String record, String screen) {
    }

    /** What POST /messages takes: exactly one of text, chipId, optionId; debug asks for the trace event. */
    public record SendMessage(String text, String chipId, String optionId, Boolean debug) {
    }

    private final ChatService chat;
    private final ObjectMapper json;

    public ChatController(ChatService chat, ObjectMapper json) {
        this.chat = chat;
        this.json = json;
    }

    /** GET /v1/chat/issues — the published issue chips, and whether the Debug toggle may be shown. */
    @GetMapping("/issues")
    public Map<String, Object> issues() {
        return Map.of("issues", chat.issues(), "debugAvailable", chat.debugEnabled());
    }

    /**
     * GET /v1/chat/diagnostics?generate= — are the classifier and LLM keys working? Free by default;
     * {@code generate=true} spends one real LLM request. 404 when debug mode is off.
     */
    @GetMapping("/diagnostics")
    public Map<String, Object> diagnostics(@RequestParam(defaultValue = "false") boolean generate) {
        requireDebug();
        return chat.diagnostics(generate);
    }

    /** GET /v1/chat/sessions/{id}/trace — the last turns' traces and log lines (debug mode only). */
    @GetMapping("/sessions/{sessionId}/trace")
    public Map<String, Object> trace(@RequestAttribute(AuthInterceptor.ACCOUNT_ID) String me,
                                     @PathVariable String sessionId) {
        requireDebug();
        return Map.of("turns", chat.traces(chat.require(me, sessionId)));
    }

    private void requireDebug() {
        if (!chat.debugEnabled()) {
            throw ApiException.notFound("Debug mode");
        }
    }

    /** POST /v1/chat/sessions — a new session, remembering where the chat was opened from. */
    @PostMapping("/sessions")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, String> create(@RequestAttribute(AuthInterceptor.ACCOUNT_ID) String me,
                                      @RequestBody(required = false) CreateSession request) {
        CreateSession r = request == null ? new CreateSession(null, null, null) : request;
        ChatSession session = chat.create(me, r.intent(), r.record(), r.screen());
        return Map.of("sessionId", session.id);
    }

    /**
     * POST /v1/chat/sessions/{id}/messages — one turn in, a stream of events out. A tree reply
     * arrives as one burst, an agent reply when the model is done. 404 for another account's session.
     */
    @PostMapping(value = "/sessions/{sessionId}/messages", produces = "text/event-stream")
    public void send(@RequestAttribute(AuthInterceptor.ACCOUNT_ID) String me,
                     @PathVariable String sessionId,
                     @RequestBody(required = false) SendMessage request,
                     HttpServletResponse response) throws IOException {
        ChatSession session = chat.require(me, sessionId);
        SendMessage r = request == null ? new SendMessage(null, null, null, false) : request;
        response.setContentType("text/event-stream");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("Cache-Control", "no-cache");
        PrintWriter out = response.getWriter();
        chat.send(session, r.text(), r.chipId(), r.optionId(), Boolean.TRUE.equals(r.debug()), (name, data) -> {
            try {
                out.write("event: " + name + "\ndata: " + json.writeValueAsString(data) + "\n\n");
                out.flush();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }
}
