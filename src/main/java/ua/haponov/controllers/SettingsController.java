package ua.haponov.controllers;

import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import ua.haponov.dto.Event;
import ua.haponov.services.DictionaryService;
import ua.haponov.services.InvalidSettingException;
import ua.haponov.bases.BaseContext;
import ua.haponov.bases.JournalPath;
import ua.haponov.services.SettingsService;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/settings")
@RequiredArgsConstructor
public class SettingsController {

    private final SettingsService settingsService;
    private final DictionaryService dictionaryService;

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
        if (key.equals(SettingsService.JOURNAL_FILES_CLEANUP) && "true".equals(value == null ? null : value.trim())
                && !JournalPath.isTextJournal(BaseContext.current().sqlitePath())) {
            throw new InvalidSettingException("Only files of a text journal can be deleted");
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