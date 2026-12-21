package com.nl2query.query_engine.confidence;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import tools.jackson.core.JsonToken;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.*;

import static com.nl2query.query_engine.confidence.GenerationConfidence.*;

/** Map provider token boundaries to the original UTF-8 JSON before SQL or bindings are normalized. */
@Component
public class StructuredConfidenceScorer {
    private static final JsonMapper JSON = new JsonMapper();
    private final String method;
    private final ConfidenceScoringStrategy strategy;

    public StructuredConfidenceScorer(Map<String, ConfidenceScoringStrategy> strategies,
            @Value("${nl2sql.confidence.strategy:" + TokenGeometricMean.METHOD + "}") String method) {
        this.method = method;
        this.strategy = strategies.get(method);
        if (strategy == null) throw new IllegalArgumentException("Unknown confidence scoring strategy: " + method);
    }

    private GenerationConfidence unavailable(String reason) {
        return new GenerationConfidence(method, null, Map.of(), reason);
    }

    private record Token(int start, int end, double logp) {}

    public GenerationConfidence score(String content, JsonNode entries, int limit) {
        if (entries.isMissingNode() || entries.isNull()) return unavailable("LOGPROBS_NOT_RETURNED");
        if (!entries.isArray() || entries.isEmpty() || entries.size() > limit)
            return unavailable("INVALID_TOKEN_METADATA");
        try {
            byte[] raw = content.getBytes(StandardCharsets.UTF_8);
            List<Token> tokens = align(raw, entries);
            if (tokens == null) return unavailable("TOKEN_ALIGNMENT_FAILED");
            if (tokens.stream().allMatch(t -> t.logp == 0)) return unavailable("ALL_ZERO_LOGPROBS");
            return fields(raw, tokens);
        } catch (RuntimeException malformed) {
            // Scoring is optional. The regular generation parser decides whether the SQL can proceed.
            return unavailable("INVALID_TOKEN_METADATA");
        }
    }

    private static List<Token> align(byte[] raw, JsonNode entries) {
        var tokens = new ArrayList<Token>(entries.size());
        int offset = 0;
        for (var entry : entries) {
            int start = offset;
            var bytes = entry.path("bytes");
            if (bytes.isArray()) {
                for (var b : bytes) {
                    if (!b.isIntegralNumber() || !b.canConvertToInt() || offset >= raw.length
                            || b.asInt() != Byte.toUnsignedInt(raw[offset++])) return null;
                }
            } else {
                if ((!bytes.isMissingNode() && !bytes.isNull()) || !entry.path("token").isString()) return null;
                for (byte b : entry.get("token").asString().getBytes(StandardCharsets.UTF_8))
                    if (offset >= raw.length || b != raw[offset++]) return null;
            }
            if (offset == start) return null;
            var probability = entry.path("logprob");
            tokens.add(new Token(start, offset, probability.isNumber() ? probability.asDouble() : Double.NaN));
        }
        return offset == raw.length ? tokens : null;
    }

    private GenerationConfidence fields(byte[] raw, List<Token> tokens) {
        var remaining = tokens.listIterator();
        Field sql = null;
        var names = new HashMap<String, String>();
        var values = new HashMap<String, Field>();
        try (var parser = JSON.createParser(raw)) {
            while (parser.nextToken() != null) {
                if (!parser.currentToken().isScalarValue()) continue;
                String path = parser.streamReadContext().pathAsPointer().toString();
                if (path.startsWith("/parameters/") && path.endsWith("/name")) {
                    names.put(path.substring(0, path.lastIndexOf('/')), parser.getString());
                    continue;
                }
                if (!path.equals("/sql") && !(path.startsWith("/parameters/") && path.endsWith("/value"))) continue;
                int start = Math.toIntExact(parser.currentTokenLocation().getByteOffset());
                boolean quoted = parser.currentToken() == JsonToken.VALUE_STRING;
                // Force lazy string decoding before reading the offset after the closing quote.
                String value = parser.getString();
                int end = quoted ? Math.toIntExact(parser.currentLocation().getByteOffset()) - 1 : start + value.length();
                Field field = measure(remaining, quoted ? start + 1 : start, end);
                if (path.equals("/sql")) sql = field;
                else values.put(path.substring(0, path.lastIndexOf('/')), field);
            }
        }
        if (sql == null || !names.keySet().equals(values.keySet())) return unavailable("FIELD_MAPPING_FAILED");
        var parameters = new HashMap<String, Field>();
        values.forEach((path, field) -> parameters.put(names.get(path), field));
        return new GenerationConfidence(method, sql, parameters, null);
    }

    private Field measure(ListIterator<Token> tokens, int start, int end) {
        var logs = new ArrayList<Double>();
        int covered = 0;
        // Fields arrive in source order, so each token is visited at most once per overlapping field.
        while (tokens.hasNext()) {
            var t = tokens.next();
            if (t.start >= end) {
                tokens.previous();
                break;
            }
            if (t.start < start || t.end > end) continue;
            if (!Double.isFinite(t.logp) || t.logp > 0 || t.logp <= -9999)
                return new Field(null, 0, 0, end - start, null, null, null);
            logs.add(t.logp);
            covered += t.end - t.start;
        }
        if (logs.isEmpty()) return new Field(null, 0, 0, end - start, null, null, null);
        double score;
        try {
            score = strategy.score(List.copyOf(logs));
        } catch (RuntimeException failure) {
            return new Field(null, 0, 0, end - start, null, null, null);
        }
        if (!Double.isFinite(score) || score < 0 || score > 1)
            return new Field(null, 0, 0, end - start, null, null, null);
        double sum = logs.stream().mapToDouble(Double::doubleValue).sum();
        logs.sort(null);
        int n = logs.size();
        return new Field(score, n, covered, end - start, sum, Math.exp(logs.getFirst()),
                Math.exp(logs.get((n - 1) / 20)));
    }
}
