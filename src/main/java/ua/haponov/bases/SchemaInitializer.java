package ua.haponov.bases;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.EncodedResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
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
                warnAboutStatistics(connection);
            } catch (Exception e) {
                failures.put(base.id(), new Failure(System.nanoTime(), e));
                throw new BaseUnavailableException(base, e);
            }
            ready.add(base.id());
            failures.remove(base.id());
            log.info("Database schema is up to date.");
        }
    }

    @EventListener
    void forget(BaseRemoved base) {
        ready.remove(base.id());
        failures.remove(base.id());
    }

    /** Сразу после неудачи новые обращения отклоняются, а не ждут таймаута подключения по очереди. */
    private boolean isReady(InfoBase base) {
        Failure failure = failures.get(base.id());
        if (failure != null && System.nanoTime() - failure.time() < RETRY_DELAY.toNanos()) {
            throw new BaseUnavailableException(base, failure.cause());
        }
        return ready.contains(base.id());
    }

    /** Параметр базы сервис не меняет: ею могут пользоваться и другие. */
    private static void warnAboutStatistics(Connection connection) {
        try (Statement stmt = connection.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT QUOTENAME(name) FROM sys.databases WHERE database_id = DB_ID() "
                     + "AND is_auto_update_stats_on = 1 AND is_auto_update_stats_async_on = 0")) {
            if (rs.next()) {
                log.warn("MS SQL updates statistics synchronously in this database: the log search may wait for seconds while "
                        + "many records are being loaded. To avoid it, run: ALTER DATABASE {} SET AUTO_UPDATE_STATISTICS_ASYNC ON", rs.getString(1));
            }
        } catch (SQLException e) {
            log.debug("Cannot check the statistics settings of the database", e);
        }
    }

    public static void run(Connection connection) {
        for (String script : new String[]{"schema.sql", "data.sql"}) {
            ScriptUtils.executeSqlScript(connection,
                    new EncodedResource(new ClassPathResource(script), StandardCharsets.UTF_8),
                    false, false, "--", "GO", "/*", "*/");
        }
    }
}
