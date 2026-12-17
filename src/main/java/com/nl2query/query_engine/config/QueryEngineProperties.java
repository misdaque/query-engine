package com.nl2query.query_engine.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Binds the nl2sql configuration to typed settings for database pools, model calls, query limits,
 * retrieval, template reuse, and Redis sessions.
 */
@ConfigurationProperties("nl2sql")
public record QueryEngineProperties(
        Db knowledgeDb,
        Db businessDb,
        Provider provider,
        Execution execution,
        Retrieval retrieval,
        Semantic semanticCache,
        Session session) {
    /**
     * Configures the connection details and pool size for one PostgreSQL database.
     */
    public record Db(String url, String username, String password, int maxPoolSize) {}

    /**
     * Configures the model endpoint, credentials, timeouts, and model names. The embedding
     * identity includes the model, version, and dimensions. A null temperature leaves SQL
     * generation sampling up to the provider.
     */
    public record Provider(
            String url,
            String key,
            String embedding,
            String version,
            int dimensions,
            String model,
            Double temperature,
            Duration timeout) {
        public Provider {
            if (temperature != null
                    && (!Double.isFinite(temperature) || temperature < 0 || temperature > 2))
                throw new IllegalArgumentException("nl2sql.provider.temperature must be between 0 and 2");
        }

        public String identity() {
            return embedding + ":" + version + ":" + dimensions;
        }

        public boolean configured() {
            return !key.isBlank() && !embedding.isBlank() && !model.isBlank();
        }
    }

    /**
     * Validates the maximum returned row count and SQL statement timeout at configuration binding
     * time.
     */
    public record Execution(int maxRows, int statementTimeoutMs) {
        public Execution {
            if (maxRows < 1
                    || maxRows > 10000
                    || statementTimeoutMs < 1
                    || statementTimeoutMs > 60000)
                throw new IllegalArgumentException("Invalid execution limits");
        }
    }

    /**
     * Limits the number of retrieved schema candidates and the character count of the dynamic
     * prompt.
     */
    public record Retrieval(int topK, int maxContextChars) {}

    /**
     * Controls exact and semantic template lookup, candidate count, and the minimum similarity
     * threshold.
     */
    public record Semantic(boolean enabled, boolean exactEnabled, int topK, double minSimilarity) {}

    /**
     * Sets the Redis session idle timeout and maximum number of retained messages.
     */
    public record Session(Duration idleTtl, int maxMessages) {}
}
