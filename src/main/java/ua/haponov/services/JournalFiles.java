package ua.haponov.services;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.TreeMap;

/**
 * Какие файлы .lgp прочитаны от начала до конца (таблица JournalFiles). Только их можно удалять из журнала 1С: по одной
 * позиции не видно, что файл пропущен из-за даты начала загрузки или прочитан не с начала.
 */
final class JournalFiles {

    /**
     * @param readSize  размер, до которого файл прочитан; null - прочитан не весь
     * @param deleting  удаление начато: после сбоя по этому видно, что файл мог удалить сервис
     * @param deletedAt когда файл удален сервисом
     * @param indexLeft файл .lgp удален, а его .lgx еще нет
     */
    record Entry(String name, String journalId, Long readSize, LocalDateTime deleting, LocalDateTime deletedAt,
                 boolean indexLeft, LocalDateTime firstDate, LocalDateTime lastDate) {
        boolean isRead() {
            return readSize != null && deletedAt == null;
        }
    }

    private JournalFiles() {
    }

    static Map<String, Entry> load(Connection conn) throws SQLException {
        Map<String, Entry> entries = new TreeMap<>();
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT file_name, journal_id, read_size, delete_started, deleted_at, index_left, "
                     + "first_date, last_date FROM JournalFiles")) {
            while (rs.next()) {
                entries.put(rs.getString(1), new Entry(rs.getString(1), rs.getString(2), rs.getObject(3, Long.class),
                        rs.getObject(4, LocalDateTime.class), rs.getObject(5, LocalDateTime.class), rs.getBoolean(6),
                        rs.getObject(7, LocalDateTime.class), rs.getObject(8, LocalDateTime.class)));
            }
        }
        return entries;
    }

    /** Файл читается с самого начала. */
    static void begin(Connection conn, String name, String journalId) throws SQLException {
        update(conn, "DELETE FROM JournalFiles WHERE file_name = ?", name);
        update(conn, "INSERT INTO JournalFiles (file_name, journal_id) VALUES (?, ?)", name, journalId);
    }

    /** Файл дочитан. Если он читался не с начала, строки о нем нет, и он останется недоступным для удаления. */
    static void finish(Connection conn, String name, String journalId, long size) throws SQLException {
        update(conn, "UPDATE JournalFiles SET read_size = ? WHERE file_name = ? AND journal_id = ? AND deleted_at IS NULL",
                size, name, journalId);
    }

    /** Журнал другой: о его файлах ничего не известно. Сведения об удаленных остаются. */
    static void reset(Connection conn) throws SQLException {
        update(conn, "DELETE FROM JournalFiles WHERE deleted_at IS NULL");
    }

    /** Позицию сохранила версия сервиса, в которой этой таблицы еще не было. */
    static boolean isFromEarlierVersion(Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT 1 FROM TextJournalState WHERE files_known IS NULL")) {
            return rs.next();
        }
    }

    static void markKnown(Connection conn) throws SQLException {
        update(conn, "UPDATE TextJournalState SET files_known = 1");
    }

    static int update(Connection conn, String sql, Object... values) throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) {
                stmt.setObject(i + 1, values[i]);
            }
            return stmt.executeUpdate();
        }
    }
}
