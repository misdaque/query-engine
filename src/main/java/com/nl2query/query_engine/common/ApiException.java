package com.nl2query.query_engine.common;

import java.util.UUID;

/**
 * Represents an application failure with an HTTP status, a stable error code, and a client-facing
 * message. The orchestrator attaches the query ID when an audit entry exists.
 */
public class ApiException extends RuntimeException {
    public final int status;
    public final String code;
    /** Application-defined log category. Never pass through provider text or user input. */
    public final String reasonCode;
    public UUID queryId;
    public QueryDiagnostics diagnostics;

    // Creates an API error whose reason defaults to its public code.
    public ApiException(int status, String code, String message) {
        this(status, code, code, message);
    }

    // Creates an API error with a specific reason code and public message.
    public ApiException(int status, String code, String reasonCode, String message) {
        super(message);
        this.status = status;
        this.code = code;
        this.reasonCode = reasonCode;
    }

    // Creates the error for a rejected query.
    public static ApiException rejected() {
        return new ApiException(422, "REJECTED", "Request outside supported read-only scope.");
    }

    // Creates the error for a prompt that exceeds its context limit.
    public static ApiException contextTooLarge() {
        return new ApiException(422, "CLARIFICATION_REQUIRED", "CONTEXT_LIMIT",
                "The question and related data definitions exceed the model input budget. Which records and measure should I focus on?");
    }

    // Creates the error for a missing resource.
    public static ApiException missing() {
        return new ApiException(404, "NOT_FOUND", "Unknown session or record.");
    }

    // Creates the error for an unavailable service.
    public static ApiException unavailable(String service) {
        return new ApiException(503, "UNAVAILABLE", service + " unavailable.");
    }

    // Creates the error for invalid request input.
    public static ApiException invalid() {
        return new ApiException(400, "INVALID_INPUT", "Check the supplied request fields.");
    }
}
