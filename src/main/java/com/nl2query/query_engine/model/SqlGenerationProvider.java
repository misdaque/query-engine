package com.nl2query.query_engine.model;

/**
 * Defines the model call that takes system instructions and a separate input message. The caller
 * interprets the returned text using the query engine's JSON contract.
 */
public interface SqlGenerationProvider {
    String generate(String instructions, String input);
}
