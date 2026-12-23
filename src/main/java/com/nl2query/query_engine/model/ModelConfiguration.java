package com.nl2query.query_engine.model;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.config.QueryEngineProperties.*;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Resolve adapters once per role. The recorder is supplied separately on every invocation. */
@Configuration(proxyBeanMethods = false)
public class ModelConfiguration {
    private final ModelProviderRegistry providers;

    // Wires the registry used to resolve configured provider implementations.
    public ModelConfiguration(ModelProviderRegistry providers) {
        this.providers = providers;
    }

    // Creates the embedding provider for the application's embedding settings.
    @Bean
    public EmbeddingProvider embeddingProvider(QueryEngineProperties settings) {
        var config = settings.embedding();
        var factory = providers.embedding(config);
        if (!factory.configured(config))
            return (inputs, usage) -> { throw ApiException.unavailable("Model configuration"); };
        return MeteredProviders.embedding(config, factory.create(config));
    }

    // Creates the provider used for SQL generation.
    @Bean
    public SqlGenerationProvider sqlGenerationProvider(QueryEngineProperties settings) {
        return textProvider(settings.generation(), settings.confidence().observes(settings.generation()));
    }

    // Creates a metered generation provider for the supplied settings.
    public SqlGenerationProvider textProvider(Generation config) {
        return textProvider(config, false);
    }

    private SqlGenerationProvider textProvider(Generation config, boolean observe) {
        var factory = providers.generation(config);
        if (!factory.configured(config))
            return (instructions, input, usage) -> { throw ApiException.unavailable("Model configuration"); };
        return MeteredProviders.generation(config, factory.create(config), observe);
    }

    // Creates the provider used for the separate explanation model.
    public SqlGenerationProvider explanationProvider(Generation config) {
        if (!providers.generation(config).configured(config))
            throw new IllegalArgumentException("Configure the separate explanation model");
        return textProvider(config);
    }
}
