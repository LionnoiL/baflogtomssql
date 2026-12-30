package ua.haponov.services;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.sql.SQLException;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import ua.haponov.MssqlTestBase;
import ua.haponov.bases.WindowsLogin;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
class LogMigrationServiceTest extends MssqlTestBase {

    /** 2026-01-01 00:00:00 UTC в единицах журнала. */
    private static final long BASE = (62135596800L + 1767225600L) * 10_000;
    private static final int BATCH = 3;

    @TempDir
    private Path dir;
    private Path file;
    private JdbcTemplate journal;
    private Runnable migration;
    private JournalChangeService journalChanges;
    private final SourceCleanupStatus deletions = new SourceCleanupStatus();

    @BeforeEach
    void setUp() {
        file = dir.resolve("1Cv8.lgd");
        createJournal();
        journalChanges = new JournalChangeService(jdbc);
        migration = service(file);
    }

    // --- пункт 3: длинные и неполные записи

    @Test
    void longRecordIsStoredWholeAndDoesNotStopTheNextOnes() {
        String longText = "Ж".repeat(50_000);
        event(1, 1);
        journal.update("UPDATE EventLog SET comment = ?, dataPresentation = ?, data = ? WHERE rowID = 1",
                longText, longText, longText);
        event(2, 2);
        journal.update("UPDATE EventLog SET data = NULL WHERE rowID = 2");
        event(3, 3);
        journal.update("UPDATE EventLog SET data = '12:' WHERE rowID = 3");
        event(4, 4);

        migration.run();

        assertThat(rowIds()).containsExactly(1L, 2L, 3L, 4L);
        assertThat(jdbc.queryForMap("SELECT comment, data_info, data FROM EventLogSync WHERE row_id = 1"))
                .containsEntry("comment", longText).containsEntry("data_info", longText).containsEntry("data", longText);
    }

    // --- пункт 4: точка продолжения

    @Test
    void continuesFromCheckpointAfterCleanupRemovedEverything() {
        events(1, 4, 0);
        migration.run();
        jdbc.update("DELETE FROM EventLogSync");
        event(5, 5);

        migration.run();

        assertThat(rowIds()).containsExactly(5L);
    }

    @Test
    void existingDatabaseContinuesFromMaxRowId() {
        events(1, 4, 0);
        migration.run();
        // Так выглядит база прежней версии: точки продолжения нет, доли секунды отброшены
        jdbc.update("DELETE FROM SyncState");
        jdbc.update("UPDATE EventLogSync SET event_date = DATEADD(MILLISECOND, -DATEPART(MILLISECOND, event_date), event_date)");
        event(5, 5);

        migration.run();

        assertThat(rowIds()).containsExactly(1L, 2L, 3L, 4L, 5L);
        assertThat(offset()).isZero();
    }

    @Test
    void existingDatabaseWithAlreadyRestartedNumbering() {
        events(1, 4, 0);
        migration.run();
        jdbc.update("DELETE FROM SyncState");
        recreateJournal();
        events(1, 6, 1000);

        migration.run();

        assertThat(rowIds()).hasSize(10).doesNotHaveDuplicates();
    }

    @Test
    void deletingAllSourceRowsIsNotAReset() {
        events(1, 4, 0);
        migration.run();
        journal.update("DELETE FROM EventLog");
        migration.run();
        journal.update("INSERT INTO EventLog (date, severity) VALUES (?, 1)", BASE + 100_000);

        migration.run();

        assertThat(rowIds()).containsExactly(1L, 2L, 3L, 4L, 5L);
        assertThat(offset()).isZero();
    }

    @Test
    void restartedNumberingLosesNothingAndKeepsOldRowsIntact() {
        events(1, 4, 0);
        migration.run();
        recreateJournal();
        // В новом файле те же коды означают других пользователей
        journal.update("UPDATE UserCodes SET name = 'Петров', uuid = 'u-petrov' WHERE code = 1");
        journal.update("INSERT INTO UserCodes VALUES (2, 'Иванов', 'u-ivanov')");
        events(1, 2, 1000);
        journal.update("UPDATE EventLog SET userCode = 2 WHERE rowID = 2");

        migration.run();
        migration.run();

        assertThat(jdbc.queryForList("SELECT user_name FROM ViewEventLog ORDER BY row_id", String.class))
                .containsExactly("Иванов", "Иванов", "Иванов", "Иванов", "Петров", "Иванов");
        assertThat(rowIds()).containsExactly(1L, 2L, 3L, 4L, 5L, 6L);
        assertThat(count("Users")).isEqualTo(2);
    }

    @Test
    void restartIsDetectedEvenIfNewJournalOutgrewCheckpoint() {
        events(1, 4, 0);
        migration.run();
        recreateJournal();
        events(1, 9, 1000);

        migration.run();

        assertThat(rowIds()).hasSize(13).doesNotHaveDuplicates();
    }

    @Test
    void restartIsDetectedWhenCheckpointRowIsMissing() {
        events(1, 4, 0);
        migration.run();
        recreateJournal();
        events(1, 9, 1000);
        journal.update("DELETE FROM EventLog WHERE rowID = 4");

        migration.run();

        assertThat(rowIds()).hasSize(12);
    }

    @Test
    void restoredBackupIsNotLoadedTwice() throws Exception {
        events(1, 3, 0);
        Path backup = dir.resolve("backup.lgd");
        Files.copy(file, backup);
        events(4, 6, 0);
        migration.run();
        Files.copy(backup, file, StandardCopyOption.REPLACE_EXISTING);
        events(4, 5, 1000);

        migration.run();

        // Последняя строка копии новая, поэтому совпадающее начало загружается повторно, но ничего не теряется
        assertThat(rowIds()).doesNotHaveDuplicates().hasSize(6 + 5);

        cleanDatabase();
        Files.copy(backup, file, StandardCopyOption.REPLACE_EXISTING);
        events(4, 6, 0);
        migration.run();
        Files.copy(backup, file, StandardCopyOption.REPLACE_EXISTING);
        migration.run();
        events(4, 5, 1000);
        migration.run();

        // Сброс замечен до появления новых строк - повторов нет
        assertThat(rowIds()).doesNotHaveDuplicates().hasSize(6 + 2);
    }

    @Test
    void checkpointIsRolledBackTogetherWithTheBatch() {
        events(1, 3, 0);
        migration.run();
        events(4, 6, 0);
        journal.update("UPDATE EventLog SET severity = 99 WHERE rowID = 6"); // нарушает внешний ключ

        migration.run();
        assertThat(rowIds()).containsExactly(1L, 2L, 3L);
        assertThat(checkpoint()).isEqualTo(3);

        journal.update("UPDATE EventLog SET severity = 1 WHERE rowID = 6");
        migration.run();
        assertThat(rowIds()).containsExactly(1L, 2L, 3L, 4L, 5L, 6L);
        assertThat(checkpoint()).isEqualTo(6);
    }

    // --- смена пути к журналу

    @Test
    void movedJournalContinuesWithoutConfirmation() throws Exception {
        events(1, 4, 0);
        migration.run();
        jdbc.update("DELETE FROM EventLogSync WHERE row_id = 4"); // копию последней строки могла удалить очистка
        moveJournal("moved.lgd");
        event(5, 5);

        service(file).run();

        assertThat(rowIds()).containsExactly(1L, 2L, 3L, 5L);
        assertThat(journalChanges.current()).isNull();
        assertThat(sourcePath()).isEqualTo(file.toString());
        assertThat(offset()).isZero();
    }

    @Test
    void anotherJournalIsNeitherTransferredNorClearedUntilConfirmed() throws Exception {
        setting("cleanup_sqlite_enabled", "true");
        events(1, 4, 0);
        migration.run();
        Path own = file;
        file = dir.resolve("other.lgd"); // журнал другой базы, номера те же
        createJournal();
        events(1, 9, 1000);
        jdbc.update("INSERT INTO PendingSourceDelete (first_id, last_id) VALUES (1, 4)");

        service(file).run();
        service(file).run();

        assertThat(rowIds()).hasSize(4);
        assertThat(journalIds()).hasSize(9);
        assertThat(sourcePath()).isEqualTo(own.toString());
        assertThat(journalChanges.current()).isEqualTo(new JournalChange(own.toString(), file.toString(), null));

        // путь вернули - все работает без подтверждения
        migration.run();
        assertThat(journalChanges.current()).isNull();

        service(file).run();
        assertThat(journalChanges.confirm("/some/other/path")).isFalse();
        service(file).run();
        assertThat(rowIds()).hasSize(4);

        assertThat(journalChanges.confirm(file.toString())).isTrue();
        service(file).run();
        assertThat(rowIds()).hasSize(13).doesNotHaveDuplicates();
        assertThat(journalIds()).isEmpty();
    }

    @Test
    void movedJournalWithoutCheckpointRowNeedsConfirmation() throws Exception {
        events(1, 4, 0);
        migration.run();
        journal.update("DELETE FROM EventLog");
        moveJournal("moved.lgd");
        journal.update("INSERT INTO EventLog (date, severity) VALUES (?, 1)", BASE + 100_000);

        service(file).run();
        assertThat(rowIds()).hasSize(4);

        journalChanges.confirm(file.toString());
        service(file).run();
        assertThat(rowIds()).containsExactly(1L, 2L, 3L, 4L, 5L);
    }

    @Test
    void previousVersionRemembersCurrentPath() {
        events(1, 4, 0);
        migration.run();
        jdbc.update("UPDATE SyncState SET source_path = NULL");
        event(5, 5);
        migration.run();
        assertThat(rowIds()).hasSize(5);
        assertThat(sourcePath()).isEqualTo(file.toString());
    }

    @Test
    void pathMayChangeBeforeAnythingIsTransferred() {
        migration.run();
        file = dir.resolve("other.lgd");
        createJournal();
        events(1, 2, 0);
        service(file).run();
        assertThat(rowIds()).hasSize(2);
    }

    // --- пункт 5: файл журнала

    @Test
    void journalFileIsNotChangedWhenSqliteCleanupIsDisabled() throws Exception {
        events(1, 7, 0);
        assertThat(journal.queryForObject("PRAGMA auto_vacuum", Integer.class)).isZero();
        byte[] before = Files.readAllBytes(file);

        migration.run();

        assertThat(rowIds()).hasSize(7);
        assertThat(Files.readAllBytes(file)).isEqualTo(before);
        try (var files = Files.list(dir)) {
            assertThat(files).containsExactly(file);
        }
    }

    @Test
    void missingJournalIsNotCreated() {
        Path missing = dir.resolve("missing.lgd");
        service(missing).run();
        assertThat(missing).doesNotExist();
    }

    @Test
    void transferredRowsAreDeletedFromJournalWhenEnabled() {
        setting("cleanup_sqlite_enabled", "true");
        events(1, 7, 0);

        migration.run();

        assertThat(rowIds()).hasSize(7);
        assertThat(journal.queryForObject("SELECT COUNT(*) FROM EventLog", Integer.class)).isZero();
        event(8, 8);
        migration.run();
        assertThat(rowIds()).hasSize(8);
        assertThat(offset()).isZero();
    }

    @Test
    void failedDeletionIsRetriedAndDoesNotStopMigration() throws Exception {
        events(1, 2, 0);
        migration.run(); // до включения настройки: эти строки остаются в журнале
        setting("cleanup_sqlite_enabled", "true");
        events(3, 9, 0);

        // 1С читает журнал: записывать в файл нельзя
        try (Connection reader = DriverManager.getConnection("jdbc:sqlite:" + file);
             Statement stmt = reader.createStatement();
             ResultSet open = stmt.executeQuery("SELECT rowID FROM EventLog")) {
            open.next();
            migration.run();
        }
        assertThat(rowIds()).hasSize(9);
        assertThat(journalIds()).hasSize(9);
        assertThat(deletions.of("").code()).isEqualTo("busy");
        assertThat(deletions.of("").pending()).isEqualTo(3);

        migration.run(); // новых строк нет, но остаток удаляется
        assertThat(journalIds()).containsExactly(1L, 2L);
        assertThat(count("PendingSourceDelete")).isZero();
    }

    /** 1 - нет прав на файл, 2 - на папку, 3 - на то и другое. */
    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3})
    void lostRightsAreReportedAndForgottenAfterDeletion(int denied, CapturedOutput output) {
        setting("cleanup_sqlite_enabled", "true");
        events(1, 2, 0);
        migration.run();
        assertThat(deletions.of("")).isNull();
        events(3, 9, 0);
        try {
            assertThat((denied & 1) == 0 || file.toFile().setWritable(false)).isTrue();
            assertThat((denied & 2) == 0 || dir.toFile().setWritable(false)).isTrue();
            migration.run();
            migration.run();
            assertThat(rowIds()).hasSize(9);
            assertThat(deletions.of("").code()).isEqualTo("no-access");
            assertThat(deletions.of("").pending()).isEqualTo(count("PendingSourceDelete")).isEqualTo(3);
        } finally {
            dir.toFile().setWritable(true);
            file.toFile().setWritable(true);
        }
        assertThat(output.getAll().split("Failed to clear", -1)).hasSize(2);
        migration.run();
        assertThat(journalIds()).isEmpty();
        assertThat(deletions.of("")).isNull();
        assertThat(output).contains("works again");
    }

    @Test
    void warningsAreRareButEveryNewReasonIsLogged(CapturedOutput output) {
        SQLException busy = new SQLException("x", null, 5);
        SQLException denied = new SQLException("x", null, 8);
        java.util.function.IntSupplier warnings = () -> output.getAll().split("Failed to clear", -1).length - 1;
        deletions.failed(busy, 1);
        deletions.failed(busy, 2);
        assertThat(warnings.getAsInt()).isEqualTo(1);
        assertThat(deletions.of("").pending()).isEqualTo(2);
        deletions.failed(denied, 2);
        deletions.failed(busy, 2);
        deletions.failed(busy, 2);
        assertThat(warnings.getAsInt()).isEqualTo(3);
        deletions.succeeded();
        deletions.failed(busy, 1); // 1С занимает файл снова и снова
        deletions.succeeded();
        assertThat(warnings.getAsInt()).isEqualTo(3);
        assertThat(output.getAll().split("works again", -1)).hasSize(2);
        deletions.failed(denied, 1); // а права пропали во второй раз
        assertThat(warnings.getAsInt()).isEqualTo(4);
        deletions.warningInterval = java.time.Duration.ZERO;
        deletions.failed(denied, 1);
        assertThat(warnings.getAsInt()).isEqualTo(5);
        assertThat(deletions.of("").code()).isEqualTo("no-access");
        deletions.failed(new SQLException("x", null, 13), 1);
        assertThat(deletions.of("").code()).isEqualTo("other");
    }

    @Test
    void deletedSpaceIsReusedWithoutRebuildingTheFile() throws Exception {
        setting("cleanup_sqlite_enabled", "true");
        largeEvents(1, 300);
        long size = Files.size(file);
        migration.run();
        assertThat(journalIds()).isEmpty();
        assertThat(journal.queryForObject("PRAGMA auto_vacuum", Integer.class)).isZero();
        assertThat(Files.size(file)).isEqualTo(size);
        assertThat(journal.queryForObject("PRAGMA freelist_count", Integer.class)).isGreaterThan(200);

        largeEvents(301, 590);
        assertThat(Files.size(file)).isEqualTo(size);
        migration.run();
        assertThat(rowIds()).hasSize(590);
        assertThat(journalIds()).isEmpty();
        assertThat(journal.queryForList("PRAGMA integrity_check", String.class)).containsExactly("ok");
    }

    /** Такие файлы оставила версия 1.1.0. */
    @Test
    void fileInIncrementalModeStillShrinks() throws Exception {
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + file); Statement stmt = conn.createStatement()) {
            stmt.execute("PRAGMA auto_vacuum = INCREMENTAL");
            stmt.execute("VACUUM");
        }
        setting("cleanup_sqlite_enabled", "true");
        largeEvents(1, 300);
        long size = Files.size(file);
        migration.run();
        assertThat(journalIds()).isEmpty();
        assertThat(journal.queryForObject("PRAGMA auto_vacuum", Integer.class)).isEqualTo(2);
        assertThat(Files.size(file)).isLessThan(size); // драйвер возвращает системе по странице за удаление
    }

    /** Копия файлов посреди удаления - то же, что остается на диске после сбоя службы. */
    @Test
    void interruptedDeletionLosesNothing() throws Exception {
        largeEvents(1, 300);
        Path copy = Files.createDirectory(dir.resolve("crash")).resolve("1Cv8.lgd");
        Path hot = copy.resolveSibling("1Cv8.lgd-journal");
        byte[] before = Files.readAllBytes(file);
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + file); Statement stmt = conn.createStatement()) {
            stmt.execute("PRAGMA cache_size = 5"); // измененные страницы попадают в файл до конца транзакции
            conn.setAutoCommit(false);
            stmt.executeUpdate("DELETE FROM EventLog WHERE rowID <= 250");
            Files.copy(file, copy);
            Files.copy(file.resolveSibling("1Cv8.lgd-journal"), hot);
            conn.rollback();
        }
        assertThat(Files.readAllBytes(copy)).isNotEqualTo(before);

        assertThat(SourceLog.deleteRange(copy.toString(), 1, 10, Long.MAX_VALUE, null)).isEqualTo(10);
        assertThat(hot).doesNotExist();
        JdbcTemplate restored = new JdbcTemplate(new DriverManagerDataSource("jdbc:sqlite:" + copy));
        assertThat(restored.queryForObject("SELECT COUNT(*) FROM EventLog", Integer.class)).isEqualTo(290);
        assertThat(restored.queryForList("PRAGMA integrity_check", String.class)).containsExactly("ok");
    }

    private void largeEvents(int from, int to) {
        events(from, to, from);
        journal.update("UPDATE EventLog SET comment = ? WHERE rowID >= ?", "x".repeat(3500), from);
    }

    @Test
    void switchedOffDeletionIsNotAnError() {
        setting("cleanup_sqlite_enabled", "true");
        deletions.failed(new SQLException("x", null, 5), 1);
        setting("cleanup_sqlite_enabled", "false");
        migration.run();
        assertThat(deletions.of("")).isNull();
    }

    @Test
    void accessCheckDoesNotTouchTheJournal() throws Exception {
        events(1, 3, 0);
        byte[] before = Files.readAllBytes(file);
        var modified = Files.getLastModifiedTime(file);
        assertThat(SourceAccess.check(file.toString())).isNull();
        assertThat(SourceAccess.check(dir.toString())).isNull();
        assertThat(SourceAccess.check(dir.resolve("none.lgd").toString()).code()).isEqualTo("unknown");
        assertThat(Files.readAllBytes(file)).isEqualTo(before);
        assertThat(Files.getLastModifiedTime(file)).isEqualTo(modified);
        try (var files = Files.list(dir)) {
            assertThat(files).containsExactly(file);
        }
        try {
            file.toFile().setWritable(false);
            assertThat(SourceAccess.check(file.toString()).code()).isEqualTo("file");
            dir.toFile().setWritable(false);
            assertThat(SourceAccess.check(file.toString()).code()).isEqualTo("both");
            file.toFile().setWritable(true);
            assertThat(SourceAccess.check(file.toString()))
                    .isEqualTo(new SourceAccess.Problem("folder", dir.toString(), WindowsLogin.account()));
        } finally {
            dir.toFile().setWritable(true);
            file.toFile().setWritable(true);
        }
    }

    @Test
    void pendingDeletionWaitsWhileSettingIsOff() {
        setting("cleanup_sqlite_enabled", "false");
        events(1, 6, 0);
        migration.run();
        jdbc.update("INSERT INTO PendingSourceDelete (first_id, last_id) VALUES (1, 3)");

        migration.run();
        assertThat(journalIds()).hasSize(6);

        setting("cleanup_sqlite_enabled", "true");
        migration.run();
        assertThat(journalIds()).containsExactly(4L, 5L, 6L);
    }

    @Test
    void pendingDeletionIsDiscardedWhenNumberingRestarts() {
        events(1, 4, 0);
        migration.run();
        jdbc.update("INSERT INTO PendingSourceDelete (first_id, last_id) VALUES (1, 4)");
        recreateJournal();
        events(1, 2, 1000);

        migration.run();
        setting("cleanup_sqlite_enabled", "true");
        migration.run();

        assertThat(rowIds()).hasSize(6);
        assertThat(journalIds()).containsExactly(1L, 2L);
    }

    @Test
    void rowsNewerThanTransferredAreNeverDeleted() throws Exception {
        events(1, 2, 0);
        events(3, 4, 1000);
        assertThat(SourceLog.deleteRange(file.toString(), 1, 4, BASE + 500 * 10_000L, null)).isEqualTo(2);
        assertThat(journalIds()).containsExactly(3L, 4L);
    }

    // --- пункты 6-8

    @Test
    void allPendingBatchesAreTransferredInOneCycle() {
        events(1, BATCH * 4 + 1, 0);
        migration.run();
        assertThat(rowIds()).hasSize(BATCH * 4 + 1);
    }

    @Test
    void repeatedDictionaryValuesDoNotStopMigration() {
        journal.update("INSERT INTO UserCodes VALUES (2, 'Иванов (новый)', 'u-ivanov')");
        journal.update("INSERT INTO ComputerCodes VALUES (2, 'pc-1'), (3, NULL)");
        journal.update("INSERT INTO EventCodes VALUES (2, '\"Обмен.Загрузка\"'), (3, '\"ОБМЕН.загрузка\"')");
        events(1, 3, 0);
        journal.update("UPDATE EventLog SET userCode = 2, computerCode = 2, eventCode = 3 WHERE rowID = 2");

        migration.run();

        assertThat(jdbc.queryForMap("SELECT user_name, computer_name, event_code FROM ViewEventLog WHERE row_id = 2"))
                .containsEntry("user_name", "Иванов (новый)").containsEntry("computer_name", "pc-1")
                .containsEntry("event_code", "ОБМЕН.загрузка");
        assertThat(rowIds()).hasSize(3);
    }

    @Test
    void unknownCodeGetsPlaceholder() {
        event(1, 1);
        journal.update("UPDATE EventLog SET userCode = 77, eventCode = 78");
        migration.run();
        assertThat(jdbc.queryForMap("SELECT user_name, event_human_name FROM ViewEventLog"))
                .containsEntry("user_name", "Unknown User (77)").containsEntry("event_human_name", "Unknown Event (78)");
    }

    @Test
    void fractionsOfSecondAreKept() {
        assertThat(LogMigrationService.convertTicks(BASE + 1234).getNano()).isEqualTo(123_400_000);
        LocalDateTime whole = LogMigrationService.convertTicks(BASE);
        assertThat(LogMigrationService.convertTicks(BASE + 9999).withNano(0)).isEqualTo(whole);
    }

    // --- события, которые не переносятся

    @Test
    void skippedEventsStayInTheJournal() {
        setting("skipped_events", "_$Transaction$_.Begin");
        setting("cleanup_sqlite_enabled", "true");
        journal.update("INSERT INTO EventCodes VALUES (2, '\"_$Transaction$_.Begin\"')");
        events(1, 100, 0);
        journal.update("UPDATE EventLog SET eventCode = 2 WHERE rowID % 10 <> 0");
        journal.update("UPDATE EventLog SET eventCode = 7 WHERE rowID = 5"); // такого кода нет в справочнике

        migration.run();

        assertThat(rowIds()).containsExactly(5L, 10L, 20L, 30L, 40L, 50L, 60L, 70L, 80L, 90L, 100L);
        assertThat(checkpoint()).isEqualTo(100);
        assertThat(count("PendingSourceDelete")).isZero();
        assertThat(journalIds()).hasSize(89).doesNotContain(5L, 10L, 100L);

        // Настройку выключили: пропущенное не догружается и не удаляется
        setting("skipped_events", "");
        event(101, 101);
        journal.update("UPDATE EventLog SET eventCode = 2 WHERE rowID = 101");
        migration.run();
        assertThat(rowIds()).hasSize(12).endsWith(101L);
        assertThat(journalIds()).hasSize(89);
    }

    @Test
    void longRunOfSkippedEventsDoesNotStopTransfer() {
        setting("skipped_events", "_$Transaction$_.Begin");
        journal.update("INSERT INTO EventCodes VALUES (2, '\"_$Transaction$_.Begin\"')");
        events(1, 201, 0);
        journal.update("UPDATE EventLog SET eventCode = 2 WHERE rowID < 201");
        migration.run();
        assertThat(rowIds()).containsExactly(201L);
    }

    /** Последние строки журнала пропущены: восстановленная копия все равно узнается. */
    @Test
    void restoredBackupEndingWithSkippedEvents() throws Exception {
        setting("skipped_events", "_$Transaction$_.Begin");
        journal.update("INSERT INTO EventCodes VALUES (2, '\"_$Transaction$_.Begin\"')");
        events(1, 6, 0);
        journal.update("UPDATE EventLog SET eventCode = 2 WHERE rowID IN (5, 6)");
        Path backup = dir.resolve("backup.lgd");
        Files.copy(file, backup);
        events(7, 9, 0);
        migration.run();
        assertThat(rowIds()).containsExactly(1L, 2L, 3L, 4L, 7L, 8L, 9L);

        Files.copy(backup, file, StandardCopyOption.REPLACE_EXISTING);
        migration.run();
        event(7, 1000);
        migration.run();
        assertThat(rowIds()).hasSize(8);
    }

    // --- вспомогательное

    private Runnable service(Path path) {
        LogMigrationService service = new LogMigrationService(BATCH, jdbc.getDataSource(),
                new SettingsService(jdbc), new DictionaryService(jdbc), journalChanges, new TransferStatus(), deletions);
        return () -> service.runMigration(path.toString());
    }

    private void moveJournal(String name) throws Exception {
        Path target = dir.resolve(name);
        Files.move(file, target);
        file = target;
        journal = new JdbcTemplate(new DriverManagerDataSource("jdbc:sqlite:" + file + "?synchronous=OFF"));
    }

    private static String sourcePath() {
        return jdbc.queryForObject("SELECT source_path FROM SyncState", String.class);
    }

    private void recreateJournal() {
        assertThat(file.toFile().delete()).isTrue();
        createJournal();
    }

    /** DDL снят с журнала 1С (платформа 8.3), лишние для сервиса таблицы опущены. */
    private void createJournal() {
        journal = new JdbcTemplate(new DriverManagerDataSource("jdbc:sqlite:" + file + "?synchronous=OFF"));
        journal.execute("""
                CREATE TABLE EventLog (rowID INTEGER PRIMARY KEY AUTOINCREMENT, severity INTEGER, date INTEGER,
                    connectID INTEGER, session INTEGER, transactionStatus INTEGER, transactionDate INTEGER,
                    transactionID INTEGER, userCode INTEGER, computerCode INTEGER, appCode INTEGER, eventCode INTEGER,
                    comment TEXT, metadataCodes TEXT, sessionDataSplitCode INTEGER, dataType INTEGER, data TEXT,
                    dataPresentation TEXT, workServerCode INTEGER, primaryPortCode INTEGER, secondaryPortCode INTEGER)
                """);
        journal.execute("CREATE INDEX EventLog_idx_date ON EventLog (date)");
        for (String table : List.of("UserCodes", "MetadataCodes")) {
            journal.execute("CREATE TABLE " + table + " (code INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT, uuid TEXT)");
        }
        for (String table : List.of("ComputerCodes", "AppCodes", "EventCodes")) {
            journal.execute("CREATE TABLE " + table + " (code INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT)");
        }
        journal.update("INSERT INTO UserCodes VALUES (1, '\"Иванов\"', 'u-ivanov')");
        journal.update("INSERT INTO MetadataCodes VALUES (1, '\"Справочник.Товары\"', 'm-1')");
        journal.update("INSERT INTO ComputerCodes VALUES (1, '\"PC-1\"')");
        journal.update("INSERT INTO AppCodes VALUES (1, '\"1CV8C\"')");
        journal.update("INSERT INTO EventCodes VALUES (1, '\"_$Data$_.New\"')");
    }

    private void events(int from, int to, int startSecond) {
        for (int id = from; id <= to; id++) {
            event(id, startSecond + id);
        }
    }

    private void event(int id, int second) {
        journal.update("""
                INSERT INTO EventLog (rowID, severity, date, session, transactionDate, transactionID, userCode,
                                      computerCode, appCode, eventCode, comment, metadataCodes, data, dataPresentation)
                VALUES (?, 1, ?, 10, 0, ?, 1, 1, 1, 1, 'комментарий', '1', '', '')
                """, id, BASE + second * 10_000L + 5_000, id);
    }

    private List<Long> journalIds() {
        return journal.queryForList("SELECT rowID FROM EventLog ORDER BY rowID", Long.class);
    }

    private static List<Long> rowIds() {
        return jdbc.queryForList("SELECT row_id FROM EventLogSync ORDER BY row_id", Long.class);
    }

    private static long checkpoint() {
        return jdbc.queryForObject("SELECT last_source_row_id FROM SyncState", Long.class);
    }

    private static long offset() {
        return jdbc.queryForObject("SELECT row_id_offset FROM SyncState", Long.class);
    }
}
