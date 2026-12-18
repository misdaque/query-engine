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

    public ModelConfiguration(ModelProviderRegistry providers) {
        this.providers = providers;
    }

    @Bean
    public EmbeddingProvider embeddingProvider(QueryEngineProperties settings) {
        var config = settings.embedding();
        var factory = providers.embedding(config);
        if (!factory.configured(config))
            return (inputs, usage) -> { throw ApiException.unavailable("Model configuration"); };
        return MeteredProviders.embedding(config, factory.create(config));
    }

    @Bean
    public SqlGenerationProvider sqlGenerationProvider(QueryEngineProperties settings) {
        return textProvider(settings.generation());
    }

    public SqlGenerationProvider textProvider(Generation config) {
        var factory = providers.generation(config);
        if (!factory.configured(config))
            return (instructions, input, usage) -> { throw ApiException.unavailable("Model configuration"); };
        return MeteredProviders.generation(config, factory.create(config));
    }

    public SqlGenerationProvider explanationProvider(Generation config) {
        if (!providers.generation(config).configured(config))
            throw new IllegalArgumentException("Configure the separate explanation model");
        return textProvider(config);
    }
}
