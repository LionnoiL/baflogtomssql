package ua.haponov.services;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Последние перенесенные события. Нужны, когда точка продолжения не годится (журнал создан заново или сменился
 * формат): чтение начинается за час до последнего события, а то, что уже есть в MS SQL, пропускается.
 * Час нужен из-за перевода часов: осенью один час местного времени повторяется.
 */
final class TransferredEvents {

    private static final Duration CLOCK_CHANGE = Duration.ofHours(1);
    /** Так читается пустое значение из MS SQL. */
    private static final Set<String> NO_EVENT = Set.of("null");

    private final LocalDateTime from;
    private final LocalDateTime to;
    private final Map<String, Integer> counts = new HashMap<>();
    /** Пропущенные по настройке события: в MS SQL их нет, но недостающими они не считаются. */
    private final Map<String, LocalDateTime> lastSkipped = new HashMap<>();

    /** @param last время последнего перенесенного события */
    TransferredEvents(LocalDateTime last, Connection conn) throws SQLException {
        from = windowStart(last);
        to = last.plus(CLOCK_CHANGE);
        try (PreparedStatement stmt = conn.prepareStatement(
                "SELECT l.event_date, l.session_id, l.severity, l.comment, l.data_info, e.event_code FROM EventLogSync l "
                        + "LEFT JOIN EventNames e ON e.event_id = l.event_id WHERE l.event_date >= ?")) {
            stmt.setTimestamp(1, Timestamp.valueOf(from));
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    counts.merge(key(rs.getTimestamp(1).toLocalDateTime(), rs.getInt(2), rs.getInt(3),
                            rs.getString(4), rs.getString(5)) + rs.getString(6), 1, Integer::sum);
                }
            }
        }
        try (PreparedStatement stmt = conn.prepareStatement("SELECT event_code, last_date FROM SkippedEvents");
             ResultSet rs = stmt.executeQuery()) {
            while (rs.next()) {
                lastSkipped.put(rs.getString(1), rs.getTimestamp(2).toLocalDateTime());
            }
        }
    }

    static LocalDateTime windowStart(LocalDateTime last) {
        return last.truncatedTo(ChronoUnit.SECONDS).minus(CLOCK_CHANGE);
    }

    /** Такие поздние события перенесены быть не могли, сверка закончена. */
    boolean isAfterWindow(LocalDateTime date) {
        return date.isAfter(to);
    }

    /**
     * Есть ли событие в MS SQL. Каждое перенесенное событие учитывается один раз: одинаковые события в одну секунду
     * бывают, поэтому сверяется количество.
     *
     * @param names что код события означает или означал раньше: после сокращения 1С начинает коды заново
     */
    boolean contains(EventRow event, Set<String> names) {
        if (event.date().isBefore(from)) {
            return true; // с более старыми событиями сверять нечем, об этом есть предупреждение в логе
        }
        String key = key(event.date(), event.session(), event.severity(), event.comment(), event.dataInfo());
        Set<String> possible = event.eventCode() == 0 ? NO_EVENT : new LinkedHashSet<>(names);
        if (event.eventCode() != 0) {
            possible.add(DictionarySync.unknownEvent(event.eventCode())); // перенесено раньше, чем стало известно название
        }
        for (String name : possible) {
            if (counts.containsKey(key + name)) {
                counts.computeIfPresent(key + name, (k, count) -> count == 1 ? null : count - 1);
                return true;
            }
        }
        return false;
    }

    /** Могло ли событие быть пропущено по настройке, которая действовала тогда. */
    boolean wasSkipped(EventRow event, Set<String> names) {
        LocalDateTime date = event.date().truncatedTo(ChronoUnit.SECONDS); // в текстовом журнале долей секунды нет
        return !names.isEmpty() && names.stream().allMatch(name ->
                lastSkipped.containsKey(name) && !date.isAfter(lastSkipped.get(name)));
    }

    /**
     * CR в ключ не входит: переводы строк в разных форматах и версиях записаны по-разному.
     */
    private static String key(LocalDateTime date, int session, int severity, String comment, String dataInfo) {
        String text = (comment == null ? "" : comment) + '\0' + (dataInfo == null ? "" : dataInfo);
        try {
            return date.truncatedTo(ChronoUnit.SECONDS) + "|" + session + "|" + severity + "|" + HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.replace("\r", "").getBytes(StandardCharsets.UTF_8))) + "|";
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
