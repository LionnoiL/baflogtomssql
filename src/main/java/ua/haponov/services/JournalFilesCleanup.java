package ua.haponov.services;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.actuate.health.Status;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import ua.haponov.bases.BaseRemoved;
import ua.haponov.bases.BasesHealth;
import ua.haponov.bases.InfoBase;
import ua.haponov.bases.JournalPath;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Удаляет из текстового журнала 1С старые файлы, целиком перенесенные в MS SQL. Отдельные записи из .lgp вырезать нельзя.
 * <p>
 * Удаление необратимо, поэтому при любом сомнении файл остается. Файл с записью о сокращении журнала не удаляется никогда:
 * по таким записям CodeRestarts определяет, какими кодами сделаны остальные, и понадобиться они могут даже после потери
 * базы MS SQL. Вызывается в том же потоке, что и перенос, сразу после него: позиция за это время измениться не может.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class JournalFilesCleanup {

    /** @param reason ключ status.files.kept.* */
    public record Kept(String file, String reason) {
    }

    public record Deleted(String file, long size, LocalDateTime firstDate, LocalDateTime lastDate, LocalDateTime time) {
    }

    /**
     * @param files            число файлов .lgp; null - журнал в формате SQLite
     * @param notTransferred   сколько файлов до позиции переноса прочитаны не целиком или не читались
     * @param lastDeleted      null - сервис ничего не удалял
     */
    public record Journal(long size, Integer files, int notTransferred, long notTransferredSize, Deleted lastDeleted) {
    }

    /** @param code ключ status.files.problem.* */
    public record Problem(LocalDateTime time, String code, String file) {
    }

    /** Результат просмотра файла: пока он не изменился, читать его снова незачем. */
    private record Scan(long size, FileTime modified, String journalId, LocalDateTime firstDate, LocalDateTime lastDate,
                        boolean reduction, boolean damaged) {
        boolean isOf(BasicFileAttributes file) {
            return size == file.size() && modified.equals(file.lastModifiedTime());
        }
    }

    private static final class Memory {
        private final Map<String, Scan> scans = new HashMap<>();
        private final Map<String, Long> warnedAt = new HashMap<>();
        private boolean deleted;
        private volatile Problem problem;
        private volatile List<Kept> kept = List.of();
        private volatile Journal journal;
    }

    private static final Pattern FILE_NAME = Pattern.compile("\\d{14}\\.lgp");
    private static final long WARNING_INTERVAL_NANOS = Duration.ofDays(1).toNanos();

    private final DataSource dataSource;
    private final SettingsService settings;
    private final BasesHealth health;
    private final TransferStatus transfer;
    private final Map<String, Memory> memory = new ConcurrentHashMap<>();

    /** Сведения о папке журнала; null - еще не собраны. */
    public Journal journal(String baseId) {
        return memory(baseId).journal;
    }

    /** Почему не удалось последнее удаление; null - все в порядке. */
    public Problem problem(String baseId) {
        return memory(baseId).problem;
    }

    /** Файлы старше срока, которые сервис решил не удалять. */
    public List<Kept> kept(String baseId) {
        return memory(baseId).kept;
    }

    private Memory memory(String baseId) {
        return memory.computeIfAbsent(baseId, id -> new Memory());
    }

    @EventListener
    void forget(BaseRemoved base) {
        memory.remove(base.id());
    }

    /**
     * Удаляет файлы базы, выбранной в BaseContext. За один вызов просматривает не больше одного нового файла, чтобы не
     * задерживать перенос. Ошибки на перенос и состояние базы не влияют.
     */
    public void clean(InfoBase base) {
        Memory known = memory(base.id());
        Problem[] problem = new Problem[1];
        try {
            if (!isReady(base)) {
                return;
            }
            JournalPath journal = JournalPath.of(base.sqlitePath());
            if (!journal.text() || !settings.isJournalFilesCleanupEnabled()) {
                known.problem = null;
                known.kept = List.of();
                return;
            }
            clean(base, journal.file().toAbsolutePath().normalize(), known, problem);
        } catch (Exception e) {
            if (Thread.currentThread().isInterrupted()) {
                return; // сервис останавливается
            }
            log.debug("Cleanup of the journal files failed", e);
            problem[0] = report(known, e instanceof IOException io ? code(io) : "failed", "", e);
        }
        known.problem = problem[0];
        if (known.deleted) {
            known.deleted = false;
            inspect(base); // иначе удаленный файл еще минуту был бы виден в состоянии
        }
    }

    private boolean isReady(InfoBase base) {
        return health.status(base).equals(Status.UP) && transfer.of(base.id()).phase() == TransferStatus.Phase.UP_TO_DATE;
    }

    private void clean(InfoBase base, Path lgf, Memory known, Problem[] problem) throws SQLException, IOException {
        Path dir = lgf.getParent();
        List<Kept> kept = new ArrayList<>();
        try (Connection conn = dataSource.getConnection()) {
            TextPosition position = TextPosition.load(conn);
            SyncState state = SyncState.load(conn);
            if (position == null || position.resyncDate() != null || state == null || state.sourcePath() == null
                    || !SyncState.samePath(state.sourcePath(), lgf.toString())) {
                return;
            }
            Map<String, JournalFiles.Entry> entries = JournalFiles.load(conn);
            finishInterrupted(conn, dir, entries, known, problem);

            List<String> names = names(dir);
            known.scans.keySet().retainAll(names);
            int days = settings.getJournalFilesDays();
            LocalDateTime cutoff = LocalDateTime.now().minusDays(days);
            for (String name : names) {
                if (Thread.currentThread().isInterrupted() || name.compareTo(position.file()) >= 0
                        || name.equals(names.get(names.size() - 1))) {
                    break;
                }
                JournalFiles.Entry entry = entries.get(name);
                LocalDateTime started = TextJournal.fileDate(name);
                if (started == null || !started.isBefore(cutoff) || entry == null || !entry.isRead()
                        || !entry.journalId().equals(position.journalId())) {
                    continue;
                }
                BasicFileAttributes file = attributes(dir.resolve(name));
                if (file == null) {
                    continue;
                }
                if (!file.isRegularFile() || file.size() != entry.readSize()) {
                    kept.add(new Kept(name, "changed"));
                    continue;
                }
                Scan scan = known.scans.get(name);
                boolean scanned = false;
                if (scan == null || !scan.isOf(file)) {
                    try {
                        scan = scan(dir.resolve(name), lgf, file);
                    } catch (NoSuchFileException e) {
                        continue; // только что удален средствами 1С
                    } catch (IOException e) {
                        if (Thread.currentThread().isInterrupted()) {
                            return;
                        }
                        problem[0] = report(known, code(e), name, e);
                        continue;
                    }
                    known.scans.put(name, scan);
                    scanned = true;
                }
                if (scan.damaged()) {
                    kept.add(new Kept(name, "damaged"));
                } else if (scan.lastDate() != null && scan.lastDate().isBefore(cutoff) && position.journalId().equals(scan.journalId())) {
                    if (scan.reduction()) {
                        kept.add(new Kept(name, "reduction"));
                    } else if (!isStillAllowed(base, days)) {
                        return; // просмотр файла мог быть долгим, за это время настройку могли выключить
                    } else {
                        Problem failed = delete(conn, dir, name, scan, days, known);
                        problem[0] = failed == null ? problem[0] : failed;
                    }
                }
                if (scanned) {
                    break;
                }
            }
        }
        known.kept = List.copyOf(kept);
    }

    private boolean isStillAllowed(InfoBase base, int days) {
        return isReady(base) && settings.isJournalFilesCleanupEnabled() && settings.getJournalFilesDays() == days;
    }

    private static Scan scan(Path path, Path lgf, BasicFileAttributes file) throws IOException {
        LgfCodes codes = new LgfCodes(lgf);
        codes.refresh();
        try (LgpReader reader = LgpReader.open(path)) {
            if (reader == null) {
                return new Scan(file.size(), file.lastModifiedTime(), null, null, null, false, true);
            }
            LocalDateTime first = null;
            LocalDateTime last = null;
            boolean reduction = false;
            LgpReader.Record record;
            while ((record = reader.next()) != null) {
                if (record.date().getYear() < TextJournal.MIN_YEAR) {
                    continue; // пустая запись, которую 1С оставляет после повторного сокращения
                }
                first = first == null || record.date().isBefore(first) ? record.date() : first;
                last = last == null || record.date().isAfter(last) ? record.date() : last;
                reduction |= record.isReduction() && (codes.isReductionCode(record.eventCode())
                        || codes.eventNames(record.eventCode()).contains(LgfCodes.REDUCTION));
            }
            return new Scan(file.size(), file.lastModifiedTime(), reader.journalId(), first, last, reduction,
                    reader.hasTail() || reader.isDamaged() || reader.hasSkipped());
        }
    }

    /** @return причина, если удалить не удалось */
    private Problem delete(Connection conn, Path dir, String name, Scan scan, int days, Memory known) throws SQLException {
        Path path = dir.resolve(name);
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        JournalFiles.update(conn, "UPDATE JournalFiles SET delete_started = ?, first_date = ?, last_date = ? WHERE file_name = ?",
                now, scan.firstDate(), scan.lastDate(), name);
        try {
            BasicFileAttributes file = attributes(path);
            if (file == null) {
                throw new NoSuchFileException(name);
            }
            if (!file.isRegularFile() || !scan.isOf(file)) {
                cancel(conn, name);
                return null; // изменился после просмотра
            }
            Files.delete(path);
        } catch (NoSuchFileException e) {
            JournalFiles.update(conn, "DELETE FROM JournalFiles WHERE file_name = ?", name); // удален средствами 1С
            return null;
        } catch (IOException e) {
            cancel(conn, name);
            return report(known, code(e), name, e);
        }
        log.info("Deleted the journal file '{}': {} bytes, records from {} to {}, all of them are transferred and older than {} days.",
                path, scan.size(), scan.firstDate(), scan.lastDate(), days);
        markDeleted(conn, name, now);
        known.deleted = true;
        return deleteIndex(conn, dir, name, known);
    }

    private static void cancel(Connection conn, String name) throws SQLException {
        JournalFiles.update(conn, "UPDATE JournalFiles SET delete_started = NULL WHERE file_name = ?", name);
    }

    private static void markDeleted(Connection conn, String name, LocalDateTime time) throws SQLException {
        JournalFiles.update(conn, "UPDATE JournalFiles SET deleted_at = ?, index_left = 1 WHERE file_name = ?", time, name);
    }

    /** Файл .lgx без своего .lgp никому не нужен, но появиться может и новый .lgp с тем же именем. */
    private Problem deleteIndex(Connection conn, Path dir, String name, Memory known) throws SQLException {
        String index = name.substring(0, name.length() - 1) + "x";
        try {
            BasicFileAttributes file = attributes(dir.resolve(index));
            if (file != null && file.isRegularFile() && attributes(dir.resolve(name)) == null) {
                Files.deleteIfExists(dir.resolve(index));
            }
        } catch (IOException e) {
            return report(known, code(e), index, e);
        }
        JournalFiles.update(conn, "UPDATE JournalFiles SET index_left = 0 WHERE file_name = ?", name);
        return null;
    }

    /** Доделывает то, что прервано сбоем: между удалением .lgp, записью об этом и удалением .lgx. */
    private void finishInterrupted(Connection conn, Path dir, Map<String, JournalFiles.Entry> entries, Memory known,
                                   Problem[] problem) throws SQLException, IOException {
        for (JournalFiles.Entry entry : entries.values()) {
            if (!FILE_NAME.matcher(entry.name()).matches()) {
                continue;
            }
            boolean indexLeft = entry.indexLeft();
            if (entry.deleting() != null && entry.deletedAt() == null) {
                if (attributes(dir.resolve(entry.name())) != null) {
                    cancel(conn, entry.name());
                    continue;
                }
                markDeleted(conn, entry.name(), entry.deleting());
                indexLeft = true;
            }
            if (indexLeft) {
                Problem failed = deleteIndex(conn, dir, entry.name(), known);
                problem[0] = failed == null ? problem[0] : failed;
            }
        }
    }

    /** Собирает сведения о журнале базы, выбранной в BaseContext. Чего узнать не удалось, остается прежним. */
    public void inspect(InfoBase base) {
        Memory known = memory(base.id());
        try {
            JournalPath journal = JournalPath.of(base.sqlitePath());
            if (!journal.text()) {
                known.journal = new Journal(Files.size(journal.file()), null, 0, 0, null);
                return;
            }
            Path dir = journal.file().toAbsolutePath().normalize().getParent();
            TextPosition position;
            Map<String, JournalFiles.Entry> entries;
            Deleted lastDeleted;
            try (Connection conn = dataSource.getConnection()) {
                position = TextPosition.load(conn);
                entries = JournalFiles.load(conn);
                lastDeleted = lastDeleted(entries);
            }
            long size = 0;
            int files = 0;
            int notTransferred = 0;
            long notTransferredSize = 0;
            try (Stream<Path> list = Files.list(dir)) {
                for (Path path : (Iterable<Path>) list::iterator) {
                    String name = path.getFileName().toString();
                    BasicFileAttributes file = name.toLowerCase(java.util.Locale.ROOT).matches(".*\\.lg[fpx]") ? attributes(path) : null;
                    if (file == null) {
                        continue;
                    }
                    size += file.size();
                    if (TextJournal.fileDate(name) == null) {
                        continue;
                    }
                    files++;
                    JournalFiles.Entry entry = entries.get(name);
                    if (position != null && name.compareTo(position.file()) < 0 && (entry == null || !entry.isRead())) {
                        notTransferred++;
                        notTransferredSize += file.size();
                    }
                }
            }
            known.journal = new Journal(size, files, notTransferred, notTransferredSize, lastDeleted);
        } catch (Exception e) {
            log.debug("Cannot inspect the journal folder", e); // о недоступном журнале сообщает перенос
        }
    }

    private static Deleted lastDeleted(Map<String, JournalFiles.Entry> entries) {
        return entries.values().stream().filter(entry -> entry.deletedAt() != null)
                .max(java.util.Comparator.comparing(JournalFiles.Entry::deletedAt).thenComparing(JournalFiles.Entry::name))
                .map(entry -> new Deleted(entry.name(), entry.readSize() == null ? 0 : entry.readSize(), entry.firstDate(),
                        entry.lastDate(), entry.deletedAt()))
                .orElse(null);
    }

    private static List<String> names(Path dir) throws IOException {
        try (Stream<Path> list = Files.list(dir)) {
            return list.map(path -> path.getFileName().toString()).filter(name -> FILE_NAME.matcher(name).matches()).sorted().toList();
        }
    }

    /** Без перехода по ссылкам. null - файла нет. */
    private static BasicFileAttributes attributes(Path path) throws IOException {
        try {
            return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException e) {
            return null;
        }
    }

    private static String code(IOException e) {
        return e instanceof AccessDeniedException ? "no-access" : "busy";
    }

    /** Одна и та же причина попадает в лог не чаще раза в сутки. */
    private static Problem report(Memory known, String code, String file, Exception e) {
        long now = System.nanoTime();
        Long warned = known.warnedAt.get(code);
        if (warned == null || now - warned >= WARNING_INTERVAL_NANOS) {
            known.warnedAt.put(code, now);
            log.warn("Cannot delete old files of the 1C journal {}: {}. The transfer is not affected, the deletion will be repeated.", file, e.toString());
        }
        return new Problem(LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS), code, file);
    }
}
