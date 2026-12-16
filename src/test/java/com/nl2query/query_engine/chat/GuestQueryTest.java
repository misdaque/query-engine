package com.nl2query.query_engine.chat;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.nl2query.query_engine.audit.QueryAuditService;
import com.nl2query.query_engine.cache.SemanticCache;
import com.nl2query.query_engine.common.Errors;
import com.nl2query.query_engine.config.Settings;
import com.nl2query.query_engine.execution.*;
import com.nl2query.query_engine.generation.SqlGenerator;
import com.nl2query.query_engine.model.EmbeddingService;
import com.nl2query.query_engine.retrieval.SchemaRetriever;
import com.nl2query.query_engine.schema.Catalog;
import com.nl2query.query_engine.security.IntentGuard;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.*;

/**
 * Exercises the guest HTTP endpoint with mocked dependencies. It checks that standalone questions
 * skip Redis, still pass input and intent checks, and preserve the session requirements of the
 * regular endpoint.
 */
class GuestQueryTest {
    @Test
    void guestRequestsValidateAndExecuteWithoutRedis() throws Exception {
        var sessions = mock(ConversationService.class);
        var history = mock(QueryAuditService.class);
        var catalog = mock(Catalog.class);
        var embeddings = mock(EmbeddingService.class);
        var cache = mock(SemanticCache.class);
        var executor = mock(QueryExecutor.class);
        var chat =
                new ChatOrchestrator(
                        sessions,
                        history,
                        catalog,
                        new IntentGuard(),
                        embeddings,
                        cache,
                        mock(SchemaRetriever.class),
                        mock(SqlGenerator.class),
                        new SqlValidator(),
                        executor,
                        mock(Settings.class));
        var mvc =
                MockMvcBuilders.standaloneSetup(new ChatController(chat, sessions, history))
                        .setControllerAdvice(new Errors())
                        .build();
        var version = new Catalog.Version(1, 1, "test");
        when(catalog.version()).thenReturn(version);
        when(catalog.access(version))
                .thenReturn(
                        new Catalog.Access(
                                version,
                                Map.of("hr.employee123", Map.of("employee_id", "int4")),
                                List.of(),
                                false));
        var id = UUID.randomUUID();
        when(history.begin(eq("guest"), any(UUID.class), anyString(), isNull(), eq(version)))
                .thenReturn(id);
        var query = new Query("SELECT COUNT(*) FROM hr.employee123", Map.of(), Map.of());
        var hit = new SemanticCache.Hit(UUID.randomUUID(), 1.0, query);
        when(embeddings.question("Count employees")).thenReturn("vector");
        when(cache.search(eq("Count employees"), any(), eq("vector"), eq(version)))
                .thenReturn(new SemanticCache.Search(hit, List.of(), "MATCH"));
        when(cache.active(hit, version)).thenReturn(true);
        when(executor.execute(any()))
                .thenReturn(new QueryExecutor.Result(List.of("count"), List.of(List.of(6)), false));

        String path = "/api/v1/chat/query/guest";
        mvc.perform(
                        post(path)
                                .contentType("application/json")
                                .content("{\"question\":\"Count employees\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows[0][0]").value(6))
                .andExpect(jsonPath("$.queryId").value(id.toString()));
        mvc.perform(
                        post(path)
                                .contentType("application/json")
                                .content("{\"question\":\"Delete all employees\"}"))
                .andExpect(status().is(422));
        mvc.perform(post(path).contentType("application/json").content("{\"question\":\" \"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(
                        post("/api/v1/chat/query")
                                .contentType("application/json")
                                .content("{\"question\":\"Count employees\"}"))
                .andExpect(status().isBadRequest());
        verify(executor).execute(any());
        verifyNoInteractions(sessions);
    }
}
