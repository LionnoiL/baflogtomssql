package ua.haponov.services;

import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.sqlite.SQLiteException;
import ua.haponov.bases.BaseContext;
import ua.haponov.bases.BaseRemoved;
import ua.haponov.bases.JournalPath;
import ua.haponov.bases.WindowsLogin;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

/** Как идет перенос каждой базы с момента запуска сервиса. Хранится в памяти, запросов к базе не требует. */
@Component
public class TransferStatus {

    /** Столько циклов подряд должно не удаться, чтобы состояние базы ухудшилось: одиночный сбой ничего не значит. */
    static final int FAILURES_TO_DEGRADE = 3;
    /** Нет места для данных или журнала транзакций, в том числе из-за предельного размера файла. */
    private static final Set<Integer> DATABASE_FULL = Set.of(1101, 1105, 9002);

    public enum Phase {
        /** Первый цикл еще не закончился. */
        STARTING,
        /** Записей больше, чем в одной пачке: перенос догоняет журнал. */
        LOADING,
        UP_TO_DATE,
        FAILED
    }

    /**
     * @param code     ключ текста status.error.*: сам текст исключения может содержать лишнее и остается в логе
     * @param sqlError номер ошибки MS SQL или null
     * @param count    сколько циклов не удалось подряд
     */
    public record Failure(LocalDateTime time, String code, Integer sqlError, int count) {
    }

    public record State(boolean loading, LocalDateTime lastSuccess, Failure failure) {

        private static final State INITIAL = new State(false, null, null);

        public Phase phase() {
            if (loading) {
                return Phase.LOADING;
            }
            if (failure != null) {
                return Phase.FAILED;
            }
            return lastSuccess == null ? Phase.STARTING : Phase.UP_TO_DATE;
        }
    }

    private final Map<String, State> states = new ConcurrentHashMap<>();

    public State of(String baseId) {
        return states.getOrDefault(baseId, State.INITIAL);
    }

    /** Перенос не удается уже несколько циклов подряд. */
    public boolean isFailing(String baseId) {
        Failure failure = of(baseId).failure();
        return failure != null && failure.count() >= FAILURES_TO_DEGRADE;
    }

    /** Пачка записана, и за ней есть еще записи. */
    void loading() {
        update(state -> new State(true, state.lastSuccess(), state.failure()));
    }

    /** @param caughtUp прочитано все, что есть в журнале */
    void succeeded(boolean caughtUp) {
        update(state -> new State(!caughtUp, LocalDateTime.now(), null));
    }

    public void failed(String journal, Exception cause) {
        Integer sqlError = sqlError(cause);
        String code = code(journal, cause, sqlError);
        update(state -> new State(false, state.lastSuccess(), new Failure(LocalDateTime.now(), code,
                code.equals("mssql-error") ? sqlError : null, state.failure() == null ? 1 : state.failure().count() + 1)));
    }

    @EventListener
    void forget(BaseRemoved base) {
        states.remove(base.id());
    }

    private void update(UnaryOperator<State> change) {
        states.compute(Objects.requireNonNullElse(BaseContext.currentId(), ""),
                (id, state) -> change.apply(state == null ? State.INITIAL : state));
    }

    /** null - ошибка не от MS SQL. */
    private static Integer sqlError(Throwable cause) {
        Integer number = null;
        for (Throwable e = cause; e != null; e = e.getCause()) {
            if (e instanceof SQLiteException) {
                return null;
            }
            if (e instanceof SQLException sql) {
                number = number == null || number == 0 ? Integer.valueOf(sql.getErrorCode()) : number;
            }
        }
        return number;
    }

    private static String code(String journal, Exception cause, Integer sqlError) {
        if (cause instanceof JournalChangedException) {
            return "journal-changed";
        }
        if (WindowsLogin.missingLibrary(cause) != null) {
            return "mssql-windows-library";
        }
        if (sqlError != null) {
            return sqlError == 0 ? "mssql-unavailable" : DATABASE_FULL.contains(sqlError) ? "mssql-full" : "mssql-error";
        }
        return journalProblem(journal, cause);
    }

    /**
     * Что не так с журналом. Проверяется сам файл: по исключению этого не понять, без прав на папку
     * драйвер SQLite сообщает только, что не открыл файл, а Files.exists - что файла нет.
     */
    private static String journalProblem(String journal, Exception cause) {
        try {
            Path given = Path.of(journal);
            Files.getLastModifiedTime(given);
            if (Files.isDirectory(given)) {
                try (DirectoryStream<Path> files = Files.newDirectoryStream(given)) {
                    files.iterator().hasNext();
                }
            }
            try (InputStream in = Files.newInputStream(JournalPath.of(journal).file())) {
                in.read();
            }
        } catch (AccessDeniedException e) {
            return "journal-no-access";
        } catch (NoSuchFileException | IllegalStateException | InvalidPathException e) {
            return "journal-not-found";
        } catch (IOException e) {
            return "journal-unreadable";
        }
        for (Throwable e = cause; e != null; e = e.getCause()) {
            if (e instanceof AccessDeniedException) {
                return "journal-no-access"; // например, на один из файлов .lgp
            }
            if (e instanceof IOException || e instanceof SQLException) {
                return "journal-unreadable";
            }
        }
        return "internal";
    }
}
