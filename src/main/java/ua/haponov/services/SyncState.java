package ua.haponov.services;

import lombok.extern.slf4j.Slf4j;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

/**
 * Точка продолжения переноса. Хранится в таблице SyncState и сохраняется в одной транзакции с пачкой записей.
 *
 * @param lastSourceRowId последний перенесенный rowID журнала
 * @param rowIdOffset     EventLogSync.row_id = rowID журнала + сдвиг. Сдвиг ненулевой, если нумерация
 *                        в журнале начиналась заново
 * @param lastRowTicks    дата строки lastSourceRowId
 * @param maxTicks        наибольшая дата среди строк с rowID до lastSourceRowId включительно
 * @param generation      сколько раз нумерация начиналась заново
 */
@Slf4j
record SyncState(long lastSourceRowId, long rowIdOffset, Long lastRowTicks, Long maxTicks, int generation) {

    /** Читает точку продолжения; создает ее для существующей базы и сдвигает при сбросе нумерации. */
    static SyncState resolve(SourceLog source, Connection conn) throws SQLException {
        SyncState stored = load(conn);
        SyncState state = stored != null ? stored : initial(source, conn);

        String reason = state.lastSourceRowId == 0 ? null
                : stored != null ? state.resetReason(source) : initialResetReason(state, source, conn);
        if (reason != null) {
            state = state.reset(source, conn, reason);
            // Старые номера теперь могут принадлежать еще не перенесенным строкам
            SourceCleanup.discardPending(conn);
        }
        if (!state.equals(stored)) {
            state.save(conn);
        }
        return state;
    }

    SyncState advance(List<SourceLog.Row> rows) {
        SourceLog.Row last = rows.get(rows.size() - 1);
        long max = maxTicks == null ? Long.MIN_VALUE : maxTicks;
        for (SourceLog.Row row : rows) {
            max = Math.max(max, row.date());
        }
        return new SyncState(last.rowId(), rowIdOffset, last.date(), max, generation);
    }

    void save(Connection conn) throws SQLException {
        String sql = """
                MERGE INTO SyncState AS target
                USING (SELECT 1 AS id) AS source ON target.id = source.id
                WHEN MATCHED THEN
                    UPDATE SET last_source_row_id = ?, row_id_offset = ?, last_row_ticks = ?, max_ticks = ?, generation = ?
                WHEN NOT MATCHED THEN
                    INSERT (id, last_source_row_id, row_id_offset, last_row_ticks, max_ticks, generation)
                    VALUES (1, ?, ?, ?, ?, ?);
                """;
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            for (int start = 1; start <= 6; start += 5) {
                stmt.setLong(start, lastSourceRowId);
                stmt.setLong(start + 1, rowIdOffset);
                stmt.setObject(start + 2, lastRowTicks, Types.BIGINT);
                stmt.setObject(start + 3, maxTicks, Types.BIGINT);
                stmt.setInt(start + 4, generation);
            }
            stmt.executeUpdate();
        }
    }

    private static SyncState load(Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT last_source_row_id, row_id_offset, last_row_ticks, "
                     + "max_ticks, generation FROM SyncState WHERE id = 1")) {
            return rs.next()
                    ? new SyncState(rs.getLong(1), rs.getLong(2), rs.getObject(3, Long.class),
                    rs.getObject(4, Long.class), rs.getInt(5))
                    : null;
        }
    }

    /** База прежней версии (или пустая): продолжаем с MAX(row_id). */
    private static SyncState initial(SourceLog source, Connection conn) throws SQLException {
        long lastId = maxTargetRowId(conn);
        return new SyncState(lastId, 0, source.ticksAt(lastId), source.maxTicksUpTo(lastId), 0);
    }

    private String resetReason(SourceLog source) throws SQLException {
        long issued = source.maxIssuedRowId();
        if (issued < lastSourceRowId) {
            return "journal has only reached row " + issued;
        }
        Long ticks = source.ticksAt(lastSourceRowId);
        if (ticks != null && lastRowTicks != null && !ticks.equals(lastRowTicks)) {
            return "last transferred row now has a different date";
        }
        if (maxTicks != null && source.hasNewerUpTo(lastSourceRowId, maxTicks)) {
            return "rows with already transferred numbers have newer dates";
        }
        return null;
    }

    /** Для базы прежней версии даты из журнала не сохранены, поэтому сравниваем с датой в EventLogSync. */
    private static String initialResetReason(SyncState state, SourceLog source, Connection conn) throws SQLException {
        long issued = source.maxIssuedRowId();
        if (issued < state.lastSourceRowId) {
            return "journal has only reached row " + issued;
        }
        LocalDateTime target = targetRow(conn, state.lastSourceRowId).date();
        if (state.lastRowTicks != null) {
            return sameSecond(LogMigrationService.convertTicks(state.lastRowTicks), target)
                    ? null : "last transferred row now has a different date";
        }
        // Запас в час - на перевод часов
        return state.maxTicks != null
                && LogMigrationService.convertTicks(state.maxTicks).isAfter(target.plusHours(1))
                ? "rows with already transferred numbers have newer dates" : null;
    }

    /**
     * Нумерация началась заново. Перенос продолжается с начала журнала, а новые записи получают
     * номера после уже имеющихся. Если журнал восстановлен из копии и его последняя строка уже перенесена,
     * продолжаем после нее, чтобы не загружать то же самое второй раз.
     */
    private SyncState reset(SourceLog source, Connection conn, String reason) throws SQLException {
        long maxTarget = Math.max(maxTargetRowId(conn), lastSourceRowId + rowIdOffset);

        long start = 0;
        SourceLog.Row last = source.lastRow();
        if (last != null && last.rowId() <= lastSourceRowId) {
            TargetRow target = targetRow(conn, last.rowId() + rowIdOffset);
            if (target != null && target.session() == last.session()
                    && target.transactionId() == last.transactionId()
                    && sameSecond(LogMigrationService.convertTicks(last.date()), target.date())) {
                start = last.rowId();
            }
        }

        log.warn("Row numbering in the 1C journal has restarted: {}. Last transferred row was {}, "
                        + "continuing after row {}; new records get row_id above {}.",
                reason, lastSourceRowId, start, maxTarget);
        return new SyncState(start, maxTarget - start, source.ticksAt(start), source.maxTicksUpTo(start),
                generation + 1);
    }

    private record TargetRow(LocalDateTime date, int session, int transactionId) {
    }

    private static TargetRow targetRow(Connection conn, long rowId) throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement(
                "SELECT event_date, session_id, transaction_id FROM EventLogSync WHERE row_id = ?")) {
            stmt.setLong(1, rowId);
            try (ResultSet rs = stmt.executeQuery()) {
                return rs.next()
                        ? new TargetRow(rs.getTimestamp(1).toLocalDateTime(), rs.getInt(2), rs.getInt(3))
                        : null;
            }
        }
    }

    /** Прежние версии отбрасывали доли секунды. */
    private static boolean sameSecond(LocalDateTime a, LocalDateTime b) {
        return Duration.between(a, b).abs().compareTo(Duration.ofSeconds(1)) <= 0;
    }

    private static long maxTargetRowId(Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT ISNULL(MAX(row_id), 0) FROM EventLogSync")) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
