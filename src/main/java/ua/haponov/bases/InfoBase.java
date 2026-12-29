package ua.haponov.bases;

/**
 * База 1С: ее журнал и база MS SQL, в которую он переносится.
 */
public record InfoBase(String id, String name, String sqlitePath, String mssqlUrl) {
}
