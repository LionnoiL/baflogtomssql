package ua.haponov.services;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.Objects;

/**
 * Точка продолжения для текстового журнала. Сохраняется в одной транзакции с пачкой записей.
 *
 * @param file       имя файла .lgp
 * @param offset     позиция сразу после последней прочитанной записи
 * @param lastStart  начало этой записи
 * @param lastHash   ее отпечаток; null - в файле еще ничего не прочитано
 * @param lastDate   наибольшее время перенесенных записей
 * @param atEnd      файл был дочитан до конца
 * @param resyncDate не null, пока записи после восстановления сверяются с уже перенесенными
 * @param codes      первое поколение кодов, к которому могут относиться следующие записи; null - неизвестно
 */
record TextPosition(String journalId, String file, long offset, long lastStart, String lastHash,
                    LocalDateTime lastDate, boolean atEnd, LocalDateTime resyncDate, Integer codes) {

    static TextPosition startOf(String journalId, String file, LocalDateTime lastDate, LocalDateTime resyncDate) {
        return new TextPosition(journalId, file, 0, 0, null, lastDate, false, resyncDate, null);
    }

    TextPosition withAtEnd() {
        return new TextPosition(journalId, file, offset, lastStart, lastHash, lastDate, true, resyncDate, codes);
    }

    TextPosition withCodes(int codes) {
        return new TextPosition(journalId, file, offset, lastStart, lastHash, lastDate, atEnd, resyncDate, codes);
    }

    boolean isSamePlace(TextPosition other) {
        return journalId.equals(other.journalId) && file.equals(other.file) && offset == other.offset
                && Objects.equals(lastHash, other.lastHash);
    }

    static TextPosition load(Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT journal_id, file_name, file_offset, last_start, last_hash, "
                     + "last_date, at_end, resync_date, code_generation FROM TextJournalState WHERE id = 1")) {
            return rs.next()
                    ? new TextPosition(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4), rs.getString(5),
                    rs.getObject(6, LocalDateTime.class), rs.getBoolean(7), rs.getObject(8, LocalDateTime.class),
                    rs.getObject(9, Integer.class))
                    : null;
        }
    }

    void save(Connection conn) throws SQLException {
        delete(conn);
        try (PreparedStatement stmt = conn.prepareStatement("INSERT INTO TextJournalState (id, journal_id, file_name, "
                + "file_offset, last_start, last_hash, last_date, at_end, resync_date, code_generation, files_known) VALUES (1, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)")) {
            stmt.setString(1, journalId);
            stmt.setString(2, file);
            stmt.setLong(3, offset);
            stmt.setLong(4, lastStart);
            stmt.setString(5, lastHash);
            stmt.setObject(6, lastDate, java.sql.Types.TIMESTAMP);
            stmt.setBoolean(7, atEnd);
            stmt.setObject(8, resyncDate, java.sql.Types.TIMESTAMP);
            stmt.setObject(9, codes, java.sql.Types.INTEGER);
            stmt.executeUpdate();
        }
    }

    static void delete(Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("DELETE FROM TextJournalState");
        }
    }
}
