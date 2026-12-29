package ua.haponov.services;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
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
        private final CodeRestarts restarts;
        /** Где остановилось чтение: границы поколений кодов найдены для этого места. */
        private TextPosition readTo;
        private String switchFrom;
        private long switchSize;
        private long switchSince;
        private String reported;
        private TextPosition windowStart;
        /** Незаконченная сверка с уже перенесенным и место, где она остановилась. */
        private TransferredEvents unfinished;
        private TextPosition unfinishedAt;
        Memory(Path lgf) {
            this.codes = new LgfCodes(lgf);
            this.restarts = new CodeRestarts(lgf.toAbsolutePath().normalize().getParent(), codes);
        }
    }

    private interface FileChange {
        void save(Connection conn) throws SQLException;
    }

    private static final DateTimeFormatter FILE_DATE = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final int FILE_DATE_LENGTH = 14;
    /** Во сколько раз больше записей, чем переносится за один раз, можно прочитать, если остальные пропускаются. */
    static final int READ_LIMIT = 20;
    /** Более ранние даты не помещаются в тип DATETIME, который нужен вычисляемым колонкам MS SQL. */
    static final int MIN_YEAR = 1753;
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
    /** Что записать в JournalFiles вместе с позицией. */
    private final List<FileChange> fileChanges = new ArrayList<>();
    private boolean codesChanged;
    /** Позиция сдвинута назад для сверки. */
    private boolean returned;
    /** Не null, пока записи сверяются с уже перенесенными. */
    private TransferredEvents transferred;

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

    /** @return появились ли новые значения справочников после прошлого вызова */
    boolean codesChanged() {
        boolean changed = codesChanged;
        codesChanged = false;
        return changed;
    }

    /**
     * Находит, откуда продолжать.
     *
     * @throws JournalChangedException если путь к журналу другой и не видно, что журнал прежний
     */
    void resolve(Connection conn) throws SQLException, IOException {
        memory.codes.refresh();
        TransferredEvents unfinished = memory.unfinished;
        TextPosition unfinishedAt = memory.unfinishedAt;
        TextPosition readTo = memory.readTo;
        memory.readTo = null;
        memory.unfinished = null; // при ошибке в этом цикле сверку придется начать сначала
        SyncState stored = SyncState.load(conn);
        position = TextPosition.load(conn);
        lastRowId = Math.max(SyncState.maxTargetRowId(conn),
                stored == null ? 0 : stored.lastSourceRowId() + stored.rowIdOffset());
        generation = stored == null ? 0 : stored.generation();

        boolean moved = stored != null && stored.sourcePath() != null && !SyncState.samePath(stored.sourcePath(), lgf.toString());
        // Записи могли быть прочитаны, но все пропущены по настройке: тогда продолжаем как обычно
        boolean nothingTransferred = lastRowId == 0 && (moved || position == null || position.lastDate() == null);
        if (nothingTransferred) {
            if (position == null || moved || !isValid(false)) {
                position = null;
                findStart(conn);
            }
        } else if (position == null) {
            // Раньше эта база переносилась из журнала SQLite
            LocalDateTime last = lastTransferred(stored, conn);
            if (moved) {
                throw new JournalChangedException(new JournalChange(stored.sourcePath(), lgf.toString(), TransferredEvents.windowStart(last)));
            }
            resync(conn, last, "the journal format has changed");
        } else {
            boolean sameJournal = isValid(moved);
            if (moved && !sameJournal) {
                throw new JournalChangedException(
                        new JournalChange(stored.sourcePath(), lgf.toString(), TransferredEvents.windowStart(position.lastDate())));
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
            } else if (position.resyncDate() != null && unfinished != null && position.isSamePlace(unfinishedAt)) {
                transferred = unfinished; // сверка продолжается с того же места
            } else if (position.resyncDate() != null) {
                startResync(conn, position.resyncDate()); // прошлый раз сверка не закончилась
            }
        }
        if (position != null && (readTo == null || !position.isSamePlace(readTo))) {
            memory.restarts.forget();
        }
        if (generation == 0 && fileChanges.isEmpty() && transferred == null) {
            findEarlierFiles(conn);
        }
        locateCodes();
        if (stored == null || moved || stored.sourcePath() == null) {
            save(conn);
        }
    }

    /** Записи, возможно, есть, но читать их рано: еще не известно, какими кодами они сделаны. */
    boolean isWaiting() {
        return position != null && !memory.restarts.isLocated();
    }

    /** @return можно ли читать дальше: известно, какими кодами сделаны следующие записи */
    private boolean locateCodes() throws IOException {
        if (position == null || memory.restarts.isLocated()) {
            return true;
        }
        if (!memory.restarts.locate(position, files(), position.codes(), returned, settleTime)) {
            return false;
        }
        returned = false;
        codesChanged = true;
        return true;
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
        fileChanges.add(JournalFiles::reset);
        if (startDate == null) {
            position = TextPosition.startOf(id, files.get(0), null, null);
        } else {
            position = seek(startDate, null);
            log.info("Initial load starts from the records of {}: file {}, offset {}.", startDate, position.file(), position.offset());
        }
        beginFile();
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

    /** Запоминает, что файл текущей позиции будет прочитан с самого начала. */
    private void beginFile() {
        if (position.offset() == 0 && !position.file().isEmpty()) {
            String file = position.file();
            String journalId = position.journalId();
            fileChanges.add(conn -> JournalFiles.begin(conn, file, journalId));
        }
    }

    /**
     * Файлы, прочитанные до появления таблицы JournalFiles. Пока чтение ни разу не начиналось заново, записи переносились
     * подряд: все, что не раньше первой перенесенной записи и до позиции, прочитано.
     */
    private void findEarlierFiles(Connection conn) throws SQLException, IOException {
        if (position == null || !JournalFiles.isFromEarlierVersion(conn)) {
            return;
        }
        LocalDateTime first = firstTransferred(conn);
        for (String name : first == null ? List.<String>of() : files()) {
            if (name.compareTo(position.file()) > 0) {
                break;
            }
            try (LgpReader file = open(name)) {
                LgpReader.Record record = file == null ? null : file.next();
                if (record != null && !record.date().isBefore(first)) {
                    JournalFiles.begin(conn, name, position.journalId());
                    if (!name.equals(position.file())) {
                        JournalFiles.finish(conn, name, position.journalId(), file.size());
                    }
                }
            } catch (NoSuchFileException e) {
                // удален только что
            }
        }
        JournalFiles.markKnown(conn);
    }

    private static LocalDateTime firstTransferred(Connection conn) throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement("SELECT TOP 1 event_date FROM EventLogSync ORDER BY row_id");
             ResultSet rs = stmt.executeQuery()) {
            return rs.next() ? rs.getObject(1, LocalDateTime.class) : null;
        }
    }

    private static TextPosition after(TextPosition start, LgpReader file, LgpReader.Record record) throws IOException {
        return record == null ? start : new TextPosition(start.journalId(), start.file(), record.end(), record.start(),
                file.hash(record.start(), record.end()), start.lastDate(), false, start.resyncDate(), start.codes());
    }

    private void resync(Connection conn, LocalDateTime last, String reason) throws SQLException, IOException {
        generation++;
        if (position == null || !position.journalId().equals(memory.codes.journalId())) {
            fileChanges.add(JournalFiles::reset);
        }
        memory.windowStart = null;
        log.warn("1C journal '{}': {}. Last transferred record is dated {}. Continuing with the records since {}; "
                        + "those already transferred are skipped, older records that were not transferred will not be loaded.",
                lgf, reason, last, TransferredEvents.windowStart(last));
        startResync(conn, last);
        SourceCleanup.discardPending(conn); // относится к прежнему журналу SQLite
        save(conn);
    }

    private void startResync(Connection conn, LocalDateTime last) throws SQLException, IOException {
        TextPosition start = memory.windowStart;
        if (start == null || !last.equals(start.resyncDate()) || !Files.exists(dir.resolve(start.file()))) {
            if (files().isEmpty()) {
                start = new TextPosition(memory.codes.journalId(), "", 0, 0, null, last, true, last, null);
            } else {
                start = seek(TransferredEvents.windowStart(last), last);
                memory.windowStart = start;
            }
        }
        // В новом журнале коды другие, а в прежнем поколение точно не новее сохраненного
        boolean sameCodes = position != null && position.codes() != null && position.journalId().equals(memory.codes.journalId());
        position = sameCodes ? start.withCodes(position.codes()) : start;
        beginFile();
        returned = true;
        memory.restarts.forget();
        transferred = new TransferredEvents(last, conn);
    }

    private static LocalDateTime lastTransferred(SyncState stored, Connection conn) throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement("SELECT MAX(event_date) FROM EventLogSync");
             ResultSet rs = stmt.executeQuery()) {
            rs.next();
            LocalDateTime transferred = rs.getTimestamp(1) == null ? null : rs.getTimestamp(1).toLocalDateTime();
            // Последние строки могли быть пропущены по настройке или уже удалены очисткой MS SQL
            LocalDateTime read = stored == null || stored.maxTicks() == null ? null
                    : LogMigrationService.convertTicks(stored.maxTicks());
            if (transferred == null) {
                return read == null ? LocalDateTime.now() : read;
            }
            return read != null && read.isAfter(transferred) ? read : transferred;
        }
    }

    /**
     * Следующие записи журнала без пропущенных по настройке. Пустой список - новых записей нет или все они пропущены:
     * тогда позиция все равно сдвигается.
     */
    List<EventRow> nextBatch(int limit, EventFilter filter) throws IOException {
        List<EventRow> rows = new ArrayList<>();
        long bytes = 0;
        long read = 0;
        LgpReader.Record last = null;
        if (!locateCodes()) {
            return rows;
        }
        while (position != null && rows.size() < limit && bytes < MAX_BATCH_BYTES && read < (long) limit * READ_LIMIT) {
            if (reader == null && !openCurrent()) {
                break;
            }
            List<LgpReader.Record> records = read(LogMigrationService.readSize(limit, rows.size()));
            if (records.isEmpty()) {
                if (last != null) {
                    break;
                }
                String next = nextFile(position.file());
                if (next != null) {
                    // Последние записи могли появиться в файле уже после его конца, но до появления следующего
                    records = read(limit);
                }
                if (records.isEmpty()) {
                    if (next == null || !isReadyToSwitch(next)) {
                        reportDamagedEnd();
                        if (!reader.hasTail()) {
                            position = position.withAtEnd();
                            if (next == null) {
                                memory.restarts.allRecordsRead();
                            }
                        }
                        break;
                    }
                    if (reader.hasTail()) {
                        log.warn("Skipped {} bytes of an unfinished record at the end of the journal file '{}', offset {}.",
                                reader.size() - position.offset(), position.file(), position.offset());
                    } else {
                        String file = position.file();
                        String journalId = position.journalId();
                        long size = reader.size();
                        fileChanges.add(conn -> JournalFiles.finish(conn, file, journalId, size));
                    }
                    switchTo(next);
                    continue;
                }
            }
            // После чтения записей: значения справочников 1С пишет раньше, чем записи с ними
            codesChanged |= memory.codes.refresh();
            if (!memory.restarts.isLocated()) {
                // Коды только что начались заново: прочитанное могло быть сделано и новыми
                reader.seek(Math.max(position.offset(), reader.firstRecordOffset()));
                if (last != null || !locateCodes()) {
                    break;
                }
                continue;
            }
            int sameCodes = 0;
            while (sameCodes < records.size() && !memory.restarts.isNext(position.file(), records.get(sameCodes))) {
                sameCodes++;
            }
            if (sameCodes == 0) {
                if (last != null) {
                    reader.seek(position.offset());
                    break; // в пачке все записи должны быть с одними кодами
                }
                memory.restarts.start();
                codesChanged = true;
                sameCodes = 1;
            }
            if (sameCodes < records.size()) {
                records = records.subList(0, sameCodes);
                reader.seek(records.get(sameCodes - 1).end());
            }
            read += records.size();
            last = records.get(records.size() - 1);
            LocalDateTime lastDate = position.lastDate();
            for (LgpReader.Record record : records) {
                EventRow row = record.toRow(lastRowId + 1);
                if (transferred != null && transferred.isAfterWindow(row.date())) {
                    transferred = null; // дальше уже перенесенного быть не может
                }
                if (isNew(row, filter)) {
                    rows.add(row);
                    lastRowId++;
                    bytes += record.end() - record.start();
                }
                lastDate = lastDate == null || record.date().isAfter(lastDate) ? record.date() : lastDate;
            }
            position = new TextPosition(position.journalId(), position.file(), last.end(), last.start(), null,
                    lastDate, false, transferred == null ? null : position.resyncDate(), position.codes());
        }
        if (last != null) {
            position = new TextPosition(position.journalId(), position.file(), last.end(), last.start(),
                    reader.hash(last.start(), last.end()), position.lastDate(), false, position.resyncDate(), position.codes());
        }
        if (position != null && memory.restarts.isLocated()) {
            position = position.withCodes(memory.restarts.from());
        }
        return rows;
    }

    private List<LgpReader.Record> read(int limit) throws IOException {
        List<LgpReader.Record> records = new ArrayList<>();
        long bytes = 0;
        LgpReader.Record record;
        while (records.size() < limit && bytes < MAX_BATCH_BYTES && (record = reader.next()) != null) {
            records.add(record);
            bytes += record.end() - record.start();
        }
        return records;
    }

    private boolean isNew(EventRow row, EventFilter filter) {
        if (row.date().getYear() < MIN_YEAR) {
            log.warn("Skipped an empty record dated {} in the journal file '{}': 1C leaves such records after a repeated reduction.",
                    row.date(), position.file());
            return false;
        }
        Set<String> names = memory.codes.possibleEventNames(row.eventCode());
        if (transferred != null && transferred.contains(row, memory.codes.eventNames(row.eventCode()))) {
            return false;
        }
        return !filter.skips(names, row.date()) && (transferred == null || !transferred.wasSkipped(row, names));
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
        Integer codes = position.codes();
        log.info("Journal file {} is finished, continuing with {}.", position.file(), next);
        position = TextPosition.startOf(position.journalId(), next, position.lastDate(), position.resyncDate());
        position = codes == null ? position : position.withCodes(codes);
        beginFile();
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
    static LocalDateTime fileDate(String name) {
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
        for (FileChange change : fileChanges) {
            change.save(conn);
        }
        fileChanges.clear();
    }

    /** Цикл закончен без ошибок, все прочитанное сохранено. */
    void finished() {
        memory.unfinished = transferred;
        memory.unfinishedAt = position;
        memory.readTo = position;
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
