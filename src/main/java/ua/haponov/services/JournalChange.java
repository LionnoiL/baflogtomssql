package ua.haponov.services;

import java.time.LocalDateTime;

/** @param continueFrom после подтверждения загрузятся только записи с этого времени; null - перенос по номерам строк */
public record JournalChange(String previousPath, String currentPath, LocalDateTime continueFrom) {
}
