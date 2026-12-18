package com.nl2query.query_engine.schema;

import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.model.ModelProviderRegistry;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * Exposes local endpoints to start schema synchronization, inspect the active index, and check
 * database, Redis, and model configuration readiness.
 */
@Profile("local")
@RestController
@RequestMapping("/api/v1")
public class SchemaController {
    private final JdbcTemplate knowledge, business;
    private final SchemaSynchronizationService sync;
    private final QueryEngineProperties config;
    private final StringRedisTemplate redis;
    private final ModelProviderRegistry providers;

    public SchemaController(
            @Qualifier("knowledgeJdbcTemplate") JdbcTemplate knowledge,
            @Qualifier("businessJdbcTemplate") JdbcTemplate business,
            QueryEngineProperties config,
            StringRedisTemplate redis,
            ModelProviderRegistry providers,
            SchemaSynchronizationService sync) {
        this.providers = providers;
        this.sync = sync;
        this.knowledge = knowledge;
        this.business = business;
        this.config = config;
        this.redis = redis;
    }

    @PostMapping("/admin/schema/sync")
    public SchemaSynchronizationService.Report sync() {
        return sync.sync();
    }

    @GetMapping("/admin/schema/status")
    public Map<String, Object> status() {
        var result =
                knowledge.queryForMap(
                        """
                        select version_number as "schemaVersion",
                        (select version_number from policy_version where status='ACTIVE') as "policyVersion",
                        (select count(*) from schema_catalog where schema_version=v.version_number) as tables,
                        (select count(*) from column_catalog join schema_catalog using(table_id) where schema_version=v.version_number) as columns
                        from schema_version v where status='ACTIVE'
                        """);
        result.put(
                "vectors",
                knowledge.queryForList(
                        """
                        select embedding_model_version,count(*) from schema_embeddings where schema_version=? and is_active group by 1
                        """,
                        result.get("schemaVersion")));
        return result;
    }

    @GetMapping("/diagnostics")
    public Map<String, Object> diagnostics() {
        var result = new LinkedHashMap<String, Object>();
        try {
            sync.checkDimensions();
            result.put("knowledge", status());
        } catch (com.nl2query.query_engine.common.ApiException problem) {
            result.put("knowledge", problem.getMessage());
        } catch (RuntimeException e) {
            result.put("knowledge", "unavailable or missing active schema");
        }
        try {
            result.put(
                    "business", business.queryForObject("select current_database()", String.class));
        } catch (RuntimeException e) {
            result.put("business", "unavailable");
        }
        try {
            result.put("redis", redis.hasKey("nl2sql:health") != null);
        } catch (RuntimeException e) {
            result.put("redis", false);
        }
        result.put("embedding", config.embedding().identity());
        result.put("model", config.generation().model());
        // Report the model actually responsible for the rationale, including shared calls.
        if (config.explanation().mode() == QueryEngineProperties.ExplanationMode.INLINE
                && config.generation().profile().jsonResponse) {
            result.put("explanationModel", config.generation().model());
            result.put("explanationProvider", config.generation().provider());
        } else if (config.explanation().mode() == QueryEngineProperties.ExplanationMode.SEPARATE_MODEL) {
            result.put("explanationModel", config.explanation().generator().model());
            result.put("explanationProvider", config.explanation().generator().provider());
        }
        result.put("semanticCacheReadsEnabled", config.semanticCache().enabled());
        result.put("embeddingModel", config.embedding().model());
        result.put("embeddingProvider", config.embedding().provider());
        result.put("generationProvider", config.generation().provider());
        result.put("generationProfile", config.generation().profile());
        result.put("explanationMode", config.explanation().mode());
        result.put("providerConfigured", providers.embedding(config.embedding()).configured(config.embedding())
                && providers.generation(config.generation()).configured(config.generation()));
        return result;
    }
}
