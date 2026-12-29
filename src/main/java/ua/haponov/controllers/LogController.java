package ua.haponov.controllers;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import ua.haponov.services.LogService;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/logs")
public class LogController {

    private final LogService logService;

    /** Свой экземпляр сервиса: предел времени запроса не действует на перенос, очистку и страницы. */
    public LogController(DataSource dataSource, @Value("${app.api.query-timeout-seconds}") int queryTimeoutSeconds) {
        JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcTemplate.setQueryTimeout(queryTimeoutSeconds);
        this.logService = new LogService(jdbcTemplate);
    }

    @GetMapping
    public Map<String, Object> getLogs(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size,
            @RequestParam(defaultValue = "asc") String order,
            @RequestParam(required = false) String search,
            @RequestParam(required = false) String guid,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime to,
            @RequestParam(required = false) List<Integer> computerIds,
            @RequestParam(required = false) List<Integer> userIds,
            @RequestParam(required = false) List<Integer> appIds,
            @RequestParam(required = false) List<Integer> eventIds,
            @RequestParam(required = false) List<Integer> severityIds,
            @RequestParam(required = false) List<Integer> metadataIds) {

        if (!order.equals("asc") && !order.equals("desc")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid value of parameter 'order': expected asc or desc");
        }
        checkYear("from", from);
        checkYear("to", to);
        return logService.getLogsPaged(order.equals("desc"), page, size, guid, search, from, to,
                computerIds, userIds, appIds, eventIds, severityIds, metadataIds);
    }

    /** Другие годы MS SQL не хранит. */
    private static void checkYear(String name, LocalDateTime time) {
        if (time != null && (time.getYear() < 1 || time.getYear() > 9999)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Invalid value of parameter '" + name + "': year must be from 1 to 9999");
        }
    }
}
