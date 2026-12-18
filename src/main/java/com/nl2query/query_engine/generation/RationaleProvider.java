package com.nl2query.query_engine.generation;

import com.nl2query.query_engine.execution.BusinessRationale;
import com.nl2query.query_engine.execution.ParameterizedQuery;
import com.nl2query.query_engine.usage.TokenUsageRecorder;

/** Optional public justification. Every response still goes through SQL-derived verification. */
@FunctionalInterface
public interface RationaleProvider {
    BusinessRationale rationale(String question, ParameterizedQuery query, BusinessRationale inline,
            TokenUsageRecorder usage);

    default BusinessRationale rationale(String question, ParameterizedQuery query, BusinessRationale inline) {
        return rationale(question, query, inline, TokenUsageRecorder.NONE);
    }
}
