package com.crr.engine.classify;

import com.crr.engine.config.ChatConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;

/**
 * Picks the classifier (crr.classifier.provider):
 *
 *   auto   Jev when a key is configured, otherwise the offline LocalClassifier (the default)
 *   jev    always Jev; without a key every typed message falls back to the issue chips
 *   local  always the offline LocalClassifier
 *   none   no classifier: typed messages always get the issue chips (chips and trees still work)
 *
 * A domain can also bring its own IntentClassifier bean, which replaces all of these.
 */
@Configuration
public class ClassifierConfig {

    private static final Logger log = LoggerFactory.getLogger(ClassifierConfig.class);

    @Bean
    @ConditionalOnMissingBean(IntentClassifier.class)
    public IntentClassifier intentClassifier(ObjectMapper json, ChatConfig config,
                                             @Value("${crr.classifier.provider:auto}") String provider,
                                             @Value("${crr.classifier.jev.base-url:https://api.typesafe.ai}") String baseUrl,
                                             @Value("${crr.classifier.jev.api-key:}") String apiKey,
                                             @Value("${crr.classifier.jev.model:jev-1.13.0}") String model,
                                             @Value("${crr.classifier.jev.timeout-ms:800}") int timeoutMs,
                                             @Value("${crr.app.domain-hint:self-service}") String domainHint) {
        String chosen = switch (provider.toLowerCase()) {
            case "auto" -> apiKey.isBlank() ? "local" : "jev";
            case "jev", "local", "none" -> provider.toLowerCase();
            default -> throw new IllegalStateException("crr.classifier.provider must be auto, jev, local or none");
        };
        log.info("Classifier: {} (crr.classifier.provider={})", chosen, provider);
        return switch (chosen) {
            case "jev" -> new JevClassifier(json, baseUrl, apiKey, model, timeoutMs, domainHint);
            case "local" -> new LocalClassifier(config.intents().values().stream().collect(
                    java.util.stream.Collectors.toMap(i -> i.key(), i -> i.examples())));
            default -> new Unavailable();
        };
    }

    /** provider=none: every call fails, so the orchestrator shows the issue chips. */
    static final class Unavailable implements IntentClassifier {
        @Override
        public Classification classify(ChatState state, Map<String, String> intentCriteria) {
            throw new ClassifierUnavailableException("No classifier configured (crr.classifier.provider=none)", null);
        }

        @Override
        public String mapOption(String question, String reply, Map<String, String> optionCriteria) {
            throw new ClassifierUnavailableException("No classifier configured (crr.classifier.provider=none)", null);
        }
    }
}
