package com.nl2query.query_engine.confidence;

import org.springframework.stereotype.Component;

import java.util.List;

@Component(TokenGeometricMean.METHOD)
public class TokenGeometricMean implements ConfidenceScoringStrategy {
    public static final String METHOD = "TOKEN_GEOMETRIC_MEAN_V1";

    @Override
    public double score(List<Double> logProbabilities) {
        return Math.exp(logProbabilities.stream().mapToDouble(Double::doubleValue).average().orElseThrow());
    }
}
