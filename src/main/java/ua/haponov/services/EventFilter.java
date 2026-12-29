package ua.haponov.services;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Настройка "не переносить события" во время одного цикла.
 * <p>
 * Для каждого события запоминается время последней пропущенной записи (таблица SkippedEvents): по нему сверка после
 * пересоздания журнала отличает пропущенное от недостающего, даже если настройку уже изменили.
 */
final class EventFilter {

    private Set<String> events = Set.of();
    private final Map<String, LocalDateTime> lastSkipped = new HashMap<>();
    private long skipped;

    /** @param events коды событий, например _$Transaction$_.Begin */
    void setEvents(Set<String> events) {
        this.events = events;
    }

    /**
     * @param names что может означать код события в записи; пусто - неизвестно, такая запись переносится всегда
     */
    boolean skips(Set<String> names, LocalDateTime date) {
        if (names.isEmpty() || !events.containsAll(names)) {
            return false;
        }
        skipped++;
        for (String name : names) {
            lastSkipped.merge(name, date, (a, b) -> a.isAfter(b) ? a : b);
        }
        return true;
    }

    long skipped() {
        return skipped;
    }

    /** Фиксирует транзакцию вызывающий код - вместе с точкой продолжения. */
    void save(Connection conn) throws SQLException {
        if (lastSkipped.isEmpty()) {
            return;
        }
        try (PreparedStatement stmt = conn.prepareStatement("""
                MERGE INTO SkippedEvents AS target
                USING (SELECT ? AS event_code, CAST(? AS DATETIME2(3)) AS last_date) AS source
                ON target.event_code = source.event_code
                WHEN MATCHED AND target.last_date < source.last_date THEN UPDATE SET last_date = source.last_date
                WHEN NOT MATCHED THEN INSERT (event_code, last_date) VALUES (source.event_code, source.last_date);
                """)) {
            for (Map.Entry<String, LocalDateTime> event : lastSkipped.entrySet()) {
                stmt.setString(1, event.getKey());
                stmt.setTimestamp(2, Timestamp.valueOf(event.getValue()));
                stmt.executeUpdate();
            }
        }
        lastSkipped.clear();
    }
}
