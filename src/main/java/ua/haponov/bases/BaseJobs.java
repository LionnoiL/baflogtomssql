package ua.haponov.bases;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;
import ua.haponov.services.CleanupService;
import ua.haponov.services.JournalFilesCleanup;
import ua.haponov.services.LogMigrationService;
import ua.haponov.services.TransferStatus;
import ua.haponov.status.BaseStats;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;

/**
 * Перенос, очистка, проверка доступности и сбор сведений каждой базы - отдельные задания в своих потоках: долгая работа или сбой одной базы
 * не задерживает остальные.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BaseJobs {

    private static final Duration HEALTH_INTERVAL = Duration.ofSeconds(15);
    private static final Duration STATS_INTERVAL = Duration.ofSeconds(60);
    private static final int JOBS_PER_BASE = 4;
    private static final int STOP_TIMEOUT_SECONDS = 10;

    private static final class Running {
        private final ReadWriteLock lock = new ReentrantReadWriteLock();
        private volatile boolean stopped;
        private List<ScheduledFuture<?>> jobs = List.of();
    }

    private final InfoBases bases;
    private final SchemaInitializer schema;
    private final LogMigrationService migrationService;
    private final CleanupService cleanupService;
    private final BasesHealth health;
    private final TransferStatus transfer;
    private final BaseStats stats;
    private final JournalFilesCleanup journalFiles;
    private final ThreadPoolTaskScheduler scheduler;
    private final Map<String, Running> running = new ConcurrentHashMap<>();

    @Value("${app.migration.interval-ms}")
    private long migrationIntervalMs;
    @Value("${app.cleanup.interval-ms}")
    private long cleanupIntervalMs;

    @EventListener(ContextRefreshedEvent.class)
    void startAll() {
        bases.all().forEach(this::start);
    }

    public synchronized void start(InfoBase base) {
        if (running.containsKey(base.id())) {
            return;
        }
        Running state = new Running();
        running.put(base.id(), state);
        scheduler.setPoolSize(running.size() * JOBS_PER_BASE);
        state.jobs = List.of(
                schedule(state, base, Duration.ofMillis(migrationIntervalMs),
                        () -> migrate(base)),
                schedule(state, base, Duration.ofMillis(cleanupIntervalMs), () -> run(cleanupService::cleanup, e -> { })),
                schedule(state, base, HEALTH_INTERVAL, health::probe),
                schedule(state, base, STATS_INTERVAL, () -> collectStats(base)));
    }

    private ScheduledFuture<?> schedule(Running state, InfoBase base, Duration interval, Runnable job) {
        return scheduler.scheduleWithFixedDelay(() -> {
            state.lock.readLock().lock();
            try {
                if (!state.stopped) {
                    BaseContext.set(base);
                    job.run();
                }
            } finally {
                BaseContext.clear();
                state.lock.readLock().unlock();
            }
        }, interval);
    }

    /**
     * Останавливает задания базы. Перенос прерывается между пачками, незаконченная пачка откатывается. Если задание не
     * закончилось вовремя, его соединение разорвет закрытие пула.
     */
    public synchronized void stop(String id) {
        Running state = running.remove(id);
        if (state == null) {
            return;
        }
        state.stopped = true;
        state.jobs.forEach(job -> job.cancel(true));
        try {
            if (state.lock.writeLock().tryLock(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                state.lock.writeLock().unlock();
            } else {
                log.warn("Jobs of the base '{}' are still running, their connections will be closed.", id);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void migrate(InfoBase base) {
        run(() -> migrationService.runMigration(base.sqlitePath(), base.startDate()), e -> transfer.failed(base.sqlitePath(), e));
        journalFiles.clean(base);
        BaseStats.Database known = stats.of(base.id()).database();
        if (known != null && known.records() == 0) {
            stats.collect(base); // после первой загрузки не показывать "записей: 0" еще минуту
        }
    }

    /** Без MS SQL собирается остальное; о самой ошибке сообщает перенос. */
    private void collectStats(InfoBase base) {
        try {
            schema.ensureReady(); // при первом запуске таблиц еще нет
        } catch (RuntimeException e) {
            log.debug("The database is not ready", e);
        }
        stats.collect(base);
        journalFiles.inspect(base);
    }

    private void run(Runnable job, Consumer<Exception> onFailure) {
        try {
            schema.ensureReady();
            job.run();
        } catch (BaseUnavailableException e) {
            onFailure.accept(e);
            log.error("{}: {}", e.getMessage(), NestedExceptionUtils.getMostSpecificCause(e).getMessage());
        } catch (Exception e) {
            onFailure.accept(e);
            log.error("Background job failed", e);
        }
    }
}
