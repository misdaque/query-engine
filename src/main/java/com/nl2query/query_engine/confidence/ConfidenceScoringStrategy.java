package com.nl2query.query_engine.confidence;

import java.util.List;

/** A stateless field scoring formula. The Spring bean name is its versioned audit identifier. */
@FunctionalInterface
public interface ConfidenceScoringStrategy {
    /** Receives finite token log probabilities in generation order. Return a score in [0, 1]. */
    double score(List<Double> logProbabilities);
}
