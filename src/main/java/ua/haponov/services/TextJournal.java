package ua.haponov.services;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Перенос текстового журнала 1С: где продолжить, что читать дальше и когда перейти к следующему файлу.
 * <p>
 * Обычно чтение продолжается с сохраненной позиции в файле. Если файл или журнал создан заново, позиция не годится:
 * тогда чтение начинается за час до последней перенесенной записи, а записи, которые уже есть в MS SQL, пропускаются.
 * Час нужен из-за перевода часов: время в журнале местное, и осенью один час повторяется.
 */
@Slf4j
final class TextJournal implements AutoCloseable {

    /** Состояние между циклами. Его потеря при перезапуске не влияет на результат. */
    static final class Memory {
        private final LgfCodes codes;
        private String switchFrom;
        private long switchSize;
        private long switchSince;
        private String reported;
        private TextPosition windowStart;

        Memory(Path lgf) {
            this.codes = new LgfCodes(lgf);
        }
    }

    private static final DateTimeFormatter FILE_DATE = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final int FILE_DATE_LENGTH = 14;
    private static final Duration CLOCK_CHANGE = Duration.ofHours(1);
    private static final long MAX_BATCH_BYTES = 16 * 1024 * 1024;

    private final Path lgf;
    private final Path dir;
    private final Memory memory;
    private final LocalDateTime startDate;
    /** Сколько размер старого файла не должен меняться, прежде чем перейти к только что начатому новому. */
    private final Duration settleTime;

    private long lastRowId;
    private int generation;
    private TextPosition position;
    private LgpReader reader;
    /** Записи, которые уже есть в MS SQL, и их количество. */
    private Map<String, Integer> transferred = Map.of();

    TextJournal(Path lgf, Memory memory, LocalDateTime startDate, Duration settleTime) {
        this.lgf = lgf.toAbsolutePath().normalize();
        this.dir = this.lgf.getParent();
        this.memory = memory;
        this.startDate = startDate;
        this.settleTime = settleTime;
    }

    JournalCodes codes() {
        return memory.codes;
    }

    /** @return появились ли новые значения справочников */
    boolean refreshCodes() throws IOException {
        return memory.codes.refresh();
    }

    /**
     * Находит, откуда продолжать.
     *
     * @throws JournalChangedException если путь к журналу другой и не видно, что журнал прежний
     */
    void resolve(Connection conn) throws SQLException, IOException {
        memory.codes.refresh();
        SyncState stored = SyncState.load(conn);
        position = TextPosition.load(conn);
        lastRowId = Math.max(SyncState.maxTargetRowId(conn),
                stored == null ? 0 : stored.lastSourceRowId() + stored.rowIdOffset());
        generation = stored == null ? 0 : stored.generation();

        boolean moved = stored != null && stored.sourcePath() != null && !SyncState.samePath(stored.sourcePath(), lgf.toString());
        boolean nothingTransferred = lastRowId == 0;
        if (nothingTransferred) {
            if (position == null || moved || !isValid(false)) {
                position = null;
                findStart(conn);
            }
        } else if (position == null) {
            // Раньше эта база переносилась из журнала SQLite
            LocalDateTime last = lastTransferred(stored, conn);
            if (moved) {
                throw new JournalChangedException(new JournalChange(stored.sourcePath(), lgf.toString(), windowStart(last)));
            }
            resync(conn, last, "the journal format has changed");
        } else {
            boolean sameJournal = isValid(moved);
            if (moved && !sameJournal) {
                throw new JournalChangedException(
                        new JournalChange(stored.sourcePath(), lgf.toString(), windowStart(position.lastDate())));
            }
            if (moved) {
                log.info("Journal has been moved from '{}' to '{}', continuing.", stored.sourcePath(), lgf);
            }
            if (!sameJournal) {
                resync(conn, position.lastDate(), position.journalId().equals(memory.codes.journalId())
                        ? "file " + position.file() + " was recreated by 1C (for example, the journal was reduced), the last read "
                        + "offset was " + position.offset() + "; records written after it and not yet transferred are lost"
                        : "the journal was recreated");
            } else if (isReadFileMissing() && nextFile(position.file()) != null) {
                // Обычно файл удален при сокращении. Но 1С может и оставить часть его записей в файле с другим именем
                if (!position.atEnd()) {
                    log.warn("Journal file '{}' has disappeared before it was read to the end. Its remaining records, "
                                    + "if any, are lost. Last read offset: {}, last transferred record is dated {}.",
                            position.file(), position.offset(), position.lastDate());
                }
                resync(conn, position.lastDate(), "file " + position.file() + " was removed by 1C");
            } else if (position.resyncDate() != null) {
                startResync(conn, position.resyncDate()); // прошлый раз сверка не закончилась
            }
        }
        if (stored == null || moved || stored.sourcePath() == null) {
            save(conn);
        }
    }

    /**
     * Журнал тот же, и последняя прочитанная запись на месте. Размер файла не проверка: созданный заново файл мог
     * уже перерасти прежнюю позицию.
     *
     * @param fileRequired исчезнувший файл не подтверждает, что журнал прежний
     */
    private boolean isValid(boolean fileRequired) throws IOException {
        if (!position.journalId().equals(memory.codes.journalId())) {
            return false;
        }
        try (LgpReader file = LgpReader.open(dir.resolve(position.file()))) {
            if (file == null || !file.journalId().equals(position.journalId())) {
                return position.lastHash() == null && !fileRequired;
            }
            return position.lastHash() == null ? !fileRequired
                    : position.lastHash().equals(file.hash(position.lastStart(), position.offset()));
        } catch (NoSuchFileException e) {
            return !fileRequired; // старые файлы 1С удаляет при сокращении журнала
        }
    }

    private boolean isReadFileMissing() {
        return position.offset() > 0 && position.lastDate() != null && !Files.exists(dir.resolve(position.file()));
    }

    private void findStart(Connection conn) throws IOException, SQLException {
        List<String> files = files();
        if (files.isEmpty()) {
            return;
        }
        String id = memory.codes.journalId();
        if (startDate == null) {
            position = TextPosition.startOf(id, files.get(0), null, null);
        } else {
            position = seek(startDate, null);
            log.info("Initial load starts from the records of {}: file {}, offset {}.", startDate, position.file(), position.offset());
        }
        save(conn);
    }

    /** Позиция перед первой записью с указанным временем или позже. */
    private TextPosition seek(LocalDateTime from, LocalDateTime resyncDate) throws IOException {
        List<String> files = files();
        int index = 0;
        while (index + 1 < files.size() && !fileDate(files.get(index + 1)).isAfter(from)) {
            index++;
        }
        TextPosition found = TextPosition.startOf(memory.codes.journalId(), files.get(index), resyncDate, resyncDate);
        for (; index < files.size(); index++) {
            found = TextPosition.startOf(memory.codes.journalId(), files.get(index), resyncDate, resyncDate);
            try (LgpReader file = open(files.get(index))) {
                LgpReader.Record previous = null;
                LgpReader.Record record;
                while (file != null && (record = file.next()) != null) {
                    if (!record.date().isBefore(from)) {
                        return after(found, file, previous);
                    }
                    previous = record;
                }
                if (file != null) {
                    found = after(found, file, previous);
                }
            }
        }
        return found;
    }

    private static TextPosition after(TextPosition start, LgpReader file, LgpReader.Record record) throws IOException {
        return record == null ? start : new TextPosition(start.journalId(), start.file(), record.end(), record.start(),
                file.hash(record.start(), record.end()), start.lastDate(), false, start.resyncDate());
    }

    private void resync(Connection conn, LocalDateTime last, String reason) throws SQLException, IOException {
        generation++;
        memory.windowStart = null;
        log.warn("1C journal '{}': {}. Last transferred record is dated {}. Continuing with the records since {}; "
                        + "those already transferred are skipped, older records that were not transferred will not be loaded.",
                lgf, reason, last, windowStart(last));
        startResync(conn, last);
        SourceCleanup.discardPending(conn); // относится к прежнему журналу SQLite
        save(conn);
    }

    private void startResync(Connection conn, LocalDateTime last) throws SQLException, IOException {
        TextPosition start = memory.windowStart;
        if (start == null || !last.equals(start.resyncDate()) || !Files.exists(dir.resolve(start.file()))) {
            if (files().isEmpty()) {
                start = new TextPosition(memory.codes.journalId(), "", 0, 0, null, last, true, last);
            } else {
                start = seek(windowStart(last), last);
                memory.windowStart = start;
            }
        }
        position = start;
        transferred = loadTransferred(conn, windowStart(last));
    }

    private static LocalDateTime windowStart(LocalDateTime last) {
        return last.truncatedTo(ChronoUnit.SECONDS).minus(CLOCK_CHANGE);
    }

    private static LocalDateTime lastTransferred(SyncState stored, Connection conn) throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement("SELECT MAX(event_date) FROM EventLogSync");
             ResultSet rs = stmt.executeQuery()) {
            rs.next();
            if (rs.getTimestamp(1) != null) {
                return rs.getTimestamp(1).toLocalDateTime();
            }
        }
        // Все перенесенное уже удалила очистка MS SQL
        return stored != null && stored.maxTicks() != null
                ? LogMigrationService.convertTicks(stored.maxTicks()) : LocalDateTime.now();
    }

    private static Map<String, Integer> loadTransferred(Connection conn, LocalDateTime from) throws SQLException {
        Map<String, Integer> result = new HashMap<>();
        try (PreparedStatement stmt = conn.prepareStatement(
                "SELECT event_date, session_id, severity, comment, data_info FROM EventLogSync WHERE event_date >= ?")) {
            stmt.setTimestamp(1, java.sql.Timestamp.valueOf(from));
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    result.merge(key(rs.getTimestamp(1).toLocalDateTime(), rs.getInt(2), rs.getInt(3),
                            rs.getString(4), rs.getString(5)), 1, Integer::sum);
                }
            }
        }
        return result;
    }

    /** Событие в ключ не входит: при сокращении журнала 1С может начать коды событий заново. */
    private static String key(LocalDateTime date, int session, int severity, String comment, String dataInfo) {
        String text = (comment == null ? "" : comment) + '\0' + (dataInfo == null ? "" : dataInfo);
        try {
            return date.truncatedTo(ChronoUnit.SECONDS) + "|" + session + "|" + severity + "|" + HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private boolean isAlreadyTransferred(LgpReader.Record record) {
        if (record.date().isBefore(windowStart(position.resyncDate()))) {
            return true; // с более старыми записями сверять нечем, см. предупреждение в resync
        }
        String key = key(record.date(), record.session(), record.severity(), record.comment(), record.dataInfo());
        Integer left = transferred.get(key);
        if (left == null) {
            return false;
        }
        // Одинаковые события в одну секунду бывают, поэтому пропускается столько, сколько уже перенесено
        transferred.computeIfPresent(key, (k, count) -> count == 1 ? null : count - 1);
        return true;
    }

    /** Следующие записи журнала. Пустой список - новых записей пока нет. */
    List<EventRow> nextBatch(int limit) throws IOException {
        List<EventRow> rows = new ArrayList<>();
        long bytes = 0;
        LgpReader.Record last = null;
        while (position != null) {
            if (reader == null && !openCurrent()) {
                break;
            }
            LgpReader.Record record = rows.size() < limit && bytes < MAX_BATCH_BYTES ? reader.next() : null;
            if (record == null && rows.size() < limit && bytes < MAX_BATCH_BYTES && last == null) {
                String next = nextFile(position.file());
                // Последние записи могли появиться в файле уже после его конца, но до появления следующего
                record = next == null ? null : reader.next();
                if (record == null) {
                    if (next == null || !isReadyToSwitch(next)) {
                        reportDamagedEnd();
                        position = reader.hasTail() ? position : position.withAtEnd();
                        break;
                    }
                    if (reader.hasTail()) {
                        log.warn("Skipped {} bytes of an unfinished record at the end of the journal file '{}', offset {}.",
                                reader.size() - position.offset(), position.file(), position.offset());
                    }
                    switchTo(next);
                    continue;
                }
            }
            if (record == null) {
                break;
            }
            last = record;
            boolean resync = position.resyncDate() != null;
            if (resync && record.date().isAfter(position.resyncDate().plus(CLOCK_CHANGE))) {
                resync = false; // дальше уже перенесенного быть не может
                transferred = Map.of();
            }
            if (!resync || !isAlreadyTransferred(record)) {
                rows.add(record.toRow(++lastRowId));
                bytes += record.end() - record.start();
            }
            LocalDateTime lastDate = position.lastDate() == null || record.date().isAfter(position.lastDate())
                    ? record.date() : position.lastDate();
            position = new TextPosition(position.journalId(), position.file(), record.end(), record.start(), null,
                    lastDate, false, resync ? position.resyncDate() : null);
        }
        if (last != null) {
            position = new TextPosition(position.journalId(), position.file(), last.end(), last.start(),
                    reader.hash(last.start(), last.end()), position.lastDate(), false, position.resyncDate());
        }
        return rows;
    }

    /** Открывает файл текущей позиции; если его уже нет - следующий. */
    private boolean openCurrent() throws IOException {
        while (true) {
            Path file = dir.resolve(position.file());
            boolean missing = position.file().isEmpty() || !Files.exists(file);
            if (!missing) {
                LgpReader opened;
                try {
                    opened = LgpReader.open(file);
                } catch (NoSuchFileException e) {
                    continue; // удален только что
                }
                if (opened == null) {
                    if (nextFile(position.file()) == null) {
                        return false; // шапка еще не дописана
                    }
                    reportOnce(position.file(), "Journal file '{}' is empty, it is skipped.");
                } else if (opened.journalId().equals(position.journalId())) {
                    reader = opened;
                    reader.seek(Math.max(position.offset(), reader.firstRecordOffset()));
                    return true;
                }
                if (opened != null) {
                    opened.close();
                    reportOnce(position.file(), "Journal file '{}' belongs to another journal, it is skipped.");
                }
            } else if (isReadFileMissing()) {
                return false; // удален только что; решение примет resolve в следующем цикле
            }
            String next = nextFile(position.file());
            if (next == null) {
                return false;
            }
            switchTo(next);
        }
    }

    private void switchTo(String next) throws IOException {
        close();
        log.info("Journal file {} is finished, continuing with {}.", position.file(), next);
        position = TextPosition.startOf(position.journalId(), next, position.lastDate(), position.resyncDate());
    }

    /**
     * В только что закрытый файл 1С может дописать последние записи, поэтому сразу после его смены ждем, пока размер
     * перестанет меняться. Для прошлых файлов ожидания нет.
     */
    private boolean isReadyToSwitch(String next) throws IOException {
        if (nextFile(next) != null) {
            return true;
        }
        long size = reader.size();
        if (!position.file().equals(memory.switchFrom) || size != memory.switchSize) {
            memory.switchFrom = position.file();
            memory.switchSize = size;
            memory.switchSince = System.nanoTime();
        }
        return System.nanoTime() - memory.switchSince >= settleTime.toNanos();
    }

    private void reportDamagedEnd() {
        if (reader.isDamaged()) {
            reportOnce(position.file() + position.offset(), "Damaged record in the journal file '" + position.file()
                    + "' at offset " + position.offset() + ", waiting for the next intact record.");
        }
    }

    /** Одно и то же состояние повторяется в каждом цикле, а в лог нужно один раз. */
    private void reportOnce(String key, String message) {
        if (!(key + message).equals(memory.reported)) {
            memory.reported = key + message;
            log.warn(message, key);
        }
    }

    private LgpReader open(String file) throws IOException {
        LgpReader opened = LgpReader.open(dir.resolve(file));
        if (opened != null && !opened.journalId().equals(memory.codes.journalId())) {
            opened.close();
            return null;
        }
        return opened;
    }

    private List<String> files() throws IOException {
        try (Stream<Path> list = Files.list(dir)) {
            return list.map(path -> path.getFileName().toString()).filter(name -> fileDate(name) != null).sorted().toList();
        }
    }

    private String nextFile(String current) throws IOException {
        return files().stream().filter(name -> name.compareTo(current) > 0).findFirst().orElse(null);
    }

    /** null - это не файл журнала. */
    private static LocalDateTime fileDate(String name) {
        if (name.length() != FILE_DATE_LENGTH + 4 || !name.toLowerCase(java.util.Locale.ROOT).endsWith(".lgp")) {
            return null;
        }
        try {
            return LocalDateTime.parse(name.substring(0, FILE_DATE_LENGTH), FILE_DATE);
        } catch (DateTimeException e) {
            return null;
        }
    }

    /** Сохраняет точку продолжения. Фиксирует транзакцию вызывающий код - вместе с самими записями. */
    void save(Connection conn) throws SQLException {
        new SyncState(lastRowId, 0, null, null, generation, lgf.toString()).save(conn);
        if (position != null) {
            position.save(conn);
        }
    }

    TextPosition position() {
        return position;
    }

    @Override
    public void close() throws IOException {
        if (reader != null) {
            reader.close();
            reader = null;
        }
    }
}
