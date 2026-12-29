package ua.haponov.services;

import java.sql.SQLException;
import java.util.List;

/** Справочники журнала. */
interface JournalCodes {

    record Code(int code, String name, String uuid) {
    }

    /** @param table имя таблицы справочника в журнале SQLite, например UserCodes */
    List<Code> readCodes(String table, boolean withUuid) throws SQLException;
}
