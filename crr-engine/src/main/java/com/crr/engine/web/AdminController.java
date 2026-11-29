package com.crr.engine.web;

import com.crr.engine.admin.ChatAnalytics;
import com.crr.engine.admin.Handoffs;
import com.crr.engine.auth.AuthInterceptor;
import com.crr.engine.config.ChatConfig;
import com.crr.engine.tools.ToolRegistry;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read-only views of the running assistant: the tool catalogue, the published config and the
 * analytics. Any signed-in user may look; tickets and unmatched messages are limited to the
 * caller's own account, since they carry message text and transcripts.
 */
@RestController
@RequestMapping("/v1/admin")
public class AdminController {

    private final ToolRegistry registry;
    private final ChatConfig config;
    private final ChatAnalytics analytics;
    private final Handoffs handoffs;

    public AdminController(ToolRegistry registry, ChatConfig config, ChatAnalytics analytics, Handoffs handoffs) {
        this.registry = registry;
        this.config = config;
        this.analytics = analytics;
        this.handoffs = handoffs;
    }

    /** GET /v1/admin/tools — every tool with its typed inputs and documented output fields. */
    @GetMapping("/tools")
    public List<Map<String, Object>> tools() {
        return registry.all().values().stream().<Map<String, Object>>map(tool -> {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("name", tool.name());
            view.put("description", tool.description());
            view.put("params", tool.params());
            view.put("outputFields", tool.outputFields());
            return view;
        }).toList();
    }

    /** GET /v1/admin/config — the published intents, bindings, tree versions and agents. */
    @GetMapping("/config")
    public Map<String, Object> config() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("intents", config.intents().values());
        view.put("bindings", config.bindings());
        view.put("trees", config.trees().values().stream()
                .map(t -> Map.of("id", t.id(), "name", t.name(), "version", t.version(),
                        "steps", t.steps().size()))
                .toList());
        view.put("agents", config.agents().values());
        return view;
    }

    /** GET /v1/admin/analytics — containment, intents, per-step tree counts; your own tickets only. */
    @GetMapping("/analytics")
    public Map<String, Object> analytics(@RequestAttribute(AuthInterceptor.ACCOUNT_ID) String me) {
        return analytics.snapshot(me, handoffs.of(me));
    }
}
