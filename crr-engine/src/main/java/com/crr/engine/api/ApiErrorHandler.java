package com.crr.engine.api;

import com.crr.engine.auth.AuthInterceptor;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.Map;

/**
 * Turns every error into one body:
 *   { "code": "NOT_FOUND", "message": "...", "details": ..., "traceId": "..." }
 */
@RestControllerAdvice
public class ApiErrorHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiErrorHandler.class);

    /** The JSON error body. */
    public record ErrorBody(String code, String message, Object details, String traceId) {
    }

    /** Expected errors thrown by our own code. */
    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ErrorBody> handleApi(ApiException e, HttpServletRequest request) {
        return body(e.status(), e.code(), e.getMessage(), e.details(), request);
    }

    /** A required query parameter is missing. */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ErrorBody> handleMissingParam(MissingServletRequestParameterException e, HttpServletRequest request) {
        return body(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", e.getMessage(),
                Map.of("field", e.getParameterName()), request);
    }

    /** A query parameter has the wrong type, e.g. ?generate=abc. */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ErrorBody> handleTypeMismatch(MethodArgumentTypeMismatchException e, HttpServletRequest request) {
        return body(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Invalid value for " + e.getName(),
                Map.of("field", e.getName()), request);
    }

    /** A JSON body that is missing or not valid JSON. */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorBody> handleUnreadable(HttpMessageNotReadableException e, HttpServletRequest request) {
        return body(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "The request body is missing or not valid JSON", null, request);
    }

    /** No route matches the URL. */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ErrorBody> handleNoRoute(NoResourceFoundException e, HttpServletRequest request) {
        return body(HttpStatus.NOT_FOUND, "NOT_FOUND", "No such endpoint", null, request);
    }

    /** Anything unexpected: logged with its traceId, returned as a generic 500. */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorBody> handleUnexpected(Exception e, HttpServletRequest request) {
        log.error("Unexpected error, traceId={}", request.getAttribute(AuthInterceptor.TRACE_ID), e);
        return body(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "Something went wrong", null, request);
    }

    /** Builds the response with the request's traceId. */
    private ResponseEntity<ErrorBody> body(HttpStatus status, String code, String message, Object details,
                                           HttpServletRequest request) {
        Object traceId = request.getAttribute(AuthInterceptor.TRACE_ID);
        return ResponseEntity.status(status)
                .body(new ErrorBody(code, message, details, traceId == null ? null : traceId.toString()));
    }
}
