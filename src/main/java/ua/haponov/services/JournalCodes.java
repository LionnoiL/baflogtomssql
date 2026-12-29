package ua.haponov.services;

import java.sql.SQLException;
import java.util.List;
import java.util.Set;

/** Справочники журнала. */
interface JournalCodes {

    record Code(int code, String name, String uuid) {
    }

    /** @param table имя таблицы справочника в журнале SQLite, например UserCodes */
    List<Code> readCodes(String table, boolean withUuid) throws SQLException;

    /** Коды событий, которые когда-либо обозначались этим числом; пусто - число неизвестно. */
    Set<String> eventNames(int code) throws SQLException;
}
