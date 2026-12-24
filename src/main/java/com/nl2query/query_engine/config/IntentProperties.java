package com.nl2query.query_engine.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/** Binds the guard selection, remote endpoint settings and minimum probability for accepting a read. */
@ConfigurationProperties("nl2sql.intent")
public record IntentProperties(
        @DefaultValue("REGEX") String provider, String url, String key, String model,
        Duration timeout, @DefaultValue("0.95") double minReadProbability)
        implements QueryEngineProperties.Endpoint {
    /** Normalizes the provider ID and requires a read threshold above 50% and at most 100%. */
    public IntentProperties {
        provider = QueryEngineProperties.Protocol.normalize(provider);
        if (!(minReadProbability > 0.5 && minReadProbability <= 1))
            throw new IllegalArgumentException("Intent read probability must be above 0.5 and at most 1");
    }
}
