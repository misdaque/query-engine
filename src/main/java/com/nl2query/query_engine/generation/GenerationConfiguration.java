package com.nl2query.query_engine.generation;

import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.execution.SqlValidator;
import com.nl2query.query_engine.model.ModelConfiguration;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
class GenerationConfiguration {
    // Selects the SQL generation strategy for the configured profile.
    @Bean
    SqlGenerationStrategy strategy(QueryEngineProperties settings, SqlPromptBuilder prompts,
            SqlValidator validator, JsonMapper json) {
        var profile = settings.generation().profile();
        return switch (profile) {
            case STRUCTURED_JSON -> new StructuredSqlStrategy(prompts, validator);
            case GENERIC_SQL, SQLCODER -> new RawSqlStrategy(profile, settings.retrieval().maxContextChars(),
                    validator, json);
        };
    }

    // Selects the rationale source for the configured explanation mode.
    @Bean
    RationaleProvider rationaleProvider(QueryEngineProperties settings, ModelConfiguration clients, JsonMapper json) {
        var config = settings.explanation();
        return switch (config.mode()) {
            case INLINE -> (question, query, inline, usage) -> inline;
            case DETERMINISTIC -> (question, query, inline, usage) -> null;
            case SEPARATE_MODEL -> new SeparateRationaleProvider(clients.explanationProvider(config.generator()), json);
        };
    }
}
