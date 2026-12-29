package ua.haponov.bases;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.EncodedResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Создает и обновляет таблицы в базе MS SQL при первом обращении к ней после запуска.
 * Недоступная база не мешает запуску сервиса и работе остальных: попытка повторится при следующем обращении.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SchemaInitializer {

    private static final Duration RETRY_DELAY = Duration.ofSeconds(10);

    private record Failure(long time, Exception cause) {
    }

    private final DataSource dataSource;
    private final Set<String> ready = ConcurrentHashMap.newKeySet();
    private final Map<String, Failure> failures = new ConcurrentHashMap<>();
    private final Map<String, Object> locks = new ConcurrentHashMap<>();

    /** Готовит базу, выбранную в {@link BaseContext}. */
    public void ensureReady() {
        InfoBase base = BaseContext.current();
        if (isReady(base)) {
            return;
        }
        synchronized (locks.computeIfAbsent(base.id(), id -> new Object())) {
            if (isReady(base)) {
                return;
            }
            try (Connection connection = dataSource.getConnection()) {
                run(connection);
            } catch (Exception e) {
                failures.put(base.id(), new Failure(System.nanoTime(), e));
                throw new BaseUnavailableException(base, e);
            }
            ready.add(base.id());
            failures.remove(base.id());
            log.info("Database schema is up to date.");
        }
    }

    /** Сразу после неудачи новые обращения отклоняются, а не ждут таймаута подключения по очереди. */
    private boolean isReady(InfoBase base) {
        Failure failure = failures.get(base.id());
        if (failure != null && System.nanoTime() - failure.time() < RETRY_DELAY.toNanos()) {
            throw new BaseUnavailableException(base, failure.cause());
        }
        return ready.contains(base.id());
    }

    public static void run(Connection connection) {
        for (String script : new String[]{"schema.sql", "data.sql"}) {
            ScriptUtils.executeSqlScript(connection,
                    new EncodedResource(new ClassPathResource(script), StandardCharsets.UTF_8),
                    false, false, "--", "GO", "/*", "*/");
        }
    }
}
