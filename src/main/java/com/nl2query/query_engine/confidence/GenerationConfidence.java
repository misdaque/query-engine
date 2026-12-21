package com.nl2query.query_engine.confidence;

import java.util.Map;

/** Request-local field measurements. Persist only the SQL summary and binding counts. */
public record GenerationConfidence(String method, Field sql, Map<String, Field> parameters, String reason) {
    public record Field(Double score, int tokenCount, int scoredBytes, int totalBytes,
                        Double logSum, Double minimum, Double fifthPercentile) {
        boolean complete() { return score != null && scoredBytes == totalBytes; }
    }

    public GenerationConfidence {
        parameters = Map.copyOf(parameters);
    }

    public static GenerationConfidence unavailable(String reason) {
        return new GenerationConfidence(null, null, Map.of(), reason);
    }

    public record DisplayField(Double score, int tokenCount, int scoredBytes, int totalBytes) {
        static DisplayField from(Field field) {
            return new DisplayField(field.score(), field.tokenCount(), field.scoredBytes(), field.totalBytes());
        }
    }

    public record Report(String method, String status, String reason, boolean calibrated,
                         DisplayField sql, Map<String, DisplayField> parameters) {}

    public Report report(String status) {
        var bindings = new java.util.TreeMap<String, DisplayField>();
        parameters.forEach((name, field) -> bindings.put(name, DisplayField.from(field)));
        return new Report(method, status, reason, false, sql == null ? null : DisplayField.from(sql), bindings);
    }

    public record Audit(String method, String status, String reason, String profile, Field sql,
                        Integer bindingCount, Integer completeBindings, Double weakestCompleteBinding) {}

    public Audit audit(String profile) {
        int complete = (int) parameters.values().stream().filter(Field::complete).count();
        Double weakest = parameters.values().stream().filter(Field::complete).map(Field::score)
                .min(Double::compare).orElse(null);
        String status = "AVAILABLE";
        if ("CACHE_HIT".equals(reason)) status = "NOT_APPLICABLE";
        else if (sql == null || sql.score() == null && parameters.values().stream().noneMatch(f -> f.score() != null))
            status = "UNAVAILABLE";
        else if (!sql.complete() || complete < parameters.size()) status = "PARTIAL";
        return new Audit(method, status, reason, profile, sql, sql == null ? null : parameters.size(), sql == null ? null : complete, weakest);
    }
}
