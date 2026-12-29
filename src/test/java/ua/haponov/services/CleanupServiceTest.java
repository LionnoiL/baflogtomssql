package ua.haponov.services;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import ua.haponov.MssqlTestBase;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CleanupServiceTest extends MssqlTestBase {

    private CleanupService cleanup;

    @BeforeEach
    void setUp() {
        cleanup = new CleanupService(new SettingsService(jdbc), new LogService(jdbc));
        jdbc.update("INSERT INTO EventNames (event_id, event_code) VALUES (1, 'a'), (2, 'b')");
        insert(1, 500, 1);
        insert(2, 500, 2);
        insert(3, 1, 1);
    }

    @Test
    void disabledCleanupDeletesNothing() {
        setting("cleanup_enabled", "false");
        setting("cleanup_days", "365");
        cleanup.cleanup();
        assertThat(count("EventLogSync")).isEqualTo(3);
    }

    @Test
    void missingSettingsDeleteNothing() {
        cleanup.cleanup();
        assertThat(count("EventLogSync")).isEqualTo(3);
    }

    @Test
    void enabledCleanupDeletesOldRowsExceptExcludedEvents() {
        setting("cleanup_enabled", "true");
        setting("cleanup_days", "365");
        setting("cleanup_excluded_event_ids", "2");
        cleanup.cleanup();
        assertThat(jdbc.queryForList("SELECT row_id FROM EventLogSync ORDER BY row_id", Integer.class))
                .containsExactly(2, 3);
    }

    @Test
    void oldRowsWithoutEventAreDeletedToo() {
        insert(4, 500, null);
        insert(5, 1, null);
        setting("cleanup_enabled", "true");
        setting("cleanup_days", "365");
        setting("cleanup_excluded_event_ids", "2");
        cleanup.cleanup();
        assertThat(jdbc.queryForList("SELECT row_id FROM EventLogSync ORDER BY row_id", Integer.class))
                .containsExactly(2, 3, 5);
    }

    @Test
    void invalidStoredValuesDeleteNothing() {
        setting("cleanup_enabled", "true");
        setting("cleanup_days", "0");
        cleanup.cleanup();
        setting("cleanup_days", "365");
        setting("cleanup_excluded_event_ids", "2,abc");
        cleanup.cleanup();
        assertThat(count("EventLogSync")).isEqualTo(3);
    }

    @Test
    void settingsReadFailureDeletesNothing() {
        // Настройки читаются из базы, где таблицы Settings нет, а журнал удаляется из рабочей.
        JdbcTemplate broken = new JdbcTemplate(new DriverManagerDataSource(
                url() + ";databaseName=tempdb", MSSQL.getUsername(), MSSQL.getPassword()));
        SettingsService brokenSettings = new SettingsService(broken);

        assertThatThrownBy(() -> brokenSettings.getSetting("cleanup_days", "365"))
                .isInstanceOf(DataAccessException.class);

        new CleanupService(brokenSettings, new LogService(jdbc)).cleanup();
        assertThat(count("EventLogSync")).isEqualTo(3);
    }

    private void insert(long id, int daysAgo, Integer eventId) {
        LocalDateTime date = LocalDateTime.now().minusDays(daysAgo);
        jdbc.update("INSERT INTO EventLogSync (row_id, event_date, transaction_date, event_id) VALUES (?, ?, ?, ?)",
                id, date, date, eventId);
    }
}
