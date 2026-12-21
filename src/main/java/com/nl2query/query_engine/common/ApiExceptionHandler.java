package com.nl2query.query_engine.common;

import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.UUID;

/**
 * Maps application exceptions and invalid HTTP requests to structured JSON errors. Unexpected
 * failures receive a generic message to keep internal exception details out of API responses.
 */
@RestControllerAdvice(basePackages = "com.nl2query.query_engine")
public class ApiExceptionHandler {
    /**
     * Returns a stable error code and message with the affected query ID when available.
     */
    record ErrorBody(String code, String message, UUID queryId, QueryDiagnostics diagnostics) {}

    // Serializes the public error code, message, query ID, and diagnostics.
    @ExceptionHandler(ApiException.class)
    ResponseEntity<ErrorBody> problem(ApiException e) {
        return ResponseEntity.status(e.status)
                .body(new ErrorBody(e.code, e.getMessage(), e.queryId, e.diagnostics));
    }

    // Returns the standard bad request response for invalid input.
    @ExceptionHandler({
        MethodArgumentNotValidException.class,
        MethodArgumentTypeMismatchException.class,
        HttpMessageNotReadableException.class,
        MissingServletRequestParameterException.class
    })
    ResponseEntity<ErrorBody> invalid() {
        return problem(ApiException.invalid());
    }

    // Maps an unexpected exception to a generic unavailable response.
    @ExceptionHandler(Exception.class)
    ResponseEntity<ErrorBody> other() {
        return problem(ApiException.unavailable("Application dependency"));
    }
}
