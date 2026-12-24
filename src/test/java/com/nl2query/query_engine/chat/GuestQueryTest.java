package com.nl2query.query_engine.chat;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.nl2query.query_engine.audit.QueryAuditService;
import com.nl2query.query_engine.cache.SqlTemplateCache;
import com.nl2query.query_engine.common.ApiExceptionHandler;
import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.execution.*;
import com.nl2query.query_engine.generation.SqlGenerator;
import com.nl2query.query_engine.model.EmbeddingService;
import com.nl2query.query_engine.model.IntentClassifier;
import com.nl2query.query_engine.security.DecisionIntentGuard;
import com.nl2query.query_engine.usage.TokenUsage;
import com.nl2query.query_engine.retrieval.QueryContextRetriever;
import com.nl2query.query_engine.schema.SchemaCatalogRepository;
import com.nl2query.query_engine.security.RegexIntentGuard;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.*;

/**
 * Exercises the guest HTTP endpoint with mocked dependencies. It checks that standalone questions
 * skip Redis, still pass input and intent checks, and preserve the session requirements of the
 * regular endpoint.
 */
class GuestQueryTest {
    /** Verifies that an off-topic guest request records intent usage and stops before SQL reuse or generation. */
    @Test
    void unrelatedQuestionStopsBeforeTemplateLookupAndRecordsIntentUsage() throws Exception {
        var history = mock(QueryAuditService.class);
        var catalog = mock(SchemaCatalogRepository.class);
        var cache = mock(SqlTemplateCache.class);
        var embeddings = mock(EmbeddingService.class);
        var generator = mock(SqlGenerator.class);
        var executor = mock(QueryExecutor.class);
        var guard = new DecisionIntentGuard((input, usage) -> {
            usage.record("OPENROUTER", "mock", TokenUsage.reported(18L, 2L, null));
            return new IntentClassifier.Decision(IntentClassifier.Intent.OTHER, .99);
        }, .95);
        var sessions = mock(RedisSessionStore.class);
        var chat = new ChatOrchestrator(sessions, history, catalog, guard, embeddings, cache,
                mock(QueryContextRetriever.class), generator, new SqlValidator(), executor,
                (question, query, inline, usage) -> inline, mock(QueryEngineProperties.class));
        var mvc = MockMvcBuilders.standaloneSetup(new ChatController(chat, sessions, history))
                .setControllerAdvice(new ApiExceptionHandler()).build();
        mvc.perform(post("/api/v1/chat/query/guest").contentType("application/json")
                        .content("{\"question\":\"Hi, how are you?\"}"))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.code").value("REJECTED"))
                .andExpect(jsonPath("$.message").value(
                        "I can help you explore your data. Try a new question asking for a count, list or comparison."))
                .andExpect(jsonPath("$.diagnostics.failureStage").value("INTENT"))
                .andExpect(jsonPath("$.diagnostics.generationAttempts").value(0))
                .andExpect(jsonPath("$.diagnostics.tokenUsage.intent.totalTokens").value(20));
        verifyNoInteractions(cache, embeddings, generator, executor);
    }

    @Test
    void guestRequestsValidateAndExecuteWithoutRedis() throws Exception {
        var sessions = mock(RedisSessionStore.class);
        var history = mock(QueryAuditService.class);
        var catalog = mock(SchemaCatalogRepository.class);
        var embeddings = mock(EmbeddingService.class);
        var settings = mock(QueryEngineProperties.class);
        when(settings.confidence()).thenReturn(new QueryEngineProperties.Confidence(QueryEngineProperties.ConfidenceMode.OFF));
        when(settings.semanticCache()).thenReturn(new QueryEngineProperties.Semantic(true, true, 3, 0.90, 0.80));
        var cache = mock(SqlTemplateCache.class);
        var executor = mock(QueryExecutor.class);
        var chat =
                new ChatOrchestrator(
                        sessions,
                        history,
                        catalog,
                        new RegexIntentGuard(),
                        embeddings,
                        cache,
                        mock(QueryContextRetriever.class),
                        mock(SqlGenerator.class),
                        new SqlValidator(),
                        executor,
                        (question, query, inline, usage) -> inline,
                        settings);
        var mvc =
                MockMvcBuilders.standaloneSetup(new ChatController(chat, sessions, history))
                        .setControllerAdvice(new ApiExceptionHandler())
                        .build();
        var version = new SchemaCatalogRepository.Version(1, 1, "test");
        when(catalog.version()).thenReturn(version);
        when(catalog.scope(version))
                .thenReturn(
                        new SchemaCatalogRepository.Access(
                                version,
                                Map.of("hr.employee123", Map.of("employee_id", "int4")),
                                List.of(), Map.of("hr.employee123", "employee_id")));
        var id = UUID.randomUUID();
        when(history.begin(eq("guest"), any(UUID.class), anyString(), isNull(), eq(version)))
                .thenReturn(id);
        var query = new ParameterizedQuery("SELECT COUNT(*) FROM hr.employee123", Map.of(), Map.of());
        var hit = new SqlTemplateCache.Hit(UUID.randomUUID(), query, Set.of("hr.employee123"));
        when(cache.search(eq("Count employees"), any()))
                .thenReturn(new SqlTemplateCache.Search(hit, "EXACT_MATCH"));
        when(cache.active(hit, version)).thenReturn(true);
        when(executor.execute(any()))
                .thenReturn(new QueryExecutor.Result(List.of("count"), List.of(List.of(6)), false));

        String path = "/api/v1/chat/query/guest";
        mvc.perform(
                        post(path)
                                .contentType("application/json")
                                .content("{\"question\":\"Count employees\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.confidence").doesNotExist())
                .andExpect(jsonPath("$.rows[0][0]").value(6))
                .andExpect(jsonPath("$.diagnostics.tokenUsage.totalTokens").value(0))
                .andExpect(jsonPath("$.diagnostics.tokenUsage.calls").isEmpty())
                .andExpect(jsonPath("$.diagnostics.tokenUsage.embeddingCache").value("SKIPPED"))
                .andExpect(jsonPath("$.explanation.steps[1]").value("Show the number of matching records."))
                .andExpect(jsonPath("$.explanation.rationale").doesNotExist())
                .andExpect(jsonPath("$.queryId").value(id.toString()));
        mvc.perform(
                        post(path)
                                .contentType("application/json")
                                .content("{\"question\":\"Delete all employees\"}"))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.message").value(
                        "This looks like a database command. I can only read data. Ask which records match your conditions."))
                .andExpect(jsonPath("$.queryId").value(id.toString()))
                .andExpect(jsonPath("$.diagnostics.generationAttempts").value(0))
                .andExpect(jsonPath("$.diagnostics.tokenUsage.measurement").value("NO_CALLS"))
                .andExpect(jsonPath("$.diagnostics.failureStage").value("INTENT"));
        mvc.perform(post(path).contentType("application/json").content("{\"question\":\" \"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(
                        post("/api/v1/chat/query")
                                .contentType("application/json")
                                .content("{\"question\":\"Count employees\"}"))
                .andExpect(status().isBadRequest());
        verify(executor).execute(any());
        verifyNoInteractions(sessions, embeddings);
    }
}
