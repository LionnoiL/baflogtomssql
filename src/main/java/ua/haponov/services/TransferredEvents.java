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
import java.util.Map;

/**
 * Последние перенесенные события. Нужны, когда точка продолжения не годится (журнал создан заново или сменился
 * формат): чтение начинается за час до последнего события, а то, что уже есть в MS SQL, пропускается.
 * Час нужен из-за перевода часов: осенью один час местного времени повторяется.
 */
final class TransferredEvents {

    private static final Duration CLOCK_CHANGE = Duration.ofHours(1);

    private final LocalDateTime from;
    private final LocalDateTime to;
    private final Map<String, Integer> counts = new HashMap<>();

    /** @param last время последнего перенесенного события */
    TransferredEvents(LocalDateTime last, Connection conn) throws SQLException {
        from = windowStart(last);
        to = last.plus(CLOCK_CHANGE);
        try (PreparedStatement stmt = conn.prepareStatement(
                "SELECT event_date, session_id, severity, comment, data_info FROM EventLogSync WHERE event_date >= ?")) {
            stmt.setTimestamp(1, Timestamp.valueOf(from));
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    counts.merge(key(rs.getTimestamp(1).toLocalDateTime(), rs.getInt(2), rs.getInt(3),
                            rs.getString(4), rs.getString(5)), 1, Integer::sum);
                }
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

    /** Нужно ли пропустить событие. Каждое перенесенное событие учитывается один раз. */
    boolean skip(LocalDateTime date, int session, int severity, String comment, String dataInfo) {
        if (date.isBefore(from)) {
            return true; // с более старыми событиями сверять нечем, об этом есть предупреждение в логе
        }
        // Одинаковые события в одну секунду бывают, поэтому пропускается столько, сколько уже перенесено
        String key = key(date, session, severity, comment, dataInfo);
        boolean found = counts.containsKey(key);
        counts.computeIfPresent(key, (k, count) -> count == 1 ? null : count - 1);
        return found;
    }

    /**
     * Событие в ключ не входит: при сокращении журнала 1С может начать коды событий заново.
     * CR тоже: переводы строк в разных форматах и версиях записаны по-разному.
     */
    private static String key(LocalDateTime date, int session, int severity, String comment, String dataInfo) {
        String text = (comment == null ? "" : comment) + '\0' + (dataInfo == null ? "" : dataInfo);
        try {
            return date.truncatedTo(ChronoUnit.SECONDS) + "|" + session + "|" + severity + "|" + HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.replace("\r", "").getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
