package com.nl2query.query_engine.audit;

import com.nl2query.query_engine.confidence.GenerationConfidence;
import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.common.QueryDiagnostics;
import com.nl2query.query_engine.execution.ParameterizedQuery;
import com.nl2query.query_engine.execution.QueryExplanation;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Version;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;

/**
 * Creates a pending query history entry before processing and records the final status, SQL,
 * parameters, timing, and row count. Feedback and refinement use this stored execution to
 * identify what actually ran.
 */
@Service
public class QueryAuditService {
    private final JdbcTemplate db;
    private final JsonMapper json;

    // Connects query history persistence to JDBC and JSON serialization.
    public QueryAuditService(@Qualifier("knowledgeJdbcTemplate") JdbcTemplate db, JsonMapper json) {
        this.db = db;
        this.json = json;
    }

    // Creates a pending history entry and returns its query ID.
    public UUID begin(String user, UUID session, String question, UUID parent, Version v) {
        return db.queryForObject(
                """
                insert into query_history(user_id,session_id,original_question,parent_query_id,schema_version,policy_version,embedding_model_version)
                values (?,?,?,?,?,?,?) returning query_id
                """,
                UUID.class,
                user,
                session.toString(),
                question,
                parent,
                v.schema(),
                v.policy(),
                v.model());
    }

    /**
     * Represents a saved query attempt with its version, source, outcome, and execution details
     * for review or refinement.
     */
    public record Execution(
            UUID queryId,
            String originalQuestion,
            String source,
            UUID templateId,
            UUID parentQueryId,
            Version version,
            String status,
            ParameterizedQuery executed,
            int rowCount,
            long executionTimeMs,
            Double similarityScore,
            String errorCode,
            QueryExplanation explanation,
            QueryDiagnostics diagnostics,
            String errorMessage) {}

    // A versioned marker prevents legacy approvals from being silently promoted to direct reuse.
    public static final String EXACT_REUSE_VERSION = "EXACT_V1";

    // Marks standalone approvals as eligible for exact reuse.
    public static Map<String, String> reuseSignature(UUID parent) {
        return parent == null ? Map.of("reuse", EXACT_REUSE_VERSION) : Map.of();
    }

    // Loads one query history entry for its owner.
    public Execution get(UUID id, String user) {
        return db
                .query(
                        """
                        select *,query_signature->'types' as types,query_signature->'explanation' as explanation,
                               query_signature->'diagnostics' as diagnostics
                        from query_history where query_id=? and user_id=?
                        """,
                        (rs, i) -> readExecution(id, rs),
                        id,
                        user)
                .stream()
                .findFirst()
                .orElseThrow(ApiException::missing);
    }

    // Maps a saved history row to the execution details returned to callers.
    private Execution readExecution(UUID id, ResultSet rs) throws SQLException {
        var version =
                new Version(
                        rs.getLong("schema_version"),
                        rs.getLong("policy_version"),
                        rs.getString("embedding_model_version"));
        return new Execution(
                id,
                rs.getString("original_question"),
                rs.getString("query_source"),
                rs.getObject("template_id", UUID.class),
                rs.getObject("parent_query_id", UUID.class),
                version,
                rs.getString("execution_status"),
                readQuery(rs),
                rs.getInt("row_count"),
                rs.getLong("execution_time_ms"),
                rs.getObject("similarity_score", Double.class),
                rs.getString("error_code"),
                readOptionalJson(rs, "explanation", QueryExplanation.class),
                readOptionalJson(rs, "diagnostics", QueryDiagnostics.class),
                rs.getString("error_message"));
    }

    // Restores SQL and typed parameters when the history row contains a template.
    private ParameterizedQuery readQuery(ResultSet rs) throws SQLException {
        if (rs.getString("executed_sql") == null || rs.getString("types") == null) return null;
        return new ParameterizedQuery(
                rs.getString("executed_sql"),
                json.readerFor(new TypeReference<Map<String, Object>>() {})
                        .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                        .readValue(rs.getString("executed_parameters")),
                json.readValue(rs.getString("types"), new TypeReference<Map<String, String>>() {}));
    }

    // Reads optional JSON metadata from current and older history rows.
    private <T> T readOptionalJson(ResultSet rs, String column, Class<T> type) throws SQLException {
        return rs.getString(column) == null ? null : json.readValue(rs.getString(column), type);
    }

    // Records a successful execution and updates related records in the same transaction.
    @Transactional("knowledgeTransactionManager")
    public void success(
            UUID id,
            UUID parent,
            String source,
            UUID template,
            Double score,
            String model,
            ParameterizedQuery query,
            QueryExplanation explanation,
            QueryDiagnostics diagnostics,
            GenerationConfidence.Audit confidence,
            int rows,
            long executionMs,
            long totalMs) {
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("signature", reuseSignature(parent));
        metadata.put("diagnostics", diagnostics);
        if (confidence != null) metadata.put("generationConfidence", confidence);
        metadata.put("types", query.types());
        if (explanation != null) metadata.put("explanation", explanation);
        int updates =
                db.update(
                        """
                        update query_history set execution_status='SUCCESS',query_source=?,template_id=?,similarity_score=?,
                        llm_model_version=?,generated_sql=?,executed_sql=?,executed_parameters=cast(? as jsonb),
                        query_signature=cast(? as jsonb),row_count=?,execution_time_ms=?,total_response_time_ms=?,completed_at=now()
                        where query_id=? and execution_status='PENDING'
                        """,
                        source,
                        template,
                        score,
                        model,
                        model == null ? null : query.sql(),
                        query.sql(),
                        json.writeValueAsString(query.values()),
                        json.writeValueAsString(metadata),
                        rows,
                        executionMs,
                        totalMs,
                        id);
        if (updates != 1) throw ApiException.unavailable("Query history");
        updateRelatedRecords(id, parent, template);
    }

    // Updates reuse statistics and links a successful correction to the original feedback.
    private void updateRelatedRecords(UUID id, UUID parent, UUID template) {
        if (template != null)
            db.update(
                    "update sql_templates set reuse_count=reuse_count+1,last_used_at=now() where"
                        + " template_id=?",
                    template);
        if (parent != null)
            db.update(
                    "update query_feedback set corrected_query_id=?,updated_at=now() where"
                        + " query_id=? and rating<5",
                    id,
                    parent);
    }

    // Records the public error and diagnostics for a pending query.
    public void fail(UUID id, ApiException error, long elapsed) {
        String status =
                switch (error.code) {
                    case "CLARIFICATION_REQUIRED", "REJECTED", "TIMEOUT" -> error.code;
                    default -> "FAILED";
                };
        db.update(
                """
                update query_history set execution_status=?,error_code=?,error_message=?,
                    query_signature=cast(? as jsonb),total_response_time_ms=?,completed_at=now()
                where query_id=? and execution_status='PENDING'
                """,
                status,
                error.code,
                error.code.equals("REJECTED") || error instanceof com.nl2query.query_engine.execution.SqlCandidateException
                        ? error.getMessage() : null,
                json.writeValueAsString(Map.of("diagnostics", error.diagnostics)),
                elapsed,
                id);
    }
}
