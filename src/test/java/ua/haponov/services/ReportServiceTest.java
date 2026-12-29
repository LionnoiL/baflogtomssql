package ua.haponov.services;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.StaticMessageSource;
import ua.haponov.MssqlTestBase;
import ua.haponov.dto.reports.BackgroundTaskDto;
import ua.haponov.dto.reports.CurrentUserDto;
import ua.haponov.dto.reports.SuspicionDto;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ReportServiceTest extends MssqlTestBase {

    private static final LocalDateTime DAY = LocalDate.of(2026, 3, 4).atStartOfDay(); // среда

    private ReportService reports;
    private LogService logs;
    private long nextId;

    @BeforeEach
    void setUp() {
        nextId = 1;
        logs = new LogService(jdbc);
        reports = new ReportService(jdbc, new SettingsService(jdbc), new DictionaryService(jdbc),
                new StaticMessageSource());
        jdbc.update("INSERT INTO Applications VALUES (1, '1CV8C')");
        jdbc.update("INSERT INTO Users VALUES (1, N'Иванов', 'u1')");
        jdbc.update("""
                INSERT INTO EventNames (event_id, event_code) VALUES (1, '_$Job$_.Start'), (2, '_$Job$_.Succeed'),
                    (3, '_$Job$_.Fail'), (4, '_$Job$_.Finish'), (5, '_$Session$_.Start'), (6, '_$Session$_.Finish')
                """);
    }

    @Test
    void backgroundTasksWithSameSessionNumberAreSeparateRuns() {
        event(DAY.plusHours(1), 7, 1);
        event(DAY.plusHours(1).plusSeconds(10), 7, 2);
        event(DAY.plusHours(2), 7, 1);
        event(DAY.plusHours(2).plusSeconds(20), 7, 3);
        event(DAY.plusHours(3), 7, 1);

        List<BackgroundTaskDto> tasks = reports.getBackgroundTasks("2026-03-04", "2026-03-04");

        assertThat(tasks).extracting(BackgroundTaskDto::status).containsExactly("succeed", "fail", "running");
        assertThat(tasks).extracting(BackgroundTaskDto::duration).containsExactly(10L, 20L, 0L);
    }

    @Test
    void currentUsersIncludeSessionsStartedBeforeToday() {
        LocalDateTime now = LocalDateTime.now();
        event(now.minusDays(2), 1, 5);
        event(now.minusDays(3), 2, 5);
        event(now.minusDays(2), 2, 6);
        event(now.minusDays(40), 3, 5);

        assertThat(reports.getCurrentUsers()).extracting(CurrentUserDto::sessionId).containsExactly(1);
    }

    @Test
    void nightIntervalWithinOneDayAndOverMidnight() {
        for (int hour : new int[]{0, 3, 12, 23}) {
            event(DAY.plusHours(hour).plusMinutes(30), 1, 5);
        }
        setting("night_start_time", "01:00:00");
        setting("night_end_time", "05:00:00");
        assertThat(suspicionTimes()).containsExactly("04.03.2026 03:30:00");

        setting("night_start_time", "23:00:00");
        setting("night_end_time", "01:00:00");
        assertThat(suspicionTimes()).containsExactly("04.03.2026 23:30:00", "04.03.2026 00:30:00");
    }

    @Test
    void pageParametersAreLimited() {
        event(DAY, 1, 5);
        assertThat(page(-1, 0)).containsEntry("page", 0).containsEntry("size", 1).containsEntry("totalPages", 1);
        assertThat(page(Integer.MAX_VALUE, Integer.MAX_VALUE)).containsEntry("size", LogService.MAX_PAGE_SIZE)
                .containsEntry("content", List.of());
    }

    @Test
    void oldRowsAreDeletedInPortions() {
        int rows = LogService.DELETE_BATCH_SIZE * 2 + 1;
        jdbc.update("INSERT INTO EventLogSync (row_id, event_date, transaction_date) "
                + "SELECT TOP (?) ROW_NUMBER() OVER (ORDER BY (SELECT 1)), '20200101', '20200101' "
                + "FROM sys.all_columns a CROSS JOIN sys.all_columns b", rows);
        assertThat(logs.deleteLogs(DAY, List.of())).isEqualTo(rows);
        assertThat(count("EventLogSync")).isZero();
    }

    private Map<String, Object> page(int page, int size) {
        return logs.getLogsPaged(page, size, null, null, null, null, null, null, null, null, null, null);
    }

    private List<String> suspicionTimes() {
        return reports.getSuspicionsReasons("2026-03-04", "2026-03-04").stream().map(SuspicionDto::eventDate).toList();
    }

    private void event(LocalDateTime date, int session, int eventId) {
        jdbc.update("INSERT INTO EventLogSync (row_id, event_date, transaction_date, session_id, event_id, user_id, app_id) "
                + "VALUES (?, ?, ?, ?, ?, 1, 1)", nextId++, date, date, session, eventId);
    }
}
