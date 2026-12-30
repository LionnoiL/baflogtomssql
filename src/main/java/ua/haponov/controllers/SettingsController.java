package ua.haponov.controllers;

import lombok.RequiredArgsConstructor;
import org.springframework.context.MessageSource;
import org.springframework.context.MessageSourceResolvable;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import ua.haponov.bases.BaseContext;
import ua.haponov.dto.Event;
import ua.haponov.services.DictionaryService;
import ua.haponov.services.InvalidSettingException;
import ua.haponov.services.SettingsService;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/settings")
@RequiredArgsConstructor
public class SettingsController {

    private final SettingsService settingsService;
    private final DictionaryService dictionaryService;
    private final MessageSource messages;

    @GetMapping
    public Map<String, String> getAllSettings() {
        return settingsService.getAllSettings();
    }

    /** События, которые можно выбрать в настройке skipped_events. */
    @GetMapping("/known-events")
    public List<Event> getKnownEvents() {
        return dictionaryService.getKnownEvents();
    }

    @PostMapping("/{key}")
    public void updateSetting(@PathVariable String key, @RequestBody(required = false) String value) {
        if (key.equals("cleanup_sqlite_enabled") && value != null && value.trim().equals("true")) {
            MessageSourceResolvable problem = settingsService.sourceCleanupProblem(BaseContext.current());
            if (problem != null) {
                throw new InvalidSettingException(messages.getMessage(problem, LocaleContextHolder.getLocale()));
            }
        }
        settingsService.setSetting(key, value == null ? "" : value);
    }

    @ExceptionHandler(InvalidSettingException.class)
    public ResponseEntity<Map<String, String>> handleInvalidSetting(InvalidSettingException e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }

    @GetMapping("/cleanup/status")
    public Map<String, Object> getCleanupSettings() {
        return Map.of(
                "sqliteEnabled", settingsService.isCleanupSQLiteEnabled(),
                "enabled", settingsService.isCleanupEnabled(),
                "days", settingsService.getCleanupDays(),
                "excludedEventIds", settingsService.getExcludedEventIds()
        );
    }
}