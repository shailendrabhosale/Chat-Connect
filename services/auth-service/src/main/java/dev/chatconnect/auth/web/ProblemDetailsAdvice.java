package dev.chatconnect.auth.web;

import dev.chatconnect.auth.account.EmailTakenException;
import dev.chatconnect.auth.account.InvalidCredentialsException;
import dev.chatconnect.auth.session.InvalidRefreshTokenException;
import dev.chatconnect.auth.throttle.ThrottledException;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * RFC 7807 for every error this service produces (MP §0, DEBT-9, ADR-026):
 * {@code type = urn:chatconnect:problem:<slug>}, {@code title}, {@code status}, {@code instance},
 * {@code traceId}. Validation errors list field + message, never the rejected value (passwords).
 * The traceId comes from the MDC (Micrometer fills it), so web-slice tests need no Tracer.
 */
@RestControllerAdvice
public class ProblemDetailsAdvice extends ResponseEntityExceptionHandler {

    public static final String TYPE_PREFIX = "urn:chatconnect:problem:";
    private static final Logger log = LoggerFactory.getLogger(ProblemDetailsAdvice.class);

    @ExceptionHandler(EmailTakenException.class)
    ResponseEntity<Object> emailTaken(EmailTakenException e, WebRequest request) {
        return problem(HttpStatus.CONFLICT, "email-taken", "Email already registered", new HttpHeaders(), request);
    }

    @ExceptionHandler(InvalidCredentialsException.class)
    ResponseEntity<Object> invalidCredentials(InvalidCredentialsException e, WebRequest request) {
        return problem(HttpStatus.UNAUTHORIZED, "invalid-credentials", "Invalid email or password", new HttpHeaders(), request);
    }

    @ExceptionHandler(InvalidRefreshTokenException.class)
    ResponseEntity<Object> invalidRefresh(InvalidRefreshTokenException e, WebRequest request) {
        return problem(HttpStatus.UNAUTHORIZED, "invalid-refresh-token", "Refresh token invalid or expired", new HttpHeaders(), request);
    }

    @ExceptionHandler(ThrottledException.class)
    ResponseEntity<Object> throttled(ThrottledException e, WebRequest request) {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.RETRY_AFTER, Long.toString(e.retryAfterSeconds()));
        return problem(HttpStatus.TOO_MANY_REQUESTS, "too-many-requests", "Too many attempts; retry later", headers, request);
    }

    /** @PreAuthorize denials surface here (inside MVC), not in the filter chain: keep them 403. */
    @ExceptionHandler(AccessDeniedException.class)
    ResponseEntity<Object> accessDenied(AccessDeniedException e, WebRequest request) {
        return problem(HttpStatus.FORBIDDEN, "forbidden", "Not allowed", new HttpHeaders(), request);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Object> unexpected(Exception e, WebRequest request) {
        log.error("unhandled error", e);
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "internal-error", "Internal error", new HttpHeaders(), request);
    }

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(
            MethodArgumentNotValidException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        ProblemDetail body = ex.getBody();
        body.setType(URI.create(TYPE_PREFIX + "validation-failed"));
        body.setTitle("Request validation failed");
        body.setDetail(null);
        List<Map<String, String>> errors = ex.getBindingResult().getFieldErrors().stream()
                .map(error -> Map.of("field", error.getField(), "message", String.valueOf(error.getDefaultMessage())))
                .toList();
        body.setProperty("errors", errors);
        return handleExceptionInternal(ex, body, headers, status, request);
    }

    /** Every framework-generated problem (400 malformed JSON, 404, 405, 415, ...) gets our shape. */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(
            Exception ex, Object body, HttpHeaders headers, HttpStatusCode statusCode, WebRequest request) {
        ResponseEntity<Object> response = super.handleExceptionInternal(ex, body, headers, statusCode, request);
        if (response != null && response.getBody() instanceof ProblemDetail problem) {
            decorate(problem, statusCode, request);
        }
        return response;
    }

    private static ResponseEntity<Object> problem(
            HttpStatus status, String slug, String title, HttpHeaders headers, WebRequest request) {
        ProblemDetail problem = ProblemDetail.forStatus(status);
        problem.setType(URI.create(TYPE_PREFIX + slug));
        problem.setTitle(title);
        decorate(problem, status, request);
        return ResponseEntity.status(status).headers(headers).body(problem);
    }

    private static void decorate(ProblemDetail problem, HttpStatusCode status, WebRequest request) {
        if (problem.getType() == null || "about:blank".equals(problem.getType().toString())) {
            HttpStatus known = HttpStatus.resolve(status.value());
            String slug = known == null ? "http-" + status.value() : known.name().toLowerCase(Locale.ROOT).replace('_', '-');
            problem.setType(URI.create(TYPE_PREFIX + slug));
        }
        if (problem.getInstance() == null && request instanceof ServletWebRequest servlet) {
            problem.setInstance(URI.create(servlet.getRequest().getRequestURI()));
        }
        String traceId = MDC.get("traceId");
        if (traceId != null) {
            problem.setProperty("traceId", traceId);
        }
    }
}
