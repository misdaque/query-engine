package com.nl2query.query_engine.chat;

import com.nl2query.query_engine.audit.QueryAuditService;
import com.nl2query.query_engine.cache.*;
import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.execution.*;
import com.nl2query.query_engine.generation.*;
import com.nl2query.query_engine.model.EmbeddingService;
import com.nl2query.query_engine.retrieval.QueryContextRetriever;
import com.nl2query.query_engine.schema.SchemaCatalogRepository;
import com.nl2query.query_engine.security.IntentGuard;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;

/**
 * Coordinates a question from intent screening through embedding, template lookup, and SQL
 * generation on a cache miss. It validates and executes either path, records the outcome, and
 * adds message summaries for session requests.
 */
@Service
public class ChatOrchestrator {
    private final RedisSessionStore sessions;
    private final QueryAuditService history;
    private final SchemaCatalogRepository catalog;
    private final IntentGuard guard;
    private final EmbeddingService embeddings;
    private final SqlTemplateCache cache;
    private final QueryContextRetriever retrieval;
    private final SqlGenerator generator;
    private final SqlValidator validator;
    private final QueryExecutor executor;
    private final QueryEngineProperties settings;

    public ChatOrchestrator(
            RedisSessionStore sessions,
            QueryAuditService history,
            SchemaCatalogRepository catalog,
            IntentGuard guard,
            EmbeddingService embeddings,
            SqlTemplateCache cache,
            QueryContextRetriever retrieval,
            SqlGenerator generator,
            SqlValidator validator,
            QueryExecutor executor,
            QueryEngineProperties settings) {
        this.sessions = sessions;
        this.history = history;
        this.catalog = catalog;
        this.guard = guard;
        this.embeddings = embeddings;
        this.cache = cache;
        this.retrieval = retrieval;
        this.generator = generator;
        this.validator = validator;
        this.executor = executor;
        this.settings = settings;
    }

    /**
     * Returns the query result alongside the executed SQL, bindings, source, timing, and cache
     * diagnostics.
     */
    public record Response(
            UUID queryId,
            String status,
            String source,
            String sql,
            Map<String, Object> parameters,
            List<String> columns,
            List<List<Object>> rows,
            int rowCount,
            boolean truncated,
            long schemaVersion,
            UUID templateId,
            Double similarityScore,
            long latencyMs,
            Map<String, Object> diagnostics) {}

    public Response ask(String user, UUID session, String text, UUID parent) {
        return process(user, session, text, parent, true);
    }

    public Response askAsGuest(String question) {
        // query_history requires both identifiers. This UUID groups only this execution.
        return process("guest", UUID.randomUUID(), question, null, false);
    }

    private Response process(
            String user, UUID session, String text, UUID parent, boolean useSession) {
        long start = System.nanoTime();
        if (useSession) sessions.activity(user, session, "touch", null);
        SqlPromptBuilder.Correction correction = null;
        String question = text;
        if (parent != null) {
            var previous = history.get(parent, user);
            if (!previous.status().equals("SUCCESS") || previous.executed() == null)
                throw ApiException.invalid();
            correction =
                    new SqlPromptBuilder.Correction(
                            previous.originalQuestion(), previous.executed().sql(), text);
            question = previous.originalQuestion() + "\nCorrection: " + text;
            if (question.length() > 2000) throw ApiException.invalid();
        }
        var version = catalog.version();
        UUID id = history.begin(user, session, question, parent, version);
        Response response;
        try {
            if (useSession) {
                sessions.activity(
                        user,
                        session,
                        "append",
                        Map.of(
                                "role",
                                "user",
                                "queryId",
                                id,
                                "question",
                                text,
                                "timestamp",
                                Instant.now()));
            }
            guard.check(question);
            response = run(id, parent, version, question, correction, start);
        } catch (RuntimeException failure) {
            ApiException problem =
                    failure instanceof ApiException p ? p : ApiException.unavailable("Query processing");
            problem.queryId = id;
            history.fail(id, problem, elapsed(start));
            if (!useSession) throw problem;
            try {
                sessions.activity(
                        user,
                        session,
                        "append",
                        Map.of(
                                "role",
                                "assistant",
                                "queryId",
                                id,
                                "status",
                                problem.code,
                                "timestamp",
                                Instant.now()));
            } catch (ApiException ignored) {
                /* Preserve original failure when the session has expired. */
            }
            throw problem;
        }
        if (!useSession) return response;
        try {
            sessions.activity(
                    user,
                    session,
                    "append",
                    Map.of(
                            "role",
                            "assistant",
                            "queryId",
                            id,
                            "status",
                            "SUCCESS",
                            "timestamp",
                            Instant.now(),
                            "sql",
                            response.sql(),
                            "parameters",
                            response.parameters().keySet().stream()
                                    .collect(java.util.stream.Collectors.toMap(k -> k, k -> "***")),
                            "rowCount",
                            response.rowCount(),
                            "source",
                            response.source()));
        } catch (ApiException p) {
            p.queryId = id;
            throw p;
        }
        return response;
    }

    private Response run(
            UUID id,
            UUID parent,
            SchemaCatalogRepository.Version version,
            String question,
            SqlPromptBuilder.Correction correction,
            long start) {
        var diagnostics = new LinkedHashMap<String, Object>();
        diagnostics.put("embeddingModelVersion", version.model());
        var access = catalog.access(version);
        if (access.columns().isEmpty()) throw ApiException.unavailable("Schema index (run schema sync)");
        var parsed = EmployeeQueryParser.extract(question);
        String vector = timed(diagnostics, "embeddingMs", () -> embeddings.question(question));
        var search =
                timed(
                        diagnostics,
                        "semanticSearchMs",
                        () -> cache.search(question, parsed, vector, version));
        var hit = search.hit();
        diagnostics.put("semanticCandidates", search.candidates());
        diagnostics.put("cacheOutcome", search.outcome());
        diagnostics.put("equivalenceValidated", hit != null);
        diagnostics.put("llmInvoked", hit == null);
        diagnostics.put("exampleCount", 0);
        ParameterizedQuery query;
        Set<String> selected;
        String source;
        if (hit != null) {
            source = hit.score() == null ? "EXACT_CACHE" : "SEMANTIC_CACHE";
            selected = Set.of("hr.employee123");
            query = hit.query();
        } else {
            source = parent == null ? "LLM_GENERATED" : "FEEDBACK_CORRECTED";
            var context =
                    timed(diagnostics, "ragMs", () -> retrieval.retrieve(question, vector, access));
            selected = context.access().columns().keySet();
            diagnostics.put("selectedChunks", context.chunks());
            diagnostics.put("exampleCount", context.examples().size());
            query =
                    timed(
                            diagnostics,
                            "generationMs",
                            () ->
                                    generator.generate(
                                            question,
                                            context,
                                            parsed.map(EmployeeQueryParser.Match::query).orElse(null),
                                            correction));
        }
        diagnostics.put("selectedTables", selected);
        if (!version.equals(catalog.version()) || hit != null && !cache.active(hit, version))
            throw new ApiException(409, "STALE", "Schema or template changed. Retry the question.");
        var validated = validator.validate(query, catalog.access(version).restrict(selected));
        var result = timed(diagnostics, "executionMs", () -> executor.execute(validated));
        UUID template = hit == null ? null : hit.templateId();
        Double score = hit == null ? null : hit.score();
        history.success(
                id,
                parent,
                source,
                template,
                score,
                hit == null ? settings.provider().model() : null,
                query,
                parsed.map(EmployeeQueryParser.Match::signature).orElse(Map.of()),
                result.rows().size(),
                (long) diagnostics.get("executionMs"),
                elapsed(start));
        return new Response(
                id,
                "SUCCESS",
                source,
                query.sql(),
                query.values(),
                result.columns(),
                result.rows(),
                result.rows().size(),
                result.truncated(),
                version.schema(),
                template,
                score,
                elapsed(start),
                diagnostics);
    }

    private static long elapsed(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }

    private static <T> T timed(Map<String, Object> timings, String key, Supplier<T> work) {
        long start = System.nanoTime();
        T result = work.get();
        timings.put(key, elapsed(start));
        return result;
    }
}
