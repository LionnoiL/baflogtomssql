package ua.haponov;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.mssqlserver.MSSQLServerContainer;
import ua.haponov.bases.SchemaInitializer;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * Настоящий MS SQL в Docker: один контейнер на весь прогон, схема из schema.sql и data.sql.
 */
public abstract class MssqlTestBase {

    protected static final MSSQLServerContainer MSSQL =
            new MSSQLServerContainer("mcr.microsoft.com/mssql/server:2022-latest").acceptLicense();

    protected static JdbcTemplate jdbc;

    @BeforeAll
    static void startDatabase() throws SQLException {
        MSSQL.start();
        jdbc = new JdbcTemplate(new DriverManagerDataSource(url(), MSSQL.getUsername(), MSSQL.getPassword()));
        applySchema();
    }

    @BeforeEach
    protected void cleanDatabase() {
        for (String table : new String[]{"EventLogSync", "SyncState", "PendingSourceDelete", "TextJournalState", "JournalFiles", "SkippedEvents", "Users", "Computers", "Applications",
                "Metadata", "EventNames", "Settings"}) {
            jdbc.update("DELETE FROM " + table);
        }
    }

    protected static String url() {
        return MSSQL.getJdbcUrl();
    }

    /** Переключает класс тестов на новую базу с указанной сортировкой. Вызывается из @BeforeAll. */
    protected static void useDatabaseWithCollation(String collation) throws SQLException {
        String name = "Logs_" + collation;
        jdbc.execute("CREATE DATABASE " + name + " COLLATE " + collation);
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                url() + ";databaseName=" + name, MSSQL.getUsername(), MSSQL.getPassword()));
        applySchema();
    }

    /** Выполняет те же скрипты, что и сервис при старте. */
    protected static void applySchema() throws SQLException {
        try (Connection connection = jdbc.getDataSource().getConnection()) {
            SchemaInitializer.run(connection);
        }
    }

    protected static void setting(String key, String value) {
        jdbc.update("DELETE FROM Settings WHERE setting_key = ?", key);
        jdbc.update("INSERT INTO Settings (setting_key, setting_value) VALUES (?, ?)", key, value);
    }

    protected static int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }
}
