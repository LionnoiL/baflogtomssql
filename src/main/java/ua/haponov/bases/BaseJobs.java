package ua.haponov.bases;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;
import ua.haponov.services.CleanupService;
import ua.haponov.services.LogMigrationService;

import java.time.Duration;

/**
 * Перенос и очистка каждой базы - отдельные задания в своих потоках: долгая работа или сбой одной базы
 * не задерживает остальные.
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
public class BaseJobs implements SchedulingConfigurer {

    private final InfoBases bases;
    private final SchemaInitializer schema;
    private final LogMigrationService migrationService;
    private final CleanupService cleanupService;

    @Value("${app.migration.interval-ms}")
    private long migrationIntervalMs;
    @Value("${app.cleanup.interval-ms}")
    private long cleanupIntervalMs;

    @Bean
    public ThreadPoolTaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(bases.all().size() * 2);
        scheduler.setThreadNamePrefix("scheduling-");
        return scheduler;
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        registrar.setTaskScheduler(taskScheduler());
        for (InfoBase base : bases.all()) {
            registrar.addFixedDelayTask(() -> run(base, () -> migrationService.runMigration(base.sqlitePath())),
                    Duration.ofMillis(migrationIntervalMs));
            registrar.addFixedDelayTask(() -> run(base, cleanupService::cleanup),
                    Duration.ofMillis(cleanupIntervalMs));
        }
    }

    private void run(InfoBase base, Runnable job) {
        BaseContext.set(base);
        try {
            schema.ensureReady();
            job.run();
        } catch (BaseUnavailableException e) {
            log.error("{}: {}", e.getMessage(), NestedExceptionUtils.getMostSpecificCause(e).getMessage());
        } catch (Exception e) {
            log.error("Background job failed", e);
        } finally {
            BaseContext.clear();
        }
    }
}
