package com.crr.engine.tools;

import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The one catalogue of read-only tools: every tool the trees, the ADK agents and the
 * MCP endpoint can reach is registered here, and nothing else. Guardrails live at this choke point:
 *
 *   - every call runs as the account resolved from the user's token (the caller resolves it);
 *   - no tool writes;
 *   - expected failures come back as {@code {error: "..."}} results, never exceptions, so a tree's
 *     {@code on_error} and an agent's wording both have something to work with.
 *
 * The MCP server (com.crr.engine.mcp) serves this registry over the MCP protocol; the ADK agents reach
 * it in-process through AdkToolAdapter. Both faces call {@link #run} and nothing else.
 */
@Component
public class ToolRegistry {

    private final Map<String, ChatTool> tools = new LinkedHashMap<>();

    public ToolRegistry(List<ToolPack> packs) {
        packs.stream().flatMap(p -> p.tools().stream()).forEach(t -> {
            if (tools.put(t.name(), t) != null) {
                throw new IllegalStateException("Two tools named " + t.name());
            }
        });
    }

    /** A bundle of tools; implemented by the domain (one per area: bills, orders, …). */
    public interface ToolPack {
        List<ChatTool> tools();
    }

    /** All tools, in registration order. */
    public Map<String, ChatTool> all() {
        return Collections.unmodifiableMap(tools);
    }

    public ChatTool get(String name) {
        ChatTool tool = tools.get(name);
        if (tool == null) {
            throw new IllegalArgumentException("No tool named " + name);
        }
        return tool;
    }

    /** Runs a tool for an account. An expected failure becomes an {@code {error}} result. */
    public Map<String, Object> run(String accountId, String name, Map<String, Object> args) {
        try {
            return get(name).run(accountId, args == null ? Map.of() : args);
        } catch (ChatTool.ToolException e) {
            return Map.of("error", e.getMessage());
        } catch (com.crr.engine.api.ApiException e) {
            // e.g. a prepaid-only tool asked about a postpaid number: an answer, not a crash
            return Map.of("error", e.getMessage());
        }
    }
}
