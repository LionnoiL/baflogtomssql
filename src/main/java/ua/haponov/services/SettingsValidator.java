package ua.haponov.services;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/**
 * Белый список настроек. Для каждого ключа - проверка значения и приведение к виду, в котором оно хранится.
 */
final class SettingsValidator {

    private static final int MAX_CLEANUP_DAYS = 36500;

    private static final Map<String, UnaryOperator<String>> RULES = Map.of(
            "cleanup_enabled", SettingsValidator::bool,
            "cleanup_sqlite_enabled", SettingsValidator::bool,
            "cleanup_days", value -> String.valueOf(integer(value, 1, MAX_CLEANUP_DAYS)),
            "cleanup_excluded_event_ids", value -> integerList(value, 0, Integer.MAX_VALUE),
            "weekend_days", value -> integerList(value, 1, 7),
            "night_start_time", SettingsValidator::time,
            "night_end_time", SettingsValidator::time
    );

    private SettingsValidator() {
    }

    static String normalize(String key, String value) {
        UnaryOperator<String> rule = RULES.get(key);
        if (rule == null) {
            throw new InvalidSettingException("Unknown setting");
        }
        return rule.apply(value == null ? "" : value.trim());
    }

    private static String bool(String value) {
        if (!value.equals("true") && !value.equals("false")) {
            throw new InvalidSettingException("Expected true or false");
        }
        return value;
    }

    private static int integer(String value, int min, int max) {
        try {
            int number = Integer.parseInt(value.trim());
            if (number >= min && number <= max) {
                return number;
            }
        } catch (NumberFormatException e) {
            // сообщение ниже общее для обоих случаев
        }
        throw new InvalidSettingException("Expected an integer from " + min + " to " + max);
    }

    /** Пустой список допустим. */
    private static String integerList(String value, int min, int max) {
        if (value.isEmpty()) {
            return "";
        }
        return Arrays.stream(value.split(",", -1))
                .map(item -> String.valueOf(integer(item, min, max)))
                .collect(Collectors.joining(","));
    }

    /** Пустое время допустимо: оно отключает проверку ночного времени в отчете. */
    private static String time(String value) {
        if (value.isEmpty()) {
            return "";
        }
        try {
            return LocalTime.parse(value).format(DateTimeFormatter.ofPattern("HH:mm:ss"));
        } catch (DateTimeParseException e) {
            throw new InvalidSettingException("Expected time in HH:mm or HH:mm:ss format");
        }
    }
}
