package com.crr.engine;

import com.crr.engine.auth.DemoIdentity;
import com.crr.engine.auth.Identity;
import com.crr.engine.spi.TemplatedAnswers;
import com.crr.engine.spi.ToolDocs;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;

import java.time.Clock;

/**
 * Plugs the engine into any Spring Boot app that has it on the classpath. A domain app brings:
 *
 *   required  a RecordDirectory bean, one or more ToolRegistry.ToolPack beans, and the JSON config
 *             under resources/crr/ (intents, bindings, trees, agents, vocabulary, users)
 *   optional  an Identity (default: DemoIdentity over crr/users.json), TemplatedAnswers (default:
 *             none), ToolDocs for MCP clients (default: none), its own IntentClassifier
 *
 * Every optional bean below backs off when the domain defines its own.
 */
@AutoConfiguration
@ComponentScan("com.crr.engine")
public class CrrAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public Clock clock() {
        return Clock.systemDefaultZone();
    }

    @Bean
    @ConditionalOnMissingBean(Identity.class)
    public Identity identity(ObjectMapper json, @Value("${crr.auth.password:1234}") String password) {
        return new DemoIdentity(json, password);
    }

    @Bean
    @ConditionalOnMissingBean
    public TemplatedAnswers templatedAnswers() {
        return TemplatedAnswers.NONE;
    }

    @Bean
    @ConditionalOnMissingBean
    public ToolDocs toolDocs() {
        return ToolDocs.NONE;
    }
}
