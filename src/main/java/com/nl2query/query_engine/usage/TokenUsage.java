package com.nl2query.query_engine.usage;

/** A missing count is unknown. A reported total can still be useful without its breakdown. */
public record TokenUsage(Long inputTokens, Long outputTokens, Long totalTokens) {
    public static final TokenUsage UNKNOWN = new TokenUsage(null, null, null);

    // Creates a usage reading from the reported token counts.
    public static TokenUsage reported(Long input, Long output, Long total) {
        if (input != null && input < 0 || output != null && output < 0 || total != null && total < 0)
            return UNKNOWN;
        if (total != null && (input != null && input > total || output != null && output > total))
            return UNKNOWN;
        if (input != null && output != null) {
            if (input > Long.MAX_VALUE - output) return UNKNOWN;
            long sum = input + output;
            if (total != null && total != sum) return UNKNOWN;
            total = sum;
        }
        return new TokenUsage(input, output, total);
    }
}
