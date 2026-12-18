package com.nl2query.query_engine.generation;

import com.nl2query.query_engine.execution.ParameterizedQuery;
import com.nl2query.query_engine.execution.SqlCandidateException;
import com.nl2query.query_engine.execution.SqlCandidateException.Reason;
import com.nl2query.query_engine.model.SqlGenerationProvider;
import com.nl2query.query_engine.retrieval.QueryContextRetriever.Context;

import org.springframework.stereotype.Service;

import java.util.Set;

/** All profiles share the same canonical checks and the orchestrator's validation/retry path. */
@Service
public class LlmSqlGenerator implements SqlGenerator {
    private final SqlGenerationStrategy strategy;
    private final SqlGenerationProvider provider;

    public LlmSqlGenerator(SqlGenerationStrategy strategy, SqlGenerationProvider provider) {
        this.strategy = strategy;
        this.provider = provider;
    }

    public Candidate generate(String question, Context context, ParameterizedQuery expected,
            SqlGenerator.Correction correction, Set<Reason> feedback) {
        var prompt = strategy.prompt(question, context, expected, correction, feedback);
        String response = provider.generate(prompt.instructions(), prompt.input() + prompt.prefix());
        var candidate = strategy.parse(prompt.complete(response), context);
        if (expected != null && !expected.equals(candidate.query()))
            throw new SqlCandidateException(Reason.CANONICAL);
        return candidate;
    }
}
