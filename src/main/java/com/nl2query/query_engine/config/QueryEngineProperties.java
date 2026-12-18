package com.nl2query.query_engine.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;

/**
 * Binds the nl2sql configuration to typed settings for database pools, model calls, query limits,
 * retrieval, template reuse, and Redis sessions.
 */
@ConfigurationProperties("nl2sql")
public record QueryEngineProperties(
        Db knowledgeDb,
        Db businessDb,
        Embedding embedding,
        Generation generation,
        Explanation explanation,
        Execution execution,
        Retrieval retrieval,
        Semantic semanticCache,
        Session session) {
    /**
     * Configures the connection details and pool size for one PostgreSQL database.
     */
    public record Db(String url, String username, String password, int maxPoolSize) {}

    public enum Protocol { OPENAI_COMPATIBLE, OLLAMA }
    public enum Profile {
        STRUCTURED_JSON(true, false),
        GENERIC_SQL(false, false),
        SQLCODER(false, true);

        public final boolean jsonResponse;
        public final boolean textCompletion;

        Profile(boolean jsonResponse, boolean textCompletion) {
            this.jsonResponse = jsonResponse;
            this.textCompletion = textCompletion;
        }

        public List<String> stopSequences() {
            return this == SQLCODER ? List.of("\n###", "\\n\\n###", "[/SQL]") : List.of();
        }
    }

    public enum ExplanationMode { INLINE, DETERMINISTIC, SEPARATE_MODEL }

    public interface Endpoint {
        Protocol provider();
        String url();
        String key();
        String model();
        Duration timeout();

        default boolean configured() {
            return provider() != null && url() != null && !url().isBlank()
                    && model() != null && !model().isBlank()
                    && timeout() != null && timeout().isPositive()
                    && (provider() == Protocol.OLLAMA || key() != null && !key().isBlank());
        }
    }

    public record Embedding(Protocol provider, String url, String key, String model,
            Duration timeout, String version, int dimensions, boolean sendDimensions,
            String questionPrefix, String documentPrefix) implements Endpoint {
        public Embedding {
            if (dimensions < 1 || version == null || version.isBlank())
                throw new IllegalArgumentException("Provide embedding dimensions and a version");
            questionPrefix = questionPrefix == null ? "" : questionPrefix;
            documentPrefix = documentPrefix == null ? "" : documentPrefix;
        }

        // Keep the original local index readable. Never include credentials in an identity.
        public String identity() {
            String base = model + ":" + version + ":" + dimensions;
            if (provider == Protocol.OPENAI_COMPATIBLE && "http://localhost:11434/v1".equals(url)
                    && questionPrefix.isEmpty() && documentPrefix.isEmpty() && base.length() <= 100)
                return base;
            var material = List.of(provider.name(), url, model, version,
                    Integer.toString(dimensions), questionPrefix, documentPrefix);
            try {
                var hash = MessageDigest.getInstance("SHA-256");
                for (var value : material) {
                    hash.update(value.getBytes(StandardCharsets.UTF_8));
                    hash.update((byte) 0);
                }
                return "embedding:" + HexFormat.of().formatHex(hash.digest());
            } catch (NoSuchAlgorithmException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
    }

    public record Generation(Protocol provider, String url, String key, String model,
            Duration timeout, Profile profile, Double temperature, int maxTokens) implements Endpoint {
        public Generation {
            if (profile == null || maxTokens < 1)
                throw new IllegalArgumentException("Provide a generation profile and positive max-tokens");
            if (temperature != null
                    && (!Double.isFinite(temperature) || temperature < 0 || temperature > 2))
                throw new IllegalArgumentException("Model temperature must be between 0 and 2");
        }
    }

    public record Explanation(ExplanationMode mode, Generation generator) {
        public Explanation {
            if (mode == null || mode == ExplanationMode.SEPARATE_MODEL && (generator == null
                    || !generator.configured() || generator.profile() != Profile.STRUCTURED_JSON))
                throw new IllegalArgumentException("Separate explanations require a configured JSON generator");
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

    /** Both thresholds use cosine similarity. A reusable query must also qualify as an example. */
    public record Semantic(boolean enabled, boolean exactEnabled, int topK,
            double minSimilarity, double exampleRetrievalThreshold) {
        public Semantic {
            if (topK < 1 || !(0 <= exampleRetrievalThreshold
                    && exampleRetrievalThreshold <= minSimilarity && minSimilarity <= 1))
                throw new IllegalArgumentException(
                        "Require positive semantic-cache.top-k and 0 <= example-retrieval-threshold <= min-similarity <= 1");
        }
    }

    /**
     * Sets the Redis session idle timeout and maximum number of retained messages.
     */
    public record Session(Duration idleTtl, int maxMessages) {}
}
