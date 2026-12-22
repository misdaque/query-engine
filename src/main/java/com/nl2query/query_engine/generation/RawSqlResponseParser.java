package com.nl2query.query_engine.generation;

import com.nl2query.query_engine.config.QueryEngineProperties.SqlBudget;
import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.execution.SqlCandidateException;
import com.nl2query.query_engine.execution.SqlCandidateException.Reason;

/** Unwrap one complete SQL code block, never extract a query from mixed prose or multiple blocks. */
final class RawSqlResponseParser {
    // Keeps parsing of raw model responses static.
    private RawSqlResponseParser() {}

    // Extracts a raw SQL statement or reports a rejection or clarification.
    static String statement(String response) {
        if (response == null || response.isBlank() || response.length() > SqlBudget.CHAR_CEILING + 40)
            throw new SqlCandidateException(Reason.FORMAT);
        String raw = response.strip();
        if (raw.equals("CLARIFICATION_REQUIRED"))
            throw new ApiException(422, "CLARIFICATION_REQUIRED", "MODEL_NEEDS_DETAIL",
                    "Which records, measure and filters should I use?");
        if (raw.equals("REJECTED") || raw.startsWith("REJECTED "))
            throw ModelRejection.rejected(raw.substring("REJECTED".length()).strip());
        if (raw.startsWith("```")) {
            var lines = raw.lines().toList();
            if (lines.size() < 3 || !lines.getFirst().matches("(?i)```(?:sql|postgresql)?")
                    || !lines.getLast().equals("```"))
                throw new SqlCandidateException(Reason.FORMAT);
            raw = String.join("\n", lines.subList(1, lines.size() - 1)).strip();
        }
        if (!raw.regionMatches(true, 0, "SELECT", 0, 6) || raw.contains("```"))
            throw new SqlCandidateException(Reason.FORMAT);
        return raw;
    }
}
