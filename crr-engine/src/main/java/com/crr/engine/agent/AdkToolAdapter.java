package com.crr.engine.agent;

import com.crr.engine.debug.ChatTrace;
import com.crr.engine.session.ChatSessions;
import com.crr.engine.session.ChatSessions.ChatSession;
import com.crr.engine.tools.ChatTool;
import com.crr.engine.tools.ToolRegistry;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.ToolContext;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.Schema;
import io.reactivex.rxjava3.core.Single;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * One registry tool as an ADK tool, for the LLM agents. This is the in-process face of the
 * same catalogue the MCP endpoint serves; swapping the agents onto ADK's McpToolset against /mcp
 * would replace only this class (the MCP client transport cannot yet carry a per-session bearer
 * token cleanly, so agents stay in-process).
 *
 * Guardrails live here for the agent path:
 *   - the account comes from the chat session (set at session creation from the user's token),
 *     never from the model;
 *   - at most 20 tool calls per reply; past the budget the tool answers with an error;
 *   - every result is copied to the session's turn record for the reply validator.
 */
public class AdkToolAdapter extends BaseTool {

    static final int MAX_TOOL_CALLS_PER_TURN = 20;

    private final ChatTool tool;
    private final ToolRegistry registry;
    private final ChatSessions sessions;
    private final ChatTrace trace;
    private final String recordParam;

    public AdkToolAdapter(ChatTool tool, ToolRegistry registry, ChatSessions sessions, ChatTrace trace, String recordParam) {
        super(tool.name(), tool.description());
        this.tool = tool;
        this.registry = registry;
        this.sessions = sessions;
        this.trace = trace;
        this.recordParam = recordParam;
    }

    @Override
    public Optional<FunctionDeclaration> declaration() {
        Map<String, Schema> properties = new LinkedHashMap<>();
        tool.params().forEach((name, p) -> properties.put(name, Schema.builder()
                .type(p.type().toUpperCase(java.util.Locale.ROOT))
                .description(p.description())
                .build()));
        return Optional.of(FunctionDeclaration.builder()
                .name(tool.name())
                .description(tool.description())
                .parameters(Schema.builder()
                        .type("OBJECT")
                        .properties(properties)
                        .required(tool.params().entrySet().stream()
                                .filter(e -> e.getValue().required()).map(Map.Entry::getKey).toList())
                        .build())
                .build());
    }

    @Override
    public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
        return Single.fromCallable(() -> {
            ChatSession session = sessions.get(toolContext.sessionId());
            if (session == null) {
                return Map.of("error", "No chat session");
            }
            if (++session.turnToolCalls > MAX_TOOL_CALLS_PER_TURN) {
                trace.warn(session.id, ChatTrace.Stage.TOOL, tool.name() + " refused: 20-call budget used", args);
                return Map.of("error", "Tool budget for this reply is used up; answer with what you have");
            }
            // A tool needing a record gets the one the router resolved for this turn when the
            // model leaves it out (the model only knows records masked, e.g. "ending 1234").
            Map<String, Object> callArgs = args;
            if (tool.params().containsKey(recordParam) && args.get(recordParam) == null && session.agentRecord != null) {
                callArgs = new LinkedHashMap<>(args);
                callArgs.put(recordParam, session.agentRecord);
            }
            long start = System.currentTimeMillis();
            Map<String, Object> result = registry.run(session.accountId, tool.name(), callArgs);
            session.turnToolResults.add(result);
            trace.add(session.id, ChatTrace.Stage.TOOL, "Agent tool " + tool.name()
                            + (result.containsKey("error") ? " → error" : " → ok"),
                    result.containsKey("error") ? "warn" : "ok", System.currentTimeMillis() - start,
                    ChatTrace.detail("args", args,
                            "argsUsed", callArgs == args ? null : Map.of(recordParam, "the turn's record"), "result", result));
            return result;
        });
    }
}
