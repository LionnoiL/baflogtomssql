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
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Service
@RequiredArgsConstructor
public class LogService {

    static final int MAX_PAGE_SIZE = 1000;

    private static final int GUID_LENGTH = 36;
    private static final Pattern GUID = Pattern.compile("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    /** Среди скольких последних записей периода текст ищется сначала. */
    static final int FIRST_SEARCH_ROWS = 10_000;

    private static final String SELECT_LOGS = "SELECT els.row_id as id, els.event_date as timestamp, els.comment as message, els.data_info as dataInfo, " +
            "u.user_name as userName, en.event_human_name as eventName, c.computer_name as computerName, " +
            "app.app_name as applicationName, m.metadata_name as metadataName, sl.severity_name as severityName, sl.severity_color as severityColor, " +
            "els.data_key as data, en.event_code as eventCode, els.severity as severityId, els.session_id as session, els.transaction_id as transactionId ";

    /**
     * Поиск не ждет, пока перенос зафиксирует пачку: ее строки заблокированы, и они пропускаются. READCOMMITTEDLOCK
     * нужен, чтобы то же работало и в базе с READ_COMMITTED_SNAPSHOT. ROWLOCK - потому что пропускаются только строки:
     * заблокированную страницу поиск ждал бы.
     */
    private static final String SKIP_LOCKED = "READCOMMITTEDLOCK, READPAST, ROWLOCK";
    /** Полный просмотр таблицы с блокировкой каждой строки в несколько раз дольше, поэтому здесь ROWLOCK нет. */
    private static final String FULL_SCAN = "READCOMMITTEDLOCK, READPAST, INDEX(1)";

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

    /** Старые записи сначала. */
    public Map<String, Object> getLogsPaged(
            int page, int size, String guid, String search, LocalDateTime from, LocalDateTime to,
            List<Integer> computerIds, List<Integer> userIds, List<Integer> appIds,
            List<Integer> eventIds, List<Integer> severityIds, List<Integer> metadataIds) {
        return getLogsPaged(false, page, size, guid, search, from, to,
                computerIds, userIds, appIds, eventIds, severityIds, metadataIds);
    }

    public Map<String, Object> getLogsPaged(
            boolean newestFirst, int page, int size, String guid, String search, LocalDateTime from, LocalDateTime to,
            List<Integer> computerIds, List<Integer> userIds, List<Integer> appIds,
            List<Integer> eventIds, List<Integer> severityIds, List<Integer> metadataIds) {

        page = Math.max(page, 0);
        size = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);

        Filter filter = filter(guid, search, from, to, computerIds, userIds, appIds, eventIds, severityIds, metadataIds);
        List<Log> logs = findPage(filter, newestFirst ? "DESC" : "ASC", (long) page * size, size);
        int totalRows = total(filter, page, size, logs.size());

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

        boolean textOnly = search != null && !search.isBlank() && (guid == null || guid.isBlank())
                && Stream.of(computerIds, userIds, appIds, eventIds, severityIds, metadataIds)
                .allMatch(ids -> ids == null || ids.isEmpty());
        if (textOnly) {
            // Частый текст обычно есть среди последних записей, просматривать ради него весь период незачем.
            // Каждая попытка в 10 раз больше прежней, поэтому для редкого текста лишней работы немного
            for (long latest = FIRST_SEARCH_ROWS; ; latest *= 10) {
                LocalDateTime start = dateOfLatest(latest, from, to);
                if (start == null) {
                    break; // в периоде столько записей нет
                }
                List<Log> found = findPage(filter(null, search, start, to, null, null, null, null, null, null),
                        "DESC", 0, limit);
                if (found.size() == limit) {
                    return found; // просмотрены все записи не старше start, значит новее найденных нет
                }
            }
        }
        return findPage(filter(guid, search, from, to, computerIds, userIds, appIds, eventIds, severityIds, metadataIds),
                "DESC", 0, limit);
    }

    /** Дата записи, которая идет за указанным числом последних записей периода, или null, если их меньше. */
    private LocalDateTime dateOfLatest(long rows, LocalDateTime from, LocalDateTime to) {
        StringBuilder where = new StringBuilder(" WHERE 1=1 ");
        List<Object> params = new ArrayList<>();
        addPeriod(where, params, from, to);
        params.add(rows);
        List<LocalDateTime> dates = jdbcTemplate.queryForList("SELECT els.event_date FROM EventLogSync els WITH (" + SKIP_LOCKED + ")" + where
                + " ORDER BY els.event_date DESC OFFSET ? ROWS FETCH NEXT 1 ROWS ONLY", LocalDateTime.class, params.toArray());
        return dates.isEmpty() ? null : dates.get(0);
    }

    /** Отбор по EventLogSync els. */
    private record Filter(String from, List<Object> params, String option) {
    }

    /**
     * Сначала находит по индексу номера нужной страницы и только потом читает сами записи: иначе для далекой
     * страницы сервер прочитал бы и все предыдущие. LOOP закрепляет этот порядок: план, запомненный для короткого
     * периода, сервер использует и для длинного, а там он мог бы заново просматривать весь период.
     */
    private List<Log> findPage(Filter filter, String direction, long offset, int size) {
        String order = " ORDER BY els.event_date " + direction + ", els.row_id " + direction;
        List<Object> params = new ArrayList<>(filter.params());
        params.add(offset);
        params.add(size);
        List<Log> logs = jdbcTemplate.query(SELECT_LOGS + "FROM (SELECT els.row_id" + filter.from() + order
                        + " OFFSET ? ROWS FETCH NEXT ? ROWS ONLY) page INNER LOOP JOIN EventLogSync els WITH (" + SKIP_LOCKED + ") ON els.row_id = page.row_id "
                        + getJoins() + order + filter.option(),
                new BeanPropertyRowMapper<>(Log.class), params.toArray());
        for (Log log : logs) {
            // В data_key попадает любое значение нужной длины, не только GUID
            if (log.getData() != null && !GUID.matcher(log.getData()).matches()) {
                log.setData(null);
            }
        }
        return logs;
    }

    /** На неполной странице количество уже известно, отдельный подсчет - второй такой же поиск - не нужен. */
    private int total(Filter filter, int page, int size, int found) {
        if (found < size && (found > 0 || page == 0)) {
            return page * size + found;
        }
        return jdbcTemplate.queryForObject("SELECT COUNT(*)" + filter.from() + filter.option(), Integer.class, filter.params().toArray());
    }

    private Filter filter(String guid, String search, LocalDateTime from, LocalDateTime to,
                          List<Integer> computerIds, List<Integer> userIds, List<Integer> appIds,
                          List<Integer> eventIds, List<Integer> severityIds, List<Integer> metadataIds) {
        StringBuilder where = new StringBuilder(" WHERE 1=1 ");
        List<Object> params = new ArrayList<>();

        addPeriod(where, params, from, to);
        boolean hasPeriod = !params.isEmpty();
        String period = where.toString();
        List<Object> periodParams = List.copyOf(params);

        addInClause(where, params, "els.computer_id", computerIds);
        addInClause(where, params, "els.user_id", userIds);
        addInClause(where, params, "els.app_id", appIds);
        addInClause(where, params, "els.event_id", eventIds);
        addInClause(where, params, "els.severity", severityIds);
        addInClause(where, params, "els.metadata_id", metadataIds);
        if (guid != null && !guid.isBlank()) {
            // data_key - короткая копия data с индексом, есть только у значений длиной с GUID
            where.append(guid.length() == GUID_LENGTH ? " AND els.data_key = ? " : " AND els.data = ? ");
            params.add(guid);
        }

        String hint = SKIP_LOCKED;
        String option = "";
        if (search != null && !search.isBlank()) {
            // Просмотр не должен занимать все ядра сервера, на котором работает и 1С. План составляется заново:
            // запомненный для короткого периода не годится для длинного
            option = " OPTION (MAXDOP 4, RECOMPILE)";
            if (params.size() == periodParams.size()) {
                // Других отборов нет, просматривать придется весь период. Без подсказки (1 - кластерный индекс)
                // сервер может искать каждую запись периода отдельно, это на порядок дольше
                hint = FULL_SCAN;
            }
            if (hasPeriod) {
                addRowRange(where, params, period, periodParams);
            }
            // Двоичное сравнение в верхнем регистре тоже не различает регистр, но в несколько раз быстрее обычного
            where.append(" AND UPPER(els.search_content) COLLATE Latin1_General_BIN2 LIKE UPPER(?) COLLATE Latin1_General_BIN2 ");
            params.add("%" + search + "%");
        }
        return new Filter(" FROM EventLogSync els WITH (" + hint + ")" + where, params, option);
    }

    /**
     * Таблица упорядочена по row_id, а записи одного периода лежат в ней рядом: границы номеров не дают
     * просматривать остальные годы. COUNT(*) нужен, чтобы сервер прошел по индексу даты: один MIN он ищет
     * просмотром таблицы с начала до первой подходящей даты.
     */
    private void addRowRange(StringBuilder where, List<Object> params, String period, List<Object> periodParams) {
        long[] range = jdbcTemplate.queryForObject(
                "SELECT ISNULL(MIN(els.row_id), 0), ISNULL(MAX(els.row_id), -1), COUNT(*) FROM EventLogSync els WITH (" + SKIP_LOCKED + ")" + period,
                (rs, rowNum) -> new long[]{rs.getLong(1), rs.getLong(2)}, periodParams.toArray());
        where.append(" AND els.row_id BETWEEN ? AND ? ");
        params.add(range[0]);
        params.add(range[1]);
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

    private static void addPeriod(StringBuilder where, List<Object> params, LocalDateTime from, LocalDateTime to) {
        if (from != null) {
            where.append(" AND els.event_date >= ? ");
            params.add(from);
        }
        if (to != null) {
            where.append(" AND els.event_date <= ? ");
            params.add(to);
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