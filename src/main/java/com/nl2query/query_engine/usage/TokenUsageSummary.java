package com.nl2query.query_engine.usage;

import java.util.List;
import java.util.function.Function;

/** Only counts and configured model identifiers are retained. Calls are in invocation order. */
public record TokenUsageSummary(
        EmbeddingCache embeddingCache, Stage intent, Stage embedding, Stage generation, Stage explanation,
        Long totalInputTokens, Long totalOutputTokens, Long totalTokens,
        Measurement measurement, List<Call> calls) {
    public enum Operation { INTENT, QUESTION_EMBEDDING, SQL_GENERATION, QUERY_EXPLANATION }
    public enum EmbeddingCache { SKIPPED, HIT, MISS }
    public enum Measurement { NO_CALLS, PROVIDER_REPORTED, PARTIAL, UNAVAILABLE }
    public record Call(Operation operation, String provider, String model, TokenUsage usage) {}
    public record Stage(int attempts, Long inputTokens, Long outputTokens, Long totalTokens) {}

    // Aggregates recorded calls and embedding cache usage into a query summary.
    static TokenUsageSummary from(EmbeddingCache cache, List<Call> entries) {
        var calls = List.copyOf(entries);
        var all = totals(calls);
        var measurement = calls.isEmpty() ? Measurement.NO_CALLS
                : all.totalTokens() != null ? Measurement.PROVIDER_REPORTED
                : calls.stream().allMatch(c -> c.usage().equals(TokenUsage.UNKNOWN))
                    ? Measurement.UNAVAILABLE : Measurement.PARTIAL;
        return new TokenUsageSummary(cache, stage(calls, Operation.INTENT), stage(calls, Operation.QUESTION_EMBEDDING),
                stage(calls, Operation.SQL_GENERATION), stage(calls, Operation.QUERY_EXPLANATION),
                all.inputTokens(), all.outputTokens(), all.totalTokens(), measurement, calls);
    }

    // Summarizes usage for one operation.
    private static Stage stage(List<Call> calls, Operation operation) {
        return totals(calls.stream().filter(c -> c.operation() == operation).toList());
    }

    // Combines the available token counts and tracks incomplete measurements.
    private static Stage totals(List<Call> calls) {
        return new Stage(calls.size(), sum(calls, TokenUsage::inputTokens),
                sum(calls, TokenUsage::outputTokens), sum(calls, TokenUsage::totalTokens));
    }

    // A partial sum must never look like the cost of the entire request.
    private static Long sum(List<Call> calls, Function<TokenUsage, Long> field) {
        long sum = 0;
        for (var call : calls) {
            Long count = field.apply(call.usage());
            if (count == null || count < 0 || count > Long.MAX_VALUE - sum) return null;
            sum += count;
        }
        return sum;
    }
}
