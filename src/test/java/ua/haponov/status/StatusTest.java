package ua.haponov.status;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import ua.haponov.Main;
import ua.haponov.MssqlTestBase;
import ua.haponov.bases.BaseContext;
import ua.haponov.bases.BasesHealth;
import ua.haponov.bases.InfoBase;
import ua.haponov.bases.InfoBases;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Состояние баз в работающем сервисе. */
@ExtendWith(OutputCaptureExtension.class)
class StatusTest extends MssqlTestBase {

    private static final Locale RU = Locale.forLanguageTag("ru");
    private static final int ALL = 61;

    @TempDir
    private Path dir;
    private Path journal;
    private String database;
    private ConfigurableApplicationContext app;

    @BeforeEach
    void journal() throws Exception {
        journal = Files.createDirectory(dir.resolve("1Cv8Log"));
        try (Stream<Path> files = Files.list(Path.of("src/test/resources/journal/p18"))) {
            for (Path file : files.toList()) {
                Files.copy(file, journal.resolve(file.getFileName()));
            }
        }
        database = "Status" + System.nanoTime();
        jdbc.execute("CREATE DATABASE " + database);
    }

    @AfterEach
    void stop() {
        journal.toFile().setReadable(true);
        journal.toFile().setExecutable(true);
        if (app != null) {
            app.close();
        }
    }

    @Test
    void lostRightsToTheJournalAreNoticedAndForgottenAfterSuccess() {
        start("sa", MSSQL.getPassword());
        awaitState("UP", "UP_TO_DATE");
        assertThat(journal.toFile().setReadable(false)).isTrue();
        assertThat(journal.toFile().setExecutable(false)).isTrue();

        await().atMost(Duration.ofSeconds(20)).until(() -> base().transfer().equals("FAILED"));
        awaitState("DEGRADED", "FAILED");
        StatusReport.Base failed = base();
        assertThat(failed.reason()).isEqualTo("нет прав на чтение журнала 1С");
        assertThat(failed.lastError().text()).isEqualTo(failed.reason());
        assertThat(failed.lastError().failedCycles()).isGreaterThanOrEqualTo(3);
        assertThat(failed.lastSuccessfulCycle()).isNotNull();
        assertThat(app.getBean(BasesHealth.class).health().getDetails())
                .containsEntry("main", "DEGRADED").containsEntry("main.reason", "journal-no-access");

        assertThat(journal.toFile().setReadable(true)).isTrue();
        assertThat(journal.toFile().setExecutable(true)).isTrue();
        awaitState("UP", "UP_TO_DATE");
        assertThat(base().lastError()).isNull();
        assertThat(app.getBean(BasesHealth.class).health().getDetails()).containsOnlyKeys("main");
    }

    @Test
    void catchingUpIsShownWithoutWaitingForTheTransfer() {
        start("sa", MSSQL.getPassword(), "--app.migration.interval-ms=3600000", "--app.migration.batch-size=1000000");
        awaitState("UP", "UP_TO_DATE");
        app.close();
        database().execute("DELETE FROM EventLogSync; DELETE FROM SyncState; DELETE FROM TextJournalState");

        // Запись посередине журнала вставляется долго, ее транзакция держит блокировки
        database().execute("CREATE TRIGGER Slow ON EventLogSync AFTER INSERT AS "
                + "IF EXISTS (SELECT 1 FROM inserted WHERE row_id = 30) WAITFOR DELAY '00:00:08'");
        start("sa", MSSQL.getPassword(), "--app.migration.interval-ms=3600000", "--app.migration.batch-size=5");
        await().atMost(Duration.ofSeconds(20)).until(() -> base().transfer().equals("LOADING"));
        BaseStats stats = app.getBean(BaseStats.class);
        InfoBase info = app.getBean(InfoBases.class).all().get(0);
        await().atMost(Duration.ofSeconds(6)).untilAsserted(() -> {
            long start = System.nanoTime();
            BaseContext.set(info);
            stats.collect(info);
            BaseContext.clear();
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
            assertThat(base().records()).isBetween(25L, 31L);
        });
        assertThat(base().transfer()).isEqualTo("LOADING");
        assertThat(base().lastSuccessfulCycle()).isNull();
        assertThat(base().lastRecord()).isNotNull();
        awaitState("UP", "UP_TO_DATE");
        assertThat(database().queryForObject("SELECT COUNT(*) FROM EventLogSync", Integer.class)).isEqualTo(ALL);
    }

    @Test
    void restartKeepsWhatIsKnownAndIsNeverDegraded() {
        start("sa", MSSQL.getPassword());
        awaitState("UP", "UP_TO_DATE");
        app.close();
        start("sa", MSSQL.getPassword(), "--app.migration.interval-ms=3600000");
        List<String> seen = new ArrayList<>();
        await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(20)).until(() -> {
            seen.add(base().state());
            return base().records() != null && base().transfer().equals("UP_TO_DATE") && base().state().equals("UP");
        });
        assertThat(seen).doesNotContain("DEGRADED", "DOWN");
        assertThat(base().records()).isEqualTo(ALL);
        assertThat(base().lastRecord()).isEqualTo(database().queryForObject(
                "SELECT CAST(MAX(event_date) AS DATETIME2(0)) FROM EventLogSync", java.time.LocalDateTime.class));
        assertThat(base().dataMb()).isPositive();
        assertThat(base().transactionLogMb()).isPositive();
        assertThat(base().dataUsedMb()).isLessThanOrEqualTo(base().dataMb());
        assertThat(base().journalFormat()).isEqualTo("text");
    }

    @Test
    void unavailableDatabaseIsNamedWithoutSecrets(CapturedOutput output) {
        jdbc.execute("DROP DATABASE " + database);
        start("sa", MSSQL.getPassword());
        await().atMost(Duration.ofSeconds(30)).until(() -> base().state().equals("DOWN") && base().lastError() != null);
        assertThat(base().reason()).isEqualTo("база MS SQL недоступна");
        assertThat(base().records()).isNull();
        assertThat(report().toString()).doesNotContain(MSSQL.getPassword(), "jdbc:", MSSQL.getHost() + ":");
        assertThat(report().disks()).isNotEmpty(); // место для журнала и сервиса известно и без MS SQL
        assertThat(output.getAll()).doesNotContain(MSSQL.getPassword());
    }

    @Test
    void diskOfMssqlIsUnknownWithoutRightsAndOtherDisksAreNotRepeated() {
        String login = "st" + System.nanoTime();
        jdbc.execute("CREATE LOGIN " + login + " WITH PASSWORD = 'Zk7-qwerty-Moon'");
        jdbc.execute("ALTER AUTHORIZATION ON DATABASE::" + database + " TO " + login);
        start(login, "Zk7-qwerty-Moon");
        awaitState("UP", "UP_TO_DATE");
        await().atMost(Duration.ofSeconds(10)).until(() -> base().records() != null);

        assertThat(report().unknownDisks()).singleElement().satisfies(disk -> {
            assertThat(disk.usedFor()).isEqualTo("MS SQL: main");
            assertThat(disk.reason()).contains("VIEW SERVER STATE");
        });
        assertThat(report().disks()).singleElement().satisfies(disk -> {
            assertThat(disk.usedFor()).containsExactly("сервис", "журнал 1С: main");
            assertThat(disk.freeGb()).isPositive().isLessThanOrEqualTo(disk.totalGb());
        });
        assertThat(base().dataMb()).isPositive(); // размеры базы видны ее владельцу
    }

    @Test
    void lowSpaceIsWarnedOnceAndDoesNotChangeTheState(CapturedOutput output) {
        start("sa", MSSQL.getPassword(), "--app.disk.min-free-gb=1000000");
        awaitState("UP", "UP_TO_DATE");
        await().atMost(Duration.ofSeconds(10)).until(() -> report().disks().size() == 2); // этот компьютер и контейнер MS SQL
        assertThat(report().disks()).allMatch(StatusReport.Disk::low);
        assertThat(report().warnings()).hasSize(2).allMatch(text -> text.startsWith("Мало места на диске"));

        BaseStats stats = app.getBean(BaseStats.class);
        InfoBase info = app.getBean(InfoBases.class).all().get(0);
        BaseContext.set(info);
        stats.collect(info);
        stats.collect(info);
        BaseContext.clear();
        assertThat(output.getAll().split("Low disk space on", -1)).hasSize(3); // по одному на диск
        assertThat(base().state()).isEqualTo("UP");
    }

    /** Служба с правом только на чтение журнала: удалить нельзя, но на перенос и состояние это не влияет. */
    @Test
    void oldJournalFilesAreDeletedWhenRightsAllow() throws Exception {
        Files.delete(journal.resolve("20261228000000.lgp"));
        String header = "\uFEFF1CV8LOG(ver 2.0)\r\nid-1\r\n\r\n";
        Files.writeString(journal.resolve("1Cv8.lgf"), header + "{1,u-1,\"U\",1},\r\n{2,\"PC\",1},\r\n{3,\"1CV8C\",1},\r\n{4,\"_$Data$_.New\",1}");
        for (String day : List.of("20250101", "20250201", "20250301")) {
            Files.writeString(journal.resolve(day + "000000.lgp"), header + "{" + day + "100000,N,\r\n{0,0},1,1,1,1,1,I,\"\",0,\r\n{\"U\"},\"\",1,1,0,5,0,\r\n{0}\r\n}");
        }
        assertThat(journal.toFile().setWritable(false)).isTrue();
        try {
            start("sa", MSSQL.getPassword());
            awaitState("UP", "UP_TO_DATE");
            await().atMost(Duration.ofSeconds(10)).until(() -> base().journal() != null);
            assertThat(base().journal().deletionProblem()).isNull(); // по умолчанию выключено
            InfoBase info = app.getBean(InfoBases.class).all().get(0);
            BaseContext.set(info);
            app.getBean(ua.haponov.services.SettingsService.class).setSetting("journal_files_cleanup_enabled", "true");
            BaseContext.clear();
            await().atMost(Duration.ofSeconds(10)).until(() -> base().journal().deletionProblem() != null);
            assertThat(base().journal().deletionProblem()).contains("нет прав на удаление").doesNotContain(journal.toString());
            assertThat(base().state()).isEqualTo("UP");
            assertThat(base().lastError()).isNull();

            assertThat(journal.toFile().setWritable(true)).isTrue();
            await().atMost(Duration.ofSeconds(10)).until(() -> Files.notExists(journal.resolve("20250101000000.lgp")));
            // К последнему файлу перенос переходит через 30 секунд, до этого предыдущий считается текущим
            assertThat(journal.resolve("20250201000000.lgp")).exists();
            await().atMost(Duration.ofSeconds(10)).until(() -> base().journal().deletionProblem() == null);
            await().atMost(Duration.ofSeconds(10)).until(() -> base().journal().lastDeleted() != null);
            assertThat(base().journal().lastDeleted().file()).isEqualTo("20250101000000.lgp");
            assertThat(base().journal().files()).isEqualTo(2);
        } finally {
            journal.toFile().setWritable(true);
        }
    }

    @Test
    void localServerIsRecognizedByAddressAndName() {
        assertThat(BaseStats.isLocal("127.0.0.1", "127.0.0.1", "SRV", "srv")).isTrue();
        assertThat(BaseStats.isLocal("10.0.0.1", "10.0.0.1", "VERYLONGCOMPUTE", "VeryLongComputerName.domain.local")).isTrue();
        assertThat(BaseStats.isLocal("127.0.0.1", "127.0.0.1", "REMOTE", "srv")).isFalse(); // туннель
        assertThat(BaseStats.isLocal("10.0.0.2", "10.0.0.1", "SRV", "srv")).isFalse();
        assertThat(BaseStats.isLocal(null, null, "SRV", "srv")).isFalse();
    }

    @Test
    void diskOfMissingPath() throws Exception {
        DiskSpace here = DiskSpace.of(dir, true);
        assertThat(DiskSpace.of(dir.resolve("a/b/c"), false).key()).isEqualTo(here.key());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> DiskSpace.of(dir.resolve("a/b/c"), true))
                .isInstanceOf(java.nio.file.NoSuchFileException.class);
    }

    private void start(String login, String password, String... args) {
        List<String> all = new ArrayList<>(List.of("--server.port=0", "--app.security.username=admin", "--app.security.password=test-password",
                "--app.config.dir=" + dir.resolve("config"), "--app.sqlite.path=" + journal,
                "--app.mssql.url=" + url() + ";databaseName=" + database, "--app.mssql.username=" + login,
                "--app.mssql.password=" + password));
        all.addAll(List.of(args));
        if (Stream.of(args).noneMatch(arg -> arg.contains("interval-ms"))) {
            all.add("--app.migration.interval-ms=300");
        }
        app = new SpringApplicationBuilder(Main.class).run(all.toArray(String[]::new));
    }

    private StatusReport report() {
        return app.getBean(StatusService.class).report(app.getBean(InfoBases.class).all(), RU);
    }

    private StatusReport.Base base() {
        return report().bases().get(0);
    }

    private void awaitState(String state, String transfer) {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            assertThat(base().state()).isEqualTo(state);
            assertThat(base().transfer()).isEqualTo(transfer);
        });
    }

    private JdbcTemplate database() {
        return new JdbcTemplate(new DriverManagerDataSource(url() + ";databaseName=" + database, "sa", MSSQL.getPassword()));
    }
}
