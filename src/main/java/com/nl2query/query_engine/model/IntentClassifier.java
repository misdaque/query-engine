package com.nl2query.query_engine.model;

import com.nl2query.query_engine.usage.TokenUsageRecorder;

/** Classifies prepared questions independently of the guard's acceptance threshold. */
public interface IntentClassifier {
    /** Distinguishes data reads, persistent changes and requests outside the supported scope. */
    enum Intent { READ, MODIFY, OTHER }
    /** Pairs the selected intent with its own probability, even when the selection is MODIFY or OTHER. */
    record Decision(Intent intent, double probability) {}

    /** Returns the predicted intent and reports the token usage of the call through the usage recorder. */
    Decision classify(String input, TokenUsageRecorder usage);
}
