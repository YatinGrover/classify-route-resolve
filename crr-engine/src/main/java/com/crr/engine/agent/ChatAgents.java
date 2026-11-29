package com.crr.engine.agent;

import com.crr.engine.admin.ChatAnalytics;
import com.crr.engine.admin.Handoffs;
import com.crr.engine.classify.IntentClassifier;
import com.crr.engine.config.ChatConfig;
import com.crr.engine.config.ChatConfigModel.AgentDef;
import com.crr.engine.config.Messages;
import com.crr.engine.debug.ChatTrace;
import com.crr.engine.debug.Diagnostics;
import com.crr.engine.route.Router;
import com.crr.engine.session.ChatSessions;
import com.crr.engine.spi.RecordDirectory;
import com.crr.engine.spi.TemplatedAnswers;
import com.crr.engine.tools.ChatTool;
import com.crr.engine.tools.ToolRegistry;
import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.LlmAgent;
import com.google.adk.models.Gemini;
import com.google.adk.runner.Runner;
import com.google.adk.sessions.InMemorySessionService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds the ADK agent tree: the orchestrator at the root, the tree runner and the LLM specialists
 * from crr/agents.json under it, and one Runner with an in-memory session service driving it all.
 *
 * Each LlmAgent gets its instruction file and only the tools agents.json lists, as AdkToolAdapters
 * over the shared registry. Without an LLM key the LLM agents are not built at all; the
 * orchestrator then answers those routes with templated answers or the issue chips, and the trees —
 * which never use an LLM — keep the product running.
 */
@Configuration
public class ChatAgents {

    public static final String APP_NAME = "crr-chat";

    @Bean
    public TreeRunnerAgent treeRunner(ChatConfig config, ToolRegistry registry, ChatSessions sessions,
                                      IntentClassifier classifier, RecordDirectory records, Messages messages,
                                      Handoffs handoffs, ChatAnalytics analytics, ChatTrace trace) {
        return new TreeRunnerAgent(config, registry, sessions, classifier, records, messages, handoffs, analytics, trace);
    }

    /** The LLM specialists by name; empty when no key is configured (and not in mock mode). */
    @Bean
    public Map<String, BaseAgent> llmAgents(ChatConfig config, ToolRegistry registry, ChatSessions sessions,
                                            ChatTrace trace, Diagnostics diagnostics, MockGemini.Control mockControl,
                                            RecordDirectory records,
                                            @Value("${crr.llm.mode:live}") String mode,
                                            @Value("${crr.llm.api-key:}") String apiKey,
                                            @Value("${crr.llm.model:gemini-3.8-flash}") String model) {
        Map<String, BaseAgent> agents = new LinkedHashMap<>();
        boolean mock = "mock".equalsIgnoreCase(mode);
        if (!mock && apiKey.isBlank()) {
            return agents;
        }
        // live: streams from Gemini and merges the chunks into one response (see StreamMergingGemini).
        // mock: a scripted model, so tests never call Gemini (see MockGemini).
        StreamMergingGemini live = mock ? null
                : new StreamMergingGemini(Gemini.builder().modelName(model).apiKey(apiKey).build());
        for (AgentDef def : config.agents().values()) {
            List<String> allowed = def.tools() == null ? List.of() : def.tools();
            List<ChatTool> toolset = registry.all().values().stream()
                    .filter(t -> allowed.isEmpty() || allowed.contains(t.name()))
                    .toList();
            List<AdkToolAdapter> tools = toolset.stream()
                    .map(t -> new AdkToolAdapter(t, registry, sessions, trace, records.toolParam()))
                    .toList();
            ModelTraceCallbacks callbacks = new ModelTraceCallbacks(trace, diagnostics, def.name(),
                    mock ? "mock-gemini" : model);
            agents.put(def.name(), LlmAgent.builder()
                    .name(def.name())
                    .description(def.description() == null ? def.name() : def.description())
                    .model(mock ? new MockGemini(def.name(), accountLevel(toolset), mockControl) : live)
                    .instruction(instruction(def))
                    .tools(List.copyOf(tools))
                    .beforeModelCallbackSync(callbacks.before())
                    .afterModelCallbackSync(callbacks.after())
                    .onModelErrorCallbackSync(callbacks.onError())
                    .build());
        }
        return agents;
    }

    /** What the mock model asks for first: up to two tools that need no argument. */
    private static List<String> accountLevel(List<ChatTool> tools) {
        return tools.stream()
                .filter(t -> t.params().values().stream().noneMatch(p -> p.required()))
                .map(ChatTool::name)
                .limit(2)
                .toList();
    }

    @Bean
    public OrchestratorAgent orchestrator(ChatSessions sessions, ChatConfig config, IntentClassifier classifier,
                                          Router router, TreeRunnerAgent treeRunner,
                                          Map<String, BaseAgent> llmAgents, Handoffs handoffs,
                                          ChatAnalytics analytics, Clock clock, RecordDirectory records,
                                          ChatTrace trace, TemplatedAnswers templates, Messages messages) {
        return new OrchestratorAgent(sessions, config, classifier, router, treeRunner, llmAgents,
                handoffs, analytics, clock, records, trace, templates, messages);
    }

    @Bean
    public InMemorySessionService adkSessions() {
        return new InMemorySessionService();
    }

    @Bean
    public Runner chatRunner(OrchestratorAgent orchestrator, InMemorySessionService adkSessions) {
        return Runner.builder()
                .agent(orchestrator)
                .appName(APP_NAME)
                .sessionService(adkSessions)
                .build();
    }

    private static String instruction(AgentDef def) {
        try {
            return new String(new ClassPathResource("crr/" + def.instruction()).getInputStream()
                    .readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Missing instruction file crr/" + def.instruction(), e);
        }
    }
}
