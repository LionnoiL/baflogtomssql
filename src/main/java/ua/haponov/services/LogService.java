package ua.haponov.services;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ua.haponov.dto.Log;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class LogService {

    static final int MAX_PAGE_SIZE = 1000;

    private static final String SELECT_LOGS = "SELECT els.row_id as id, els.event_date as timestamp, els.comment as message, els.data_info as dataInfo, " +
            "u.user_name as userName, en.event_human_name as eventName, c.computer_name as computerName, " +
            "app.app_name as applicationName, m.metadata_name as metadataName, sl.severity_name as severityName, sl.severity_color as severityColor " +
            "FROM EventLogSync els ";

    // Меньше 5000 блокировок, чтобы MS SQL не блокировал таблицу целиком
    static final int DELETE_BATCH_SIZE = 4000;

    private final JdbcTemplate jdbcTemplate;

    @Transactional
    public int deleteLogs(LocalDateTime date) {
        String sql = "DELETE FROM EventLogSync WHERE event_date <= ?";
        return jdbcTemplate.update(sql, date);
    }

    /** Удаляет порциями, каждая - отдельная транзакция: журнал блокировок не растет, перенос не ждет. */
    public int deleteLogs(LocalDateTime date, List<Integer> excludedEventIds) {
        StringBuilder sql = new StringBuilder("DELETE TOP (" + DELETE_BATCH_SIZE + ") FROM EventLogSync WHERE event_date <= ?");
        List<Object> params = new ArrayList<>();
        params.add(date);

        if (excludedEventIds != null && !excludedEventIds.isEmpty()) {
            String placeholders = excludedEventIds.stream()
                    .map(id -> "?")
                    .collect(Collectors.joining(","));
            // NULL NOT IN (...) не истинно: без IS NULL записи без события не удалялись бы никогда
            sql.append(" AND (event_id IS NULL OR event_id NOT IN (").append(placeholders).append("))");
            params.addAll(excludedEventIds);
        }

        int total = 0;
        int deleted;
        do {
            deleted = jdbcTemplate.update(sql.toString(), params.toArray());
            total += deleted;
        } while (deleted == DELETE_BATCH_SIZE);
        return total;
    }

    @Transactional
    public int deleteLogsByDateAndEvent(LocalDateTime date, Integer eventId) {
        StringBuilder sql = new StringBuilder("DELETE FROM EventLogSync WHERE event_date <= ?");
        List<Object> params = new ArrayList<>();
        params.add(date);

        if (eventId != null) {
            sql.append(" AND event_id = ?");
            params.add(eventId);
        }

        return jdbcTemplate.update(sql.toString(), params.toArray());
    }

    public Map<String, Object> getLogsPaged(
            int page, int size, String guid, String search, LocalDateTime from, LocalDateTime to,
            List<Integer> computerIds, List<Integer> userIds, List<Integer> appIds,
            List<Integer> eventIds, List<Integer> severityIds, List<Integer> metadataIds) {

        page = Math.max(page, 0);
        size = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);

        StringBuilder whereClause = new StringBuilder(" WHERE 1=1 ");
        List<Object> params = new ArrayList<>();

        buildWhereClause(whereClause, params, guid, search, from, to, computerIds, userIds, appIds, eventIds, severityIds, metadataIds);

        String countSql = "SELECT COUNT(*) FROM EventLogSync els " + getJoins() + whereClause;
        Integer totalRows = jdbcTemplate.queryForObject(countSql, Integer.class, params.toArray());

        // Сортировка по дате идет по индексу; по одному row_id сервер просматривал бы таблицу с начала
        String dataSql = SELECT_LOGS + getJoins() + whereClause +
                " ORDER BY els.event_date, els.row_id OFFSET ? ROWS FETCH NEXT ? ROWS ONLY";

        params.add((long) page * size);
        params.add(size);

        List<Log> logs = jdbcTemplate.query(dataSql, params.toArray(), new BeanPropertyRowMapper<>(Log.class));

        return Map.of(
                "content", logs,
                "totalElements", totalRows,
                "page", page,
                "size", size,
                "totalPages", (int) Math.ceil((double) totalRows / size)
        );
    }

    /** Последние записи по отбору, новые сначала. Общее количество не считается. */
    public List<Log> findLatest(
            int limit, String guid, String search, LocalDateTime from, LocalDateTime to,
            List<Integer> computerIds, List<Integer> userIds, List<Integer> appIds,
            List<Integer> eventIds, List<Integer> severityIds, List<Integer> metadataIds) {

        StringBuilder whereClause = new StringBuilder(" WHERE 1=1 ");
        List<Object> params = new ArrayList<>();
        buildWhereClause(whereClause, params, guid, search, from, to, computerIds, userIds, appIds, eventIds, severityIds, metadataIds);
        params.add(limit);

        return jdbcTemplate.query(SELECT_LOGS + getJoins() + whereClause +
                        " ORDER BY els.event_date DESC, els.row_id DESC OFFSET 0 ROWS FETCH NEXT ? ROWS ONLY",
                new BeanPropertyRowMapper<>(Log.class), params.toArray());
    }

    private String getJoins() {
        return """
                LEFT JOIN Users u ON els.user_id = u.user_id
                LEFT JOIN EventNames en ON els.event_id = en.event_id
                LEFT JOIN Computers c ON els.computer_id = c.computer_id
                LEFT JOIN Applications app ON els.app_id = app.app_id
                LEFT JOIN Metadata m ON els.metadata_id = m.metadata_id
                LEFT JOIN SeverityLevels sl ON els.severity = sl.severity_id
                """;
    }

    private void buildWhereClause(StringBuilder where, List<Object> params, String guid, String search,
                                  LocalDateTime from, LocalDateTime to,
                                  List<Integer> computerIds, List<Integer> userIds,
                                  List<Integer> appIds, List<Integer> eventIds,
                                  List<Integer> severityIds, List<Integer> metadataIds) {

        if (guid != null && !guid.isBlank()) {
            where.append(" AND els.data = ? ");
            params.add(guid);
        }
        if (from != null) {
            where.append(" AND els.event_date >= ? ");
            params.add(from);
        }
        if (to != null) {
            where.append(" AND els.event_date <= ? ");
            params.add(to);
        }

        addInClause(where, params, "els.computer_id", computerIds);
        addInClause(where, params, "els.user_id", userIds);
        addInClause(where, params, "els.app_id", appIds);
        addInClause(where, params, "els.event_id", eventIds);
        addInClause(where, params, "els.severity", severityIds);
        addInClause(where, params, "els.metadata_id", metadataIds);

        if (search != null && !search.isBlank()) {
            String pattern = "%" + search + "%";
            where.append("""
                    AND (els.search_content LIKE ?)
                    """);
            params.add(pattern);
        }
    }

    private void addInClause(StringBuilder where, List<Object> params, String column, List<Integer> ids) {
        if (ids != null && !ids.isEmpty()) {
            String placeholders = ids.stream().map(id -> "?").collect(Collectors.joining(","));
            where.append(" AND ").append(column).append(" IN (").append(placeholders).append(") ");
            params.addAll(ids);
        }
    }
}