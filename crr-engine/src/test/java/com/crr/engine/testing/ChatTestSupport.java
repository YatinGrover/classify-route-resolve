package com.crr.engine.testing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

import java.util.ArrayList;
import java.util.List;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Endpoint-test helpers every domain's tests share (published in the engine's test-jar): demo
 * sign-in by token, chat sessions, one turn read back as its SSE events, and admin calls.
 * Subclasses add {@code @SpringBootTest @AutoConfigureMockMvc} with the mock LLM and blank keys.
 */
public abstract class ChatTestSupport {

    @Autowired
    protected MockMvc mvc;

    protected final ObjectMapper json = new ObjectMapper();

    /** One server-sent event of a reply. */
    public record Sse(String event, JsonNode data) {
    }

    protected ResultActions getAs(String user, String url) throws Exception {
        return mvc.perform(get(url).header("Authorization", "Bearer token-" + user));
    }

    /** POST/PUT/GET as the business admin (token-admin). */
    protected ResultActions admin(String method, String url, String body) throws Exception {
        var request = switch (method) {
            case "POST" -> post(url);
            case "PUT" -> put(url);
            default -> get(url);
        };
        return mvc.perform(request.header("Authorization", "Bearer token-admin")
                .contentType(MediaType.APPLICATION_JSON).content(body == null ? "" : body));
    }

    /** A new chat session for a demo user; returns its id. */
    protected String session(String user) throws Exception {
        MvcResult result = mvc.perform(post("/v1/chat/sessions").header("Authorization", "Bearer token-" + user)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isCreated()).andReturn();
        return json.readTree(result.getResponse().getContentAsString()).get("sessionId").asText();
    }

    /** One turn: {@code body} is {"text": …}, {"chipId": …} or {"optionId": …}. */
    protected List<Sse> send(String user, String sessionId, String body) throws Exception {
        MvcResult result = mvc.perform(post("/v1/chat/sessions/" + sessionId + "/messages")
                        .header("Authorization", "Bearer token-" + user)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn();
        List<Sse> events = new ArrayList<>();
        for (String block : result.getResponse().getContentAsString().split("\n\n")) {
            String[] lines = block.split("\n", 2);
            if (lines.length == 2 && lines[0].startsWith("event: ")) {
                events.add(new Sse(lines[0].substring(7), json.readTree(lines[1].substring(6))));
            }
        }
        return events;
    }

    protected List<Sse> chip(String user, String sessionId, String chipId) throws Exception {
        return send(user, sessionId, "{\"chipId\":\"" + chipId + "\"}");
    }

    protected List<Sse> option(String user, String sessionId, String optionId) throws Exception {
        return send(user, sessionId, "{\"optionId\":\"" + optionId + "\"}");
    }

    protected List<Sse> text(String user, String sessionId, String text) throws Exception {
        return send(user, sessionId, json.writeValueAsString(java.util.Map.of("text", text)));
    }

    /** Every message text of a reply, joined by newlines. */
    protected static String texts(List<Sse> events) {
        return events.stream().filter(e -> e.event().equals("message"))
                .map(e -> e.data().get("text").asText()).reduce("", (a, b) -> a + "\n" + b);
    }

    protected static boolean hasButton(List<Sse> events, String screen) {
        return events.stream().anyMatch(e -> e.event().equals("button") && e.data().get("screen").asText().equals(screen));
    }

    protected static boolean hasEvent(List<Sse> events, String name) {
        return events.stream().anyMatch(e -> e.event().equals(name));
    }

    protected static JsonNode first(List<Sse> events, String name) {
        return events.stream().filter(e -> e.event().equals(name)).findFirst().orElseThrow().data();
    }

    protected JsonNode body(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString());
    }
}
