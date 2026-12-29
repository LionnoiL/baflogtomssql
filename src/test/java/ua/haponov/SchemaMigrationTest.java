package ua.haponov;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SchemaMigrationTest extends MssqlTestBase {

    /** База от прежней версии: узкие колонки, в таблице есть данные. */
    @Test
    void widensColumnsOfExistingDatabase() throws Exception {
        jdbc.execute("ALTER TABLE EventLogSync ALTER COLUMN comment NVARCHAR(4000)");
        jdbc.execute("ALTER TABLE EventLogSync ALTER COLUMN data_info NVARCHAR(1000)");
        jdbc.execute("ALTER TABLE EventLogSync ALTER COLUMN data NVARCHAR(4000)");
        jdbc.update("INSERT INTO EventLogSync (row_id, event_date, transaction_date, comment) "
                + "VALUES (1, GETDATE(), GETDATE(), N'старая запись')");

        applySchema();
        applySchema(); // повторный запуск ничего не ломает

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys.columns WHERE object_id = OBJECT_ID('EventLogSync') "
                + "AND name IN ('comment', 'data_info', 'data') AND max_length = -1", Integer.class)).isEqualTo(3);
        String longText = "я".repeat(100_000);
        jdbc.update("INSERT INTO EventLogSync (row_id, event_date, transaction_date, comment, data_info, data) "
                + "VALUES (2, GETDATE(), GETDATE(), ?, ?, ?)", longText, longText, longText);
        assertThat(jdbc.queryForList("SELECT comment FROM ViewEventLog ORDER BY row_id", String.class))
                .containsExactly("старая запись", longText);
    }

    @Test
    void dropsUniqueConstraintsAndWidensDictionariesOfExistingDatabase() throws Exception {
        jdbc.execute("DROP TABLE EventLogSync");
        jdbc.execute("DROP TABLE EventNames");
        jdbc.execute("CREATE TABLE EventNames (event_id INT PRIMARY KEY, event_code VARCHAR(255) UNIQUE NOT NULL, "
                + "event_human_name NVARCHAR(255))");
        jdbc.execute("ALTER TABLE Users ADD UNIQUE (uuid)");
        jdbc.update("INSERT INTO EventNames VALUES (1, 'code', N'Имя')");

        applySchema();

        jdbc.update("INSERT INTO EventNames VALUES (2, N'code', N'Имя'), (3, ?, NULL)", "Ж".repeat(1000));
        jdbc.update("INSERT INTO Users VALUES (1, 'a', 'u'), (2, 'b', 'u')");
        assertThat(count("EventNames")).isEqualTo(3);
    }

    @Test
    void severityNamesAreReadableAndDamagedOnesAreRepaired() throws Exception {
        jdbc.update("UPDATE SeverityLevels SET severity_name = '??????' WHERE severity_id = 3");
        applySchema();
        assertThat(jdbc.queryForList("SELECT severity_name FROM SeverityLevels ORDER BY severity_id", String.class))
                .containsExactly("Примечание", "Информация", "Предупреждение", "Ошибка");
    }
}
