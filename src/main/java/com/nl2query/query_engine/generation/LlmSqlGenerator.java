package com.nl2query.query_engine.generation;

import com.nl2query.query_engine.execution.SqlCandidateException.Reason;
import com.nl2query.query_engine.execution.SqlCandidateException;
import com.nl2query.query_engine.model.SqlGenerationProvider;
import com.nl2query.query_engine.retrieval.QueryContextRetriever.Context;
import com.nl2query.query_engine.usage.TokenUsageRecorder;

import org.springframework.stereotype.Service;

import java.util.Set;

/** All profiles share the orchestrator's validation and retry path. */
@Service
public class LlmSqlGenerator implements SqlGenerator {
    private final SqlGenerationStrategy strategy;
    private final SqlGenerationProvider provider;

    // Connects the prompt and parsing strategy to the SQL model provider.
    public LlmSqlGenerator(SqlGenerationStrategy strategy, SqlGenerationProvider provider) {
        this.strategy = strategy;
        this.provider = provider;
    }

    // Builds a prompt, requests generation, and parses the candidate.
    public Candidate generate(String question, Context context,
            SqlGenerator.Correction correction, Set<Reason> feedback, TokenUsageRecorder usage) {
        var prompt = strategy.prompt(question, context, correction, feedback);
        var output = provider.generateOutput(prompt.instructions(), prompt.input() + prompt.prefix(), usage);
        String response = output.content();
        if (response == null || response.isBlank()) throw SqlCandidateException.emptyResponse();
        var candidate = strategy.parse(prompt.complete(response), context);
        return new Candidate(candidate.query(), candidate.rationale(), candidate.generatedSql(), output.confidence());
    }
}
