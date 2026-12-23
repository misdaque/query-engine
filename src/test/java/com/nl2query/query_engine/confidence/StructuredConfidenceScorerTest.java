package com.nl2query.query_engine.confidence;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.*;

class StructuredConfidenceScorerTest {
    private static final JsonMapper JSON = new JsonMapper();

    private final StructuredConfidenceScorer scorer = new StructuredConfidenceScorer(
            Map.of(TokenGeometricMean.METHOD, new TokenGeometricMean()), TokenGeometricMean.METHOD);

    @Test
    void separatesSqlAndSalaryRegardlessOfPropertyOrder() {
        String start = "{\"parameters\":[{\"value\":";
        String middle = ",\"name\":\"amount\"}],\"sql\":\"";
        var parts = List.of(start, "150", "000", middle, "A", "B", "\"}");
        var logs = List.of(-9.0, 0.0, 0.0, -9.0, Math.log(.81), 0.0, -9.0);
        var entries = JSON.createArrayNode();
        for (int i = 0; i < parts.size(); i++)
            entries.addObject().put("token", parts.get(i)).put("logprob", logs.get(i));
        var result = scorer.score(String.join("", parts), entries, 20);
        assertThat(result.sql().score()).isCloseTo(.90, within(1e-12));
        assertThat(result.parameters().get("amount").score()).isOne();
        assertThat(result.audit("STRUCTURED_JSON").status()).isEqualTo("AVAILABLE");

        entries.get(1).asObject().put("logprob", -9999);
        result = scorer.score(String.join("", parts), entries, 20);
        assertThat(result.sql().score()).isCloseTo(.90, within(1e-12));
        assertThat(result.parameters().get("amount").score()).isNull();
        assertThat(result.audit("STRUCTURED_JSON").status()).isEqualTo("PARTIAL");
    }

    @Test
    void selectsAnInstalledFormulaByConfigurationAndAuditsItsVersion() {
        var context = new ApplicationContextRunner()
                .withUserConfiguration(StructuredConfidenceScorer.class, TokenGeometricMean.class)
                .withBean("WEAKEST_TOKEN_V1", ConfidenceScoringStrategy.class,
                        () -> logs -> Math.exp(Collections.min(logs)));
        String[] pieces = {"{\"sql\":\"", "A", "B", "\",\"parameters\":[{\"value\":", "150000", ",\"name\":\"salary\"}]}"};
        var entries = JSON.createArrayNode();
        for (String piece : pieces) {
            double logp = switch (piece) {
                case "A" -> Math.log(.81);
                case "150000" -> Math.log(.64);
                default -> 0;
            };
            entries.addObject().put("token", piece).put("logprob", logp);
        }
        context.run(app -> {
            var result = app.getBean(StructuredConfidenceScorer.class).score(String.join("", pieces), entries, 20);
            assertThat(result.sql().score()).isCloseTo(.90, within(1e-12));
            assertThat(result.audit("STRUCTURED_JSON").method()).isEqualTo(TokenGeometricMean.METHOD);
        });
        context.withPropertyValues("nl2sql.confidence.strategy=WEAKEST_TOKEN_V1").run(app -> {
            var result = app.getBean(StructuredConfidenceScorer.class).score(String.join("", pieces), entries, 20);
            assertThat(result.sql().score()).isCloseTo(.81, within(1e-12));
            assertThat(result.parameters().get("salary").score()).isCloseTo(.64, within(1e-12));
            assertThat(result.audit("STRUCTURED_JSON").method()).isEqualTo("WEAKEST_TOKEN_V1");
        });
        context.withPropertyValues("nl2sql.confidence.strategy=MISSING").run(app ->
                assertThat(app.getStartupFailure()).hasRootCauseMessage("Unknown confidence scoring strategy: MISSING"));
    }

    @Test
    void countsEscapesAndSplitUtf8AndExcludesCrossingTokens() {
        var raw = "{\"sql\":\"a₹\\\"b\",\"parameters\":[]}";
        var entries = JSON.createArrayNode();
        var data = raw.getBytes(StandardCharsets.UTF_8);
        // First token contains the opening quote and the first SQL character.
        int first = raw.indexOf('a') + 1;
        entries.addObject().put("token", raw.substring(0, first)).put("logprob", 0);
        for (int i = first; i < data.length; i++)
            entries.addObject().put("logprob", -1).putArray("bytes").add(Byte.toUnsignedInt(data[i]));
        var result = scorer.score(raw, entries, 100);
        assertThat(result.sql().totalBytes()).isEqualTo(7);
        assertThat(result.sql().scoredBytes()).isEqualTo(6);
        assertThat(result.audit("STRUCTURED_JSON").status()).isEqualTo("PARTIAL");
        entries.remove(1);
        assertThat(scorer.score(raw, entries, 100).reason()).isEqualTo("TOKEN_ALIGNMENT_FAILED");
    }
}
