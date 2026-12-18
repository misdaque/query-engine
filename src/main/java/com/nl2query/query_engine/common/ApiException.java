package com.nl2query.query_engine.common;

import java.util.UUID;

/**
 * Represents an application failure with an HTTP status, a stable error code, and a client-facing
 * message. The orchestrator attaches the query ID when an audit entry exists.
 */
public class ApiException extends RuntimeException {
    public final int status;
    public final String code;
    public UUID queryId;
    public QueryDiagnostics diagnostics;

    public ApiException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public static ApiException rejected() {
        return new ApiException(422, "REJECTED", "Request outside supported read-only scope.");
    }

    public static ApiException missing() {
        return new ApiException(404, "NOT_FOUND", "Unknown session or record.");
    }

    public static ApiException unavailable(String service) {
        return new ApiException(503, "UNAVAILABLE", service + " unavailable.");
    }

    public static ApiException invalid() {
        return new ApiException(400, "INVALID_INPUT", "Check the supplied request fields.");
    }
}
