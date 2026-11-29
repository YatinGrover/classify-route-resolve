package com.crr.engine.spi;

import java.util.Map;
import java.util.Optional;

/**
 * What an MCP client (for example the MCP Inspector) shows for each tool beyond what the tool
 * declares: a title, an area and arguments that work for a demo user, plus a markdown guide served
 * as a resource. Documentation only; optional.
 */
public interface ToolDocs {

    /** @param example arguments that work for the demo user named in the guide */
    record Doc(String title, String area, Map<String, Object> example) {
    }

    Optional<Doc> doc(String toolName);

    /** The markdown guide (demo users, their records, an example call per tool), or empty. */
    default String guide() {
        return "";
    }

    ToolDocs NONE = name -> Optional.empty();
}
