package com.nl2query.query_engine.security;

import com.nl2query.query_engine.config.IntentProperties;
import com.nl2query.query_engine.model.OpenRouterDecisionClient;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

/** Selects the application-wide intent guard from the bound provider settings. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(IntentProperties.class)
public class IntentConfiguration {
    /** Creates the remote client only when explicitly selected and rejects unknown providers at startup. */
    @Bean
    IntentGuard intentGuard(IntentProperties settings, JsonMapper json) {
        return switch (settings.provider()) {
            case "REGEX" -> new RegexIntentGuard();
            case "OPENROUTER" -> new DecisionIntentGuard(
                    new OpenRouterDecisionClient(settings, json), settings.minReadProbability());
            default -> throw new IllegalArgumentException("Unknown nl2sql.intent.provider");
        };
    }
}
