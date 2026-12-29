package ua.haponov.services;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.actuate.health.Status;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import ua.haponov.MssqlTestBase;
import ua.haponov.bases.BaseContext;
import ua.haponov.bases.BasesHealth;
import ua.haponov.bases.InfoBase;
import ua.haponov.bases.SchemaInitializer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Что удаляется из журнала 1С и, главное, что не удаляется. */
@ExtendWith(OutputCaptureExtension.class)
class JournalFilesCleanupTest extends MssqlTestBase {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final String CODES = """
            {1,u-old,"Старый",1},
            {2,"PC-1",1},
            {3,"Designer",1},
            {4,"_$Session$_.Start",1},
            {4,"_$Data$_.New",2},
            {5,m-1,"Справочник.Товары",1}""";
    private static final String REDUCED = """
            ,
            {1,u-new,"Новый",1},
            {3,"1CV8C",1},
            {4,"_$InfoBase$_.EventLogReduce",1},
            {4,"_$Data$_.Update",2}""";
    private static final String REDUCED_AGAIN = """
            ,
            {4,"_$InfoBase$_.EventLogReduce",1},
            {4,"_$Data$_.Delete",2}""";

    @TempDir
    private Path root;
    private Path dir;
    private String id = "id-1";
    private InfoBase base;
    private TransferStatus transfer;
    private LogMigrationService migration;
    private JournalFilesCleanup cleanup;
    private JournalChangeService changes;
    private final BasesHealth health = mock(BasesHealth.class);

    @BeforeEach
    void setUp() throws IOException {
        dir = Files.createDirectory(root.resolve("1Cv8Log"));
        base = new InfoBase("a", "A", dir.toString(), "url");
        BaseContext.set(base);
        when(health.status(any())).thenReturn(Status.UP);
        codes(CODES);
        restart();
        setting("journal_files_cleanup_enabled", "true");
        setting("journal_files_days", "30");
    }

    @AfterEach
    void clear() {
        BaseContext.clear();
        dir.toFile().setWritable(true);
    }

    // --- удаляется

    @Test
    void oldTransferredFilesAreDeletedWithTheirIndexes(CapturedOutput output) throws IOException {
        threeFiles();
        Files.writeString(dir.resolve(index(100)), "x");
        Files.writeString(dir.resolve(index(10)), "x");
        cycle(3);

        assertThat(names()).containsExactly("1Cv8.lgf", file(10), index(10), file(1));
        assertThat(comments()).containsExactly("d100", "d60", "d10", "d1");
        assertThat(output).contains("Deleted the journal file").contains(file(100)).contains("older than 30 days");
        cleanup.inspect(base);
        JournalFilesCleanup.Journal journal = cleanup.journal("a");
        assertThat(journal.files()).isEqualTo(2);
        assertThat(journal.notTransferred()).isZero();
        assertThat(journal.lastDeleted().file()).isEqualTo(file(60));
        assertThat(journal.lastDeleted().lastDate()).isEqualTo(date(60).atTime(10, 0));
        assertThat(cleanup.problem("a")).isNull();

        // Перенос продолжается, и после перезапуска тоже
        restart();
        append(1, record(1, "11", "new"));
        cycle(2);
        assertThat(comments()).containsExactly("d100", "d60", "d10", "d1", "new");
        assertThat(jdbc.queryForObject("SELECT generation FROM SyncState", Integer.class)).isZero();
    }

    /** Просмотр файла задерживает перенос, поэтому за цикл просматривается только один. */
    @Test
    void oneFileIsScannedPerCycle() throws IOException {
        threeFiles();
        cycle(1);
        assertThat(names()).contains(file(60)).doesNotContain(file(100));
    }

    @Test
    void filesReadByTheEarlierVersionAreRecognized() throws IOException {
        append(100, record(100, "10", "before start"));
        append(60, record(60, "10", "d60"));
        append(50, record(50, "10", "d50"));
        append(1, record(1, "10", "d1"));
        migration.runMigration(dir.toString(), date(60));
        jdbc.update("DELETE FROM JournalFiles");
        jdbc.update("UPDATE TextJournalState SET files_known = NULL");
        restart();
        cycle(3);
        assertThat(names()).containsExactly("1Cv8.lgf", file(100), file(1));
    }

    // --- не удаляется: каждый раз не выполнено одно условие

    @Test
    void nothingIsDeletedByDefault() throws IOException {
        jdbc.update("DELETE FROM Settings");
        setting("cleanup_sqlite_enabled", "true"); // настройка для .lgd на файлы .lgp не действует
        threeFiles();
        untouched();
    }

    @ParameterizedTest
    @ValueSource(strings = {"6", "0", "-5", "abc", ""})
    void nothingIsDeletedWithWrongDays(String days) throws IOException {
        setting("journal_files_days", days);
        threeFiles();
        untouched();
        assertThat(cleanup.problem("a").code()).isEqualTo("failed");
    }

    @ParameterizedTest
    @ValueSource(strings = {"DOWN", "DEGRADED", "UNKNOWN"})
    void nothingIsDeletedWhenTheBaseIsNotUp(String status) throws IOException {
        when(health.status(any())).thenReturn(new Status(status));
        threeFiles();
        untouched();
    }

    @Test
    void nothingIsDeletedWhileTheTransferIsNotUpToDate() throws IOException {
        threeFiles();
        migration.runMigration(dir.toString());
        transfer.loading();
        cleanup.clean(base);
        transfer.failed(dir.toString(), new IOException());
        cleanup.clean(base);
        assertThat(names()).contains(file(100), file(60));
        restart(); // первый цикл еще не закончен
        cleanup.clean(base);
        assertThat(names()).contains(file(100), file(60));
    }

    @Test
    void currentAndLastFilesStay() throws IOException {
        append(100, record(100, "10", "a"));
        append(60, record(60, "10", "b"));
        cycle(1);
        assertThat(names()).containsExactly("1Cv8.lgf", file(60)); // на нем стоит позиция
        cycle(3);
        assertThat(names()).containsExactly("1Cv8.lgf", file(60));

        // Позиция дальше, чем последний файл в папке
        append(50, record(50, "10", "c"));
        migration.runMigration(dir.toString());
        Files.delete(dir.resolve(file(50)));
        cleanup.clean(base);
        assertThat(names()).containsExactly("1Cv8.lgf", file(60));
    }

    @Test
    void positionIsTakenFromTheDatabase() throws IOException {
        threeFiles();
        migration.runMigration(dir.toString());
        jdbc.update("UPDATE TextJournalState SET file_name = ?", file(100));
        cleanup.clean(base);
        assertThat(names()).contains(file(100), file(60));
        jdbc.update("DELETE FROM TextJournalState");
        cleanup.clean(base);
        assertThat(names()).contains(file(100), file(60));
    }

    @Test
    void fileWithARecentRecordStays() throws IOException {
        append(100, record(100, "10", "old"), record(5, "10", "recent"), record(99, "10", "old"));
        append(1, record(1, "10", "d1"));
        untouched();
    }

    @Test
    void filesBeforeTheStartDateStayAndAreShown() throws IOException {
        threeFiles();
        migration.runMigration(dir.toString(), date(80));
        for (int i = 0; i < 3; i++) {
            cleanup.clean(base);
        }
        assertThat(names()).contains(file(100)).doesNotContain(file(60));
        cleanup.inspect(base);
        assertThat(cleanup.journal("a").notTransferred()).isEqualTo(1);
        assertThat(cleanup.journal("a").notTransferredSize()).isEqualTo(Files.size(dir.resolve(file(100))));
    }

    @Test
    void fileReadNotFromTheBeginningStays() throws IOException {
        append(100, record(100, "10", "skipped"), record(98, "10", "read"));
        append(1, record(1, "10", "d1"));
        migration.runMigration(dir.toString(), date(99));
        cleanup.clean(base);
        assertThat(comments()).containsExactly("read", "d1");
        assertThat(names()).contains(file(100));
    }

    @Test
    void changedFileStays() throws IOException {
        threeFiles();
        migration.runMigration(dir.toString());
        append(100, record(100, "11", "appended after the transfer"));
        cleanup.clean(base);
        assertThat(names()).contains(file(100)).doesNotContain(file(60));
        assertThat(cleanup.kept("a")).containsExactly(new JournalFilesCleanup.Kept(file(100), "changed"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void damagedFileStays(boolean atTheEnd) throws IOException {
        String damaged = record(100, "11", "x").replace("\"x\"", "\"x");
        append(100, atTheEnd ? new String[]{record(100, "10", "a"), damaged} : new String[]{record(100, "10", "a"), damaged, record(100, "12", "b")});
        append(1, record(1, "10", "d1"));
        untouched();
    }

    @Test
    void emptyFilesAndFilesOfAnotherJournalStay() throws IOException {
        Files.writeString(dir.resolve(file(100)), "");
        Files.writeString(dir.resolve(file(90)), header());
        id = "id-2";
        append(80, record(80, "10", "other"));
        id = "id-1";
        append(1, record(1, "10", "d1"));
        untouched();
    }

    @Test
    void onlyExactNamesAreDeletedAndLinksAreNotFollowed() throws IOException {
        threeFiles();
        migration.runMigration(dir.toString());
        Path outside = Files.move(dir.resolve(file(100)), root.resolve("outside.lgp"));
        Files.createSymbolicLink(dir.resolve(file(100)), outside);
        Path outsideIndex = Files.writeString(root.resolve("outside.lgx"), "x");
        Files.createSymbolicLink(dir.resolve(index(60)), outsideIndex);
        for (String name : List.of("20200101000000.lgp.bak", "copy20200101000000.lgp", "2020.lgp", "20209901000000.lgp", "20200101000000.lgx")) {
            Files.writeString(dir.resolve(name), "x");
        }
        cleanup.clean(base);
        cleanup.clean(base);
        assertThat(names()).contains(file(100), index(60), "20200101000000.lgp.bak", "copy20200101000000.lgp", "2020.lgp",
                "20209901000000.lgp", "20200101000000.lgx", "1Cv8.lgf").doesNotContain(file(60));
        assertThat(outside).exists();
        assertThat(outsideIndex).exists();
    }

    @Test
    void confirmedNewJournalStartsWithoutKnownFiles() throws IOException {
        threeFiles();
        migration.runMigration(dir.toString());
        Path copy = Files.createDirectory(root.resolve("copy"));
        for (String name : names()) {
            Files.copy(dir.resolve(name), copy.resolve(name));
        }
        Files.delete(copy.resolve(file(1))); // последняя запись не видна, поэтому нужно подтверждение
        dir = copy;
        base = new InfoBase("a", "A", copy.toString(), "url");
        cycle(1);
        assertThat(names()).contains(file(100), file(60));
        assertThat(changes.confirm(changes.current().currentPath())).isTrue();
        cycle(3);
        assertThat(names()).contains(file(100), file(60));
    }

    @Test
    void settingSwitchedOffIsRespectedAtOnce() throws IOException {
        threeFiles();
        cycle(1);
        setting("journal_files_cleanup_enabled", "false");
        cycle(2);
        assertThat(names()).contains(file(60)).doesNotContain(file(100));
    }

    // --- сокращения

    /** Записи о сокращениях остаются, поэтому и после перезапуска, и при загрузке в новую базу коды читаются верно. */
    @Test
    void fileWithAReductionStaysAndNamesAreCorrectAfterwards(CapturedOutput output) throws IOException {
        append(100, record(100, "10", "new 1"));
        append(90, record(90, "10", "new 2"));
        migration.runMigration(dir.toString());
        codes(CODES + REDUCED);
        append(90, reduction(90, "11"), record(90, "12", "update 1"));
        append(80, record(80, "10", "update 2"));
        append(1, record(1, "10", "update 3"));
        cycle(4);
        assertThat(names()).containsExactly("1Cv8.lgf", file(90), file(1));
        assertThat(cleanup.kept("a")).containsExactly(new JournalFilesCleanup.Kept(file(90), "reduction"));

        restart();
        append(1, record(1, "11", "update 4"));
        codes(CODES + REDUCED + REDUCED_AGAIN);
        append(1, reduction(1, "12"), record(1, "13", "delete 1"));
        cycle(2);
        restart();
        jdbc.update("UPDATE TextJournalState SET code_generation = NULL"); // поиск границ по всему журналу
        append(1, record(1, "14", "delete 2"));
        cycle(2);
        assertThat(events()).containsExactly("new 1|New", "new 2|New", "reduced|EventLogReduce", "update 1|Update", "update 2|Update",
                "update 3|Update", "update 4|Update", "reduced|EventLogReduce", "delete 1|Delete", "delete 2|Delete");

        cleanDatabase();
        restart();
        migration.runMigration(dir.toString());
        assertThat(events()).containsExactly("new 2|New", "reduced|EventLogReduce", "update 1|Update",
                "update 3|Update", "update 4|Update", "reduced|EventLogReduce", "delete 1|Delete", "delete 2|Delete");
        assertThat(output).doesNotContain("place of some restarts is unknown");
    }

    /** 1С сократила журнал сама: удалила часть файлов до нас, а один - между просмотром и удалением. */
    @Test
    void journalReducedBy1CAtTheSameTime() throws IOException {
        append(120, record(120, "10", "d120"));
        threeFiles();
        migration.runMigration(dir.toString());
        Files.delete(dir.resolve(file(120)));
        when(health.status(any())).thenReturn(Status.UP).thenAnswer(call -> {
            Files.deleteIfExists(dir.resolve(file(100)));
            return Status.UP;
        });
        cleanup.clean(base);
        assertThat(cleanup.problem("a")).isNull();
        cleanup.clean(base);
        cycle(1);
        assertThat(names()).containsExactly("1Cv8.lgf", file(10), file(1));
        assertThat(comments()).hasSize(5);
        cleanup.inspect(base);
        assertThat(cleanup.journal("a").lastDeleted().file()).isEqualTo(file(60)); // чужое удаление себе не приписываем
    }

    @Test
    void fileChangedBetweenScanAndDeletionStays() throws IOException {
        threeFiles();
        migration.runMigration(dir.toString());
        when(health.status(any())).thenReturn(Status.UP).thenAnswer(call -> {
            append(100, record(100, "12", "late"));
            return Status.UP;
        });
        cleanup.clean(base);
        assertThat(names()).contains(file(100));
        assertThat(jdbc.queryForObject("SELECT COUNT(delete_started) FROM JournalFiles", Integer.class)).isZero();
    }

    // --- сбои

    @Test
    void lackOfRightsIsReportedOnceAndDoesNotAffectTheTransfer(CapturedOutput output) throws IOException {
        threeFiles();
        assertThat(dir.toFile().setWritable(false)).isTrue();
        cycle(4);
        assertThat(names()).contains(file(100), file(60));
        assertThat(cleanup.problem("a").code()).isEqualTo("no-access");
        assertThat(output.getAll().split("Cannot delete old files", -1)).hasSize(2);
        assertThat(transfer.of("a").phase()).isEqualTo(TransferStatus.Phase.UP_TO_DATE);
        assertThat(transfer.of("a").failure()).isNull();

        assertThat(dir.toFile().setWritable(true)).isTrue();
        cycle(2);
        assertThat(names()).doesNotContain(file(100), file(60));
        assertThat(cleanup.problem("a")).isNull();
    }

    /** Сбой после удаления .lgp: до записи об этом и до удаления .lgx. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void interruptedDeletionIsFinished(boolean recorded) throws IOException {
        threeFiles();
        Files.writeString(dir.resolve(index(100)), "x");
        migration.runMigration(dir.toString());
        jdbc.update("UPDATE JournalFiles SET delete_started = SYSDATETIME(), deleted_at = ?, index_left = ? WHERE file_name = ?",
                recorded ? LocalDateTime.now() : null, recorded, file(100));
        Files.delete(dir.resolve(file(100)));
        restart();
        cycle(1);
        assertThat(names()).doesNotContain(index(100), file(100));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM JournalFiles WHERE deleted_at IS NOT NULL AND index_left = 0", Integer.class))
                .isPositive();
    }

    @Test
    void deletionThatDidNotHappenIsRepeated() throws IOException {
        threeFiles();
        migration.runMigration(dir.toString());
        jdbc.update("UPDATE JournalFiles SET delete_started = SYSDATETIME() WHERE file_name = ?", file(100));
        restart();
        cycle(2);
        assertThat(names()).doesNotContain(file(100));
    }

    @Test
    void indexOfAFileThatAppearedAgainStays() throws IOException {
        threeFiles();
        migration.runMigration(dir.toString());
        jdbc.update("UPDATE JournalFiles SET deleted_at = SYSDATETIME(), index_left = 1 WHERE file_name = ?", file(100));
        Files.writeString(dir.resolve(index(100)), "x");
        cleanup.clean(base);
        cleanup.clean(base);
        assertThat(names()).contains(file(100), index(100)); // восстановлен из копии: снова не удаляем
    }

    // --- две базы

    @Test
    void eachBaseHasItsOwnSettings() throws Exception {
        threeFiles();
        cycle(3);
        assertThat(names()).doesNotContain(file(100), file(60));

        JdbcTemplate first = jdbc;
        first.execute("IF DB_ID('FilesB') IS NULL CREATE DATABASE FilesB");
        try {
            jdbc = new JdbcTemplate(new DriverManagerDataSource(url() + ";databaseName=FilesB", MSSQL.getUsername(), MSSQL.getPassword()));
            try (Connection conn = jdbc.getDataSource().getConnection()) {
                SchemaInitializer.run(conn);
            }
            dir = Files.createDirectory(root.resolve("b"));
            base = new InfoBase("b", "B", dir.toString(), "url");
            BaseContext.set(base);
            codes(CODES);
            restart();
            threeFiles();
            cycle(3);
            assertThat(names()).contains(file(100), file(60));
            setting("journal_files_cleanup_enabled", "true");
            setting("journal_files_days", "80");
            cycle(3);
            assertThat(names()).contains(file(60)).doesNotContain(file(100));
        } finally {
            jdbc = first;
        }
    }

    // --- вспомогательное

    private void restart() {
        SettingsService settings = new SettingsService(jdbc);
        transfer = new TransferStatus();
        changes = new JournalChangeService(jdbc);
        migration = new LogMigrationService(100, jdbc.getDataSource(), settings, new DictionaryService(jdbc), changes, transfer);
        migration.settleTime = Duration.ZERO;
        cleanup = new JournalFilesCleanup(jdbc.getDataSource(), settings, health, transfer);
    }

    private void cycle(int times) {
        for (int i = 0; i < times; i++) {
            migration.runMigration(dir.toString());
            cleanup.clean(base);
        }
    }

    private void threeFiles() throws IOException {
        for (int day : new int[]{100, 60, 10, 1}) {
            append(day, record(day, "10", "d" + day));
        }
    }

    private void untouched() throws IOException {
        List<String> before = names();
        cycle(3);
        assertThat(names()).isEqualTo(before);
    }

    private List<String> names() throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.map(path -> path.getFileName().toString()).sorted(java.util.Comparator
                    .comparing((String name) -> !name.endsWith("lgf")).thenComparing(name -> name)).toList();
        }
    }

    private static LocalDate date(int daysAgo) {
        return LocalDate.now().minusDays(daysAgo);
    }

    private static String file(int daysAgo) {
        return date(daysAgo).atStartOfDay().format(TIME) + ".lgp";
    }

    private static String index(int daysAgo) {
        return file(daysAgo).replace(".lgp", ".lgx");
    }

    private void codes(String records) throws IOException {
        Files.writeString(dir.resolve("1Cv8.lgf"), header() + records.replace("\n", "\r\n"));
    }

    private String header() {
        return "\uFEFF1CV8LOG(ver 2.0)\r\n" + id + "\r\n\r\n";
    }

    private void append(int daysAgo, String... records) throws IOException {
        Path path = dir.resolve(file(daysAgo));
        String text = (Files.exists(path) ? ",\r\n" : header()) + String.join(",\r\n", records);
        Files.write(path, text.getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private static String record(int daysAgo, String hour, String comment) {
        return event(2, daysAgo, hour, comment, "{\"U\"}");
    }

    private static String reduction(int daysAgo, String hour) {
        return event(1, daysAgo, hour, "reduced", "{\"P\",\r\n{\r\n{\"D\",20260201000000}\r\n}\r\n}");
    }

    private static String event(int code, int daysAgo, String hour, String comment, String data) {
        return "{" + date(daysAgo).format(DateTimeFormatter.BASIC_ISO_DATE) + hour + "0000,N,\r\n{0,0},1,1,1,1," + code + ",I,\""
                + comment + "\",1,\r\n" + data + ",\"\",1,1,0,5,0,\r\n{0}\r\n}";
    }

    private static List<String> comments() {
        return jdbc.queryForList("SELECT comment FROM EventLogSync ORDER BY row_id", String.class);
    }

    private static List<String> events() {
        return jdbc.queryForList("SELECT CONCAT(l.comment, '|', REVERSE(LEFT(REVERSE(e.event_code), CHARINDEX('.', REVERSE(e.event_code)) - 1))) "
                + "FROM EventLogSync l JOIN EventNames e ON e.event_id = l.event_id ORDER BY l.row_id", String.class);
    }
}
