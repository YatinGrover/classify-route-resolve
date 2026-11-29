package com.crr.engine.mcp;

import com.crr.engine.auth.Identity;
import com.crr.engine.spi.ToolDocs;
import com.crr.engine.tools.ChatTool;
import com.crr.engine.tools.ToolParam;
import com.crr.engine.tools.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures.SyncResourceSpecification;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.JsonSchema;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The MCP server: the ToolRegistry served over the Model Context Protocol at POST /mcp (streamable
 * HTTP). It is the same catalogue the in-process agents use, so an MCP client (an IDE, the MCP
 * Inspector, a remote agent) sees exactly what the internal agents see, under the same rules.
 *
 * User scoping: the transport's context extractor captures the Authorization header of every
 * request, and each tool call resolves that bearer token through {@link Identity}, exactly like
 * the REST AuthInterceptor. No token, an unknown one or a business user's → the call fails; there
 * is no default account.
 *
 * What a client sees: the server (crr.mcp.server-name, with crr.mcp.instructions), every registry
 * tool with read-only annotations, its inputs as JSON Schema and its documented outputs, and — when
 * the domain provides ToolDocs — titles, working examples and a crr://guide resource.
 */
@Configuration
public class McpServerConfig {

    static final String AUTH_KEY = "authorization";
    static final String GUIDE_URI = "crr://guide";

    @Bean
    public HttpServletStreamableServerTransportProvider mcpTransport() {
        return HttpServletStreamableServerTransportProvider.builder()
                .mcpEndpoint("/mcp")
                .contextExtractor(request -> McpTransportContext.create(
                        Map.of(AUTH_KEY, Optional.ofNullable(request.getHeader("Authorization")).orElse(""))))
                .build();
    }

    /** The MCP endpoint is a servlet, not a Spring controller, so it is registered by hand. */
    @Bean
    public ServletRegistrationBean<HttpServletStreamableServerTransportProvider> mcpServlet(
            HttpServletStreamableServerTransportProvider transport) {
        return new ServletRegistrationBean<>(transport, "/mcp/*", "/mcp");
    }

    @Bean
    public McpSyncServer mcpServer(HttpServletStreamableServerTransportProvider transport,
                                   ToolRegistry registry, Identity identity, ToolDocs docs, ObjectMapper json,
                                   @Value("${crr.mcp.server-name:crr-assistant}") String serverName,
                                   @Value("${crr.mcp.instructions:Read-only tools for one signed-in user. Every request must send \"Authorization: Bearer <token>\"; each call runs as that token's account.}") String instructions) {
        List<SyncToolSpecification> specs = registry.all().values().stream()
                .map(tool -> toolSpec(tool, registry, identity, docs, json))
                .toList();
        List<SyncResourceSpecification> resources = new ArrayList<>();
        if (!docs.guide().isBlank()) {
            resources.add(guide(docs.guide()));
        }
        return McpServer.sync(transport)
                .serverInfo(serverName, "0.1.0")
                .instructions(instructions)
                .capabilities(McpSchema.ServerCapabilities.builder().tools(true).resources(false, false).build())
                .tools(specs.toArray(SyncToolSpecification[]::new))
                .resources(resources.toArray(SyncResourceSpecification[]::new))
                .build();
    }

    /** crr://guide: documentation only (demo users and example calls), so it needs no token. */
    private static SyncResourceSpecification guide(String text) {
        McpSchema.Resource resource = McpSchema.Resource.builder()
                .uri(GUIDE_URI).name("guide").title("How to use these tools")
                .description("Demo users and tokens, their records, and a working example call for every tool")
                .mimeType("text/markdown").build();
        return new SyncResourceSpecification(resource, (exchange, request) -> new McpSchema.ReadResourceResult(
                List.of(new McpSchema.TextResourceContents(GUIDE_URI, "text/markdown", text))));
    }

    /** One registry tool as an MCP tool: schema from its params, result as JSON text. */
    private static SyncToolSpecification toolSpec(ChatTool tool, ToolRegistry registry, Identity identity,
                                                  ToolDocs docs, ObjectMapper json) {
        ToolDocs.Doc doc = docs.doc(tool.name()).orElse(null);
        String title = doc == null ? tool.name() : doc.title();
        McpSchema.Tool mcpTool = McpSchema.Tool.builder()
                .name(tool.name())
                .title(title)
                .description(description(tool, doc))
                .inputSchema(schema(tool.params(), doc))
                // Read-only, no side effects, same answer for the same data, and only this app's data.
                .annotations(new McpSchema.ToolAnnotations(title, true, false, true, false, null))
                .build();
        return new SyncToolSpecification(mcpTool, (exchange, request) -> {
            Object header = exchange.transportContext().get(AUTH_KEY);
            String token = header == null ? "" : String.valueOf(header).replaceFirst("(?i)^Bearer\\s+", "");
            Optional<Identity.Principal> principal = identity.byToken(token).filter(p -> !p.business());
            if (principal.isEmpty()) {
                return CallToolResult.builder().isError(true)
                        .addTextContent("Send Authorization: Bearer <token> of a signed-in customer").build();
            }
            try {
                Map<String, Object> result = registry.run(principal.get().accountId(), tool.name(), request.arguments());
                // An expected refusal ({"error": "That order is not on this account"}) is an MCP error result.
                return CallToolResult.builder().isError(result.containsKey("error"))
                        .addTextContent(json.writeValueAsString(result)).build();
            } catch (Exception e) {
                return CallToolResult.builder().isError(true).addTextContent("Tool failed: " + e.getMessage()).build();
            }
        });
    }

    /** The tool's sentence, then its area, an example call and every output field. */
    static String description(ChatTool tool, ToolDocs.Doc doc) {
        StringBuilder d = new StringBuilder(tool.description());
        if (doc != null) {
            d.append("\n\nArea: ").append(doc.area()).append(". Read-only; runs as the bearer token's account.")
                    .append("\nExample arguments: ").append(doc.example());
        }
        d.append("\n\nReturns:");
        tool.outputFields().forEach((field, meaning) -> d.append("\n- ").append(field).append(": ").append(meaning));
        return d.toString();
    }

    /** JSON Schema of the inputs: type and description per param, plus the working example value. */
    private static JsonSchema schema(Map<String, ToolParam> params, ToolDocs.Doc doc) {
        Map<String, Object> properties = new LinkedHashMap<>();
        params.forEach((name, p) -> {
            Map<String, Object> prop = new LinkedHashMap<>();
            prop.put("type", p.type());
            prop.put("description", p.description());
            if (doc != null && doc.example().containsKey(name)) {
                prop.put("examples", List.of(doc.example().get(name)));
            }
            properties.put(name, prop);
        });
        List<String> required = params.entrySet().stream()
                .filter(e -> e.getValue().required()).map(Map.Entry::getKey).toList();
        return new JsonSchema("object", properties, required, false, null, null);
    }
}
