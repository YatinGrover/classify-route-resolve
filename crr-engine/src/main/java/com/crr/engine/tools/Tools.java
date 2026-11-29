package com.crr.engine.tools;

import java.util.Map;
import java.util.function.BiFunction;

/** Builds a {@link ChatTool} from its parts, so a tool pack reads like a catalogue. */
public final class Tools {

    private Tools() {
    }

    public static ChatTool tool(String name, String description, Map<String, ToolParam> params,
                                Map<String, String> outputFields,
                                BiFunction<String, Map<String, Object>, Map<String, Object>> body) {
        return new ChatTool() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String description() {
                return description;
            }

            @Override
            public Map<String, ToolParam> params() {
                return params;
            }

            @Override
            public Map<String, String> outputFields() {
                return outputFields;
            }

            @Override
            public Map<String, Object> run(String accountId, Map<String, Object> args) {
                return body.apply(accountId, args);
            }
        };
    }
}
