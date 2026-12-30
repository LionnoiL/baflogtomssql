package ua.haponov.services;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import ua.haponov.MssqlTestBase;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
class TextJournalTest extends MssqlTestBase {

    private static final Path SAMPLES = Path.of("src/test/resources/journal");
    private static final String DAY1 = "20260301000000.lgp";
    private static final String DAY2 = "20260302000000.lgp";
    private static final String DAY3 = "20260303000000.lgp";
    private static final String CODES = """
            {1,u-ivanov,"Иванов",1},
            {2,"PC-1",1},
            {3,"1CV8C",1},
            {4,"_$Data$_.New",1},
            {4,"_$Data$_.Update",2},
            {5,m-1,"Справочник.Товары",1}""".replace("\n", "\r\n");

    @TempDir
    private Path dir;
    private String id = "id-1";
    private JournalChangeService changes;
    private LogMigrationService service;

    @BeforeEach
    void setUp() throws IOException {
        changes = new JournalChangeService(jdbc);
        restart();
        codes(CODES);
    }

    // --- продолжение

    @Test
    void newRecordsAreReadFromTheSavedOffset() throws IOException {
        append(DAY1, record("20260301100000", "a"), record("20260301100001", "b"));
        run();
        append(DAY1, record("20260301100002", "c"));
        restart();
        run();
        run();

        assertThat(comments()).containsExactly("a", "b", "c");
        assertThat(rowIds()).containsExactly(1L, 2L, 3L);
        assertThat(offset()).isEqualTo(Files.size(dir.resolve(DAY1)));
    }

    /** 1С могла записать только часть последней записи: обрыв проверяется на каждом байте. */
    @Test
    void recordCutAtEveryByteIsTransferredOnceWhenCompleted() throws IOException {
        byte[] last = (",\r\n" + record("20260301100001", "ї, \"\"}{\"\" \"\\d83d\"\\de00\r\n")).getBytes(StandardCharsets.UTF_8);
        append(DAY1, record("20260301100000", "a"));
        for (int cut = 0; cut < last.length; cut++) {
            write(DAY1, Arrays.copyOf(last, cut));
            run();
            assertThat(count("EventLogSync")).as("cut %d", cut).isEqualTo(cut + 1);
            write(DAY1, Arrays.copyOfRange(last, cut, last.length));
            run();
            assertThat(count("EventLogSync")).as("cut %d", cut).isEqualTo(cut + 2);
        }
        assertThat(comments().subList(1, last.length + 1)).containsOnly("ї, \"}{\" \uD83D\uDE00\n");
    }

    @Test
    void restartInTheMiddleOfFile() throws IOException {
        String[] records = new String[10];
        for (int i = 0; i < 10; i++) {
            records[i] = record("2026030110000" + i, "r" + i);
        }
        append(DAY1, records);
        jdbc.execute("CREATE TRIGGER StopTransfer ON EventLogSync AFTER INSERT AS "
                + "IF EXISTS (SELECT 1 FROM inserted WHERE comment = 'r7') THROW 50000, 'stop', 1");
        try {
            run();
        } finally {
            jdbc.execute("DROP TRIGGER StopTransfer");
        }
        assertThat(rowIds()).containsExactly(1L, 2L, 3L, 4L, 5L, 6L);
        restart();
        run();

        assertThat(comments()).hasSize(10).doesNotHaveDuplicates();
        assertThat(rowIds()).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L);
    }

    @Test
    void transactionStatusChangedInPlaceIsNotARecreation(CapturedOutput output) throws IOException {
        append(DAY1, record("20260301100000", "a").replace(",N,", ",U,"));
        run();
        String text = Files.readString(dir.resolve(DAY1));
        Files.writeString(dir.resolve(DAY1), text.replace(",U,", ",C,"));
        append(DAY1, record("20260301100001", "b"));
        run();

        assertThat(comments()).containsExactly("a", "b");
        assertThat(output).doesNotContain("recreated");
    }

    @Test
    void damagedRecordIsSkippedAndReported(CapturedOutput output) throws IOException {
        append(DAY1, record("20260301100000", "a"), record("20260301100001", "x").replace("\"x\"", "\"x"));
        run();
        assertThat(comments()).containsExactly("a");
        append(DAY1, record("20260301100002", "b"));
        run();

        assertThat(comments()).containsExactly("a", "b");
        assertThat(output).contains("damaged bytes").contains(DAY1);
    }

    // --- файлы

    @Test
    void lateRecordsOfTheOldFileAreNotLost() throws IOException {
        append(DAY1, record("20260301235958", "a"));
        run();
        service.settleTime = Duration.ofHours(1);
        append(DAY2, record("20260302000000", "c"));
        run();
        assertThat(comments()).containsExactly("a");
        append(DAY1, record("20260301235959", "b"));
        run();
        service.settleTime = Duration.ZERO;
        run();

        assertThat(comments()).containsExactly("a", "b", "c");
    }

    @Test
    void readFilesMayBeDeleted(CapturedOutput output) throws IOException {
        append(DAY1, record("20260301100000", "a"));
        append(DAY2, record("20260302100000", "b"));
        run();
        Files.delete(dir.resolve(DAY1));
        run();
        Files.delete(dir.resolve(DAY2));
        append(DAY3, record("20260303100000", "c"));
        run();

        assertThat(comments()).containsExactly("a", "b", "c");
        assertThat(output).doesNotContain("disappeared").doesNotContain("recreated");
    }

    /** Граница сокращения внутри файла: остаток его записей 1С переписывает в файл с другим именем. */
    @Test
    void restOfTheReadFileMovedToAnotherOne() throws IOException {
        append(DAY1, record("20260301100000", "a"), record("20260302100000", "b"), record("20260302100001", "c"));
        run();
        Files.delete(dir.resolve(DAY1));
        append(DAY2, record("20260302100000", "b"), record("20260302100001", "c"), record("20260302100001", "c"));
        run();
        append(DAY2, record("20260302100002", "d"));
        run();

        assertThat(comments()).containsExactly("a", "b", "c", "c", "d");
    }

    @Test
    void unreadFileDisappeared(CapturedOutput output) throws IOException {
        append(DAY1, record("20260301100000", "a"));
        write(DAY1, ",\r\n{2026".getBytes());
        run();
        Files.delete(dir.resolve(DAY1));
        append(DAY2, record("20260302100000", "b"));
        run();

        assertThat(comments()).containsExactly("a", "b");
        assertThat(output).contains(DAY1).contains("disappeared before it was read to the end");
    }

    @Test
    void unfinishedRecordAndEmptyFileDoNotStopTheNextFiles() throws IOException {
        append(DAY1, record("20260301100000", "a"));
        write(DAY1, ",\r\n{2026".getBytes());
        Files.createFile(dir.resolve(DAY2));
        append(DAY3, record("20260303100000", "b"));
        run();

        assertThat(comments()).containsExactly("a", "b");
    }

    /** 8.3.18 при сокращении обнуляет текущий файл, а коды в том же .lgf начинает заново. */
    @Test
    void reducedCurrentFileOutgrewTheOffset(CapturedOutput output) throws IOException {
        append(DAY1, record("20260301100000", "a"), record("20260301100001", "b"));
        run();
        Files.delete(dir.resolve(DAY1));
        Files.writeString(dir.resolve("1Cv8.lgf"), ",\r\n{4,\"_$InfoBase$_.EventLogReduce\",1},\r\n{1,u-petrov,\"Петров\",1}",
                StandardOpenOption.APPEND);
        append(DAY1, record("20260301100100", "c"), record("20260301100101", "d"), record("20260301100102", "x".repeat(2000)));
        run();
        run();

        assertThat(jdbc.queryForList("SELECT user_name + '|' + event_human_name + '|' + LEFT(comment, 1) FROM ViewEventLog ORDER BY row_id",
                String.class)).containsExactly("Иванов|Данные. Добавление|a", "Иванов|Данные. Добавление|b",
                "Петров|ИБ. Сокращение журнала регистрации|c", "Петров|ИБ. Сокращение журнала регистрации|d",
                "Петров|ИБ. Сокращение журнала регистрации|x");
        assertThat(rowIds()).containsExactly(1L, 2L, 3L, 4L, 5L);
        assertThat(output).contains(DAY1 + " was recreated by 1C").contains("last read offset").contains("2026-03-01T10:00:01");
    }

    // --- пересоздание и чужой журнал

    @Test
    void recreatedJournalContinuesWithoutConfirmation() throws IOException {
        append(DAY1, record("20260301100000", "a"));
        run();
        Files.delete(dir.resolve(DAY1));
        id = "id-2";
        codes("{1,u-petrov,\"Петров\",1},\r\n{4,\"_$Data$_.New\",1}");
        append(DAY1, record("20260301110000", "b"));
        run();

        assertThat(comments()).containsExactly("a", "b");
        assertThat(jdbc.queryForList("SELECT user_name FROM ViewEventLog ORDER BY row_id", String.class))
                .containsExactly("Иванов", "Петров");
        assertThat(changes.current()).isNull();
    }

    @Test
    void anotherJournalWaitsForConfirmation(@TempDir Path other) throws IOException {
        append(DAY1, record("20260301100000", "a"));
        run();
        dir = other;
        id = "id-2";
        codes(CODES);
        append(DAY1, record("20260301080000", "old"), record("20260301100005", "b"));
        run();
        assertThat(comments()).containsExactly("a");
        assertThat(changes.current().continueFrom()).isEqualTo(LocalDateTime.of(2026, 3, 1, 9, 0));

        assertThat(changes.confirm(changes.current().currentPath())).isTrue();
        run();
        assertThat(comments()).containsExactly("a", "b");
    }

    @Test
    void movedJournalContinuesWithoutConfirmation(@TempDir Path other) throws IOException {
        append(DAY1, record("20260301100000", "a"));
        run();
        for (String name : List.of(DAY1, "1Cv8.lgf")) {
            Files.move(dir.resolve(name), other.resolve(name));
        }
        dir = other;
        append(DAY1, record("20260301100001", "b"));
        run();

        assertThat(comments()).containsExactly("a", "b");
        assertThat(changes.current()).isNull();
    }

    /**
     * Осенью час с 3 до 4 повторяется. Перенесена часть второго прохода, затем журнал создан заново с теми же записями:
     * одинаковые события одной секунды сверяются по количеству.
     */
    @Test
    void repeatedHourAfterRecreation() throws IOException {
        String file = "20261025000000.lgp";
        String[] first = {record("20261025020000", "early"), record("20261025030500", "x"), record("20261025035959", "y"),
                record("20261025030500", "x"), record("20261025030500", "x")};
        append(file, first);
        run();
        assertThat(comments()).hasSize(5);
        Files.delete(dir.resolve(file));
        id = "id-2";
        codes(CODES);
        append(file, first);
        append(file, record("20261025030500", "x"), record("20261025030600", "z"), record("20261025035959", "y"));
        run();
        restart();
        run();
        append(file, record("20261025035959", "last"), record("20261025060000", "after"));
        run();
        run();

        assertThat(comments()).containsExactly("early", "x", "y", "x", "x", "x", "z", "y", "last", "after");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM TextJournalState WHERE resync_date IS NULL", Integer.class)).isOne();
    }

    /** Пока сверка не закончена, каждый цикл продолжает ее, а не начинает сначала. */
    @Test
    void unfinishedComparisonIsContinued(CapturedOutput output) throws IOException {
        codes(EVENTS);
        setting("skipped_events", SKIP);
        append(DAY1, record("20260301100000", "x"), event(11, "20260301100000", ""));
        run();
        Files.delete(dir.resolve(DAY1));
        id = "id-2";
        codes(EVENTS);
        append(DAY1, record("20260301100000", "x"), event(11, "20260301100000", ""));
        run();
        append(DAY1, record("20260301100000", "x"));
        run();
        run();
        assertThat(comments()).containsExactly("x", "x");
        assertThat(output.getOut().split("Skipped 1 records", -1)).hasSize(3);

        // Ошибка посреди сверки: повтор с начала ничего не теряет и не удваивает
        append(DAY1, record("20260301100001", "y"), record("20260301100001", "y"));
        jdbc.execute("CREATE TRIGGER StopTransfer ON EventLogSync AFTER INSERT AS THROW 50000, 'stop', 1");
        try {
            run();
        } finally {
            jdbc.execute("DROP TRIGGER StopTransfer");
        }
        run();
        run();
        assertThat(comments()).containsExactly("x", "x", "y", "y");
    }

    /** Обычное продолжение от времени записей не зависит. */
    @Test
    void clockMovedBackDuringNormalTransfer() throws IOException {
        append(DAY1, record("20260301100000", "a"));
        run();
        append(DAY1, record("20260301070000", "b"), record("20260301100000", "a"));
        run();
        assertThat(comments()).containsExactly("a", "b", "a");
    }

    // --- справочники и настройки

    @Test
    void codeUnknownYetGetsItsNameLater() throws IOException {
        append(DAY1, record("20260301100000", "a").replace("{0,0},1,1,1,1,1,", "{0,0},2,1,1,1,1,"));
        run();
        Files.writeString(dir.resolve("1Cv8.lgf"), ",\r\n{1,u-petrov,\"Петров\",2},\r\n{1,u-ivanov,\"Иванов-мл\",1},\r\n{1,u-ivanov,\"Иванов-мл\",3}",
                StandardOpenOption.APPEND);
        append(DAY1, record("20260301100001", "b"));
        run();

        assertThat(jdbc.queryForList("SELECT user_name FROM ViewEventLog ORDER BY row_id", String.class))
                .containsExactly("Петров", "Иванов-мл");
        assertThat(count("Users")).isEqualTo(2);
    }

    @Test
    void firstLoadStartsFromTheDate() throws IOException {
        append(DAY1, record("20260301100000", "a"));
        append(DAY2, record("20260302100000", "b"));
        append(DAY3, record("20260303100000", "c"));
        service.runMigration(dir.toString(), LocalDate.of(2026, 3, 2));
        service.runMigration(dir.toString(), LocalDate.of(2026, 3, 1));

        assertThat(comments()).containsExactly("b", "c");
    }

    @Test
    void deletionSettingChangesNothing() throws IOException {
        setting("cleanup_sqlite_enabled", "true");
        append(DAY1, record("20260301100000", "a"));
        byte[] before = Files.readAllBytes(dir.resolve(DAY1));
        run();

        assertThat(comments()).containsExactly("a");
        assertThat(Files.readAllBytes(dir.resolve(DAY1))).isEqualTo(before);
        assertThat(count("PendingSourceDelete")).isZero();
    }

    @Test
    void folderWithoutJournalIsExplained(@TempDir Path empty, CapturedOutput output) throws IOException {
        service.runMigration(empty.toString());
        assertThat(output).contains("No 1C journal is found");
        Files.createFile(empty.resolve("1Cv8.lgd"));
        Files.createFile(empty.resolve("1Cv8.lgf"));
        service.runMigration(empty.toString());
        assertThat(output).contains("specify the file that 1C is using now");
    }

    // --- события, которые не переносятся

    private static final String EVENTS = CODES + """
            ,
            {4,"_$Transaction$_.Begin",11},
            {4,"_$Transaction$_.Commit",12}""".replace("\n", "\r\n");
    private static final String SKIP = "_$Transaction$_.Begin\n_$Transaction$_.Commit";

    /** Больше предела чтения за раз (3 * 20): пачки целиком из пропущенных, позиция все равно сдвигается. */
    @Test
    void skippedEventsMoveThePosition(CapturedOutput output) throws IOException {
        codes(EVENTS);
        setting("skipped_events", SKIP);
        append(DAY1, record("20260301100000", "a"));
        for (int i = 0; i < 200; i++) {
            append(DAY1, event(11 + i % 2, "20260301100001", ""));
        }
        run();
        assertThat(comments()).containsExactly("a");
        assertThat(offset()).isEqualTo(Files.size(dir.resolve(DAY1)));
        assertThat(output).contains("Skipped 200 records");
        restart();
        run();
        append(DAY1, event(11, "20260301100002", ""), record("20260301100002", "b"), event(12, "20260301100002", ""));
        append(DAY2, event(11, "20260302100002", ""), record("20260302100002", "c"));
        run();

        assertThat(comments()).containsExactly("a", "b", "c");
        assertThat(rowIds()).containsExactly(1L, 2L, 3L);
        assertThat(output.getOut().split("Skipped 200 records")).hasSize(2);
        assertThat(jdbc.queryForList("SELECT event_code FROM SkippedEvents ORDER BY event_code", String.class))
                .containsExactly("_$Transaction$_.Begin", "_$Transaction$_.Commit");
    }

    @Test
    void restartAmongSkippedEvents() throws IOException {
        codes(EVENTS);
        setting("skipped_events", SKIP);
        for (int i = 0; i < 10; i++) {
            append(DAY1, event(11, "2026030110000" + i, ""), record("2026030110000" + i, "r" + i), event(12, "2026030110000" + i, ""));
        }
        jdbc.execute("CREATE TRIGGER StopTransfer ON EventLogSync AFTER INSERT AS "
                + "IF EXISTS (SELECT 1 FROM inserted WHERE comment = 'r7') THROW 50000, 'stop', 1");
        try {
            run();
        } finally {
            jdbc.execute("DROP TRIGGER StopTransfer");
        }
        assertThat(comments()).isNotEmpty().hasSizeLessThan(8);
        restart();
        run();
        assertThat(comments()).containsExactly("r0", "r1", "r2", "r3", "r4", "r5", "r6", "r7", "r8", "r9");
    }

    @Test
    void settingAffectsOnlyNewRecords() throws IOException {
        codes(EVENTS);
        append(DAY1, event(11, "20260301100000", "t1"));
        run();
        setting("skipped_events", SKIP);
        append(DAY1, event(11, "20260301100001", "t2"));
        run();
        setting("skipped_events", "");
        append(DAY1, event(11, "20260301100002", "t3"));
        run();
        assertThat(comments()).containsExactly("t1", "t3");
    }

    /** До смены журнала прочитаны только пропущенные события, в MS SQL ничего нет. */
    @Test
    void fileDisappearedWhenEverythingWasSkipped() throws IOException {
        codes(EVENTS);
        setting("skipped_events", SKIP);
        append(DAY1, event(11, "20260301100000", ""));
        run();
        Files.delete(dir.resolve(DAY1));
        append(DAY2, record("20260302100000", "a"));
        run();
        run();
        assertThat(comments()).containsExactly("a");
    }

    /** Сверка после пересоздания: пропущенное не загружается, даже если настройку уже выключили. */
    @Test
    void skippedEventsAreNotTakenForMissingOnes() throws IOException {
        for (String after : List.of(SKIP, "")) {
            cleanDatabase();
            restart();
            id = "id-1";
            codes(EVENTS);
            Files.deleteIfExists(dir.resolve(DAY1));
            // Начало транзакции и запись данных неотличимы ничем, кроме события
            append(DAY1, event(11, "20260301100000", ""));
            run();
            setting("skipped_events", SKIP);
            append(DAY1, event(12, "20260301100001", ""), record("20260301100002", "b"), event(11, "20260301100003", ""));
            run();
            assertThat(comments()).containsExactly("", "b");
            setting("skipped_events", after);
            id = "id-2";
            codes(EVENTS);
            Files.delete(dir.resolve(DAY1));
            append(DAY1, record("20260301100000", ""), event(11, "20260301100000", ""), event(12, "20260301100001", ""),
                    record("20260301100002", "b"), event(11, "20260301100003", ""), event(11, "20260301100004", "new"));
            run();
            run();
            assertThat(comments()).as("setting: '%s'", after)
                    .isEqualTo(after.isEmpty() ? List.of("", "b", "", "new") : List.of("", "b", ""));
        }
    }

    /**
     * После сокращения код 1 стал началом транзакции, а в непрочитанных записях он еще означает добавление данных:
     * по ошибке пропустить такую запись нельзя. Когда журнал дочитан, код действует в новом значении.
     */
    @Test
    void reusedCodeIsNotSkippedUntilTheJournalIsRead() throws IOException {
        codes(CODES);
        setting("skipped_events", SKIP);
        append(DAY1, record("20260301100000", "a"));
        run();
        append(DAY1, record("20260301100001", "old meaning"));
        Files.writeString(dir.resolve("1Cv8.lgf"), ",\r\n{4,\"_$Transaction$_.Begin\",1}", StandardOpenOption.APPEND);
        run();
        append(DAY1, event(1, "20260301100002", "begin"), event(2, "20260301100003", "update"));
        run();
        assertThat(comments()).containsExactly("a", "old meaning", "update");
    }

    @Test
    void unknownCodeIsTransferredAndNewOneIsSkippedAtOnce() throws IOException {
        setting("skipped_events", SKIP + "\nUnknown Event (50)");
        append(DAY1, event(50, "20260301100000", "unknown"));
        run();
        Files.writeString(dir.resolve("1Cv8.lgf"), ",\r\n{4,\"_$Transaction$_.Begin\",11}", StandardOpenOption.APPEND);
        append(DAY1, event(11, "20260301100001", "begin"), record("20260301100001", "a"));
        run();
        assertThat(comments()).containsExactly("unknown", "a");
    }

    /** Настоящий журнал в обоих форматах: переносится все, кроме транзакций. */
    @Test
    void bothFormatsSkipTheSameEvents() {
        List<Map<String, Object>> all = load("lgd");
        List<Map<String, Object>> expected = all.stream()
                .filter(row -> !SKIP.contains((String) row.get("event_code"))).toList();
        assertThat(expected).hasSizeBetween(20, all.size() - 5);
        for (String sample : List.of("lgd", "lgf")) {
            assertThat(load(sample, SKIP)).as(sample).isEqualTo(expected);
        }
    }

    // --- коды начались заново после сокращения журнала

    /** Как в журнале сервера 1С: заново объявлены и события, и пользователи, и приложения. */
    private static final String OLD_CODES = """
            {1,u-old,"Старый",1},
            {2,"PC-1",1},
            {3,"Designer",1},
            {4,"_$Session$_.AuthenticationError",1},
            {4,"_$Data$_.New",2},
            {4,"_$InfoBase$_.DBConfigUpdateStart",4},
            {4,"_$Transaction$_.Begin",5},
            {4,"_$Transaction$_.Commit",6},
            {5,m-1,"Справочник.Товары",1}""".replace("\n", "\r\n");
    private static final String NEW_CODES = """
            ,
            {1,u-new,"Новый",1},
            {3,"1CV8C",1},
            {4,"_$InfoBase$_.EventLogReduce",1},
            {13,1,1},
            {4,"_$Transaction$_.Begin",4},
            {4,"_$Transaction$_.Commit",5},
            {4,"_$Session$_.Finish",6}""".replace("\n", "\r\n");
    /** Ошибка аутентификации с тем же кодом 1, что и сокращение после нее. */
    private static final String[] OLD_RECORDS = {
            event(1, "20260301100000", "auth error").replace("{\"U\"}", "{\"P\",\r\n{6,\r\n{\"S\",\"x\"}\r\n}\r\n}"),
            event(4, "20260301100001", "config"), event(5, "20260301100002", ""), event(2, "20260301100003", "old data"),
            event(6, "20260301100004", "")};
    private static final String[] NEW_RECORDS = {
            event(4, "20260302100001", ""), event(2, "20260302100002", "new data"), event(5, "20260302100003", ""),
            event(6, "20260302100004", "finish")};

    private static String reduction(String date) {
        return event(1, date, "reduced").replace("{\"U\"}", "{\"P\",\r\n{\r\n{\"D\",20260201000000}\r\n}\r\n}");
    }

    private static List<String> named() {
        return jdbc.queryForList("SELECT CONCAT(l.comment, '|', e.event_code, '|', u.user_name, '|', a.app_name) FROM EventLogSync l "
                + "JOIN EventNames e ON e.event_id = l.event_id JOIN Users u ON u.user_id = l.user_id "
                + "JOIN Applications a ON a.app_id = l.app_id ORDER BY l.row_id", String.class);
    }

    private static final List<String> NAMED = List.of("auth error|_$Session$_.AuthenticationError|Старый|Designer",
            "config|_$InfoBase$_.DBConfigUpdateStart|Старый|Designer", "old data|_$Data$_.New|Старый|Designer",
            "reduced|_$InfoBase$_.EventLogReduce|Новый|1CV8C", "new data|_$Data$_.New|Новый|1CV8C",
            "finish|_$Session$_.Finish|Новый|1CV8C");

    @Test
    void recordsBeforeReductionKeepTheirNames(CapturedOutput output) throws IOException {
        codes(OLD_CODES + NEW_CODES);
        setting("skipped_events", SKIP);
        append(DAY1, OLD_RECORDS);
        append(DAY1, reduction("20260301120000"));
        append(DAY1, NEW_RECORDS);
        run();
        assertThat(named()).isEqualTo(NAMED);
        assertThat(output).contains("Skipped 4 records").doesNotContain("place of some restarts is unknown");
    }

    /** Остановка в любом месте, в том числе с перезапуском сервиса: граница не теряется. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void boundarySurvivesRestartAnywhere(boolean savedByOlderVersion) throws IOException {
        List<String> all = new ArrayList<>(List.of(OLD_RECORDS));
        all.add(reduction("20260301120000"));
        all.addAll(List.of(NEW_RECORDS));
        for (int stop = 1; stop <= all.size(); stop++) {
            cleanDatabase();
            setting("skipped_events", SKIP);
            restart();
            Files.deleteIfExists(dir.resolve(DAY1));
            // Пока сокращения нет, нет и новых кодов
            codes(stop <= OLD_RECORDS.length ? OLD_CODES : OLD_CODES + NEW_CODES);
            append(DAY1, all.subList(0, stop).toArray(String[]::new));
            run();
            restart();
            if (savedByOlderVersion) {
                jdbc.update("UPDATE TextJournalState SET code_generation = NULL");
            }
            if (stop < all.size()) {
                codes(OLD_CODES + NEW_CODES);
                append(DAY1, all.subList(stop, all.size()).toArray(String[]::new));
            }
            run();
            assertThat(named()).as("stop after %d", stop).isEqualTo(NAMED);
        }
    }

    /** 1С пишет новые коды раньше самой записи о сокращении: пока ее нет, читать дальше нельзя. */
    @Test
    void readingWaitsForTheReductionRecord() throws IOException {
        codes(OLD_CODES);
        append(DAY1, OLD_RECORDS[0]);
        run();
        service.settleTime = Duration.ofHours(1);
        codes(OLD_CODES + NEW_CODES);
        append(DAY1, OLD_RECORDS[1]);
        run();
        run();
        assertThat(count("EventLogSync")).isEqualTo(1);
        append(DAY1, OLD_RECORDS[3]);
        append(DAY1, reduction("20260301120000"));
        append(DAY1, NEW_RECORDS[1], NEW_RECORDS[3]);
        run();
        assertThat(named()).isEqualTo(NAMED);
    }

    /** Более старую запись о сокращении 1С удалила: до следующей известной границы названия неоднозначны. */
    @Test
    void lostReductionRecordMakesOlderCodesAmbiguous(CapturedOutput output) throws IOException {
        codes(OLD_CODES + NEW_CODES + ",\r\n{4,\"_$InfoBase$_.EventLogReduce\",1},\r\n{4,\"_$Session$_.Start\",4}");
        setting("skipped_events", SKIP);
        append(DAY1, event(4, "20260301100001", "begin or config"), event(5, "20260301100002", "transaction"));
        append(DAY1, reduction("20260301120000"));
        append(DAY1, event(4, "20260302100001", "start"), event(5, "20260302100003", ""));
        run();
        assertThat(comments()).containsExactly("begin or config", "reduced", "start");
        assertThat(output).contains("place of some restarts is unknown");
        restart();
        append(DAY1, event(4, "20260302100005", "start"), event(5, "20260302100005", ""));
        run();
        assertThat(comments()).containsExactly("begin or config", "reduced", "start", "start");
    }

    /** Такую запись 8.3.18 оставила на месте прежней записи о сокращении. */
    @Test
    void emptyRecordLeftByRepeatedReductionIsSkipped(CapturedOutput output) throws IOException {
        append(DAY1, record("20260301100000", "a"), "{00010101000000,N,\r\n{0,0},0,0,0,0,0,E,\"\",0,\r\n{\"U\"},\"\",0,0,0,0,0,\r\n{0}\r\n}",
                record("20260301100001", "b"));
        run();
        assertThat(comments()).containsExactly("a", "b");
        assertThat(output).contains("Skipped an empty record");
    }

    @Test
    void reductionsWithoutNewCodes(CapturedOutput output) throws IOException {
        codes(OLD_CODES + NEW_CODES);
        setting("skipped_events", SKIP);
        append(DAY1, reduction("20260301100000"), event(4, "20260301100001", "begin or config"));
        append(DAY1, reduction("20260301120000"), event(5, "20260301120001", ""));
        run();
        assertThat(comments()).containsExactly("reduced", "begin or config", "reduced");
        assertThat(output).contains("place of some restarts is unknown");
    }

    /** 8.3.18: сеанс конфигуратора, сократившего журнал, начат со старыми кодами уже в новом файле. */
    @Test
    void journalReducedBy1C() {
        service.runMigration(SAMPLES.resolve("p18reduced").toString());
        List<String> events = jdbc.queryForList("SELECT e.event_code FROM EventLogSync l JOIN EventNames e "
                + "ON e.event_id = l.event_id ORDER BY l.row_id", String.class);
        assertThat(events).startsWith("_$Session$_.Authentication", "_$Session$_.Start", "_$InfoBase$_.DBConfigUpdateStart");
        assertThat(events.subList(events.size() - 16, events.size())).containsExactly(
                "_$Session$_.Authentication", "_$Session$_.Start", "_$InfoBase$_.EventLogReduce", "_$Session$_.Finish",
                "_$Session$_.Authentication", "_$Session$_.Start", "БафлогТест.Событие", "БафлогТест.Событие",
                "БафлогТест.Событие", "_$Session$_.Finish", "_$Session$_.Authentication", "_$Session$_.Start",
                "БафлогТест.Событие", "БафлогТест.Событие", "БафлогТест.Событие", "_$Session$_.Finish");
        assertThat(events.stream().filter("_$InfoBase$_.EventLogReduce"::equals)).hasSize(1);
    }

    // --- журналы, записанные самой 1С

    private static final String COMPARED = """
            SELECT l.severity, e.event_code, m.metadata_name, a.app_name, c.computer_name, u.user_name, l.comment,
                   l.data_info, l.search_content,
                   CASE WHEN l.data LIKE '%-%-%-%-%' THEN 'guid' ELSE l.data END AS data,
                   CASE WHEN l.transaction_id = 0 THEN 0 ELSE 1 END AS has_transaction,
                   CASE WHEN l.transaction_id = 0 THEN CAST(l.transaction_date AS VARCHAR(30)) END AS no_transaction_date,
                   CASE WHEN l.transaction_id = 0 THEN 0 ELSE ABS(DATEDIFF(MINUTE, l.transaction_date, l.event_date)) END AS delay
            FROM EventLogSync l LEFT JOIN EventNames e ON e.event_id = l.event_id LEFT JOIN Metadata m ON m.metadata_id = l.metadata_id
                 LEFT JOIN Applications a ON a.app_id = l.app_id LEFT JOIN Computers c ON c.computer_id = l.computer_id
                 LEFT JOIN Users u ON u.user_id = l.user_id
            WHERE e.event_code LIKE N'Баф.%' OR e.event_code LIKE '%Data$_.%' OR e.event_code LIKE '%Transaction$_.%'
            ORDER BY l.row_id""";

    @Test
    void bothFormatsGiveTheSameRecords() {
        List<Map<String, Object>> sqlite = load("lgd");
        List<Map<String, Object>> text = load("lgf");
        List<Map<String, Object>> newer = load("p18");

        assertThat(sqlite).hasSizeGreaterThan(40);
        assertThat(text).hasSameSizeAs(sqlite);
        assertThat(newer).hasSize(sqlite.size() - 2); // 8.3.18 не пишет пустую транзакцию при выходе
        for (int i = 0; i < text.size(); i++) {
            assertThat(text.get(i)).as("record %d", i).isEqualTo(sqlite.get(i));
            if (i < newer.size()) {
                assertThat(newer.get(i)).as("8.3.18, record %d", i).isEqualTo(sqlite.get(i));
            }
        }
    }

    private List<Map<String, Object>> load(String sample) {
        return load(sample, "");
    }

    private List<Map<String, Object>> load(String sample, String skipped) {
        cleanDatabase();
        setting("skipped_events", skipped);
        restart();
        service.runMigration(SAMPLES.resolve(sample).toString());
        List<Map<String, Object>> rows = jdbc.queryForList(COMPARED);
        // Кириллица внутри данных в журнале SQLite испорчена самой платформой
        // а перевод строки в них 8.3.10 удлиняет до CRLF
        rows.forEach(row -> row.computeIfPresent("data",
                (k, v) -> DataInfoDecoder.decode1CString((String) v).replace("\r\n", "\n")));
        return rows;
    }

    /** Сервис отстал: в новом журнале те же последние события, что уже перенесены, и новые. */
    @Test
    void sqliteBaseSwitchedToTextFormat(CapturedOutput output) throws IOException {
        Files.delete(dir.resolve("1Cv8.lgf"));
        Files.copy(SAMPLES.resolve("lgd/1Cv8.lgd"), dir.resolve("1Cv8.lgd"), StandardCopyOption.REPLACE_EXISTING);
        run();
        int before = count("EventLogSync");
        LocalDateTime last = jdbc.queryForObject("SELECT MAX(event_date) FROM EventLogSync", LocalDateTime.class).withNano(0);
        List<String> old = comments();
        Files.delete(dir.resolve("1Cv8.lgd"));
        codes(CODES);
        String now = last.format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
        String next = last.plusSeconds(1).format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
        append(now.substring(0, 8) + "000000.lgp", record(now, "same second"), record(next, "new"));

        run();
        assertThat(count("EventLogSync")).isEqualTo(before);
        assertThat(changes.current().continueFrom()).isEqualTo(last.minusHours(1));
        assertThat(output).contains("transfer everything you need from the previous journal first");

        assertThat(changes.confirm(changes.current().currentPath())).isTrue();
        run();
        run();
        assertThat(comments()).startsWith(old.toArray(String[]::new)).endsWith("same second", "new").hasSize(before + 2);
        assertThat(rowIds()).doesNotHaveDuplicates();
        assertThat(jdbc.queryForObject("SELECT TOP 1 user_name FROM ViewEventLog ORDER BY row_id DESC", String.class)).isEqualTo("Иванов");
    }

    /** Те же события в журнале SQLite: перенесенные пропускаются по количеству, остальные загружаются. */
    @Test
    void textBaseSwitchedToSqliteFormat() throws IOException {
        append(DAY1, record("20260301080000", "old"), record("20260301100000", "a"), record("20260301100001", "x"),
                record("20260301100001", "x"), record("20260301100001", "line\r\nend"));
        run();
        assertThat(comments()).hasSize(5);
        Files.delete(dir.resolve("1Cv8.lgf"));
        Path file = dir.resolve("1Cv8.lgd");
        Files.copy(SAMPLES.resolve("lgd/1Cv8.lgd"), file);
        JdbcTemplate journal = new JdbcTemplate(new DriverManagerDataSource("jdbc:sqlite:" + file));
        journal.update("DELETE FROM EventLog");
        String[] events = {"07:00:00 older", "10:00:00 a", "09:30:00 missed", "10:00:01 x", "10:00:01 x", "10:00:01 x",
                "10:00:01 line\r\nend", "10:00:01 last second", "10:30:00 b", "11:00:02 c", "12:00:00 d"};
        for (String event : events) { // 12 - код того же события в этом журнале
            LocalDateTime date = LocalDateTime.parse("2026-03-01T" + event.substring(0, 8));
            journal.update("INSERT INTO EventLog (severity, date, session, transactionDate, transactionID, userCode, computerCode, "
                            + "appCode, eventCode, comment, metadataCodes, data, dataPresentation) VALUES (1, ?, 5, 0, 0, 1, 1, 1, 12, ?, '1', '', '')",
                    LogMigrationService.toTicks(date) + 7, event.substring(9));
        }

        run();
        assertThat(comments()).hasSize(5);
        assertThat(changes.current().continueFrom()).isEqualTo(LocalDateTime.of(2026, 3, 1, 9, 0, 1));
        assertThat(changes.confirm(changes.current().currentPath())).isTrue();

        // Сбой посреди сверки: все повторяется сначала
        jdbc.execute("CREATE TRIGGER StopTransfer ON EventLogSync AFTER INSERT AS "
                + "IF EXISTS (SELECT 1 FROM inserted WHERE comment = 'c') THROW 50000, 'stop', 1");
        try {
            run();
        } finally {
            jdbc.execute("DROP TRIGGER StopTransfer");
        }
        assertThat(comments()).hasSize(5);
        restart();
        run();
        run();

        assertThat(comments().subList(5, comments().size())).containsExactly("missed", "x", "last second", "b", "c", "d");
        assertThat(rowIds()).doesNotHaveDuplicates();
        assertThat(count("TextJournalState")).isZero();
    }

    // --- вспомогательное

    private void restart() {
        service = new LogMigrationService(3, jdbc.getDataSource(), new SettingsService(jdbc), new DictionaryService(jdbc), changes, new TransferStatus(), new SourceCleanupStatus());
        service.settleTime = Duration.ZERO;
    }

    private void run() {
        service.runMigration(dir.toString());
    }

    private void codes(String records) throws IOException {
        Files.writeString(dir.resolve("1Cv8.lgf"), header() + records);
    }

    private String header() {
        return "\uFEFF1CV8LOG(ver 2.0)\r\n" + id + "\r\n\r\n";
    }

    private void append(String file, String... records) throws IOException {
        Path path = dir.resolve(file);
        boolean exists = Files.exists(path);
        write(file, ((exists ? ",\r\n" : header()) + String.join(",\r\n", records)).getBytes(StandardCharsets.UTF_8));
    }

    private void write(String file, byte[] bytes) throws IOException {
        Files.write(dir.resolve(file), bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private static String record(String date, String rawComment) {
        return "{" + date + ",N,\r\n{0,0},1,1,1,1,1,I,\"" + rawComment + "\",1,\r\n{\"U\"},\"\",1,1,0,5,0,\r\n{0}\r\n}";
    }

    private static String event(int code, String date, String comment) {
        return record(date, comment).replace("{0,0},1,1,1,1,1,", "{0,0},1,1,1,1," + code + ",");
    }

    private static List<String> comments() {
        return jdbc.queryForList("SELECT comment FROM EventLogSync ORDER BY row_id", String.class);
    }

    private static List<Long> rowIds() {
        return jdbc.queryForList("SELECT row_id FROM EventLogSync ORDER BY row_id", Long.class);
    }

    private static long offset() {
        return jdbc.queryForObject("SELECT file_offset FROM TextJournalState", Long.class);
    }
}
