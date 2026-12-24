package com.nl2query.query_engine.chat;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.nl2query.query_engine.audit.QueryAuditService;
import com.nl2query.query_engine.cache.SqlTemplateCache;
import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.common.QueryDiagnostics;
import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.config.QueryEngineProperties.*;
import com.nl2query.query_engine.execution.*;
import com.nl2query.query_engine.generation.*;
import com.nl2query.query_engine.model.*;
import com.nl2query.query_engine.model.ModelProviderRegistry.*;
import com.nl2query.query_engine.retrieval.QueryContextRetriever;
import com.nl2query.query_engine.schema.SchemaCatalogRepository;
import com.nl2query.query_engine.security.RegexIntentGuard;
import com.nl2query.query_engine.usage.*;
import com.nl2query.query_engine.usage.TokenUsageSummary.*;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** Two independent, single-capability providers exercise the registry, decorators and real vector cache. */
class QueryTokenUsageTest {
    private static final String QUESTION = "List all students";
    private static final String SQL = "SELECT student_name FROM academic.student";
    private static final String VALID = """
            {"status":"SUCCESS","sql":"SELECT student_name FROM academic.student","parameters":[],"clarification":null}
            """;
    private final QueryAuditService history = mock(QueryAuditService.class);
    private final SqlTemplateCache cache = mock(SqlTemplateCache.class);
    private final GenerationClient sql = mock(GenerationClient.class);
    private final EmbeddingClient vectors = mock(EmbeddingClient.class);
    private final RationaleProvider explanation = mock(RationaleProvider.class);
    private final SqlTemplateCache.Hit hit = new SqlTemplateCache.Hit(UUID.randomUUID(),
            new ParameterizedQuery(SQL, Map.of(), Map.of()), Set.of("academic.student"));
    private ChatOrchestrator chat;

    @BeforeEach
    void setup() {
        var config = new QueryEngineProperties(null, null,
                new Embedding("vector-only", "local", "", "vector", Duration.ofSeconds(1), "v1", 2, false, "", ""),
                new Generation("sql-only", "local", "", "sql", Duration.ofSeconds(1), Profile.STRUCTURED_JSON, null, 500),
                null, new QueryEngineProperties.Execution(1000, 3000), null, new Semantic(true, true, 3, 0.9, 0.8), null,
                new QueryEngineProperties.Confidence(QueryEngineProperties.ConfidenceMode.OFF));
        EmbeddingFactory embeddingFactory = new EmbeddingFactory() {
            public String providerId() { return "VECTOR_ONLY"; }
            public EmbeddingClient create(Embedding config) { return vectors; }
        };
        GenerationFactory generationFactory = new GenerationFactory() {
            public String providerId() { return "SQL_ONLY"; }
            public GenerationClient create(Generation config) { return sql; }
        };
        var providers = new ModelConfiguration(new ModelProviderRegistry(
                List.of(embeddingFactory), List.of(generationFactory)));
        when(vectors.embed(List.of(QUESTION))).thenReturn(new ModelResponse<>(
                TokenUsage.reported(7L, 0L, 7L), () -> List.of(new float[]{0, 1})));
        var catalog = mock(SchemaCatalogRepository.class);
        var version = new SchemaCatalogRepository.Version(1, 1, "test");
        var access = new SchemaCatalogRepository.Access(version,
                Map.of("academic.student", Map.of("student_name", "varchar")), List.of(), Map.of());
        when(catalog.version()).thenReturn(version);
        when(catalog.scope(version)).thenReturn(access);
        when(cache.active(hit, version)).thenReturn(true);
        when(cache.search(any(), any())).thenReturn(new SqlTemplateCache.Search(null, "MISS"));
        when(cache.searchSimilar(any(), any())).thenReturn(new SqlTemplateCache.Search(null, "MISS"));
        var retrieval = mock(QueryContextRetriever.class);
        when(retrieval.retrieve(eq(QUESTION), anyString(), eq(access), anyBoolean()))
                .thenReturn(new QueryContextRetriever.Context(access, List.of(), List.of()));
        var prompts = mock(SqlPromptBuilder.class);
        when(prompts.instructions()).thenReturn("rules");
        when(prompts.input(eq(QUESTION), any(), isNull())).thenReturn(QUESTION);
        var executor = mock(QueryExecutor.class);
        when(executor.execute(any())).thenReturn(new QueryExecutor.Result(List.of("student_name"), List.of(), false));
        chat = new ChatOrchestrator(mock(RedisSessionStore.class), history, catalog, new RegexIntentGuard(),
                new EmbeddingService(config, providers.embeddingProvider(config)), cache, retrieval,
                new LlmSqlGenerator(new StructuredSqlStrategy(prompts, new SqlValidator()), providers.sqlGenerationProvider(config)),
                new SqlValidator(), executor, explanation, config);
    }

    private TokenUsageSummary ask() {
        return (TokenUsageSummary) chat.askAsGuest(QUESTION, true).diagnostics().get("tokenUsage");
    }

    @Test
    void concurrentMissesShareTheVectorButKeepSeparateGenerationCounts() throws Exception {
        var bothGenerating = new CyclicBarrier(2);
        when(sql.generate(any(), any())).thenAnswer(invocation -> {
            bothGenerating.await(5, TimeUnit.SECONDS);
            return new ModelResponse<>(TokenUsage.reported(40L, 2L, null), () -> VALID);
        });
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(this::ask);
            var second = workers.submit(this::ask);
            var results = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
            assertThat(results).extracting(TokenUsageSummary::totalTokens).containsExactlyInAnyOrder(42L, 49L);
            assertThat(results).extracting(TokenUsageSummary::embeddingCache)
                    .containsExactlyInAnyOrder(EmbeddingCache.MISS, EmbeddingCache.HIT);
            verify(vectors).embed(List.of(QUESTION));
            verify(sql, times(2)).generate(any(), any());
        }
    }

    @Test
    void semanticHitChargesOnlyTheLoaderAndRepeatsAreFree() {
        when(cache.searchSimilar(any(), any())).thenReturn(new SqlTemplateCache.Search(hit, "SEMANTIC_MATCH", 0.97));
        var cold = ask();
        assertThat(cold.embeddingCache()).isEqualTo(EmbeddingCache.MISS);
        assertThat(cold.totalTokens()).isEqualTo(7);
        assertThat(cold.generation().attempts()).isZero();
        var warm = ask();
        assertThat(warm.embeddingCache()).isEqualTo(EmbeddingCache.HIT);
        assertThat(warm.totalTokens()).isZero();
        assertThat(warm.calls()).isEmpty();
        verify(vectors).embed(List.of(QUESTION));
        verifyNoInteractions(sql);
    }

    @Test
    void exactHitCanStillInvokeAnExplanationModel() {
        when(cache.search(any(), any())).thenReturn(new SqlTemplateCache.Search(hit, "EXACT_MATCH"));
        when(explanation.rationale(any(), any(), any(), any())).thenAnswer(inv -> {
            TokenUsageRecorder recorder = inv.getArgument(3);
            recorder.record("WHY", "model", TokenUsage.reported(20L, 3L, null));
            return null;
        });
        var usage = ask();
        assertThat(usage.embeddingCache()).isEqualTo(EmbeddingCache.SKIPPED);
        assertThat(usage.explanation().totalTokens()).isEqualTo(23);
        assertThat(usage.totalTokens()).isEqualTo(23);
        verifyNoInteractions(sql, vectors);
    }

    @Test
    void cacheMissChargesBothAttemptsAndPersistsTheSameSnapshot() {
        when(sql.generate(any(), any()))
                .thenReturn(new ModelResponse<>(TokenUsage.reported(100L, 4L, null), () -> "invalid"))
                .thenReturn(new ModelResponse<>(TokenUsage.reported(120L, 13L, null), () -> VALID));
        var usage = ask();
        assertThat(usage.generation()).isEqualTo(new Stage(2, 220L, 17L, 237L));
        assertThat(usage.totalInputTokens()).isEqualTo(227);
        assertThat(usage.totalOutputTokens()).isEqualTo(17);
        assertThat(usage.totalTokens()).isEqualTo(244);
        assertThat(usage.calls()).extracting(Call::provider).containsExactly("VECTOR_ONLY", "SQL_ONLY", "SQL_ONLY");
        assertThat(usage.calls()).extracting(c -> c.usage().totalTokens()).containsExactly(7L, 104L, 133L);
        var snapshot = ArgumentCaptor.forClass(QueryDiagnostics.class);
        verify(history).success(any(), any(), any(), any(), any(), any(), any(), any(), snapshot.capture(), isNull(),
                anyInt(), anyLong(), anyLong());
        assertThat(snapshot.getValue().tokenUsage()).isEqualTo(usage);
        var json = new JsonMapper();
        var saved = json.writeValueAsString(snapshot.getValue());
        assertThat(saved).doesNotContain(QUESTION, SQL, "invalid");
        assertThat(json.readValue(saved, QueryDiagnostics.class)).isEqualTo(snapshot.getValue());
        assertThat(json.readValue("""
                {"generationAttempts":1,"validationFailures":[]}
                """, QueryDiagnostics.class).tokenUsage()).isNull();
    }

    @Test
    void exhaustedRetriesRetainEveryCallOnFailure() {
        when(sql.generate(any(), any())).thenReturn(new ModelResponse<>(TokenUsage.reported(11L, 2L, null), () -> "{}"));
        assertThatThrownBy(this::ask).isInstanceOfSatisfying(ApiException.class, error -> {
            var usage = error.diagnostics.tokenUsage();
            assertThat(usage.totalTokens()).isEqualTo(59);
            assertThat(usage.generation().attempts()).isEqualTo(4);
            verify(history).fail(any(), same(error), anyLong());
        });
    }

    @Test
    void failedCallDoesNotTurnAReportedSubtotalIntoACompleteTotal() {
        when(sql.generate(any(), any())).thenThrow(ApiException.unavailable("Model"));
        assertThatThrownBy(this::ask).isInstanceOfSatisfying(ApiException.class, error -> {
            var usage = error.diagnostics.tokenUsage();
            assertThat(usage.measurement()).isEqualTo(Measurement.PARTIAL);
            assertThat(usage.embedding().totalTokens()).isEqualTo(7);
            assertThat(usage.generation().totalTokens()).isNull();
            assertThat(usage.totalTokens()).isNull();
        });
    }
}
