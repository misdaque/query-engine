package com.nl2query.query_engine.chat;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.nl2query.query_engine.confidence.GenerationConfidence;
import com.nl2query.query_engine.config.QueryEngineProperties.ConfidenceMode;
import com.nl2query.query_engine.audit.QueryAuditService;
import com.nl2query.query_engine.cache.SqlTemplateCache;
import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.common.BindingIssue;
import com.nl2query.query_engine.common.QueryDiagnostics;
import com.nl2query.query_engine.config.QueryEngineProperties;
import com.nl2query.query_engine.execution.*;
import com.nl2query.query_engine.generation.*;
import com.nl2query.query_engine.model.EmbeddingService;
import com.nl2query.query_engine.retrieval.QueryContextRetriever;
import com.nl2query.query_engine.schema.SchemaCatalogRepository;
import com.nl2query.query_engine.security.IntentGuard;
import com.nl2query.query_engine.usage.TokenUsageCollector;
import com.nl2query.query_engine.usage.TokenUsageSummary.*;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
    private static final Logger log = LoggerFactory.getLogger(ChatOrchestrator.class);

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
    private final RationaleProvider rationales;
    private final QueryEngineProperties settings;

    // Wires the services used for chat, generation, validation, and execution.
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
            RationaleProvider rationales,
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
        this.rationales = rationales;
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
            Map<String, Object> diagnostics,
            QueryExplanation explanation,
            @JsonInclude(JsonInclude.Include.NON_NULL) GenerationConfidence.Report confidence) {}

    // Processes a session question with an optional parent execution.
    public Response ask(String user, UUID session, String text, UUID parent, boolean readSemanticCache) {
        return process(user, session, text, parent, true, readSemanticCache);
    }

    // Processes a standalone guest question.
    public Response askAsGuest(String question, boolean readSemanticCache) {
        // query_history requires both identifiers. This UUID groups only this execution.
        return process("guest", UUID.randomUUID(), question, null, false, readSemanticCache);
    }

    private static final class Trace {
        final TokenUsageCollector usage = new TokenUsageCollector();
        final UUID queryId;
        String stage = "SESSION";
        int attempts;
        final List<QueryDiagnostics.AttemptIssue> bindingIssues = new ArrayList<>();
        final List<QueryDiagnostics.AttemptJoin> joinIssues = new ArrayList<>();
        final List<String> failures = new ArrayList<>();

        // Starts diagnostics for a single query.
        Trace(UUID queryId) {
            this.queryId = queryId;
        }

        // Captures retry, failure, and token usage details at the current stage.
        QueryDiagnostics snapshot(boolean failed) {
            return new QueryDiagnostics(attempts, failures, failed ? stage : null, usage.snapshot(), bindingIssues, joinIssues);
        }
    }

    // Audits a question and records its outcome in the session when applicable.
    private Response process(
            String user, UUID session, String text, UUID parent, boolean useSession,
            boolean readSemanticCache) {
        long start = System.nanoTime();
        if (useSession) sessions.activity(user, session, "touch", null);
        var request = prepareQuestion(user, text, parent);
        var version = catalog.version();
        UUID id = history.begin(user, session, request.text(), parent, version);
        var trace = new Trace(id);
        Response response;
        try {
            if (useSession) appendQuestion(user, session, id, text);
            trace.stage = "INTENT";
            guard.check(request.text(), trace.usage.recorder(Operation.INTENT));
            trace.stage = "RETRIEVAL";
            response = executeQuestion(parent, version, request, start, readSemanticCache, trace);
        } catch (RuntimeException failure) {
            var problem = recordFailure(failure, start, trace);
            if (useSession) appendFailure(user, session, id, problem);
            throw problem;
        }
        if (useSession) appendSuccess(user, session, response, trace);
        return response;
    }

    private record Question(String text, SqlGenerator.Correction correction) {}

    // Builds a standalone question or attaches a correction to a prior successful query.
    private Question prepareQuestion(String user, String text, UUID parent) {
        if (parent == null) return new Question(text, null);
        var previous = history.get(parent, user);
        if (!previous.status().equals("SUCCESS") || previous.executed() == null)
            throw ApiException.invalid();
        var correction =
                new SqlGenerator.Correction(
                        previous.originalQuestion(), previous.executed().sql(), text, previous.executed().types());
        String question = previous.originalQuestion() + "\nCorrection: " + text;
        if (question.length() > 2000) throw ApiException.invalid();
        return new Question(question, correction);
    }

    // Adds the user's submitted text to the session.
    private void appendQuestion(String user, UUID session, UUID id, String text) {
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

    // Attaches diagnostics to a failed query and records the failure in history.
    private ApiException recordFailure(RuntimeException failure, long start, Trace trace) {
        UUID id = trace.queryId;
        ApiException problem =
                failure instanceof ApiException p ? p : ApiException.unavailable("Query processing");
        problem.queryId = id;
        if (failure instanceof SqlCandidateException candidate && trace.attempts == 0)
            trace.failures.add(candidate.reason.name());
        problem.diagnostics = trace.snapshot(true);
        // Error messages can include model-generated clarification text.
        log.warn("Query stopped queryId={} stage={} code={} reason={} attempts={}",
                id, trace.stage, problem.code, problem.reasonCode, trace.attempts);
        history.fail(id, problem, elapsed(start));
        return problem;
    }

    // Adds the failure to the session, preserving the original error if it expired.
    private void appendFailure(String user, UUID session, UUID id, ApiException problem) {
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
    }

    // Adds a successful result summary with masked parameter values to the session.
    private void appendSuccess(String user, UUID session, Response response, Trace trace) {
        UUID id = trace.queryId;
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
            p.diagnostics = trace.snapshot(false);
            throw p;
        }
    }

    // Chooses the cache or generation path and returns the audited result.
    private Response executeQuestion(
            UUID parent, SchemaCatalogRepository.Version version, Question request,
            long start, boolean requestedCache, Trace trace) {
        boolean readCache = requestedCache && settings.semanticCache().enabled();
        var diagnostics = new LinkedHashMap<String, Object>();
        diagnostics.put("embeddingModelVersion", version.model());
        var access = catalog.scope(version);
        if (access.isEmpty()) throw ApiException.unavailable("Schema index (run schema sync)");
        boolean searchCache = readCache && parent == null;
        var search = searchExact(request.text(), access, searchCache, diagnostics);
        diagnostics.put("semanticCandidates", List.of());

        QueryContextRetriever.Context context;
        if (search.hit() == null) {
            context = retrieveContext(request.text(), access, readCache, diagnostics, trace);
            // A conflicting or invalid exact approval must still force fresh generation.
            if (searchCache && "MISS".equals(search.outcome())) {
                search = timed(diagnostics, "semanticSearchMs", () -> cache.searchSimilar(request.text(), context));
            }
        } else {
            context = null;
            diagnostics.put("embeddingMs", 0L);
        }

        var hit = search.hit();
        diagnostics.put("cacheOutcome", search.outcome());
        diagnostics.put("equivalenceValidated", hit != null);
        diagnostics.put("llmInvoked", hit == null);
        String source;
        Executed executed;
        if (hit != null) {
            source = "EXACT_MATCH".equals(search.outcome()) ? "EXACT_CACHE" : "SEMANTIC_CACHE";
            executed = executeCached(request.text(), search, version, diagnostics, trace);
        } else {
            source = parent == null ? "LLM_GENERATED" : "FEEDBACK_CORRECTED";
            diagnostics.put("selectedTables", context.access().columns().keySet());
            diagnostics.put("exampleCount", context.examples().size());
            executed = generateAndExecute(
                    request.text(), context, request.correction(), diagnostics, trace);
        }
        return recordSuccess(parent, version, start, search, source, executed, diagnostics, trace);
    }

    // Looks for an exact approval and records whether the lookup was skipped.
    private SqlTemplateCache.Search searchExact(
            String question, SchemaCatalogRepository.Scope access, boolean enabled,
            Map<String, Object> diagnostics) {
        if (enabled) return timed(diagnostics, "semanticSearchMs", () -> cache.search(question, access));
        diagnostics.put("semanticSearchMs", 0L);
        return SqlTemplateCache.Search.disabled();
    }

    // Embeds the question and records the context selected for retrieval.
    private QueryContextRetriever.Context retrieveContext(
            String question, SchemaCatalogRepository.Scope access, boolean readCache,
            Map<String, Object> diagnostics, Trace trace) {
        trace.usage.embeddingCache(EmbeddingCache.MISS);
        var embedding = timed(diagnostics, "embeddingMs",
                () -> embeddings.lookup(question, trace.usage.recorder(Operation.QUESTION_EMBEDDING)));
        if (embedding.cacheHit()) trace.usage.embeddingCache(EmbeddingCache.HIT);
        var context = timed(diagnostics, "ragMs",
                () -> retrieval.retrieve(question, embedding.vector(), access, readCache));
        diagnostics.put("selectedChunks", context.chunks());
        diagnostics.put("selectedRuleKeys", context.rules().stream().map(rule -> rule.key()).toList());
        diagnostics.put("semanticCandidates", context.candidates().stream()
                .map(c -> Map.of("templateId", c.templateId(), "similarity", c.similarity())).toList());
        return context;
    }

    // Checks that a cached template is current before validating and executing it.
    private Executed executeCached(
            String question, SqlTemplateCache.Search search, SchemaCatalogRepository.Version version,
            Map<String, Object> diagnostics, Trace trace) {
        var hit = search.hit();
        var selected = hit.tables();
        diagnostics.put("selectedTables", selected);
        diagnostics.put("generationAttempts", 0);
        diagnostics.put("exampleCount", 0);
        if (!cache.active(hit, version)) throw stale();
        return execute(question, new SqlGenerator.Candidate(hit.query(), null), version, selected,
                "EXACT_MATCH".equals(search.outcome()), diagnostics, trace);
    }

    // Records a successful execution and builds the response with its diagnostics.
    private Response recordSuccess(
            UUID parent, SchemaCatalogRepository.Version version, long start, SqlTemplateCache.Search search,
            String source, Executed executed, Map<String, Object> diagnostics, Trace trace) {
        UUID id = trace.queryId;
        var query = executed.query();
        var result = executed.result();
        var hit = search.hit();
        logExecution(id, source, query, diagnostics);
        UUID template = hit == null ? null : hit.templateId();
        trace.stage = "AUDIT";
        diagnostics.put("validationFailures", List.copyOf(trace.failures));
        var snapshot = trace.snapshot(false);
        diagnostics.put("tokenUsage", snapshot.tokenUsage());
        if (!snapshot.joinIssues().isEmpty()) diagnostics.put("joinIssues", snapshot.joinIssues());
        if (!snapshot.bindingIssues().isEmpty()) diagnostics.put("bindingIssues", snapshot.bindingIssues());
        var measurement = confidence(executed, hit != null);
        var audit = measurement == null ? null : measurement.audit(settings.generation().profile().name());
        var report = settings.confidence().mode() == ConfidenceMode.DISPLAY ? measurement.report(audit.status()) : null;
        history.success(
                id,
                parent,
                source,
                template,
                search.similarity(),
                hit == null ? settings.generation().model() : null,
                query,
                executed.explanation(),
                snapshot,
                audit,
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
                search.similarity(),
                elapsed(start),
                diagnostics,
                executed.explanation(),
                report);
    }

    // Logs validated SQL with parameter names and numeric values masked.
    private void logExecution(UUID id, String source, ParameterizedQuery query, Map<String, Object> diagnostics) {
        if (log.isInfoEnabled()) {
            // Only validated statements reach here. Mask named bindings and literal LIMITs.
            String sql = query.sql().replaceAll(":[a-zA-Z0-9_]+|\\b[0-9]+\\b", "?").replaceAll("\\s+", " ");
            log.info("Query executed queryId={} source={} executionMs={} sql={}",
                    id, source, diagnostics.get("executionMs"), sql);
        }
    }

    private record Executed(ParameterizedQuery query, QueryExecutor.Result result, QueryExplanation explanation,
                            GenerationConfidence confidence) {}

    private GenerationConfidence confidence(Executed executed, boolean cacheHit) {
        if (settings.confidence().mode() == ConfidenceMode.OFF) return null;
        var measurement = executed.confidence();
        if (measurement == null)
            measurement = GenerationConfidence.unavailable(cacheHit ? "CACHE_HIT" : "UNSUPPORTED_CONFIGURATION");
        return measurement;
    }

    // One shared budget covers malformed output, validation and correctable PostgreSQL errors.
    private Executed generateAndExecute(
            String question,
            QueryContextRetriever.Context context,
            SqlGenerator.Correction correction,
            Map<String, Object> diagnostics, Trace trace) {
        var feedback = new LinkedHashSet<SqlCandidateException.Reason>();
        BindingIssue issue = null;
        var joinFailures = new ArrayList<SqlCandidateException>();
        var current = context;
        for (int attempt = 1; ; attempt++) {
            trace.stage = "GENERATION";
            trace.attempts = attempt;
            diagnostics.put("generationAttempts", attempt);
            var lastIssue = issue;
            var attemptContext = current;
            SqlGenerator.Candidate candidate = null;
            try {
                candidate = timed(diagnostics, "generationMs",
                        () -> generator.generate(question, attemptContext, correction, feedback,
                                trace.usage.recorder(Operation.SQL_GENERATION), lastIssue));
                return execute(question, candidate, context.access().version(), context.access().columns().keySet(),
                        false, diagnostics, trace);
            } catch (SqlCandidateException failure) {
                issue = failure.bindingIssue();
                if (issue != null) trace.bindingIssues.add(new QueryDiagnostics.AttemptIssue(attempt, issue));
                var join = failure.joinIssue();
                if (join != null) trace.joinIssues.add(new QueryDiagnostics.AttemptJoin(attempt, join));
                if (candidate != null || failure.generatedSql() != null || issue != null || join != null)
                    logRejected(trace, candidate, failure, failure.reason.guidance);
                trace.failures.add(failure.reason.name());
                if (failure.reason == SqlCandidateException.Reason.CALCULATION
                        || attempt > settings.execution().maxGenerationRetries()) throw failure;
                if (join != null) {
                    if (joinFailures.stream().anyMatch(failure::repeatsJoin)) throw failure;
                    if (joinFailures.isEmpty()) {
                        var version = context.access().version();
                        if (!version.equals(catalog.version())) throw stale();
                        var selected = context.access().columns().keySet();
                        var fresh = catalog.scope(version).restrict(selected);
                        // Resolve implicit catalog labels on both sides before comparing snapshots.
                        if (!fresh.restrict(selected).equals(context.access().restrict(selected))) throw stale();
                    }
                    joinFailures.add(failure);
                    // Rebuild once without examples. Protect all scoped relationship endpoints from pruning.
                    current = new QueryContextRetriever.Context(context.access(), context.chunks(), List.of(),
                            context.rules(), context.access().columns().keySet(), join);
                }
                log.warn("Query retry queryId={} stage={} attempt={} reason={}",
                        trace.queryId, trace.stage, attempt, failure.reasonCode);
                feedback.add(failure.reason);
                diagnostics.put("retryReasons", feedback);
            } catch (ApiException failure) {
                if (candidate != null) logRejected(trace, candidate, failure, failure.reasonCode);
                throw failure;
            }
        }
    }

    private void logRejected(Trace trace, SqlGenerator.Candidate candidate, ApiException failure, String detail) {
        var rejection = failure instanceof SqlCandidateException e ? e : null;
        String source = candidate != null && candidate.plan() != null ? "PLAN" : "LLM";
        String sql = candidate != null ? candidate.generatedSql() : rejection == null ? null : rejection.generatedSql();
        log.warn("Generated query rejected queryId={} stage={} attempt={} reason={} detail={} bindingIssue={} joinIssue={} source={} generatedSql={}",
                trace.queryId, trace.stage, trace.attempts, failure.reasonCode, detail,
                rejection == null ? null : rejection.bindingIssue(), rejection == null ? null : rejection.joinIssue(),
                source, RejectedSql.describe(trace.queryId, trace.attempts, source, sql));
    }

    // Validates and executes a candidate against the current catalog, then describes the result.
    private Executed execute(
            String question,
            SqlGenerator.Candidate candidate,
            SchemaCatalogRepository.Version version,
            Set<String> selected, boolean exactMatch,
            Map<String, Object> diagnostics, Trace trace) {
        trace.stage = "VALIDATION";
        if (!version.equals(catalog.version())) throw stale();
        var access = catalog.scope(version).restrict(selected);
        SqlValidator.ValidatedQuery validated;
        if (exactMatch) {
            validated = validator.validateExactMatch(candidate.query(), access, question);
        } else if (candidate.plan() != null) {
            validated = validator.validatePlan(candidate.plan(), candidate.query(), access, question);
            diagnostics.put("analyticalPlan", candidate.plan().operation().name());
        } else {
            validated = validator.validateForQuestion(candidate.query(), access, question);
        }
        if (validated.movedCountFilter()) diagnostics.put("movedCountFilter", true);
        if (validated.completedEntityKey()) diagnostics.put("completedEntityKey", true);
        if (validated.preservedZeroGroups()) diagnostics.put("preservedZeroGroups", true);
        if (validated.coverageRepaired()) diagnostics.put("preservedCoverage", true);
        var query = validated.query();
        trace.stage = "EXECUTION";
        var result = timed(diagnostics, "executionMs", () -> executor.execute(validated));
        var rationale = requestRationale(question, validated.staged() || validated.movedCountFilter() || validated.coverageRepaired() || validated.preservedZeroGroups()
                ? new SqlGenerator.Candidate(query, null) : candidate, query, diagnostics, trace);
        var explanation = explainResult(validated, rationale, result, diagnostics);
        return new Executed(query, result, explanation, candidate.confidence());
    }

    // Requests a business rationale and records when the provider is unavailable.
    private BusinessRationale requestRationale(
            String question, SqlGenerator.Candidate candidate, ParameterizedQuery query,
            Map<String, Object> diagnostics, Trace trace) {
        try {
            return rationales.rationale(question, query, candidate.rationale(),
                    trace.usage.recorder(Operation.QUERY_EXPLANATION));
        } catch (RuntimeException unavailable) {
            diagnostics.put("rationaleUnavailable", true);
            return null;
        }
    }

    // Describes a successful result and records any display failure.
    private QueryExplanation explainResult(
            SqlValidator.ValidatedQuery validated, BusinessRationale rationale,
            QueryExecutor.Result result, Map<String, Object> diagnostics) {
        try {
            return QueryExplanationService.explain(
                    validated, rationale, result.truncated(), result.rows().size());
        } catch (RuntimeException failure) {
            // Never retry a successful business query because a display feature failed.
            diagnostics.put("explanationUnavailable", true);
            return null;
        }
    }

    // Creates the error used when the catalog or cached template becomes stale.
    private static ApiException stale() {
        return new ApiException(409, "STALE", "Schema or template changed. Retry the question.");
    }

    // Returns the elapsed time in milliseconds from a monotonic start time.
    private static long elapsed(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }

    // Runs an operation and accumulates its duration even if it fails.
    private static <T> T timed(Map<String, Object> timings, String key, Supplier<T> work) {
        long start = System.nanoTime();
        try {
            return work.get();
        } finally {
            timings.merge(key, elapsed(start), (total, duration) -> (long) total + (long) duration);
        }
    }
}
