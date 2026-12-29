package ua.haponov.services;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class CleanupService {

    private final SettingsService settingsService;
    private final LogService logService;

    @Scheduled(fixedDelayString = "${app.cleanup.interval-ms}")
    public void cleanup() {

        int days;
        List<Integer> excludedIds;
        try {
            if (!settingsService.isCleanupEnabled()) {
                log.info("Cleanup is disabled in settings, skipping.");
                return;
            }
            days = settingsService.getCleanupDays();
            excludedIds = settingsService.getExcludedEventIds();
        } catch (Exception e) {
            log.error("Cleanup skipped: failed to read settings: {}", e.getMessage());
            return;
        }

        if (days < 1) {
            log.error("Cleanup skipped: invalid cleanup_days value {}.", days);
            return;
        }

        log.info("Starting cleanup...");

        int deletedRows = logService.deleteLogs(LocalDateTime.now().minusDays(days), excludedIds);

        log.info("Cleanup completed. Deleted {} rows older than {} days.", deletedRows, days);
    }
}
