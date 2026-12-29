package ua.haponov.services;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class SettingsService {

    /** "Служебные: транзакции" в настройках базы и на странице /setup. Отмены (Rollback) переносятся. */
    public static final List<String> TRANSACTION_EVENTS = List.of("_$Transaction$_.Begin", "_$Transaction$_.Commit");

    public static final String JOURNAL_FILES_CLEANUP = "journal_files_cleanup_enabled";

    private final JdbcTemplate jdbcTemplate;

    /**
     * Значение по умолчанию возвращается, только если настройки нет в таблице.
     * Ошибка чтения БД пробрасывается: по значению по умолчанию нельзя ничего удалять.
     */
    public String getSetting(String key, String defaultValue) {
        List<String> values = jdbcTemplate.queryForList(
                "SELECT setting_value FROM Settings WHERE setting_key = ?", String.class, key);
        return values.isEmpty() || values.get(0) == null ? defaultValue : values.get(0);
    }

    public Map<String, String> getAllSettings() {
        String sql = "SELECT setting_key, setting_value FROM Settings";
        return jdbcTemplate.query(sql, (rs, rowNum) ->
                Map.entry(rs.getString("setting_key"), rs.getString("setting_value"))
        ).stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    /** Проверка без записи. @throws InvalidSettingException как у setSetting */
    public static String check(String key, String value) {
        return SettingsValidator.normalize(key, value);
    }

    /**
     * @throws InvalidSettingException если ключ неизвестен или значение недопустимо
     */
    public void setSetting(String key, String rawValue) {
        String value = SettingsValidator.normalize(key, rawValue);
        String sql = """
                MERGE INTO Settings AS target
                USING (SELECT ? AS setting_key, ? AS setting_value) AS source
                ON (target.setting_key = source.setting_key)
                WHEN MATCHED THEN
                    UPDATE SET setting_value = source.setting_value
                WHEN NOT MATCHED THEN
                    INSERT (setting_key, setting_value)
                    VALUES (source.setting_key, source.setting_value);
                """;
        jdbcTemplate.update(sql, key, value);
        log.info("Setting {} = {}", key, value.replace("\n", "; "));
    }

    public List<Integer> getExcludedEventIds() {
        String value = getSetting("cleanup_excluded_event_ids", "");
        if (value.isBlank()) return List.of();
        return java.util.Arrays.stream(value.split(","))
                .map(String::trim)
                .map(Integer::parseInt)
                .collect(Collectors.toList());
    }

    /** Коды событий, записи которых не переносятся в MS SQL. */
    public Set<String> getSkippedEvents() {
        return getSetting(SettingsValidator.SKIPPED_EVENTS, "").lines()
                .filter(code -> !code.isBlank()).collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /**
     * События, записей которых за период в MS SQL может не быть: не переносятся сейчас или не переносились тогда.
     *
     * @param from начало периода
     */
    public Set<String> getSkippedEventsSince(LocalDate from) {
        Set<String> events = getSkippedEvents();
        events.addAll(jdbcTemplate.queryForList(
                "SELECT event_code FROM SkippedEvents WHERE last_date >= ?", String.class, Timestamp.valueOf(from.atStartOfDay())));
        return events;
    }

    public boolean isCleanupEnabled() {
        return Boolean.parseBoolean(getSetting("cleanup_enabled", "false"));
    }

    public boolean isCleanupSQLiteEnabled() {
        return Boolean.parseBoolean(getSetting("cleanup_sqlite_enabled", "false"));
    }

    /** Удалять ли из текстового журнала 1С старые перенесенные файлы. Не связано с удалением записей из .lgd. */
    public boolean isJournalFilesCleanupEnabled() {
        return Boolean.parseBoolean(getSetting(JOURNAL_FILES_CLEANUP, "false"));
    }

    /** Значение проверяется и при чтении: в таблицу его могли записать в обход сервиса. */
    public int getJournalFilesDays() {
        return Integer.parseInt(SettingsValidator.normalize("journal_files_days", getSetting("journal_files_days", "90")));
    }

    public int getCleanupDays() {
        return Integer.parseInt(getSetting("cleanup_days", "365"));
    }

    public List<Integer> getWeekendDays() {
        String value = getSetting("weekend_days", "");
        if (value.isBlank()) return List.of();
        return java.util.Arrays.stream(value.split(","))
                .map(String::trim)
                .map(Integer::parseInt)
                .collect(Collectors.toList());
    }

    public String getNightStartTime() {
        return getSetting("night_start_time", "23:00:00");
    }

    public String getNightEndTime() {
        return getSetting("night_end_time", "06:00:00");
    }
}
