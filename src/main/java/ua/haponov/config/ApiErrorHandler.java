package ua.haponov.config;

import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.Map;

/** Ошибки /api/** - JSON с полем error, без стека и текста SQL. Ошибки страниц обрабатываются как обычно. */
@Slf4j
@ControllerAdvice
@Order(1) // после BaseUnavailableHandler
public class ApiErrorHandler {

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, String>> handle(Exception e, HttpServletRequest request) throws Exception {
        if (!request.getRequestURI().startsWith(request.getContextPath() + "/api/")) {
            throw e;
        }
        if (e instanceof MethodArgumentTypeMismatchException mismatch) {
            return error(HttpStatus.BAD_REQUEST, "Invalid value of parameter '" + mismatch.getName() + "': expected "
                    + expected(mismatch.getRequiredType()));
        }
        if (e instanceof HttpMessageNotReadableException) {
            return error(HttpStatus.BAD_REQUEST, "Request body is missing or invalid");
        }
        if (e instanceof ErrorResponse response) {
            String message = e instanceof ResponseStatusException status && status.getReason() != null
                    ? status.getReason() : response.getBody().getDetail();
            return error(response.getStatusCode(), response.getHeaders(),
                    message != null ? message : response.getBody().getTitle());
        }
        if (e instanceof QueryTimeoutException) {
            log.warn("Query timed out: {}", request.getRequestURI());
            return error(HttpStatus.GATEWAY_TIMEOUT, "Query took too long, narrow the period or add filters");
        }
        if (e instanceof DataAccessResourceFailureException) {
            log.error("Connection to MS SQL is lost", e);
            return error(HttpStatus.SERVICE_UNAVAILABLE, "Database is unavailable");
        }
        log.error("Request failed: {}", request.getRequestURI(), e);
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "Internal error, see the service log");
    }

    private static String expected(Class<?> type) {
        if (type == LocalDateTime.class) {
            return "local date and time like 2026-03-04T10:00:00";
        }
        return type == int.class ? "an integer" : "integers separated by commas";
    }

    private static ResponseEntity<Map<String, String>> error(HttpStatusCode status, String message) {
        return error(status, HttpHeaders.EMPTY, message);
    }

    private static ResponseEntity<Map<String, String>> error(HttpStatusCode status, HttpHeaders headers, String message) {
        return ResponseEntity.status(status).headers(headers).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", String.valueOf(message)));
    }
}
