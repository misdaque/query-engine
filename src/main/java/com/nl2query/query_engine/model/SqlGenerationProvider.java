package com.nl2query.query_engine.model;

import com.nl2query.query_engine.usage.TokenUsageRecorder;

/**
 * Defines the model call that takes system instructions and a separate input message. The caller
 * interprets the returned text using the selected generation profile.
 */
public interface SqlGenerationProvider {
    // Requests generated text and records any measured usage.
    String generate(String instructions, String input, TokenUsageRecorder usage);

    default GenerationOutput generateOutput(String instructions, String input, TokenUsageRecorder usage) {
        return new GenerationOutput(generate(instructions, input, usage), null);
    }

    // Requests generated text without recording usage.
    default String generate(String instructions, String input) {
        return generate(instructions, input, TokenUsageRecorder.NONE);
    }
}
