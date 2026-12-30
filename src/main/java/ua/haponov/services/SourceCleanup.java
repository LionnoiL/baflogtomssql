package ua.haponov.services;

import lombok.extern.slf4j.Slf4j;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Удаление перенесенных строк из файла журнала. Диапазон запоминается в одной транзакции с пачкой
 * и забывается только после удаления, поэтому неудачная попытка повторяется в следующих циклах.
 */
@Slf4j
class SourceCleanup {

    private record Range(long firstId, long lastId, String keptEventCodes) {
    }

    private final String sqlitePath;
    private final Connection conn;
    private final SourceCleanupStatus status;
    /** После неудачи ждем следующего цикла, чтобы занятый файл не тормозил каждую пачку. */
    private boolean failed;

    SourceCleanup(String sqlitePath, Connection conn, SourceCleanupStatus status) {
        this.sqlitePath = sqlitePath;
        this.conn = conn;
        this.status = status;
    }

    /**
     * Фиксирует транзакцию вызывающий код - вместе с самими записями.
     *
     * @param skippedEventCodes события, которые в этом диапазоне не перенесены: их строки удалять нельзя
     */
    void schedule(long firstId, long lastId, Set<Integer> skippedEventCodes) throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement(
                "INSERT INTO PendingSourceDelete (first_id, last_id, kept_event_codes) VALUES (?, ?, ?)")) {
            stmt.setLong(1, firstId);
            stmt.setLong(2, lastId);
            stmt.setString(3, skippedEventCodes.isEmpty() ? null
                    : skippedEventCodes.stream().map(String::valueOf).collect(Collectors.joining(",")));
            stmt.executeUpdate();
        }
    }

    void deletePending(long maxTicks) throws SQLException {
        List<Range> ranges = loadPending();
        if (failed) {
            status.waiting(ranges.size());
            return;
        }
        int pending = ranges.size();
        for (Range range : ranges) {
            int deleted;
            try {
                deleted = SourceLog.deleteRange(sqlitePath, range.firstId(), range.lastId(), maxTicks,
                        range.keptEventCodes());
            } catch (SQLException e) {
                failed = true;
                status.failed(e, pending);
                return;
            }
            log.info("Cleared {} records in SQLite with ID range [{} - {}].",
                    deleted, range.firstId(), range.lastId());
            forget(range);
            pending--;
        }
        status.succeeded();
    }

    static void discardPending(Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("DELETE FROM PendingSourceDelete");
        }
    }

    private void forget(Range range) throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement("DELETE FROM PendingSourceDelete WHERE first_id = ?")) {
            stmt.setLong(1, range.firstId());
            stmt.executeUpdate();
        }
        conn.commit();
    }

    private List<Range> loadPending() throws SQLException {
        List<Range> ranges = new ArrayList<>();
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT first_id, last_id, kept_event_codes FROM PendingSourceDelete ORDER BY first_id")) {
            while (rs.next()) {
                ranges.add(new Range(rs.getLong(1), rs.getLong(2), rs.getString(3)));
            }
        }
        return ranges;
    }
}
