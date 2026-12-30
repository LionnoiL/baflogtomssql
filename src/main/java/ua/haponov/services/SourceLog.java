package ua.haponov.services;

import lombok.extern.slf4j.Slf4j;
import org.slf4j.event.Level;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteOpenMode;

import java.io.File;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Журнал регистрации 1С (SQLite, .lgd). Чтение идет через соединение "только чтение",
 * файл меняет единственный метод - {@link #deleteRange}.
 */
@Slf4j
final class SourceLog implements JournalCodes, AutoCloseable {

    record Row(long rowId, long date, int userCode, int eventCode, int computerCode, int appCode,
               int metadataCode, int severity, String comment, String dataInfo, String data,
               long transactionDate, int transactionId, int session) {

        EventRow toEvent(long targetRowId) {
            return new EventRow(targetRowId, LogMigrationService.convertTicks(date), userCode, eventCode, computerCode,
                    appCode, metadataCode, severity, comment, dataInfo, data,
                    LogMigrationService.convertTicks(transactionDate), transactionId, session);
        }
    }

    private static final String SELECT_ROWS = """
            SELECT rowID, date, userCode, eventCode, computerCode, appCode, metadataCodes, severity,
                   comment, dataPresentation, data, transactionDate, transactionID, session
            FROM EventLog
            """;

    /** Журналы, о начале перестройки которых уже записано в лог, но закончить ее пока не удалось. */
    private static final Set<String> REBUILDING = ConcurrentHashMap.newKeySet();

    private final Connection conn;
    private final Map<Integer, Set<String>> eventNames = new HashMap<>();

    private SourceLog(Connection conn) {
        this.conn = conn;
    }

    static SourceLog openReadOnly(String path) throws SQLException {
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(true);
        return new SourceLog(config.createConnection("jdbc:sqlite:" + path));
    }

    @Override
    public void close() throws SQLException {
        conn.close();
    }

    List<Row> readAfter(long rowId, int limit) throws SQLException {
        return readRows("WHERE rowID > ? ORDER BY rowID LIMIT ?", rowId, limit);
    }

    /** Строка с наибольшим номером или null, если журнал пуст. */
    Row lastRow() throws SQLException {
        List<Row> rows = readRows("ORDER BY rowID DESC LIMIT 1");
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Строка с указанным номером или null. */
    Row rowAt(long rowId) throws SQLException {
        List<Row> rows = readRows("WHERE rowID = ?", rowId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private List<Row> readRows(String tail, long... params) throws SQLException {
        List<Row> rows = new ArrayList<>();
        try (PreparedStatement stmt = conn.prepareStatement(SELECT_ROWS + tail)) {
            for (int i = 0; i < params.length; i++) {
                stmt.setLong(i + 1, params[i]);
            }
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    rows.add(new Row(rs.getLong("rowID"), rs.getLong("date"), rs.getInt("userCode"),
                            rs.getInt("eventCode"), rs.getInt("computerCode"), rs.getInt("appCode"),
                            rs.getInt("metadataCodes"), rs.getInt("severity"), rs.getString("comment"),
                            rs.getString("dataPresentation"), rs.getString("data"), rs.getLong("transactionDate"),
                            rs.getInt("transactionID"), rs.getInt("session")));
                }
            }
        }
        return rows;
    }

    @Override
    public List<Code> readCodes(String table, boolean withUuid) throws SQLException {
        List<Code> codes = new ArrayList<>();
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT code, name" + (withUuid ? ", uuid" : "")
                     + " FROM " + table + " ORDER BY code")) {
            while (rs.next()) {
                codes.add(new Code(rs.getInt("code"), rs.getString("name"), withUuid ? rs.getString("uuid") : null));
            }
        }
        return codes;
    }

    /** Новый код дочитывается из журнала; если его нет и там, до конца цикла он считается неизвестным. */
    @Override
    public Set<String> eventNames(int code) throws SQLException {
        Set<String> names = eventNames.get(code);
        if (names == null) {
            for (Code event : readCodes("EventCodes", false)) {
                String name = DictionarySync.eventName(event);
                eventNames.put(event.code(), name == null ? Set.of() : Set.of(name));
            }
            names = eventNames.computeIfAbsent(code, k -> Set.of());
        }
        return names;
    }

    /**
     * Наибольший номер, который журнал когда-либо выдал. У 1С rowID объявлен как AUTOINCREMENT,
     * поэтому номер сохраняется в sqlite_sequence и после удаления строк.
     */
    long maxIssuedRowId() throws SQLException {
        long max = orZero(queryLong("SELECT MAX(rowID) FROM EventLog"));
        if (queryLong("SELECT 1 FROM sqlite_master WHERE name = 'sqlite_sequence'") != null) {
            max = Math.max(max, orZero(queryLong("SELECT seq FROM sqlite_sequence WHERE name = 'EventLog'")));
        }
        return max;
    }

    Long ticksAt(long rowId) throws SQLException {
        return queryLong("SELECT date FROM EventLog WHERE rowID = ?", rowId);
    }

    /** Номер, после которого нужно читать, чтобы получить все строки с указанной даты. */
    long rowIdBefore(long ticks) throws SQLException {
        Long first = queryLong("SELECT MIN(rowID) FROM EventLog WHERE date >= ?", ticks);
        return first != null ? first - 1 : orZero(queryLong("SELECT MAX(rowID) FROM EventLog"));
    }

    Long maxTicksUpTo(long rowId) throws SQLException {
        return queryLong("SELECT MAX(date) FROM EventLog WHERE rowID <= ?", rowId);
    }

    /** Унарный плюс не дает SQLite выбрать rowID вместо индекса по date: так проверка не читает весь журнал. */
    boolean hasNewerUpTo(long rowId, long ticks) throws SQLException {
        return queryLong("SELECT 1 FROM EventLog WHERE date > ? AND +rowID <= ? LIMIT 1", ticks, rowId) != null;
    }

    private Long queryLong(String sql, long... params) throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                stmt.setLong(i + 1, params[i]);
            }
            try (ResultSet rs = stmt.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                long value = rs.getLong(1);
                return rs.wasNull() ? null : value;
            }
        }
    }

    private static long orZero(Long value) {
        return value == null ? 0 : value;
    }

    /**
     * Удаляет перенесенные строки из файла журнала. Вызывается только при включенном cleanup_sqlite_enabled.
     *
     * @param maxTicks наибольшая дата среди перенесенных строк. Более новые не удаляются: если файл журнала
     *                 только что заменили, под теми же номерами в нем уже другие, не перенесенные строки
     * @param keptEventCodes коды событий через запятую, строки которых не перенесены и остаются; может быть null
     */
    static int deleteRange(String path, long firstId, long lastId, long maxTicks, String keptEventCodes) throws SQLException {
        SQLiteConfig config = new SQLiteConfig();
        config.resetOpenMode(SQLiteOpenMode.CREATE);
        try (Connection conn = config.createConnection("jdbc:sqlite:" + path);
             Statement stmt = conn.createStatement()) {

            int autoVacuum;
            try (ResultSet rs = stmt.executeQuery("PRAGMA auto_vacuum")) {
                autoVacuum = rs.next() ? rs.getInt(1) : 0;
            }
            if (autoVacuum != 2) { // 2 = INCREMENTAL
                stmt.execute("PRAGMA auto_vacuum = INCREMENTAL");
                vacuum(stmt, path);
            }

            int deleted;
            try (PreparedStatement delete = conn.prepareStatement(
                    "DELETE FROM EventLog WHERE rowID >= ? AND rowID <= ? AND date <= ?"
                            + (keptEventCodes == null ? "" : " AND COALESCE(eventCode, 0) NOT IN (" + keptEventCodes + ")"))) {
                delete.setLong(1, firstId);
                delete.setLong(2, lastId);
                delete.setLong(3, maxTicks);
                deleted = delete.executeUpdate();
            }
            stmt.execute("PRAGMA incremental_vacuum(100)");
            return deleted;
        }
    }

    /**
     * Перестраивает весь файл: иначе режим auto_vacuum не меняется. Пока это идет, 1С не может ни писать в журнал, ни
     * читать его. После сбоя посередине SQLite вернет прежнее содержимое при следующем открытии файла для записи.
     */
    private static void vacuum(Statement stmt, String path) throws SQLException {
        File file = new File(path);
        long before = file.length();
        long start = System.nanoTime();
        boolean first = REBUILDING.add(path); // неудачная попытка повторяется каждый цикл, в лог она нужна один раз
        log.atLevel(first ? Level.INFO : Level.DEBUG).log("Rebuilding the SQLite journal '{}' before the first deletion (VACUUM): {} bytes. "
                + "1C cannot use the journal until this is finished.", path, before);
        try {
            stmt.execute("VACUUM");
        } catch (SQLException e) {
            log.atLevel(first ? Level.INFO : Level.DEBUG).log("Rebuilding of the SQLite journal '{}' stopped after {} ms, the journal is not changed.",
                    path, (System.nanoTime() - start) / 1_000_000);
            throw e;
        }
        REBUILDING.remove(path);
        log.info("The SQLite journal '{}' is rebuilt in {} ms: {} bytes before, {} bytes after. INCREMENTAL auto-vacuum mode is on.",
                path, (System.nanoTime() - start) / 1_000_000, before, file.length());
    }
}
