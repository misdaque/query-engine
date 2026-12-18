package com.nl2query.query_engine.execution;

import java.util.List;

/** Rationale is optional model prose. Steps and limitations come only from the execution. */
public record QueryExplanation(String rationale, List<String> steps, List<String> limitations) {}
