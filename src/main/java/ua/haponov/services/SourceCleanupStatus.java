package ua.haponov.services;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;
import ua.haponov.bases.BaseContext;
import ua.haponov.bases.BaseRemoved;

import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Удаются ли удаления из журнала SQLite каждой базы. На перенос и состояние базы не влияет. Хранится в памяти: после
 * перезапуска попытка повторится в первом же цикле.
 */
@Slf4j
@Component
public class SourceCleanupStatus {

    private static final String BUSY = "busy";

    /**
     * @param code    ключ текста status.deletion.*
     * @param pending сколько диапазонов записей ждет удаления
     */
    public record Failure(LocalDateTime time, String code, int pending) {
    }

    private static final class State {
        private volatile Failure failure;
        /** Сообщено ли в лог о текущем сбое: только тогда нужна и запись о восстановлении. */
        private boolean announced;
        private final Map<String, Long> warnedAt = new HashMap<>();
    }

    private final Map<String, State> states = new ConcurrentHashMap<>();
    /** Не final: в тестах ждать сутки нельзя. */
    Duration warningInterval = Duration.ofDays(1);

    /** null - последнее удаление прошло или удалять было нечего. */
    public Failure of(String baseId) {
        State state = states.get(baseId);
        return state == null ? null : state.failure;
    }

    /** Одна и та же причина попадает в лог не чаще раза в сутки, новая - сразу. */
    void failed(SQLException cause, int pending) {
        State state = state();
        String code = code(cause);
        long now = System.nanoTime();
        Long warned = state.warnedAt.get(code);
        boolean changed = state.failure != null && !state.failure.code().equals(code);
        if (changed || warned == null || now - warned >= warningInterval.toNanos()) {
            state.warnedAt.put(code, now);
            state.announced = true;
            log.warn("Failed to clear transferred records in SQLite ({}), {} ID ranges are waiting. The transfer is not affected, "
                    + "the deletion is retried in every cycle, this message is repeated once a day: {}", code, pending, cause.getMessage());
        }
        state.failure = new Failure(LocalDateTime.now(), code, pending);
    }

    /** В том же цикле добавились новые диапазоны. */
    void waiting(int pending) {
        State state = state();
        if (state.failure != null) {
            state.failure = new Failure(state.failure.time(), state.failure.code(), pending);
        }
    }

    void succeeded() {
        State state = state();
        if (state.failure != null && state.announced) {
            log.info("Clearing records in SQLite works again, nothing is waiting.");
        }
        state.failure = null;
        state.announced = false;
        // 1С может занимать файл много раз в день, а потеря прав - каждый раз отдельное событие
        state.warnedAt.keySet().removeIf(code -> !code.equals(BUSY));
    }

    /** Удаление выключено или к этой базе неприменимо. */
    void notUsed() {
        states.remove(key());
    }

    @EventListener
    void forget(BaseRemoved base) {
        states.remove(base.id());
    }

    private State state() {
        return states.computeIfAbsent(key(), id -> new State());
    }

    private static String key() {
        return Objects.requireNonNullElse(BaseContext.currentId(), "");
    }

    private static String code(SQLException cause) {
        if (cause instanceof SQLiteException e && e.getResultCode() == SQLiteErrorCode.SQLITE_IOERR_DELETE) {
            return "no-access"; // временный файл рядом с журналом создать удалось, а удалить нельзя
        }
        return switch (cause.getErrorCode() & 0xFF) { // младший байт - основной код ошибки SQLite
            case 3, 8, 14, 23 -> "no-access"; // PERM, READONLY, CANTOPEN, AUTH
            case 5, 6 -> BUSY; // BUSY, LOCKED
            default -> "other";
        };
    }
}
