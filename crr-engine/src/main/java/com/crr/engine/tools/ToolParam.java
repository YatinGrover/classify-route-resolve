package com.crr.engine.tools;

/**
 * One parameter of a {@link ChatTool}, for the Gemini function declaration, the MCP input schema
 * and the tool catalogue.
 *
 * @param type "string", "integer" or "boolean" (JSON Schema types; all tools here need)
 */
public record ToolParam(String type, String description, boolean required) {

    public static ToolParam required(String type, String description) {
        return new ToolParam(type, description, true);
    }

    public static ToolParam optional(String type, String description) {
        return new ToolParam(type, description, false);
    }
}
