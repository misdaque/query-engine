package com.nl2query.query_engine.model;

import com.nl2query.query_engine.confidence.GenerationConfidence;

public record GenerationOutput(String content, GenerationConfidence confidence) {
    @Override public String toString() { return "GenerationOutput[redacted]"; }
}
