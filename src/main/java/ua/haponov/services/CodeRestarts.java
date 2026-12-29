package ua.haponov.services;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

/**
 * Каким поколением кодов (см. LgfCodes) сделаны читаемые записи. Новые коды действуют с самой записи о сокращении.
 * <p>
 * Последняя запись о сокращении в журнале есть всегда, а более старые 1С при следующем сокращении может удалить.
 * Поэтому поколение отсчитывается с конца: сколько сокращений впереди, столько поколений еще не началось. Если
 * записей меньше, чем поколений, известны только границы: между ними поколение может быть любым.
 */
@Slf4j
final class CodeRestarts {

    private record Place(String file, long offset) {
        boolean isBefore(String otherFile, long otherOffset) {
            int order = file.compareTo(otherFile);
            return order < 0 || order == 0 && offset < otherOffset;
        }
    }

    private final Path dir;
    private final LgfCodes codes;
    private final Deque<Place> ahead = new ArrayDeque<>();
    /** Сколько поколений было в .lgf, когда искались границы; -1 - еще не искались. */
    private int restarts = -1;
    private int from;
    /** Записей о сокращении больше, чем поколений: ориентироваться на них нельзя. */
    private boolean unclear;
    private int waitingFor = -1;
    private long waitingSince;

    CodeRestarts(Path dir, LgfCodes codes) {
        this.dir = dir;
        this.codes = codes;
    }

    /** Первое поколение, к которому могут относиться следующие записи. Сохраняется вместе с позицией. */
    int from() {
        return from;
    }

    boolean isLocated() {
        return restarts == codes.restarts() && codes.isInUse();
    }

    /** Позиция сменилась не чтением: границы нужно искать заново. */
    void forget() {
        restarts = -1;
    }

    /**
     * Находит записи о сокращениях впереди.
     *
     * @param known    поколение, сохраненное вместе с позицией; null - неизвестно, нужно просмотреть весь журнал
     * @param returned позиция сдвинута назад, поэтому сохраненное поколение могло еще не начаться
     * @return false, если коды уже начались заново, а записи об этом пока нет: 1С сначала пишет справочники
     */
    boolean locate(TextPosition position, List<String> files, Integer known, boolean returned, Duration settleTime) throws IOException {
        int last = codes.restarts();
        if (known != null && known > last) {
            known = null; // справочники созданы заново
        }
        ahead.clear();
        int passed = 0;
        if (last > 0 && (known == null || returned || known < last)) {
            for (String file : files) {
                boolean current = file.equals(position.file());
                if (known != null && file.compareTo(position.file()) < 0) {
                    continue;
                }
                for (long offset : find(file, known != null && current ? position.offset() : 0, position.journalId())) {
                    if (new Place(file, offset).isBefore(position.file(), position.offset())) {
                        passed++;
                    } else {
                        ahead.add(new Place(file, offset));
                    }
                }
            }
        }
        int to = last - ahead.size();
        if (known != null && !returned && known < last && ahead.isEmpty() && !waited(last, settleTime)) {
            return false;
        }
        from = known == null ? passed : returned ? Math.min(known, to) : known;
        unclear = to < from || to < 0;
        if (unclear) {
            ahead.clear();
            from = 0;
            to = last;
        } else if (known == null && passed > 0 && ahead.isEmpty()) {
            from = to; // последняя запись о сокращении уже позади
        }
        restarts = last;
        codes.use(from, to);
        if (from < to) {
            log.warn("1C restarted the codes of the journal in '{}' {} times, but the place of some restarts is unknown. "
                    + "Names in the records before the next known restart may be wrong, and events excluded from the transfer "
                    + "are transferred if their code is ambiguous.", dir, last);
        }
        for (Place place : ahead) {
            log.info("1C restarted the codes of the journal in '{}': file {}, offset {}. Older records are read with the previous codes.",
                    dir, place.file(), place.offset());
        }
        return true;
    }

    private boolean waited(int restart, Duration settleTime) {
        if (waitingFor != restart) {
            waitingFor = restart;
            waitingSince = System.nanoTime();
        }
        return System.nanoTime() - waitingSince >= settleTime.toNanos();
    }

    private List<Long> find(String file, long offset, String journalId) throws IOException {
        try (LgpReader reader = LgpReader.open(dir.resolve(file))) {
            return reader == null || !reader.journalId().equals(journalId) ? List.of()
                    : reader.findReductions(offset, codes::isReductionCode);
        } catch (NoSuchFileException e) {
            return List.of(); // удален только что
        }
    }

    /** С этой записи действуют новые коды. */
    boolean isNext(String file, LgpReader.Record record) {
        while (!ahead.isEmpty() && ahead.peek().isBefore(file, record.start())) {
            ahead.remove(); // запись испорчена и пропущена; ее поколение началось
            pass();
        }
        return !ahead.isEmpty() && ahead.peek().equals(new Place(file, record.start()))
                || ahead.isEmpty() && !unclear && from < codes.restarts() && record.isReduction() && codes.isReductionCode(record.eventCode());
    }

    void start() {
        ahead.poll();
        pass();
    }

    private void pass() {
        int to = codes.restarts() - ahead.size();
        from = ahead.isEmpty() ? to : Math.min(from + 1, to);
        codes.use(from, to);
    }

    /** Журнал прочитан до конца: в следующих записях действуют последние значения. */
    void allRecordsRead() {
        if (ahead.isEmpty()) {
            from = codes.restarts();
            codes.use(from, from);
        }
        codes.allRecordsRead();
    }
}
