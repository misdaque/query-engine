package com.nl2query.query_engine.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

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
        Session session,
        @DefaultValue Confidence confidence) {
    public enum ConfidenceMode { OFF, OBSERVE, DISPLAY }

    public record Confidence(@DefaultValue("OFF") ConfidenceMode mode) {
        public boolean observes(Generation config) {
            return mode != ConfidenceMode.OFF && config.profile() == Profile.STRUCTURED_JSON
                    && Protocol.OPENAI_COMPATIBLE.equals(config.provider())
                    && List.of("http://localhost:11434/v1", "http://127.0.0.1:11434/v1").contains(config.url())
                    && "qwen2.5-coder:14b".equals(config.model())
                    && Double.valueOf(0).equals(config.temperature());
        }
    }

    /**
     * Configures the connection details and pool size for one PostgreSQL database.
     */
    public record Db(String url, String username, String password, int maxPoolSize) {}

    /** Built-in IDs remain stable for configuration and existing embedding identities. */
    public static final class Protocol {
        // Keeps provider ID utilities static.
        private Protocol() {}
        public static final String OPENAI_COMPATIBLE = "OPENAI_COMPATIBLE";
        public static final String OLLAMA = "OLLAMA";

        // Normalizes provider IDs and accepts the legacy OpenAI-compatible spelling.
        public static String normalize(String id) {
            if (id == null || !id.matches("[a-zA-Z0-9_-]+"))
                throw new IllegalArgumentException("Invalid model provider ID");
            var value = id.toUpperCase(java.util.Locale.ROOT).replace('-', '_');
            return value.equals("OPENAICOMPATIBLE") ? OPENAI_COMPATIBLE : value;
        }
    }
    public enum Profile {
        STRUCTURED_JSON(true, false),
        GENERIC_SQL(false, false),
        SQLCODER(false, true);

        public final boolean jsonResponse;
        public final boolean textCompletion;

        // Sets the response and completion capabilities of a generation profile.
        Profile(boolean jsonResponse, boolean textCompletion) {
            this.jsonResponse = jsonResponse;
            this.textCompletion = textCompletion;
        }

        // Returns the stop sequences used by the completion profile.
        public List<String> stopSequences() {
            return this == SQLCODER ? List.of("\n###", "\\n\\n###", "[/SQL]") : List.of();
        }
    }

    public enum ExplanationMode { INLINE, DETERMINISTIC, SEPARATE_MODEL }

    public interface Endpoint {
        // Returns the provider identifier.
        String provider();
        // Returns the provider's base URL.
        String url();
        // Returns the configured API credential.
        String key();
        // Returns the model identifier.
        String model();
        // Returns the request timeout.
        Duration timeout();

        // Checks whether the required endpoint settings are present.
        default boolean configured() {
            return provider() != null && url() != null && !url().isBlank()
                    && model() != null && !model().isBlank()
                    && timeout() != null && timeout().isPositive();
        }
    }

    public record Embedding(String provider, String url, String key, String model,
            Duration timeout, String version, int dimensions, boolean sendDimensions,
            String questionPrefix, String documentPrefix) implements Endpoint {
        // Normalizes embedding settings and validates the vector dimensions and version.
        public Embedding {
            provider = Protocol.normalize(provider);
            if (dimensions < 1 || version == null || version.isBlank())
                throw new IllegalArgumentException("Provide embedding dimensions and a version");
            questionPrefix = questionPrefix == null ? "" : questionPrefix;
            documentPrefix = documentPrefix == null ? "" : documentPrefix;
        }

        // Keep the original local index readable. Never include credentials in an identity.
        public String identity() {
            String base = model + ":" + version + ":" + dimensions;
            if (Protocol.OPENAI_COMPATIBLE.equals(provider) && "http://localhost:11434/v1".equals(url)
                    && questionPrefix.isEmpty() && documentPrefix.isEmpty() && base.length() <= 100)
                return base;
            var material = List.of(provider, url, model, version,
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

    public record Generation(String provider, String url, String key, String model,
            Duration timeout, Profile profile, Double temperature, int maxTokens) implements Endpoint {
        // Normalizes generation settings and validates the profile, token limit, and temperature.
        public Generation {
            provider = Protocol.normalize(provider);
            if (profile == null || maxTokens < 1)
                throw new IllegalArgumentException("Provide a generation profile and positive max-tokens");
            if (temperature != null
                    && (!Double.isFinite(temperature) || temperature < 0 || temperature > 2))
                throw new IllegalArgumentException("Model temperature must be between 0 and 2");
        }
    }

    public record Explanation(ExplanationMode mode, Generation generator) {
        // Validates that separate explanations have a configured structured generator.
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
    public record Execution(int maxRows, int statementTimeoutMs, @DefaultValue("3") int maxGenerationRetries,
            @DefaultValue SqlBudget sql) {
        public Execution(int maxRows, int statementTimeoutMs) {
            this(maxRows, statementTimeoutMs, 3, SqlBudget.DEFAULT);
        }

        @ConstructorBinding
        public Execution {
            if (maxRows < 1
                    || maxRows > 10000
                    || statementTimeoutMs < 1
                    || statementTimeoutMs > 60000)
                throw new IllegalArgumentException("Invalid execution limits");
            if (maxGenerationRetries < 0 || maxGenerationRetries > 3)
                throw new IllegalArgumentException("execution.max-generation-retries must be between 0 and 3");
        }
    }

    /** Operators can tighten the parser budgets without relaxing the existing safety boundaries. */
    public record SqlBudget(@DefaultValue("4000") int maxChars, @DefaultValue("300") int maxTokens,
            @DefaultValue("24") int maxParentheses) {
        public static final int CHAR_CEILING = 4000;
        public static final SqlBudget DEFAULT = new SqlBudget(CHAR_CEILING, 300, 24);

        public SqlBudget {
            if (maxChars < 1 || maxChars > CHAR_CEILING || maxTokens < 1 || maxTokens > 300
                    || maxParentheses < 1 || maxParentheses > 24)
                throw new IllegalArgumentException("Invalid execution.sql budget");
        }
    }

    /**
     * Limits the number of retrieved schema candidates and the character count of the dynamic
     * prompt.
     */
    public record Retrieval(int topK, int maxContextChars, @DefaultValue("6") int maxRules,
            Integer maxOptionalTables) {
        public Retrieval(int topK, int maxContextChars, int maxRules) {
            this(topK, maxContextChars, maxRules, topK);
        }

        @ConstructorBinding
        public Retrieval {
            if (topK < 1 || maxContextChars < 1)
                throw new IllegalArgumentException("Provide positive retrieval.top-k and retrieval.max-context-chars");
            if (maxOptionalTables == null) maxOptionalTables = topK;
            if (maxOptionalTables < 0) throw new IllegalArgumentException("Negative retrieval.max-optional-tables");
            if (maxRules < 1) throw new IllegalArgumentException("Provide a positive retrieval.max-rules");
        }
    }

    /** Both thresholds use cosine similarity. A reusable query must also qualify as an example. */
    public record Semantic(boolean enabled, boolean exactEnabled, int topK,
            double minSimilarity, double exampleRetrievalThreshold) {
        // Validates the cache candidate count and similarity threshold ordering.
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
