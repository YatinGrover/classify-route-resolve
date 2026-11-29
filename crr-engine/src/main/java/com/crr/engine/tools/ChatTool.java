package com.crr.engine.tools;

import java.util.Map;

/**
 * One read-only tool of the tool layer: the unit both the MCP server and the ADK
 * agents call. A tool never writes, and always runs as one account: the caller passes the account
 * resolved from the user's bearer token, never an account named by the model.
 *
 * {@link #outputFields()} documents every field a result can contain (dot paths for nested ones).
 * The configurator reads it (GET /v1/admin/tools) and the tree gates validate template
 * placeholders and conditions against it, so a tree can only reference fields that exist.
 */
public interface ChatTool {

    /** Tool name, e.g. "get_order". */
    String name();

    /** One sentence for the model and the tool catalogue. */
    String description();

    /** Parameters by name, in declaration order. */
    Map<String, ToolParam> params();

    /** Every output field with a one-line description: the contract trees and templates rely on. */
    Map<String, String> outputFields();

    /**
     * Runs the tool for the given account. Expected failures (a record not on the account,
     * nothing found) throw {@link ToolException}; the registry turns both into an error result.
     */
    Map<String, Object> run(String accountId, Map<String, Object> args);

    /** A tool's expected failure, e.g. "that order is not on this account". */
    class ToolException extends RuntimeException {
        public ToolException(String message) {
            super(message);
        }
    }
}
