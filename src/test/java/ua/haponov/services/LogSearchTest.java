package ua.haponov.services;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.ConnectionCallback;
import ua.haponov.MssqlTestBase;
import ua.haponov.dto.Log;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class LogSearchTest extends MssqlTestBase {

    private static final LocalDateTime DAY = LocalDateTime.of(2026, 3, 4, 0, 0);
    private static final String GUID = "8c5f3e0a-1111-2222-3333-444455556666";

    private LogService logs;

    @BeforeEach
    void setUp() {
        logs = new LogService(jdbc);
        jdbc.update("INSERT INTO Users VALUES (1, N'Иванов', 'u1'), (2, N'Петров', 'u2')");
        // Порядок дат не совпадает с порядком номеров: так бывает после сброса нумерации журнала
        insert(1, DAY.plusHours(5), 1, "Реалізація ґудзиків", GUID);
        insert(2, DAY.plusHours(1), 1, "Реализация 50% скидка_A", null);
        insert(3, DAY.plusHours(3), 2, "Ёлка, код [7]", GUID.toUpperCase());
        insert(4, DAY.plusDays(1), 2, "реализация завтра", GUID);
        insert(5, DAY.minusDays(1), 2, "РЕАЛИЗАЦИЯ вчера", "{\"S\",\"не GUID\"}");
        insert(6, DAY.plusHours(2), 2, null, "x".repeat(5000));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "реализация   | 5 2 4", "РЕАЛІЗАЦІЯ Ґ | 1", "ёлка | 3", "елка | ''", "50% | 2", "скидка_a | 2", "нет такого | ''"})
    void textIsFoundRegardlessOfCase(String text, String expected) {
        assertThat(ids(page(0, 10, null, text, null, null, null))).isEqualTo(expected);
    }

    @Test
    void textIsSearchedOnlyWithinThePeriodAndOtherFilters() {
        LocalDateTime end = DAY.plusDays(1).minusSeconds(1);
        assertThat(ids(page(0, 10, null, "реал", DAY, end, null))).isEqualTo("2 1");
        assertThat(ids(page(0, 10, null, "реал", DAY, null, null))).isEqualTo("2 1 4");
        assertThat(ids(page(0, 10, null, "реал", null, end, null))).isEqualTo("5 2 1");
        assertThat(ids(page(0, 10, null, "реал", null, null, List.of(2)))).isEqualTo("5 4");
        assertThat(ids(page(0, 10, null, "реал", DAY.plusYears(1), DAY.plusYears(2), null))).isEmpty();
        assertThat(logs.findLatest(2, null, "реал", DAY, null, null, null, null, null, null, null))
                .extracting(Log::getId).containsExactly(4L, 1L);
    }

    @Test
    void guidAndOtherDataAreFoundExactly() {
        assertThat(ids(page(0, 10, GUID, null, null, null, null))).isEqualTo("3 1 4");
        assertThat(ids(page(0, 10, GUID, "ґудз", null, null, null))).isEqualTo("1");
        assertThat(ids(page(0, 10, GUID, null, DAY, DAY.plusHours(4), List.of(2)))).isEqualTo("3");
        assertThat(ids(page(0, 10, GUID.replace('8', '9'), null, null, null, null))).isEmpty();
        assertThat(ids(page(0, 10, "{\"S\",\"не GUID\"}", null, null, null, null))).isEqualTo("5");
        assertThat(ids(page(0, 10, "x".repeat(36), null, null, null, null))).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"0, 10, 5 2 6 3 1 4", "0, 6, 5 2 6 3 1 4", "0, 4, 5 2 6 3", "1, 4, 1 4", "1, 6, ''", "7, 4, ''"})
    void totalIsTheSameOnEveryPage(int page, int size, String expected) {
        Map<String, Object> found = page(page, size, null, null, null, null, null);
        assertThat(ids(found)).isEqualTo(expected);
        assertThat(found).containsEntry("totalElements", 6).containsEntry("totalPages", (5 + size) / size);
    }

    @Test
    void emptyResult() {
        assertThat(page(0, 10, null, "нет такого", null, null, null))
                .containsEntry("totalElements", 0).containsEntry("totalPages", 0);
    }

    @Test
    void guidSearchUsesTheIndex() {
        jdbc.execute((ConnectionCallback<Void>) connection -> {
            try (var statement = connection.createStatement()) {
                statement.execute("SET SHOWPLAN_TEXT ON");
                StringBuilder plan = new StringBuilder();
                try (var rs = statement.executeQuery(
                        "SELECT COUNT(*) FROM EventLogSync els WHERE els.data_key = N'" + GUID + "'")) {
                    while (rs.next()) {
                        plan.append(rs.getString(1)).append('\n');
                    }
                }
                if (statement.getMoreResults()) {
                    try (var rs = statement.getResultSet()) {
                        while (rs.next()) {
                            plan.append(rs.getString(1)).append('\n');
                        }
                    }
                }
                statement.execute("SET SHOWPLAN_TEXT OFF");
                assertThat(plan.toString()).contains("Index Seek", "IX_EventLogSync_DataKey_Date");
            }
            return null;
        });
    }

    private Map<String, Object> page(int page, int size, String guid, String search,
                                     LocalDateTime from, LocalDateTime to, List<Integer> users) {
        return logs.getLogsPaged(page, size, guid, search, from, to, null, users, null, null, null, null);
    }

    private static String ids(Map<String, Object> page) {
        return String.join(" ", ((List<?>) page.get("content")).stream()
                .map(log -> String.valueOf(((Log) log).getId())).toList());
    }

    private static void insert(long id, LocalDateTime date, int user, String text, String data) {
        jdbc.update("INSERT INTO EventLogSync (row_id, event_date, transaction_date, user_id, search_content, data) "
                + "VALUES (?, ?, ?, ?, ?, ?)", id, date, date, user, text, data);
    }
}
