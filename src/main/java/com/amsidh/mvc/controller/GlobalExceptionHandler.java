package com.amsidh.mvc.controller;

import com.amsidh.mvc.util.TripChecks;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

import java.net.SocketTimeoutException;
import java.net.URI;
import java.util.List;
import java.util.concurrent.TimeoutException;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private static final URI PROBLEM_TYPE_BASE = URI.create("about:blank");
    private static final int MAX_DETAIL_LENGTH = 300;

    @ExceptionHandler(RequestValidationException.class)
    public ResponseEntity<ProblemDetail> handleValidation(
            RequestValidationException ex,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        String requestId = TripController.resolveAndEchoRequestId(request, response);
        List<String> errors = ex.errors();
        String detail = errors.isEmpty() ? "Request validation failed." : errors.getFirst();
        ProblemDetail problem = buildProblem(
                HttpStatus.BAD_REQUEST,
                "Invalid Trip Request",
                detail,
                request,
                requestId
        );
        problem.setProperty("errors", errors);
        return toResponseEntity(problem, HttpStatus.BAD_REQUEST);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ProblemDetail> handleUnreadableBody(
            HttpMessageNotReadableException ex,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        String requestId = TripController.resolveAndEchoRequestId(request, response);
        log.warn("Malformed request body [requestId={}]", requestId);
        ProblemDetail problem = buildProblem(
                HttpStatus.BAD_REQUEST,
                "Malformed JSON Request",
                "Request body could not be parsed as valid JSON with compatible field types.",
                request,
                requestId
        );
        return toResponseEntity(problem, HttpStatus.BAD_REQUEST);
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ProblemDetail> handleUnsupportedMediaType(
            HttpMediaTypeNotSupportedException ex,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        String requestId = TripController.resolveAndEchoRequestId(request, response);
        ProblemDetail problem = buildProblem(
                HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                "Unsupported Media Type",
                "Content-Type must be application/json.",
                request,
                requestId
        );
        return toResponseEntity(problem, HttpStatus.UNSUPPORTED_MEDIA_TYPE);
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ProblemDetail> handleMethodNotAllowed(
            HttpRequestMethodNotSupportedException ex,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        String requestId = TripController.resolveAndEchoRequestId(request, response);
        ProblemDetail problem = buildProblem(
                HttpStatus.METHOD_NOT_ALLOWED,
                "Method Not Allowed",
                "HTTP method is not supported for this endpoint.",
                request,
                requestId
        );
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON);
        if (ex.getSupportedHttpMethods() != null && !ex.getSupportedHttpMethods().isEmpty()) {
            builder.allow(ex.getSupportedHttpMethods().toArray(HttpMethod[]::new));
        }
        return builder.body(problem);
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ProblemDetail> handleResponseStatus(
            ResponseStatusException ex,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        String requestId = TripController.resolveAndEchoRequestId(request, response);
        HttpStatusCode statusCode = ex.getStatusCode();
        HttpStatus resolved = HttpStatus.resolve(statusCode.value());
        String title = resolved != null ? resolved.getReasonPhrase() : "Request Failed";
        String detail = statusCode.is4xxClientError()
                ? safeDetail(ex.getReason(), "Request could not be processed.")
                : "An unexpected error occurred while processing the request.";
        if (statusCode.is5xxServerError()) {
            log.error("Server error response [requestId={}, status={}]", requestId, statusCode.value(), ex);
        }
        ProblemDetail problem = buildProblem(statusCode, title, detail, request, requestId);
        return toResponseEntity(problem, statusCode);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ProblemDetail> handleIllegalArgument(
            IllegalArgumentException ex,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        String requestId = TripController.resolveAndEchoRequestId(request, response);
        log.warn("Invalid argument [requestId={}]: {}", requestId, TripChecks.sanitizeForLog(ex.getMessage()));
        ProblemDetail problem = buildProblem(
                HttpStatus.BAD_REQUEST,
                "Invalid Request Argument",
                safeDetail(ex.getMessage(), "Request contains an invalid argument."),
                request,
                requestId
        );
        return toResponseEntity(problem, HttpStatus.BAD_REQUEST);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> handleUnexpected(
            Exception ex,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        String requestId = TripController.resolveAndEchoRequestId(request, response);
        if (isTimeout(ex)) {
            log.warn("Request timed out [requestId={}]", requestId, ex);
            ProblemDetail timeoutProblem = buildProblem(
                    HttpStatus.GATEWAY_TIMEOUT,
                    "Gateway Timeout",
                    "The trip planning request timed out. Please retry.",
                    request,
                    requestId
            );
            return toResponseEntity(timeoutProblem, HttpStatus.GATEWAY_TIMEOUT);
        }

        log.error("Unhandled error [requestId={}]", requestId, ex);
        ProblemDetail problem = buildProblem(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "Internal Server Error",
                "An unexpected error occurred while processing the request.",
                request,
                requestId
        );
        return toResponseEntity(problem, HttpStatus.INTERNAL_SERVER_ERROR);
    }

    private static ProblemDetail buildProblem(
            HttpStatusCode status,
            String title,
            String detail,
            HttpServletRequest request,
            String requestId
    ) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(PROBLEM_TYPE_BASE);
        problem.setTitle(title);
        if (request != null) {
            String path = request.getServletPath();
            if (path == null || path.isEmpty()) {
                path = request.getRequestURI();
            }
            if (path != null && !path.isEmpty() && !TripChecks.containsControlChars(path)) {
                try {
                    problem.setInstance(URI.create(path));
                } catch (IllegalArgumentException ignored) {
                    // Omit invalid URI instances rather than failing inside the error handler.
                }
            }
        }
        problem.setProperty("requestId", requestId);
        return problem;
    }

    private static ResponseEntity<ProblemDetail> toResponseEntity(ProblemDetail problem, HttpStatusCode status) {
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    private static String safeDetail(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String sanitized = TripChecks.sanitizeForLog(raw).trim();
        if (sanitized.isEmpty()) {
            return fallback;
        }
        if (sanitized.length() > MAX_DETAIL_LENGTH) {
            return sanitized.substring(0, MAX_DETAIL_LENGTH) + "...";
        }
        return sanitized;
    }

    private static boolean isTimeout(Throwable ex) {
        for (Throwable current = ex; current != null; current = current.getCause()) {
            if (current instanceof TimeoutException || current instanceof SocketTimeoutException) {
                return true;
            }
        }
        return false;
    }

    static final class RequestValidationException extends RuntimeException {
        private final List<String> errors;

        RequestValidationException(List<String> errors) {
            super("Request validation failed.");
            this.errors = List.copyOf(errors);
        }

        List<String> errors() {
            return errors;
        }
    }
}
