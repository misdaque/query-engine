package com.nl2query.query_engine.chat;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import com.nl2query.query_engine.audit.QueryAuditService;
import com.nl2query.query_engine.cache.SqlTemplateCache;
import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.confidence.GenerationConfidence;
import com.nl2query.query_engine.execution.*;
import com.nl2query.query_engine.generation.*;
import com.nl2query.query_engine.model.*;
import com.nl2query.query_engine.retrieval.QueryContextRetriever;
import com.nl2query.query_engine.schema.SchemaCatalogRepository;
import com.nl2query.query_engine.security.RegexIntentGuard;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

import java.util.*;

/** Exercises the retry boundary with a real model response parser and SQL validator. */
class SqlGenerationRetryTest {
    private static final String QUESTION = "List all students";
    private final SqlGenerationProvider provider = mock(SqlGenerationProvider.class, CALLS_REAL_METHODS);
    private final QueryExecutor executor = mock(QueryExecutor.class);
    private final QueryAuditService history = mock(QueryAuditService.class);
    private final QueryEngineProperties settings = mock(QueryEngineProperties.class);
    private final SqlTemplateCache cache = mock(SqlTemplateCache.class);
    private final QueryContextRetriever retrieval = mock(QueryContextRetriever.class);
    private final RationaleProvider rationales = mock(RationaleProvider.class);
    private ChatOrchestrator chat;
    private final Logger logger = (Logger) LoggerFactory.getLogger(ChatOrchestrator.class);
    private final ListAppender<ILoggingEvent> events = new ListAppender<>();

    @BeforeEach
    void setup() {
        events.start();
        logger.addAppender(events);
        var catalog = mock(SchemaCatalogRepository.class);
        var version = new SchemaCatalogRepository.Version(1, 1, "test");
        var access = new SchemaCatalogRepository.Access(version,
                Map.of("academic.student", Map.of("student_name", "varchar", "student_id", "int4", "department_id", "int4"),
                        "academic.department", Map.of("department_id", "int4", "department_name", "varchar")),
                List.of(new com.nl2query.query_engine.schema.SchemaLink(
                        "academic.student", "academic.department", "department_id", "department_id")), Map.of());
        when(catalog.version()).thenReturn(version);
        when(catalog.scope(version)).thenReturn(access);
        when(settings.execution()).thenReturn(new QueryEngineProperties.Execution(1000, 3000));
        when(settings.confidence()).thenReturn(new QueryEngineProperties.Confidence(QueryEngineProperties.ConfidenceMode.OFF));
        when(settings.semanticCache()).thenReturn(new QueryEngineProperties.Semantic(true, true, 3, 0.90, 0.80));
        var embeddings = mock(EmbeddingService.class);
        when(embeddings.lookup(eq(QUESTION), any())).thenReturn(new EmbeddingService.QuestionEmbedding("vector", false));
        when(cache.search(QUESTION, access))
                .thenReturn(new SqlTemplateCache.Search(null, "MISS"));
        when(retrieval.retrieve(QUESTION, "vector", access, true))
                .thenReturn(new QueryContextRetriever.Context(access, List.of(), List.of()));
        when(cache.searchSimilar(eq(QUESTION), any()))
                .thenReturn(new SqlTemplateCache.Search(null, "MISS"));
        var prompts = mock(SqlPromptBuilder.class);
        when(prompts.input(eq(QUESTION), any(), isNull(), any())).thenReturn(QUESTION);
        when(prompts.instructions()).thenReturn("rules");
        when(prompts.input(eq(QUESTION), any(), isNull())).thenReturn(QUESTION);
        when(rationales.rationale(anyString(), any(), any(), any())).thenAnswer(call -> call.getArgument(2));
        chat = new ChatOrchestrator(mock(RedisSessionStore.class), history, catalog, new RegexIntentGuard(),
                embeddings, cache, retrieval, new LlmSqlGenerator(new StructuredSqlStrategy(prompts, new SqlValidator()), provider),
                new SqlValidator(), executor, rationales, settings);
    }

    @Test
    void refinementRepairsOnlyTheMismatchedThresholdAndExecutesOnce() throws Exception {
        var parent = UUID.randomUUID();
        String sql = "SELECT department_id FROM academic.student GROUP BY department_id"
                + " HAVING COUNT(*) >= :minimum AND COUNT(student_name) >= :named";
        var original = new ParameterizedQuery(sql, Map.of("minimum", 3, "named", 10),
                Map.of("minimum", "BIGINT", "named", "BIGINT"));
        var prior = mock(QueryAuditService.Execution.class);
        when(prior.status()).thenReturn("SUCCESS");
        when(prior.executed()).thenReturn(original);
        when(prior.originalQuestion()).thenReturn("Group by department");
        when(history.begin(any(), any(), any(), eq(parent), any())).thenReturn(UUID.randomUUID());
        when(history.get(parent, "user")).thenReturn(prior);
        var catalog = mock(SchemaCatalogRepository.class);
        var version = new SchemaCatalogRepository.Version(1, 1, "test");
        var access = new SchemaCatalogRepository.Access(version,
                Map.of("academic.student", Map.of("department_id", "int4", "student_name", "text")),
                List.of(), Map.of());
        when(catalog.version()).thenReturn(version);
        when(catalog.scope(version)).thenReturn(access);
        when(settings.retrieval()).thenReturn(new QueryEngineProperties.Retrieval(10, 10000, 6));
        when(settings.generation()).thenReturn(mock(QueryEngineProperties.Generation.class));
        var embeddings = mock(EmbeddingService.class);
        when(embeddings.lookup(anyString(), any())).thenReturn(new EmbeddingService.QuestionEmbedding("vector", false));
        when(retrieval.retrieve(anyString(), eq("vector"), eq(access), eq(false)))
                .thenReturn(new QueryContextRetriever.Context(access, List.of(), List.of()));
        var json = new tools.jackson.databind.json.JsonMapper();
        var validator = new SqlValidator();
        var model = new LlmSqlGenerator(new StructuredSqlStrategy(new SqlPromptBuilder(json, settings), validator), provider);
        var service = new ChatOrchestrator(mock(RedisSessionStore.class), history, catalog, new RegexIntentGuard(),
                embeddings, cache, retrieval, model, validator, executor, rationales, settings);
        String response = """
                {"status":"SUCCESS","sql":"%s","clarification":null,"parameters":[
                  {"name":"minimum","type":"INTEGER","value":2},{"name":"named","type":"BIGINT","value":10}]}
                """.formatted(sql);
        when(provider.generate(anyString(), anyString(), any())).thenReturn(response, response.replace("INTEGER","BIGINT"));
        when(executor.execute(any())).thenReturn(new QueryExecutor.Result(List.of("department_id"), List.of(), false));
        var result = service.ask("user", UUID.randomUUID(), "Change the minimum to two", parent, false);
        var inputs = ArgumentCaptor.forClass(String.class);
        verify(provider, times(2)).generate(anyString(), inputs.capture(), any());
        var initial = json.readTree(inputs.getAllValues().getFirst());
        assertThat(initial.at("/refinement/previousParameterTypes/minimum").asString()).isEqualTo("BIGINT");
        assertThat(initial.has("bindingIssue")).isFalse();
        var retry = json.readTree(inputs.getValue());
        assertThat(retry.at("/bindingIssue/parameter").asString()).isEqualTo("minimum");
        assertThat(retry.at("/bindingIssue/expectedType").asString()).isEqualTo("BIGINT");
        assertThat(result.parameters()).containsExactlyInAnyOrderEntriesOf(Map.of("minimum", 2L, "named", 10L));
        assertThat(result.diagnostics().get("bindingIssues").toString()).contains("TYPE_MISMATCH", "attempt=1");
        verify(executor).execute(any());
    }

    @AfterEach
    void detachLogCapture() {
        logger.detachAppender(events);
        events.stop();
    }

    @Test
    void repeatedJoinFailureStopsAfterTargetedRetryEvenWhenAliasesChange() {
        String response = """
                {"status":"SUCCESS","sql":"SELECT s.student_name FROM academic.student s JOIN academic.department d ON s.department_id = d.department_id AND s.student_name IS NULL",
                 "parameters":[],"clarification":null}
                """;
        when(provider.generate(anyString(), anyString(), any())).thenReturn(response,
                response.replace(" s JOIN"," u JOIN").replace("s.","u."));
        assertThatThrownBy(() -> chat.askAsGuest(QUESTION, true)).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.diagnostics.validationFailures()).containsExactly("LINK", "LINK");
            assertThat(e.diagnostics.joinIssues()).hasSize(2);
            assertThat(e.diagnostics.joinIssues().getLast().detail().position()).isEqualTo(1);
        });
        var prompts = ArgumentCaptor.forClass(String.class);
        verify(provider, times(2)).generate(prompts.capture(), anyString(), any());
        assertThat(prompts.getValue()).contains("ON_PREDICATE", "JOIN 1").doesNotContain("academic.student");
        assertThat(events.list).extracting(ILoggingEvent::getFormattedMessage)
                .anySatisfy(line -> assertThat(line).contains("generatedSql=SELECT s.student_name", "ON_PREDICATE"));
        verifyNoInteractions(executor);
    }

    @Test
    void failureLogMasksLiteralsAndPreventsInjectedLines() {
        String sql = "SELECT x FROM demo.data\nWHERE x = 'secret''value' AND y > 123.45 AND z = :value";
        assertThat(RejectedSql.describe(null, 1, "LLM", sql))
                .isEqualTo("SELECT x FROM demo.data WHERE x = ? AND y > ? AND z = :value");
        assertThat(RejectedSql.describe(null, 1, "LLM", sql + " -- secret")).isEqualTo("[redacted]");
        assertThat(RejectedSql.describe(null, 1, "LLM", "untrusted response")).isEqualTo("[unavailable]");
    }

    @Test
    void logsOnlyTheExecutedTemplateAndSafeRetryDetails() {
        var id = UUID.randomUUID();
        when(history.begin(any(), any(), any(), isNull(), any())).thenReturn(id);
        when(settings.generation()).thenReturn(mock(QueryEngineProperties.Generation.class));
        when(provider.generate(anyString(), anyString(), any())).thenReturn("rejected-private-text", """
                {"status":"SUCCESS","sql":"SELECT student_name FROM academic.student WHERE student_name = :private_name LIMIT 873",
                 "parameters":[{"name":"private_name","type":"VARCHAR","value":"private-value"}],"clarification":null}
                """);
        when(executor.execute(any())).thenReturn(new QueryExecutor.Result(
                List.of("student_name"), List.of(List.of("private-result")), false));
        chat.askAsGuest(QUESTION, true);
        assertThat(events.list).extracting(ILoggingEvent::getFormattedMessage).satisfiesExactly(
                retry -> assertThat(retry).contains("Query retry", id.toString(), "reason=FORMAT")
                        .doesNotContain("private", QUESTION),
                executed -> assertThat(executed).contains("Query executed", id.toString(), "source=LLM_GENERATED",
                        "SELECT student_name FROM academic.student WHERE student_name = ? LIMIT ?")
                        .doesNotContain("private", QUESTION, "LIMIT 873"));
    }

    @ParameterizedTest
    @CsvSource({"MISSING_RELATIONSHIP,MODEL_MISSING_RELATIONSHIP,connect",
            "untrusted-private-reason,MODEL_UNSPECIFIED,without giving a reason"})
    void onlyKnownModelReasonsReachTheUserAndLog(String reason, String expectedCode, String message) {
        when(provider.generate(anyString(), anyString(), any())).thenReturn("""
                {"status":"REJECTED","reason":"%s","sql":null,"parameters":[],"clarification":null}
                """.formatted(reason));
        assertThatThrownBy(() -> chat.askAsGuest(QUESTION, true)).isInstanceOf(ApiException.class)
                .hasMessageContaining(message).hasMessageNotContaining("private");
        assertThat(events.list).singleElement().satisfies(event -> assertThat(event.getFormattedMessage())
                .contains("stage=GENERATION", "code=REJECTED", "reason=" + expectedCode)
                .doesNotContain("private", QUESTION));
        verifyNoInteractions(executor);
    }

    @Test
    void zeroRetriesStillMakesOneGenerationAttempt() {
        when(settings.execution()).thenReturn(new QueryEngineProperties.Execution(1000, 3000, 0,
                QueryEngineProperties.SqlBudget.DEFAULT));
        when(provider.generate(anyString(), anyString(), any())).thenReturn(" ");
        assertThatThrownBy(() -> chat.askAsGuest(QUESTION, true)).isInstanceOf(ApiException.class);
        verify(provider).generate(anyString(), anyString(), any());
        verifyNoInteractions(executor);
    }

    @Test
    void emptyAnswerExplainsFailureAfterRetries() {
        when(provider.generate(anyString(), anyString(), any())).thenReturn(" ");
        assertThatThrownBy(() -> chat.askAsGuest(QUESTION, true)).isInstanceOf(ApiException.class)
                .hasMessageContaining("empty answer");
        verify(provider, times(4)).generate(anyString(), anyString(), any());
        verifyNoInteractions(executor);
    }

    @ParameterizedTest
    @CsvSource({"true,false", "false,true"})
    void eitherSwitchCanBypassAllSqlReads(boolean serverEnabled, boolean requestEnabled) {
        when(settings.semanticCache()).thenReturn(new QueryEngineProperties.Semantic(serverEnabled, true, 3, 0.90, 0.80));
        when(retrieval.retrieve(eq(QUESTION), eq("vector"), any(), eq(false)))
                .thenThrow(ApiException.unavailable("Schema index"));
        assertThatThrownBy(() -> chat.askAsGuest(QUESTION, requestEnabled))
                .isInstanceOf(ApiException.class);
        verifyNoInteractions(cache);
        verify(retrieval).retrieve(eq(QUESTION), eq("vector"), any(), eq(false));
        verifyNoInteractions(provider, executor);
    }

    @Test
    void onlyTheSuccessfulAttemptCanExplainTheResult() {
        var providerSettings = mock(QueryEngineProperties.Generation.class);
        when(settings.generation()).thenReturn(providerSettings);
        when(providerSettings.model()).thenReturn("test");
        var raw = """
                {"status":"SUCCESS","sql":"SELECT student_name FROM academic.student","parameters":[],
                "clarification":null,"rationale":{"approach":"LIST","why":"Student names identify each person on the list."}}
                """;
        when(provider.generate(anyString(), eq(QUESTION), any())).thenReturn(
                raw.replace("student_name", "missing").replace("Student names", "Rejected names"), raw);
        when(executor.execute(any())).thenReturn(new QueryExecutor.Result(List.of("student_name"), List.of(), false));
        when(settings.confidence()).thenReturn(new QueryEngineProperties.Confidence(QueryEngineProperties.ConfidenceMode.OBSERVE));
        when(providerSettings.profile()).thenReturn(QueryEngineProperties.Profile.STRUCTURED_JSON);
        doAnswer(inv -> {
            String content = provider.generate(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2));
            double probability = content.contains("missing") ? 0.10 : 0.90;
            var field = new GenerationConfidence.Field(probability, 1, 1, 1, Math.log(probability), probability, probability);
            return new GenerationOutput(content, new GenerationConfidence("TEST", field, Map.of(), null));
        }).when(provider).generateOutput(anyString(), anyString(), any());
        var response = chat.askAsGuest(QUESTION, true);
        assertThat(response.confidence()).isNull();
        var audit = ArgumentCaptor.forClass(GenerationConfidence.Audit.class);
        verify(history).success(any(), any(), any(), any(), any(), any(), any(), any(), any(), audit.capture(),
                anyInt(), anyLong(), anyLong());
        assertThat(audit.getValue().sql().score()).isEqualTo(0.90);
        assertThat(response.explanation().rationale()).isEqualTo("Student names identify each person on the list.");
        verify(provider, times(2)).generate(anyString(), eq(QUESTION), any());
        verify(executor).execute(any());
    }

    @Test
    void bindsDepartmentNameInsideGeneratedLookupOnFirstAttempt() {
        when(settings.generation()).thenReturn(mock(QueryEngineProperties.Generation.class));
        when(provider.generate(anyString(), anyString(), any())).thenReturn("""
                {"status":"SUCCESS","sql":"SELECT student_id, student_name FROM academic.student WHERE department_id IN (SELECT department_id FROM academic.department WHERE department_name = 'Computer Science')",
                 "parameters":[],"clarification":null}
                """);
        when(executor.execute(any())).thenReturn(new QueryExecutor.Result(
                List.of("student_id", "student_name"), List.of(), false));
        chat.askAsGuest(QUESTION, true);
        verify(provider).generate(anyString(), anyString(), any());
        verify(executor).execute(any());
    }

    @Test
    void sharesOneRetryBudgetAndNeverPromotesUntrustedSqlToInstructions() {
        String invalid = """
                {"status":"SUCCESS","sql":"SELECT student_name FROM academic.student WHERE student_name = 'private-value'",
                 "parameters":[{"name":"name","type":"VARCHAR","value":"private-value"}],"clarification":null}
                """;
        when(provider.generate(anyString(), eq(QUESTION), any())).thenReturn("{}", invalid);
        assertThatThrownBy(() -> chat.askAsGuest(QUESTION, true))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code).isEqualTo("REJECTED");
                    assertThat(e.diagnostics.validationFailures()).containsExactly("FORMAT", "BINDING", "BINDING", "BINDING");
                    assertThat(e.getMessage()).doesNotContain("private-value", "SQL");
                });
        var prompts = ArgumentCaptor.forClass(String.class);
        verify(provider, times(4)).generate(prompts.capture(), eq(QUESTION), any());
        assertThat(prompts.getAllValues().getFirst()).startsWith("rules")
                .contains("Additional supported aggregate expressions").doesNotContain("failed validation");
        assertThat(prompts.getAllValues()).allSatisfy(prompt ->
                assertThat(prompt).doesNotContain("private-value", "academic.student"));
        assertThat(prompts.getValue()).contains("Supply exactly the referenced names", "Preserve the original user intent")
                .doesNotContain("private-value");
        verify(history).fail(any(), any(), anyLong());
        assertThat(events.list).extracting(ILoggingEvent::getFormattedMessage)
                .filteredOn(line -> line.startsWith("Generated query rejected")).hasSize(3)
                .allSatisfy(line -> assertThat(line).contains("reason=BINDING", "Supply exactly the referenced names",
                        "UNUSED_PARAMETER", "parameter=name").doesNotContain("private-value", "sql="));
        assertThat(events.list).extracting(ILoggingEvent::getFormattedMessage)
                .last().asString().contains("stage=GENERATION", "reason=BINDING", "attempts=4");
        verifyNoInteractions(executor);
    }

    @ParameterizedTest
    @ValueSource(strings = {"REJECTED", "CLARIFICATION_REQUIRED", "UNAVAILABLE"})
    void stopsOnNonSqlFailures(String code) {
        if (code.equals("UNAVAILABLE")) {
            when(provider.generate(anyString(), anyString(), any())).thenThrow(ApiException.unavailable("Model"));
        } else {
            when(provider.generate(anyString(), anyString(), any())).thenReturn("""
                    {"status":"%s","sql":null,"parameters":[],"clarification":%s}
                    """.formatted(code, code.equals("REJECTED") ? "null" : "\"Which student?\""));
        }
        assertThatThrownBy(() -> chat.askAsGuest(QUESTION, true))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code).isEqualTo(code);
                    assertThat(e.diagnostics.failureStage()).isEqualTo("GENERATION");
                    assertThat(e.diagnostics.generationAttempts()).isOne();
                    assertThat(e.diagnostics.validationFailures()).isEmpty();
                });
        verify(provider).generate(anyString(), anyString(), any());
        assertThat(events.list).singleElement().satisfies(event -> assertThat(event.getFormattedMessage())
                .doesNotContain("Which student?", QUESTION));
        verifyNoInteractions(executor);
    }

    @Test
    void explanationOutageStillReturnsVerifiedStepsWithoutReexecutingSql() {
        when(settings.generation()).thenReturn(mock(QueryEngineProperties.Generation.class));
        when(provider.generate(anyString(), eq(QUESTION), any())).thenReturn("""
                {"status":"SUCCESS","sql":"SELECT student_name FROM academic.student","parameters":[],"clarification":null}
                """);
        when(executor.execute(any())).thenReturn(new QueryExecutor.Result(List.of("student_name"), List.of(), false));
        doThrow(ApiException.unavailable("explanation")).when(rationales).rationale(anyString(), any(), any(), any());
        var response = chat.askAsGuest(QUESTION, true);
        assertThat(response.diagnostics()).containsEntry("rationaleUnavailable", true);
        assertThat(response.explanation().steps()).isNotEmpty();
        assertThat(response.explanation().rationale()).isNull();
        verify(executor).execute(any());
        verify(provider).generate(anyString(), eq(QUESTION), any());
    }
}
