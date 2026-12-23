package com.nl2query.query_engine.feedback;

import com.nl2query.query_engine.audit.QueryAuditService;
import com.nl2query.query_engine.audit.QueryAuditService.Execution;
import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.execution.SqlValidator;
import com.nl2query.query_engine.model.EmbeddingService;
import com.nl2query.query_engine.schema.SchemaCatalogRepository;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.json.JsonMapper;

import java.util.*;

/**
 * Records feedback for successful executions and processes five-star ratings through a durable
 * indexing task. It revalidates SQL, publishes reusable templates or examples, and suspends
 * reused templates that receive a lower rating.
 */
@Service
public class FeedbackService {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final QueryAuditService history;
    private final SchemaCatalogRepository catalog;
    private final SqlValidator validator;
    private final EmbeddingService embeddings;
    private final JsonMapper json;

    // Wires feedback persistence, transaction handling, and indexing dependencies.
    public FeedbackService(
            @Qualifier("knowledgeJdbcTemplate") JdbcTemplate db,
            @Qualifier("knowledgeTransactionManager") PlatformTransactionManager manager,
            QueryAuditService history,
            SchemaCatalogRepository catalog,
            SqlValidator validator,
            EmbeddingService embeddings,
            JsonMapper json) {
        this.db = db;
        tx = new TransactionTemplate(manager);
        this.history = history;
        this.catalog = catalog;
        this.validator = validator;
        this.embeddings = embeddings;
        this.json = json;
    }

    /**
     * Reports the recorded rating, indexing status, and any associated template or corrected
     * execution.
     */
    public record State(
            UUID feedbackId,
            int rating,
            String status,
            UUID templateId,
            String templateStatus,
            UUID correctedQueryId) {}

    // Loads a user's feedback and any indexed template for the query.
    public State get(UUID queryId, String user) {
        return db
                .query(
                        """
                        select f.feedback_id,f.rating,f.processing_status,t.template_id,t.status,f.corrected_query_id
                        from query_feedback f join query_history h using(query_id)
                        left join sql_templates t on t.sql_template=h.executed_sql and t.schema_version=h.schema_version
                          and t.policy_version=h.policy_version and f.processing_status='INDEXED'
                        where f.query_id=? and f.user_id=?
                        """,
                        (rs, i) ->
                                new State(
                                        rs.getObject(1, UUID.class),
                                        rs.getInt(2),
                                        rs.getString(3),
                                        rs.getObject(4, UUID.class),
                                        rs.getString(5),
                                        rs.getObject(6, UUID.class)),
                        queryId,
                        user)
                .stream()
                .findFirst()
                .orElseThrow(ApiException::missing);
    }

    // Records feedback for a current successful execution and processes eligible indexing.
    public State submit(UUID queryId, String user, int rating, String comment) {
        var record = history.get(queryId, user);
        if (!record.status().equals("SUCCESS") || record.executed() == null)
            throw ApiException.invalid();
        if (!record.version().equals(catalog.version()))
            throw new ApiException(409, "STALE", "Execution belongs to a previous version.");
        var state = tx.execute(status -> register(record, user, rating, comment));
        if (rating == 5 && !state.status().equals("INDEXED")) index(record, state.feedbackId());
        var result = get(queryId, user);
        return result;
    }

    // Locks the execution and records its first rating without changing previous ratings.
    private State register(Execution record, String user, int rating, String comment) {
        UUID id = record.queryId();
        db.queryForObject(
                "select query_id from query_history where query_id=? for update", UUID.class, id);
        int inserted =
                db.update(
                        """
                        insert into query_feedback(query_id,user_id,rating,comment,processing_status)
                        values (?,?,?,?,?) on conflict(query_id,user_id) do nothing
                        """,
                        id,
                        user,
                        rating,
                        comment,
                        rating == 5 ? "PENDING" : "CORRECTION_REQUIRED");
        var state = get(id, user);
        if (state.rating() != rating)
            throw new ApiException(
                    409, "ALREADY_RATED", "Submit a refinement and rate the new execution.");
        if (inserted == 1) applyNewRating(record, state);
        return state;
    }

    // Queues indexing for a new approval or suspends an active template with a lower rating.
    private void applyNewRating(Execution record, State state) {
        if (state.rating() == 5)
            db.update(
                    """
                    insert into feedback_index_task(feedback_id,feedback_version,task_type)
                    select feedback_id,feedback_version,'INDEX_ACCEPTED_QUERY' from query_feedback where feedback_id=?
                    """,
                    state.feedbackId());
        else if (record.templateId() != null)
            db.update(
                    "update sql_templates set status='SUSPENDED',updated_at=now() where"
                        + " template_id=? and status='ACTIVE'",
                    record.templateId());
    }

    // Claims a task and indexes its approved query while the claim is current.
    private void index(Execution record, UUID feedback) {
        String owner = UUID.randomUUID().toString();
        if (!claimTask(feedback, owner)) return;
        try {
            String vector = embeddings.question(record.originalQuestion());
            tx.executeWithoutResult(status -> completeIndexing(record, vector, feedback, owner));
        } catch (RuntimeException e) {
            tx.executeWithoutResult(status -> markIndexingFailed(feedback, owner));
        }
    }

    // Claims a pending, failed, or expired task with retries still available.
    private boolean claimTask(UUID feedback, String owner) {
        int claimed =
                db.update(
                        """
                        update feedback_index_task set status='PROCESSING',locked_by=?,locked_at=now()
                        where feedback_id=? and task_type='INDEX_ACCEPTED_QUERY' and retry_count<max_retries
                        and (status in ('PENDING','FAILED') or (status='PROCESSING' and locked_at<now()-interval '2 minutes'))
                        """,
                        owner,
                        feedback);
        return claimed != 0;
    }

    // Revalidates the approved query and atomically publishes it with its completed status.
    private void completeIndexing(Execution record, String vector, UUID feedback, String owner) {
        if (!owns(feedback, owner)) return;
        if (!catalog.version().equals(record.version())) throw ApiException.rejected();
        var access = catalog.scope(record.version()).restrict(validator.tablesForStoredQuery(record.executed()));
        validator.validate(record.executed(), access);
        publish(record, vector);
        db.update(
                "update feedback_index_task set"
                    + " status='COMPLETED',completed_at=now(),last_error=null,locked_by=null,locked_at=null"
                    + " where feedback_id=? and locked_by=?",
                feedback,
                owner);
        db.update(
                "update query_feedback set"
                    + " processing_status='INDEXED',updated_at=now() where"
                    + " feedback_id=?",
                feedback);
    }

    // Marks the owned indexing task and feedback as failed and increments the retry count.
    private void markIndexingFailed(UUID feedback, String owner) {
        if (!owns(feedback, owner)) return;
        db.update(
                """
                update feedback_index_task set status='FAILED',retry_count=retry_count+1,locked_by=null,locked_at=null,
                last_error='Indexing failed' where feedback_id=? and locked_by=?
                """,
                feedback,
                owner);
        db.update(
                "update query_feedback set"
                    + " processing_status='FAILED',updated_at=now() where"
                    + " feedback_id=?",
                feedback);
    }

    // Locks and verifies that the indexing task still belongs to the current worker.
    private boolean owns(UUID feedback, String owner) {
        return !db.queryForList(
                        """
                        select t.task_id from feedback_index_task t join query_feedback f using(feedback_id,feedback_version)
                        where t.feedback_id=? and f.rating=5 and t.status='PROCESSING' and t.locked_by=? for update
                        """,
                        feedback,
                        owner)
                .isEmpty();
    }

    // Publishes the reusable SQL template and its example embedding.
    private void publish(Execution record, String vector) {
        UUID template = upsertTemplate(record);
        storeEmbedding(record, vector, template);
    }

    // Inserts or updates a compatible template and returns its identifier.
    private UUID upsertTemplate(Execution record) {
        var q = record.executed();
        var v = record.version();
        boolean standalone = record.parentQueryId() == null;
        String signature = json.writeValueAsString(QueryAuditService.reuseSignature(record.parentQueryId()));
        String types = json.writeValueAsString(q.types());
        String state = standalone ? "ACTIVE" : "EXAMPLE_ONLY";
        return db.queryForObject(
                """
                insert into sql_templates(sql_template,query_signature,parameter_schema,schema_version,policy_version,status,acceptance_count)
                values (?,cast(? as jsonb),cast(? as jsonb),?,?,?,1)
                on conflict(schema_version,policy_version,sql_template) do update
                set acceptance_count=sql_templates.acceptance_count+1,updated_at=now(),
                    status=case when excluded.status='ACTIVE' then 'ACTIVE' else sql_templates.status end,
                    query_signature=case when excluded.status='ACTIVE' then excluded.query_signature
                                         else sql_templates.query_signature end
                where sql_templates.status in ('ACTIVE','EXAMPLE_ONLY')
                  and sql_templates.parameter_schema=excluded.parameter_schema
                returning template_id
                """,
                UUID.class,
                q.sql(),
                signature,
                types,
                v.schema(),
                v.policy(),
                state);
    }

    // Associates the approved question, bindings and embedding with its template.
    private void storeEmbedding(Execution record, String vector, UUID template) {
        db.update(
                """
                insert into query_embeddings(template_id,original_question,embedding,original_parameters,embedding_model_version,source_query_id)
                values (?,?,cast(? as vector),cast(? as jsonb),?,?)
                on conflict(template_id,embedding_model_version,original_question) do nothing
                """,
                template,
                record.originalQuestion(),
                vector,
                json.writeValueAsString(record.executed().values()),
                record.version().model(),
                record.queryId());
    }
}
