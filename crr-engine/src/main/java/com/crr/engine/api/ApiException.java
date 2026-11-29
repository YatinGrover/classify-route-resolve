package com.crr.engine.api;

import org.springframework.http.HttpStatus;

/**
 * The one exception type for expected errors. Services throw it; ApiErrorHandler turns it
 * into the PRD error body { code, message, details, traceId } with the right HTTP status.
 */
public class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;
    private final Object details;

    /** Creates an error with an HTTP status, a PRD error code, a message and optional details. */
    public ApiException(HttpStatus status, String code, String message, Object details) {
        super(message);
        this.status = status;
        this.code = code;
        this.details = details;
    }

    /**
     * 404 NOT_FOUND. Also used for resources that belong to another account, so nobody can
     * tell "does not exist" apart from "not yours" and IDs cannot be enumerated (EC-4.8).
     */
    public static ApiException notFound(String what) {
        return new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", what + " not found", null);
    }

    /** 400 VALIDATION_FAILED, with the offending field in details. */
    public static ApiException validation(String field, String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", message, java.util.Map.of("field", field));
    }

    /** 409: the request is valid but the current state does not allow it, e.g. nothing left to pay. */
    public static ApiException conflict(String code, String message, Object details) {
        return new ApiException(HttpStatus.CONFLICT, code, message, details);
    }

    /** 422: understood, but the business rules do not allow it, e.g. a number that cannot be recharged. */
    public static ApiException unprocessable(String code, String message, Object details) {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, code, message, details);
    }

    /** 429 RATE_LIMITED: too many requests in the window, e.g. looking up many numbers (EC-11.13). */
    public static ApiException rateLimited(String message) {
        return new ApiException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", message, null);
    }

    /** 401 UNAUTHENTICATED: missing or unknown bearer token. */
    public static ApiException unauthenticated() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "Missing or invalid bearer token", null);
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }

    public Object details() {
        return details;
    }
}
