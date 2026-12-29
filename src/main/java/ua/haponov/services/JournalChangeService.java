package ua.haponov.services;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import ua.haponov.bases.BaseContext;
import ua.haponov.bases.BaseRemoved;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/** Базы, перенос которых остановлен до подтверждения нового пути к журналу. */
@Slf4j
@Service
@RequiredArgsConstructor
public class JournalChangeService {

    private final JdbcTemplate jdbcTemplate;
    private final Map<String, JournalChange> pending = new ConcurrentHashMap<>();

    /** Неподтвержденная смена журнала текущей базы или null. */
    public JournalChange current() {
        return pending.get(key());
    }

    public boolean isPending(String baseId) {
        return pending.containsKey(baseId);
    }

    void report(JournalChange change) {
        pending.put(key(), change);
    }

    void resolved() {
        pending.remove(key());
    }

    /**
     * @param path путь, который видел пользователь: подтверждение не должно относиться к другому журналу
     * @return false, если подтверждать нечего или путь уже другой
     */
    public boolean confirm(String path) {
        JournalChange change = current();
        if (change == null || !change.currentPath().equals(path)) {
            return false;
        }
        jdbcTemplate.update("UPDATE SyncState SET source_path = ? WHERE id = 1", path);
        // В другой папке под теми же именами могут быть другие файлы
        jdbcTemplate.update("DELETE FROM JournalFiles WHERE deleted_at IS NULL");
        jdbcTemplate.update("UPDATE TextJournalState SET files_known = 1");
        log.warn("New journal path is confirmed by the user: '{}' instead of '{}'.", path, change.previousPath());
        resolved();
        return true;
    }

    @EventListener
    void forget(BaseRemoved base) {
        pending.remove(base.id());
    }

    private static String key() {
        return Objects.requireNonNullElse(BaseContext.currentId(), "");
    }
}
