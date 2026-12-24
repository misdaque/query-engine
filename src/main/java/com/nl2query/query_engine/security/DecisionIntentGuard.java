package com.nl2query.query_engine.security;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.model.IntentClassifier;
import com.nl2query.query_engine.usage.TokenUsageRecorder;

/** Applies the read threshold and maps rejected decisions to fixed user-facing messages. */
public record DecisionIntentGuard(IntentClassifier classifier, double minReadProbability) implements IntentGuard {
    /** Screens locally before classification and lets only sufficiently probable READ requests proceed. */
    @Override
    public void check(String input, TokenUsageRecorder usage) {
        IntentInputScreen.screenInput(input);
        // Future exact cache wraps classify only. Every request is a miss today.
        var decision = classifier.classify(input, usage);
        switch (decision.intent()) {
            case MODIFY -> throw new ApiException(422, "REJECTED", "DATABASE_COMMAND",
                    "I can only read data. Please start a new question about the records you want to see.");
            case OTHER -> throw new ApiException(422, "REJECTED", "OUT_OF_SCOPE",
                    "I can help you explore your data. Try a new question asking for a count, list or comparison.");
            case READ -> {
                if (!(decision.probability() >= minReadProbability))
                    throw new ApiException(422, "REJECTED", "UNCERTAIN_INTENT",
                            "I couldn't confirm this was read-only. Please start a new question describing what to display.");
            }
        }
    }
}
