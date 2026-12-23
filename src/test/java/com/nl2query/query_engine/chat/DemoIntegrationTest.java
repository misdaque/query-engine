package com.nl2query.query_engine.chat;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.nl2query.query_engine.cache.*;
import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.execution.*;
import com.nl2query.query_engine.generation.StructuredResponseParser;
import com.nl2query.query_engine.model.*;
import com.nl2query.query_engine.retrieval.QueryContextRetriever.Candidate;
import com.nl2query.query_engine.retrieval.QueryContextRetriever.Context;
import com.nl2query.query_engine.schema.SchemaCatalogRepository;
import com.nl2query.query_engine.schema.SchemaSynchronizationService;
import com.nl2query.query_engine.usage.TokenUsage;
import com.nl2query.query_engine.usage.TokenUsageRecorder;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.Resource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.net.http.*;
import java.util.*;

/**
 * Runs the local API against disposable PostgreSQL databases and Redis with controlled model
 * responses. It exercises schema sync, SQL execution, feedback, cache reuse, refinement, and
 * failure handling.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "nl2sql.execution.max-rows=2",
            "nl2sql.confidence.mode=DISPLAY",
            "nl2sql.provider.embedding=test-vector",
            "nl2sql.provider.model=test-sql",
            "nl2sql.session.max-messages=6",
            "nl2sql.knowledge-db.url=jdbc:postgresql://localhost:5432/nltest_k_${NLTEST_SUFFIX}",
            "nl2sql.business-db.url=jdbc:postgresql://localhost:5432/nltest_b_${NLTEST_SUFFIX}"
        })
@EnabledIfEnvironmentVariable(named = "NLTEST_SUFFIX", matches = "[a-z0-9]{6,16}")
class DemoIntegrationTest {
    @MockitoBean EmbeddingProvider embeddingProvider;
    @MockitoBean SqlGenerationProvider provider;
    @Autowired com.nl2query.query_engine.confidence.StructuredConfidenceScorer scorer;
    @Autowired JsonMapper json;
    @Autowired com.nl2query.query_engine.config.QueryEngineProperties settings;
    @Autowired SqlTemplateCache semantic;
    @Autowired SchemaCatalogRepository catalog;
    @Autowired EmbeddingService embeddingService;
    @Autowired SqlValidator validator;
    @Value("classpath:legacy-generation-prompt.txt")
    Resource historicalPrompt;
    @Autowired QueryExecutor executor;
    @Autowired RedisSessionStore conversations;
    @Autowired org.springframework.data.redis.core.StringRedisTemplate redis;
    @Autowired SchemaSynchronizationService sync;

    @Autowired
    @Qualifier("knowledgeJdbcTemplate")
    JdbcTemplate db;

    @Value("${local.server.port}")
    int port;

    private final HttpClient client = HttpClient.newHttpClient();
    String session;
    final String user = "demo-user";

    JsonNode call(String path, Object body, int status) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (body != null)
            request.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode())
                .as(
                        path
                                + " "
                                + response.body()
                                        .substring(0, Math.min(300, response.body().length())))
                .isEqualTo(status);
        return status == 200 || status == 422 ? json.readTree(response.body()) : null;
    }

    JsonNode ask(String question, int status) throws Exception {
        return call(
                "/api/v1/chat/query",
                Map.of("userId", user, "sessionId", session, "question", question),
                status);
    }

    JsonNode rate(JsonNode answer, int rating) throws Exception {
        return call(
                "/api/v1/queries/" + answer.get("queryId").asString() + "/feedback",
                Map.of("userId", user, "rating", rating),
                200);
    }

    @Test
    void endToEnd() throws Exception {
        assertThat(db.queryForObject("select current_database()", String.class))
                .startsWith("nltest_k_");
        assertThat(db.queryForObject("select count(*) from query_history", Integer.class)).isZero();
        when(embeddingProvider.embed(anyList(), any()))
                .thenAnswer(
                        inv -> {
                            TokenUsageRecorder usage = inv.getArgument(1);
                            usage.record("FIXTURE", "test-vector", TokenUsage.reported(7L, 0L, 7L));
                            List<String> texts = inv.getArgument(0);
                            return texts.stream()
                                    .map(
                                            text -> {
                                                float[] v = new float[1536];
                                                v[0] = 1;
                                                if (text.endsWith("above 100000")) {
                                                    v[0] = 4;
                                                    v[1] = 3; // cosine similarity 0.80 to the original
                                                } else if (text.endsWith("above 1 lakh")) {
                                                    v[0] = 3;
                                                    v[1] = 4; // 0.60
                                                }
                                                return v;
                                            })
                                    .toList();
                        });
        when(provider.generateOutput(anyString(), anyString(), any())).thenAnswer(inv -> {
            String content = provider.generate(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2));
            var entries = json.createArrayNode();
            for (byte b : content.getBytes(StandardCharsets.UTF_8))
                entries.addObject().put("logprob", -0.25).putArray("bytes").add(Byte.toUnsignedInt(b));
            return new GenerationOutput(content, scorer.score(content, entries, 1500));
        });
        when(provider.generate(anyString(), anyString(), any()))
                .thenAnswer(
                        inv -> {
                            TokenUsageRecorder usage = inv.getArgument(2);
                            usage.record("FIXTURE", "test-sql", TokenUsage.reported(100L, 12L, 112L));
                            var input = json.readTree((String) inv.getArgument(1));
                            assertThat(input.has("canonicalEmployeeQuery") || input.has("studentPercentage")).isFalse();
                            String question = input.get("question").asString();
                            if (question.contains("lakh")) {
                                assertThat(input.path("businessRules").toString())
                                        .contains("Multiply by 100000").doesNotContain("Student", "loan");
                            }
                            if (question.equals("Show employee parking spaces"))
                                return """
                                        {"status":"REJECTED","reason":"MISSING_DATA","sql":null,
                                         "parameters":[],"clarification":null,"rationale":null}
                                        """;
                            if (!input.has("refinement") && question.contains("earning")) {
                                String fields = question.startsWith("Count") ? "COUNT(*)" : "employee_id, employee_name";
                                String operator = question.contains("less") ? "<" : ">";
                                var response = json.createObjectNode().put("status", "SUCCESS").putNull("clarification")
                                        .put("sql", "SELECT " + fields + " FROM hr.employee123 WHERE salary "
                                                + operator + " :salary");
                                response.putArray("parameters").addObject().put("name", "salary").put("type", "NUMERIC")
                                        .put("value", question.contains("2 lakh") ? 200000 : 100000);
                                response.putObject("rationale").put("approach", "FILTER")
                                        .put("why", "The salary cutoff determines which employees qualify.");
                                return json.writeValueAsString(response);
                            }
                            if (input.has("refinement"))
                                return success(
                                        "SELECT employee_id, employee_name FROM hr.employee123"
                                                + " WHERE salary > :salary AND employment_status ="
                                                + " :status",
                                        List.of(
                                                Map.of(
                                                        "name", "salary", "type", "NUMERIC",
                                                        "value", 100000),
                                                Map.of(
                                                        "name", "status", "type", "VARCHAR",
                                                        "value", "ACTIVE")));
                            if (input.get("question").asString().contains("marks")) {
                                assertThat(input.get("schema").size()).isEqualTo(7);
                                assertThat(input.get("joins").size()).isEqualTo(9);
                                assertThat(input.path("primaryKeys").path("academic.marks").asString())
                                        .isEqualTo("marks_id");
                                assertThat(input.get("joins").toString())
                                        .contains("academic.marks.student_id = academic.student.student_id");
                                return success(
                                        "SELECT AVG(m.marks_obtained) AS average_marks FROM"
                                                + " academic.marks m JOIN academic.student s ON"
                                                + " m.student_id = s.student_id JOIN"
                                                + " academic.department d ON s.department_id ="
                                                + " d.department_id WHERE d.department_name ="
                                                + " :department",
                                        List.of(
                                                Map.of(
                                                        "name",
                                                        "department",
                                                        "type",
                                                        "VARCHAR",
                                                        "value",
                                                        "Computer Science")));
                            }
                            return "{\"status\":\"CLARIFICATION_REQUIRED\",\"sql\":null,\"parameters\":[],\"clarification\":\"Which"
                                       + " metric?\"}";
                        });

        assertThat(call("/v3/api-docs", null, 200).get("paths").size()).isGreaterThanOrEqualTo(10);
        call("/swagger-ui.html", null, 302);
        var diagnostics = call("/api/v1/diagnostics", null, 200);
        assertThat(diagnostics.path("embeddingModel").asString()).isEqualTo("test-vector");
        assertThat(diagnostics.path("generationProfile").asString()).isEqualTo("STRUCTURED_JSON");
        assertThat(diagnostics.path("explanationMode").asString()).isEqualTo("INLINE");
        assertThat(diagnostics.path("model").asString()).isEqualTo("test-sql");
        assertThat(diagnostics.path("explanationModel").asString()).isEqualTo("test-sql");
        assertThat(diagnostics.path("semanticCacheReadsEnabled").asBoolean()).isTrue();
        assertThat(diagnostics.path("redis").asBoolean()).isTrue();
        assertThat(diagnostics.path("business").asString()).startsWith("nltest_b_");
        var report = call("/api/v1/admin/schema/sync", Map.of(), 200);
        assertThat(report.get("tables").asInt()).isEqualTo(18);
        assertThat(report.get("columns").asInt()).isEqualTo(77);
        assertThat(sync.sync().unchanged()).isTrue();
        assertThat(
                        db.queryForObject(
                                "select count(*) from schema_relationship where is_approved",
                                Integer.class))
                .isEqualTo(17);
        assertThat(db.queryForObject("select count(*) from schema_embeddings", Integer.class))
                .isEqualTo(18);
        session = call("/api/v1/sessions", Map.of("userId", user), 200).get("sessionId").asString();
        var current = catalog.version();
        var policy = catalog.access(current);
        checkStudentRowCounts(policy);
        var teaching = new ParameterizedQuery(
                "SELECT t.teacher_name, c.course_name, s.student_name, m.marks_obtained"
                        + " FROM academic.teachers t"
                        + " JOIN academic.course_offerings o ON t.teachers_id = o.teachers_id"
                        + " JOIN academic.courses c ON o.course_id = c.course_id"
                        + " JOIN academic.enrollments e ON o.offering_id = e.offering_id"
                        + " JOIN academic.student s ON e.student_id = s.student_id"
                        + " JOIN academic.marks m ON e.enrollment_id = m.enrollment_id"
                        + " WHERE o.academic_year = :year",
                Map.of("year", 2026), Map.of("year", "INTEGER"));
        assertThat(executor.execute(validator.validate(teaching, policy)).rows())
                .containsExactly(List.of("Test Teacher", "Math", "Test A", new java.math.BigDecimal("90.00")));
        var ordersByCity = new ParameterizedQuery(
                "SELECT c.city, COUNT(o.order_id) AS order_count FROM sales.orders o"
                        + " JOIN sales.customers c ON o.customer_id = c.customer_id GROUP BY c.city",
                Map.of(), Map.of());
        var cities = executor.execute(validator.validate(ordersByCity, policy));
        assertThat(cities.columns()).containsExactly("city", "order_count");
        assertThat(cities.truncated()).isTrue();

        var loanCount = new ParameterizedQuery(
                "SELECT COUNT(*) FROM library.loans l"
                        + " JOIN library.books b ON l.book_id = b.book_id"
                        + " JOIN library.authors a ON b.author_id = a.author_id"
                        + " JOIN library.members m ON l.member_id = m.member_id"
                        + " JOIN library.branches r ON l.branch_id = r.branch_id",
                Map.of(), Map.of());
        var loans = executor.execute(validator.validate(loanCount, policy));
        assertThat(loans.rows().getFirst().getFirst()).isEqualTo(5000L);

        var all = new ParameterizedQuery("SELECT employee_id FROM hr.employee123", Map.of(), Map.of());
        var capped = executor.execute(validator.validate(all, policy));
        assertThat(capped.truncated()).isTrue();
        assertThat(capped.rows()).hasSize(2);
        String original = "Show employees earning more than 1 lakh";
        // Bypassing reads must still publish a reusable template after approval.
        var first = call("/api/v1/chat/query", Map.of("userId", user, "sessionId", session,
                "question", original, "readSemanticCache", false), 200);
        assertCacheBypassed(first);
        assertThat(first.at("/diagnostics/selectedRuleKeys").toString())
                .contains("hr.salary-lakh").doesNotContain("academic");
        assertThat(first.get("source").asString()).isEqualTo("LLM_GENERATED");
        assertThat(first.get("rowCount").asInt()).isEqualTo(2);
        assertThat(first.at("/explanation/rationale").asString()).contains("salary cutoff");
        assertThat(first.at("/explanation/steps").toString()).contains("Employee records", "100,000");
        var saved = call("/api/v1/queries/" + first.get("queryId").asString() + "?userId=" + user, null, 200);
        assertThat(saved.get("explanation")).isEqualTo(first.get("explanation"));
        assertThat(first.at("/diagnostics/tokenUsage/totalTokens").asInt()).isEqualTo(119);
        assertThat(saved.at("/diagnostics/tokenUsage")).isEqualTo(first.at("/diagnostics/tokenUsage"));
        String confidenceSql = "select query_signature->'generationConfidence' from query_history where query_id=?";
        var observed = json.readTree(db.queryForObject(confidenceSql, String.class,
                UUID.fromString(first.get("queryId").asString())));
        assertThat(observed.path("status").asString()).isEqualTo("AVAILABLE");
        assertThat(observed.path("completeBindings").asInt()).isOne();
        assertThat(observed.path("weakestCompleteBinding").asDouble()).isCloseTo(Math.exp(-0.25), within(1e-12));
        assertThat(first.at("/confidence/status").asString()).isEqualTo("AVAILABLE");
        assertThat(first.at("/confidence/sql/score").asDouble()).isCloseTo(Math.exp(-0.25), within(1e-12));
        assertThat(first.at("/confidence/parameters/salary/score").asDouble()).isCloseTo(Math.exp(-0.25), within(1e-12));
        assertThat(first.toString()).doesNotContain("generationConfidence", "weakestCompleteBinding");
        assertThat(saved.toString()).doesNotContain("generationConfidence", "weakestCompleteBinding");
        var feedback = rate(first, 5);
        assertThat(feedback.toString()).contains("INDEXED", "ACTIVE");
        assertThat(rate(first, 5)).isEqualTo(feedback);
        assertThat(db.queryForObject("select count(*) from query_embeddings where source_query_id=?",
                Integer.class, UUID.fromString(first.get("queryId").asString()))).isOne();
        // The same question now has a hit. Bypass it without disabling reuse for other requests.
        var guest = call("/api/v1/chat/query/guest",
                Map.of("question", original, "readSemanticCache", false), 200);
        assertCacheBypassed(guest);
        assertThat(guest.at("/diagnostics/tokenUsage/embeddingCache").asString()).isEqualTo("HIT");
        assertThat(guest.at("/diagnostics/tokenUsage/totalTokens").asInt()).isEqualTo(112);
        assertThat(guest.get("source").asString()).isEqualTo("LLM_GENERATED");
        var enabled = call("/api/v1/chat/query/guest",
                Map.of("question", original, "readSemanticCache", true), 200);
        // An indexed five-star approval is shared across session and guest users.
        assertThat(enabled.get("source").asString()).isEqualTo("EXACT_CACHE");
        var cached = json.readTree(db.queryForObject(confidenceSql, String.class,
                UUID.fromString(enabled.get("queryId").asString())));
        assertThat(cached.path("status").asString()).isEqualTo("NOT_APPLICABLE");
        assertThat(cached.path("sql").isNull()).isTrue();
        assertThat(enabled.at("/confidence/status").asString()).isEqualTo("NOT_APPLICABLE");
        assertThat(enabled.at("/confidence/sql").isNull()).isTrue();
        var exactReplay = ask(original, 200);
        assertThat(exactReplay.get("source").asString()).isEqualTo("EXACT_CACHE");
        assertThat(exactReplay.at("/diagnostics/tokenUsage/embeddingCache").asString()).isEqualTo("SKIPPED");
        assertThat(exactReplay.at("/diagnostics/tokenUsage/totalTokens").asInt()).isZero();
        var rebound = ask("List employees earning above 200000", 200);
        assertThat(rebound.get("source").asString()).isEqualTo("SEMANTIC_CACHE");
        assertThat(rebound.at("/diagnostics/tokenUsage/totalTokens").asInt()).isEqualTo(7);
        assertThat(rebound.at("/diagnostics/tokenUsage/embeddingCache").asString()).isEqualTo("MISS");
        assertThat(rebound.get("templateId")).isEqualTo(feedback.get("templateId"));
        assertThat(rebound.get("similarityScore").asDouble()).isEqualTo(1);
        assertThat(rebound.at("/parameters/salary").asInt()).isEqualTo(200000);
        assertThat(rebound.get("rowCount").asInt()).isOne();
        assertThat(rebound.at("/diagnostics/llmInvoked").asBoolean()).isFalse();
        assertThat(rebound.at("/diagnostics/generationAttempts").asInt()).isZero();
        var audit = call("/api/v1/queries/" + rebound.get("queryId").asString() + "?userId=" + user, null, 200);
        assertThat(audit.get("similarityScore").asDouble()).isEqualTo(1);
        var repeat = ask("List staff earning above 2 lakh", 200);
        assertThat(repeat.get("source").asString()).isEqualTo("LLM_GENERATED");
        assertThat(repeat.get("parameters").get("salary").asInt()).isEqualTo(200000);
        assertThat(repeat.get("rowCount").asInt()).isEqualTo(1);
        assertThat(repeat.get("explanation").toString()).contains("200,000")
                .doesNotContain("100,000");
        verify(provider, times(3)).generate(anyString(), anyString(), any());
        var example = ask("Show employees earning above 100000", 200);
        assertThat(example.get("source").asString()).isEqualTo("LLM_GENERATED");
        assertThat(example.at("/diagnostics/exampleCount").asInt()).isOne();
        var below = ask("Show employees earning above 1 lakh", 200);
        assertThat(below.get("source").asString()).isEqualTo("LLM_GENERATED");
        assertThat(below.at("/diagnostics/exampleCount").asInt()).isZero();
        var other = call("/api/v1/chat/query/guest",
                Map.of("question", "List employees earning above 2 lakh"), 200);
        assertThat(other.get("source").asString()).isEqualTo("SEMANTIC_CACHE");
        assertThat(other.at("/parameters/salary").asInt()).isEqualTo(200000);
        assertThat(rate(repeat, 5).get("templateId")).isEqualTo(feedback.get("templateId"));
        assertThat(db.queryForObject("select acceptance_count from sql_templates", Integer.class))
                .isEqualTo(2);
        var exact = semantic.search(original, policy);
        assertThat(exact.outcome()).isEqualTo("EXACT_MATCH");
        assertThat(exact.hit().query().values().get("salary").toString()).isEqualTo("100000");
        assertThat(semantic.search("List staff earning above 2 lakh", policy).hit()
                .query().values().get("salary").toString()).isEqualTo("200000");
        assertThat(semantic.search(original, policy.restrict(Set.of("academic.student"))).hit()).isNull();
        var stale = new SchemaCatalogRepository.Version(current.schema(), current.policy() + 1, current.model());
        assertThat(semantic.search(original, catalog.access(stale)).hit()).isNull();
        var changedModel = new SchemaCatalogRepository.Version(current.schema(), current.policy(), "another-model");
        assertThat(semantic.search(original, catalog.access(changedModel)).hit()).isNull();
        db.update("update sql_templates set sql_template=replace(sql_template,'>','<')");
        assertThat(semantic.search(original, policy).hit()).isNull();
        db.update("update sql_templates set sql_template=replace(sql_template,'<','>')");
        var less = ask("Show employees earning less than 1 lakh", 200);
        assertThat(less.get("source").asString()).isEqualTo("LLM_GENERATED");
        assertThat(less.get("rowCount").asInt()).isOne();
        assertThat(
                        ask("Count employees earning more than 1 lakh", 200)
                                .get("rows")
                                .get(0)
                                .get(0)
                                .asInt())
                .isEqualTo(2);
        assertThat(less.get("diagnostics").get("exampleCount").asInt()).isOne();
        var lowerId = UUID.fromString(rate(less, 5).get("templateId").asString());
        var wrongOperator = new Candidate(exact.hit().templateId(), original, first.get("sql").asString(), 0.99);
        var atThreshold = new Candidate(lowerId, "Show employees earning less than 1 lakh",
                less.get("sql").asString(), 0.90);
        var ranked = new Context(policy, List.of(), List.of(wrongOperator, atThreshold));
        var lower = semantic.searchSimilar("List employees earning below 200000", ranked);
        assertThat(lower.similarity()).isEqualTo(0.90);
        assertThat(lower.hit().templateId()).isEqualTo(lowerId);
        assertThat(lower.hit().query().values().get("salary").toString()).isEqualTo("200000");
        var justBelow = new Candidate(lowerId, atThreshold.question(), atThreshold.sql(), 0.89999);
        assertThat(semantic.searchSimilar("List employees earning below 200000",
                new Context(policy, List.of(), List.of(justBelow))).hit()).isNull();
        var academic = ask("Average marks of students in the Computer Science department", 200);
        assertThat(academic.get("rows").get(0).get(0).asDouble()).isEqualTo(85);
        // A failed publication rolls back and the same feedback task can be retried.
        db.update(
                "update query_history set executed_sql='SELECT * FROM academic.marks' where"
                    + " query_id=?",
                UUID.fromString(academic.get("queryId").asString()));
        assertThat(rate(academic, 5).get("status").asString()).isEqualTo("FAILED");
        db.update(
                "update query_history set executed_sql=generated_sql where query_id=?",
                UUID.fromString(academic.get("queryId").asString()));
        assertThat(rate(academic, 5).toString()).contains("ACTIVE");
        var replay = ask("Average marks of students in the Computer Science department", 200);
        assertThat(replay.get("source").asString()).isEqualTo("EXACT_CACHE");
        assertThat(replay.get("rows")).isEqualTo(academic.get("rows"));
        assertThat(replay.at("/diagnostics/selectedTables").toString())
                .contains("academic.marks", "academic.student", "academic.department");
        ask("Delete all employees", 422);
        assertThat(ask("Show top students", 422).path("message").asString()).isEqualTo("Which metric?");
        var unavailable = ask("Show employee parking spaces", 422);
        assertThat(unavailable.path("code").asString()).isEqualTo("REJECTED");
        assertThat(unavailable.path("message").asString()).contains("available data", "records and fields");
        assertThat(unavailable.at("/diagnostics/failureStage").asString()).isEqualTo("GENERATION");
        var rejectedHistory = call("/api/v1/queries/" + unavailable.get("queryId").asString() + "?userId=" + user, null, 200);
        assertThat(rejectedHistory.get("errorMessage")).isEqualTo(unavailable.get("message"));
        var path = "/api/v1/sessions/" + session + "/messages?userId=";
        call(path + "other", null, 404);
        var messages = call(path + user, null, 200);
        assertThat(messages.size()).isEqualTo(6);
        assertThat(messages.toString()).doesNotContain("Example C", "\"rows\"");
        var rejected = ask(original, 200);
        assertThat(rate(rejected, 2).toString()).contains("CORRECTION_REQUIRED");
        var refined =
                call(
                        "/api/v1/queries/" + rejected.get("queryId").asString() + "/refine",
                        Map.of(
                                "userId",
                                user,
                                "sessionId",
                                session,
                                "correction",
                                "Exclude inactive employees",
                                "readSemanticCache", false),
                        200);
        assertCacheBypassed(refined);
        assertThat(refined.get("source").asString()).isEqualTo("FEEDBACK_CORRECTED");
        assertThat(refined.get("rowCount").asInt()).isOne();
        assertThat(refined.at("/explanation/steps").toString()).contains("ACTIVE", "100,000");
        assertThat(semantic.search(original, policy).hit()).isNull();
        assertThat(redis.getExpire("session:{" + user + ":" + session + "}")).isBetween(1L, 1800L);
        checkSharedMarksThreshold();
        checkConflictingApprovals();
        conversations.activity(user, UUID.fromString(session), "delete", null);
        call(path + user, null, 404);

        checkStudentQueryCorrection();
        checkPercentageAndRejection();

        // Force a cache miss and simulate a provider outage in this disposable database.
        db.update("update schema_embeddings set is_active=false");
        doThrow(ApiException.unavailable("test provider")).when(embeddingProvider).embed(anyList(), any());
        assertThat(rate(refined, 5).get("templateStatus").asString()).isEqualTo("EXAMPLE_ONLY");
        assertThatThrownBy(sync::sync).isInstanceOf(ApiException.class);
        assertThat(catalog.version()).isEqualTo(current);
        assertThatThrownBy(() -> embeddingService.question("unseen")).isInstanceOf(ApiException.class);

        String approved = "Average marks of students in the Computer Science department";
        assertThat(semantic.search(approved, policy).hit()).isNotNull();
        db.update("update business_rule set priority = priority + 1 where rule_key = 'academic.average'");
        assertThat(catalog.version().policy()).isGreaterThan(current.policy());
        assertThat(semantic.search(approved, catalog.access(catalog.version())).hit()).isNull();
    }

    private void assertCacheBypassed(JsonNode answer) {
        var diagnostics = answer.get("diagnostics");
        assertThat(diagnostics.get("cacheOutcome").asString()).isEqualTo("DISABLED");
        assertThat(diagnostics.get("semanticSearchMs").asLong()).isZero();
        assertThat(diagnostics.get("semanticCandidates").size()).isZero();
        assertThat(diagnostics.get("exampleCount").asInt()).isZero();
        assertThat(diagnostics.get("selectedChunks").size()).isPositive();
        assertThat(diagnostics.get("llmInvoked").asBoolean()).isTrue();
        assertThat(answer.get("templateId").isNull()).isTrue();
    }

    private void checkStudentRowCounts(SchemaCatalogRepository.Access policy) throws java.io.IOException {
        // Execute the historical examples against the disposable database.
        var examples = historicalPrompt.getContentAsString(StandardCharsets.UTF_8).lines()
                .filter(line -> line.startsWith("{") && line.contains("academic.student"))
                .map(StructuredResponseParser::parse)
                .toList();
        assertThat(examples).hasSize(3);
        for (var example : examples) {
            if (example.sql().contains("HAVING")) {
                assertThatThrownBy(() -> validator.validate(example, policy))
                        .isInstanceOf(SqlCandidateException.class);
                continue;
            }
            var result = executor.execute(validator.validate(example, policy));
            assertThat(result.truncated()).isFalse();
            if (example.sql().contains("INNER JOIN")) {
                assertThat(result.rows()).containsExactlyInAnyOrder(
                        List.of(1, "Test A"), List.of(2, "Test B"));
            } else {
                // Test C has two qualifying marks. Test B scored exactly 80.
                assertThat(example.sql()).contains(" IN (SELECT");
                assertThat(result.rows()).containsExactlyInAnyOrder(
                        List.of(1, "Test A"), List.of(3, "Test C"));
            }
        }
        var qualifying = new ParameterizedQuery(
                "SELECT COUNT(DISTINCT student_id), COUNT(*) FROM academic.marks WHERE marks_obtained > :score",
                Map.of("score", 80), Map.of("score", "NUMERIC"));
        assertThat(executor.execute(validator.validate(qualifying, policy)).rows().getFirst())
                .containsExactly(2L, 3L);

        var counts = new ParameterizedQuery(
                "SELECT s.student_id, COUNT(m.marks_id) AS mark_count FROM academic.student s"
                        + " LEFT JOIN academic.marks m ON s.student_id = m.student_id"
                        + " WHERE s.department_id = :dept GROUP BY s.student_id",
                Map.of("dept", 2), Map.of("dept", "INTEGER"));
        var result = executor.execute(validator.validate(counts, policy));
        assertThat(result.rows()).containsExactlyInAnyOrder(List.of(3, 3L), List.of(4, 0L));
    }

    private void checkSharedMarksThreshold() throws Exception {
        String original = "List all the students who got more than 70 marks in all the subjects";
        String sql = "SELECT student_id FROM academic.marks GROUP BY student_id HAVING MIN(marks_obtained) > :threshold";
        var parameter = Map.of("name", "threshold", "type", "NUMERIC", "value", 70);
        doReturn(success(sql, List.of(parameter))).when(provider).generate(anyString(), anyString(), any());
        var approved = ask(original, 200);
        assertThat(rate(approved, 5).get("status").asString()).isEqualTo("INDEXED");
        clearInvocations(provider);
        var changed = call("/api/v1/chat/query/guest", Map.of("question", original.replace("70", "80")), 200);
        assertThat(approved.get("rowCount").asInt()).isEqualTo(2);
        assertThat(changed.get("rows").toString()).isEqualTo("[[1]]");
        assertThat(changed.get("sql")).isEqualTo(approved.get("sql"));
        assertThat(changed.at("/parameters/threshold").asInt()).isEqualTo(80);
        assertThat(changed.at("/diagnostics/cacheOutcome").asString()).isEqualTo("PARAMETER_MATCH");
        assertThat(changed.at("/diagnostics/tokenUsage/totalTokens").asInt()).isZero();
        verifyNoInteractions(provider);
    }

    private void checkConflictingApprovals() throws Exception {
        String question = "List students in the selected department";
        String sql = "SELECT student_id FROM academic.student WHERE department_id = :id";
        doReturn(success(sql, List.of(Map.of("name", "id", "type", "INTEGER", "value", 1))),
                success(sql, List.of(Map.of("name", "id", "type", "INTEGER", "value", 2))))
                .when(provider).generate(anyString(), anyString(), any());
        var request = Map.of("userId", user, "sessionId", session, "question", question, "readSemanticCache", false);
        for (int i = 0; i < 2; i++) {
            var answer = call("/api/v1/chat/query", request, 200);
            assertThat(rate(answer, 5).get("status").asString()).isEqualTo("INDEXED");
        }
        var result = ask(question, 200);
        assertThat(result.at("/diagnostics/cacheOutcome").asString()).isEqualTo("AMBIGUOUS");
        assertThat(result.get("source").asString()).isEqualTo("LLM_GENERATED");
    }

    private void checkStudentQueryCorrection() throws Exception {
        String lookup = "SELECT student_name FROM academic.student WHERE department_id IN"
                + " (SELECT department_id FROM academic.department WHERE department_name = :dept)";
        String invalid = success(lookup.replace(":dept", "'CS'"), List.of(Map.of(
                "name", "dept", "type", "VARCHAR", "value", "Computer Science")));
        String valid = success(lookup, List.of(Map.of(
                "name", "dept", "type", "VARCHAR", "value", "Computer Science")));
        clearInvocations(provider);
        var responses = List.of(invalid, "{}", success(lookup, List.of()), valid).iterator();
        doAnswer(inv -> {
            TokenUsageRecorder usage = inv.getArgument(2);
            usage.record("FIXTURE", "test-sql", TokenUsage.reported(80L, 20L, null));
            return responses.next();
        }).when(provider).generate(anyString(), anyString(), any());
        var answer = call("/api/v1/chat/query/guest",
                Map.of("question", "List all students from CS department"), 200);
        assertThat(answer.get("diagnostics").get("generationAttempts").asInt()).isEqualTo(4);
        assertThat(answer.at("/diagnostics/tokenUsage/generation/totalTokens").asInt()).isEqualTo(400);
        assertThat(answer.get("rows").toString()).contains("Test A", "Test B").doesNotContain("Test C");
        verify(provider, times(4)).generate(anyString(), anyString(), any());
        verify(provider, times(3)).generate(contains("Supply exactly the referenced names"), anyString(), any());

        // A scalar lookup that returns two student IDs must be corrected to IN.
        String multiple = "SELECT marks_id FROM academic.marks WHERE student_id ="
                + " (SELECT student_id FROM academic.student WHERE department_id = :id)";
        var bindings = List.of(Map.of("name", "id", "type", "INTEGER", "value", 1));
        doReturn(success(multiple, bindings), success(multiple.replace("= (", "IN ("), bindings))
                .when(provider).generate(anyString(), anyString(), any());
        var corrected = call("/api/v1/chat/query/guest",
                Map.of("question", "List marks for students in department 1"), 200);
        assertThat(corrected.get("diagnostics").get("retryReasons").toString()).contains("MULTIPLE_ROWS");
        assertThat(corrected.get("rowCount").asInt()).isEqualTo(2);
    }

    private void checkPercentageAndRejection() throws Exception {
        String question = "Show me the list of Students who scored more than 80% in Computer Science";
        var example = historicalPrompt.getContentAsString(StandardCharsets.UTF_8).lines().filter(line -> line.startsWith("{") && line.contains(" HAVING "))
                .findFirst().orElseThrow();
        doAnswer(inv -> {
            TokenUsageRecorder usage = inv.getArgument(2);
            usage.record("FIXTURE", "test-sql", TokenUsage.reported(25L, 9L, null));
            return example;
        }).when(provider).generate(anyString(), anyString(), any());
        var rejected = call("/api/v1/chat/query/guest", Map.of("question", question), 422);
        assertThat(rejected.get("message").asString()).contains("Custom calculations").doesNotContain("HAVING");
        assertThat(rejected.at("/diagnostics/generationAttempts").asInt()).isOne();
        assertThat(rejected.at("/diagnostics/failureStage").asString()).isEqualTo("VALIDATION");
        assertThat(rejected.at("/diagnostics/validationFailures/0").asString()).isEqualTo("CALCULATION");
        var saved = call("/api/v1/queries/" + rejected.get("queryId").asString() + "?userId=guest", null, 200);
        assertThat(saved.get("diagnostics")).isEqualTo(rejected.get("diagnostics"));
        assertThat(saved.at("/diagnostics/tokenUsage/generation/totalTokens").asInt()).isEqualTo(34);
        assertThat(saved.get("errorMessage")).isEqualTo(rejected.get("message"));
        assertThat(saved.path("executed").isNull()).isTrue();

        var invalid = success("SELECT student_id FROM academic.marks HAVING AVG(marks_obtained) > :score",
                List.of(Map.of("name", "score", "type", "NUMERIC", "value", 80)));
        var valid = invalid.replace(" HAVING", " GROUP BY student_id HAVING");
        doReturn(invalid, valid).when(provider).generate(anyString(), anyString(), any());
        var result = call("/api/v1/chat/query/guest", Map.of("question", "List student IDs with average marks above 80"), 200);
        assertThat(result.get("rows").toString()).isEqualTo("[[1]]");
        assertThat(result.at("/diagnostics/generationAttempts").asInt()).isEqualTo(2);
        assertThat(result.at("/diagnostics/validationFailures/0").asString()).isEqualTo("HAVING");
        assertThat(result.at("/explanation/steps").toString()).contains("average", "greater than 80");
        var successful = call("/api/v1/queries/" + result.get("queryId").asString() + "?userId=guest", null, 200);
        assertThat(successful.at("/diagnostics/validationFailures/0").asString()).isEqualTo("HAVING");
    }

    private String success(String sql, Object parameters) {
        return json.writeValueAsString(
                        Map.of("status", "SUCCESS", "sql", sql, "parameters", parameters))
                .replaceFirst("}$", ",\"clarification\":null}");
    }
}
