package ua.haponov.services;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.ToIntFunction;

/**
 * Переносит справочники журнала и сопоставляет их коды с идентификаторами в MS SQL.
 * <p>
 * Пока нумерация журнала не сбрасывалась (generation = 0), идентификатор равен коду. После сброса те же коды
 * могут означать другие объекты, поэтому они ищутся по точному совпадению имени и uuid, а новые
 * получают свободные идентификаторы: ранее загруженные записи не меняют пользователя или событие.
 */
class DictionarySync {

    private static final int MAX_NAME_LENGTH = 1000;

    private enum Dictionary {
        USERS("UserCodes", "Users", "user_id", "user_name", true, "Unknown User"),
        COMPUTERS("ComputerCodes", "Computers", "computer_id", "computer_name", false, "Unknown Computer"),
        APPLICATIONS("AppCodes", "Applications", "app_id", "app_name", false, "Unknown App"),
        METADATA("MetadataCodes", "Metadata", "metadata_id", "metadata_name", true, "Unknown Metadata"),
        EVENTS("EventCodes", "EventNames", "event_id", "event_code", false, "Unknown Event");

        final String sourceTable;
        final String table;
        final String idColumn;
        final String nameColumn;
        final boolean hasUuid;
        final String placeholder;

        Dictionary(String sourceTable, String table, String idColumn, String nameColumn,
                   boolean hasUuid, String placeholder) {
            this.sourceTable = sourceTable;
            this.table = table;
            this.idColumn = idColumn;
            this.nameColumn = nameColumn;
            this.hasUuid = hasUuid;
            this.placeholder = placeholder;
        }
    }

    private record Value(String name, String uuid) {
    }

    private final SourceLog source;
    private final Connection conn;
    private final int generation;

    /** Код журнала -> идентификатор в MS SQL. */
    private final Map<Dictionary, Map<Integer, Integer>> ids = new EnumMap<>(Dictionary.class);
    /** Идентификатор в MS SQL -> содержимое. */
    private final Map<Dictionary, Map<Integer, Value>> values = new EnumMap<>(Dictionary.class);

    DictionarySync(SourceLog source, Connection conn, int generation) {
        this.source = source;
        this.conn = conn;
        this.generation = generation;
    }

    void sync() throws SQLException {
        for (Dictionary dictionary : Dictionary.values()) {
            ids.put(dictionary, new HashMap<>());
            values.put(dictionary, loadTarget(dictionary));
            for (SourceLog.Code code : source.readCodes(dictionary.sourceTable, dictionary.hasUuid)) {
                String name = cleanName(dictionary, code);
                if (name != null) {
                    put(dictionary, code.code(), new Value(name, uuid(dictionary, code.uuid())));
                }
            }
        }
        fillEventHumanNames();
    }

    /**
     * Гарантирует, что все коды из пачки есть в справочниках. Код мог появиться уже после sync();
     * если его нет и в журнале, создается запись-заглушка, чтобы одна строка не остановила перенос.
     */
    void ensureKnown(List<SourceLog.Row> rows) throws SQLException {
        if (!addMissing(rows, false)) {
            sync();
            addMissing(rows, true);
        }
    }

    private boolean addMissing(List<SourceLog.Row> rows, boolean create) throws SQLException {
        return addMissing(rows, Dictionary.USERS, SourceLog.Row::userCode, create)
                & addMissing(rows, Dictionary.COMPUTERS, SourceLog.Row::computerCode, create)
                & addMissing(rows, Dictionary.APPLICATIONS, SourceLog.Row::appCode, create)
                & addMissing(rows, Dictionary.METADATA, SourceLog.Row::metadataCode, create)
                & addMissing(rows, Dictionary.EVENTS, SourceLog.Row::eventCode, create);
    }

    private boolean addMissing(List<SourceLog.Row> rows, Dictionary dictionary,
                               ToIntFunction<SourceLog.Row> codeOf, boolean create) throws SQLException {
        boolean complete = true;
        for (SourceLog.Row row : rows) {
            int code = codeOf.applyAsInt(row);
            if (code != 0 && !ids.get(dictionary).containsKey(code)) {
                complete = false;
                if (create) {
                    put(dictionary, code, new Value(placeholder(dictionary, code), uuid(dictionary, null)));
                }
            }
        }
        return complete;
    }

    Integer userId(int code) {
        return ids.get(Dictionary.USERS).get(code);
    }

    Integer computerId(int code) {
        return ids.get(Dictionary.COMPUTERS).get(code);
    }

    Integer appId(int code) {
        return ids.get(Dictionary.APPLICATIONS).get(code);
    }

    Integer metadataId(int code) {
        return ids.get(Dictionary.METADATA).get(code);
    }

    Integer eventId(int code) {
        return ids.get(Dictionary.EVENTS).get(code);
    }

    String metadataName(int code) {
        Integer id = metadataId(code);
        return id == null ? "" : values.get(Dictionary.METADATA).get(id).name();
    }

    private void put(Dictionary dictionary, int code, Value value) throws SQLException {
        Map<Integer, Value> known = values.get(dictionary);
        int id;
        if (generation == 0) {
            id = code;
        } else {
            id = known.entrySet().stream()
                    .filter(e -> e.getValue().equals(value))
                    .mapToInt(Map.Entry::getKey).min()
                    .orElseGet(() -> known.keySet().stream().mapToInt(Integer::intValue).max().orElse(0) + 1);
        }

        Value current = known.get(id);
        if (current == null) {
            insert(dictionary, id, value);
        } else if (!current.equals(value)) {
            update(dictionary, id, value);
        }
        known.put(id, value);
        ids.get(dictionary).put(code, id);
    }

    private void insert(Dictionary d, int id, Value value) throws SQLException {
        String extraColumn = d.hasUuid ? ", uuid" : d == Dictionary.EVENTS ? ", event_human_name" : "";
        try (PreparedStatement stmt = conn.prepareStatement("INSERT INTO " + d.table + " (" + d.idColumn + ", "
                + d.nameColumn + extraColumn + ") VALUES (?, ?" + (extraColumn.isEmpty() ? "" : ", ?") + ")")) {
            stmt.setInt(1, id);
            stmt.setString(2, value.name());
            if (!extraColumn.isEmpty()) {
                stmt.setString(3, d.hasUuid ? value.uuid() : humanName(value.name()));
            }
            stmt.executeUpdate();
        }
    }

    private void update(Dictionary d, int id, Value value) throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement("UPDATE " + d.table + " SET " + d.nameColumn + " = ?"
                + (d.hasUuid ? ", uuid = ?" : "") + " WHERE " + d.idColumn + " = ?")) {
            int index = 1;
            stmt.setString(index++, value.name());
            if (d.hasUuid) {
                stmt.setString(index++, value.uuid());
            }
            stmt.setInt(index, id);
            stmt.executeUpdate();
        }
    }

    /** Заполненное название события не трогаем: его могли поправить вручную. */
    private void fillEventHumanNames() throws SQLException {
        Map<Integer, String> names = new HashMap<>();
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT event_id, event_code FROM EventNames "
                     + "WHERE event_human_name IS NULL OR event_human_name = ''")) {
            while (rs.next()) {
                names.put(rs.getInt(1), humanName(rs.getString(2)));
            }
        }
        try (PreparedStatement stmt = conn.prepareStatement(
                "UPDATE EventNames SET event_human_name = ? WHERE event_id = ?")) {
            for (Map.Entry<Integer, String> name : names.entrySet()) {
                stmt.setString(1, name.getValue());
                stmt.setInt(2, name.getKey());
                stmt.executeUpdate();
            }
        }
    }

    private Map<Integer, Value> loadTarget(Dictionary d) throws SQLException {
        Map<Integer, Value> result = new HashMap<>();
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT " + d.idColumn + ", " + d.nameColumn
                     + (d.hasUuid ? ", uuid" : "") + " FROM " + d.table)) {
            while (rs.next()) {
                result.put(rs.getInt(1), new Value(rs.getString(2), d.hasUuid ? rs.getString(3) : null));
            }
        }
        return result;
    }

    /** null - событие без имени: в справочник оно попадает, только если на него ссылаются записи. */
    private static String cleanName(Dictionary dictionary, SourceLog.Code code) {
        String name = code.name() == null ? "Unknown" : code.name().replace("\"", "").trim();
        if (name.isEmpty() && !dictionary.hasUuid) {
            return dictionary == Dictionary.EVENTS ? null : placeholder(dictionary, code.code());
        }
        return name.length() > MAX_NAME_LENGTH ? name.substring(0, MAX_NAME_LENGTH) : name;
    }

    private static String placeholder(Dictionary dictionary, int code) {
        return dictionary.placeholder + " (" + code + ")";
    }

    private static String uuid(Dictionary dictionary, String uuid) {
        return dictionary.hasUuid ? Objects.requireNonNullElse(uuid, "") : null;
    }

    private static String humanName(String eventCode) {
        return LogMigrationService.EVENT_NAME_MAP.getOrDefault(eventCode, eventCode);
    }
}
