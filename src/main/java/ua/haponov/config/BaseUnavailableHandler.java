package ua.haponov.config;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.servlet.ModelAndView;
import ua.haponov.bases.BaseUnavailableException;
import ua.haponov.bases.InfoBases;

import java.util.Map;

/** Если база MS SQL недоступна, страница предлагает перейти к другой базе, а API отвечает 503. */
@Slf4j
@ControllerAdvice
@RequiredArgsConstructor
public class BaseUnavailableHandler {

    private final InfoBases bases;

    @ExceptionHandler({BaseUnavailableException.class, CannotGetJdbcConnectionException.class})
    public Object handle(Exception e, HttpServletRequest request) {
        log.error("{}: {}", e.getMessage(), NestedExceptionUtils.getMostSpecificCause(e).getMessage());
        if (request.getRequestURI().equals(request.getContextPath() + "/logs")) {
            return new ModelAndView("base-unavailable", Map.of("bases", bases.all()), HttpStatus.SERVICE_UNAVAILABLE);
        }
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error", "Database is unavailable"));
    }
}
