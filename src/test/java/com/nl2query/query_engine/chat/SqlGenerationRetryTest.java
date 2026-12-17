package com.nl2query.query_engine.chat;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.nl2query.query_engine.audit.QueryAuditService;
import com.nl2query.query_engine.cache.SqlTemplateCache;
import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.execution.*;
import com.nl2query.query_engine.generation.*;
import com.nl2query.query_engine.model.*;
import com.nl2query.query_engine.retrieval.QueryContextRetriever;
import com.nl2query.query_engine.schema.SchemaCatalogRepository;
import com.nl2query.query_engine.security.IntentGuard;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.util.*;

/** Exercises the retry boundary with a real model response parser and SQL validator. */
class SqlGenerationRetryTest {
    private static final String QUESTION = "List all students";
    private final SqlGenerationProvider provider = mock(SqlGenerationProvider.class);
    private final QueryExecutor executor = mock(QueryExecutor.class);
    private final QueryAuditService history = mock(QueryAuditService.class);
    private final QueryEngineProperties settings = mock(QueryEngineProperties.class);
    private final SqlTemplateCache cache = mock(SqlTemplateCache.class);
    private final QueryContextRetriever retrieval = mock(QueryContextRetriever.class);
    private ChatOrchestrator chat;

    @BeforeEach
    void setup() {
        var catalog = mock(SchemaCatalogRepository.class);
        var version = new SchemaCatalogRepository.Version(1, 1, "test");
        var access = new SchemaCatalogRepository.Access(version,
                Map.of("academic.student", Map.of("student_name", "varchar")), List.of(), Map.of(), false);
        when(catalog.version()).thenReturn(version);
        when(catalog.access(version)).thenReturn(access);
        when(settings.semanticCache()).thenReturn(new QueryEngineProperties.Semantic(true, true, 5, 0.9));
        var embeddings = mock(EmbeddingService.class);
        when(embeddings.question(QUESTION)).thenReturn("vector");
        when(cache.search(eq(QUESTION), any(), eq("vector"), eq(version)))
                .thenReturn(new SqlTemplateCache.Search(null, List.of(), "NO_CANDIDATE"));
        when(retrieval.retrieve(QUESTION, "vector", access, true))
                .thenReturn(new QueryContextRetriever.Context(access, List.of(), List.of()));
        var prompts = mock(SqlPromptBuilder.class);
        when(prompts.instructions()).thenReturn("rules");
        when(prompts.input(eq(QUESTION), any(), isNull(), isNull())).thenReturn(QUESTION);
        chat = new ChatOrchestrator(mock(RedisSessionStore.class), history, catalog, new IntentGuard(),
                embeddings, cache, retrieval, new LlmSqlGenerator(prompts, provider),
                new SqlValidator(), executor, settings);
    }

    @ParameterizedTest
    @CsvSource({"true,false", "false,true"})
    void eitherSwitchCanBypassAllSqlReads(boolean serverEnabled, boolean requestEnabled) {
        when(settings.semanticCache()).thenReturn(new QueryEngineProperties.Semantic(serverEnabled, true, 5, 0.9));
        when(retrieval.retrieve(eq(QUESTION), eq("vector"), any(), eq(false)))
                .thenThrow(ApiException.unavailable("Schema index"));
        assertThatThrownBy(() -> chat.askAsGuest(QUESTION, requestEnabled))
                .isInstanceOf(ApiException.class);
        verifyNoInteractions(cache);
        verify(retrieval).retrieve(eq(QUESTION), eq("vector"), any(), eq(false));
        verifyNoInteractions(provider, executor);
    }

    @Test
    void sharesOneRetryBudgetAndNeverPromotesUntrustedSqlToInstructions() {
        String invalid = """
                {"status":"SUCCESS","sql":"SELECT student_name FROM academic.student WHERE student_name = 'private-value'",
                 "parameters":[],"clarification":null}
                """;
        when(provider.generate(anyString(), eq(QUESTION))).thenReturn("{}", invalid);
        assertThatThrownBy(() -> chat.askAsGuest(QUESTION, true))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code).isEqualTo("REJECTED"));
        var prompts = ArgumentCaptor.forClass(String.class);
        verify(provider, times(4)).generate(prompts.capture(), eq(QUESTION));
        assertThat(prompts.getAllValues().getFirst()).isEqualTo("rules");
        assertThat(prompts.getValue()).contains("Hardcoded string literals", "Preserve the original user intent")
                .doesNotContain("private-value");
        verify(history).fail(any(), any(), anyLong());
        verifyNoInteractions(executor);
    }

    @ParameterizedTest
    @ValueSource(strings = {"REJECTED", "CLARIFICATION_REQUIRED", "UNAVAILABLE"})
    void stopsOnNonSqlFailures(String code) {
        if (code.equals("UNAVAILABLE")) {
            when(provider.generate(anyString(), anyString())).thenThrow(ApiException.unavailable("Model"));
        } else {
            when(provider.generate(anyString(), anyString())).thenReturn("""
                    {"status":"%s","sql":null,"parameters":[],"clarification":%s}
                    """.formatted(code, code.equals("REJECTED") ? "null" : "\"Which student?\""));
        }
        assertThatThrownBy(() -> chat.askAsGuest(QUESTION, true))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code).isEqualTo(code));
        verify(provider).generate(anyString(), anyString());
        verifyNoInteractions(executor);
    }
}
