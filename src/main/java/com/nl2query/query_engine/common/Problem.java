package com.nl2query.query_engine.common;

import java.util.UUID;

/**
 * Represents an application failure with an HTTP status, a stable error code, and a client-facing
 * message. The orchestrator attaches the query ID when an audit entry exists.
 */
public class Problem extends RuntimeException {
    public final int status;
    public final String code;
    public UUID queryId;

    public Problem(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public static Problem rejected() {
        return new Problem(422, "REJECTED", "Request outside supported read-only scope.");
    }

    public static Problem missing() {
        return new Problem(404, "NOT_FOUND", "Unknown session or record.");
    }

    public static Problem unavailable(String service) {
        return new Problem(503, "UNAVAILABLE", service + " unavailable.");
    }

    public static Problem invalid() {
        return new Problem(400, "INVALID_INPUT", "Check the supplied request fields.");
    }
}
