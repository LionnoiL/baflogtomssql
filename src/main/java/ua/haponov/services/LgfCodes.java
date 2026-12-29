package ua.haponov.services;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Справочники текстового журнала (1Cv8.lgf). Файл дописывается, поэтому читается только его новая часть.
 * <p>
 * При сокращении журнала 1С (8.3.18) начинает коды заново и дописывает их в тот же файл, начиная с самого события
 * сокращения. Поэтому значения делятся на поколения. Часть кодов 1С заново не объявляет, они действуют дальше:
 * значение кода берется из последнего поколения, где он есть. Какие поколения относятся к читаемым сейчас записям,
 * определяет CodeRestarts. Внутри поколения код может повториться, например после переименования объекта.
 */
@Slf4j
final class LgfCodes implements JournalCodes {

    /** Вид записи .lgf -> таблица справочника в журнале SQLite. */
    private static final Map<String, String> TABLES = Map.of("1", "UserCodes", "2", "ComputerCodes", "3", "AppCodes",
            "4", "EventCodes", "5", "MetadataCodes");

    static final String REDUCTION = "_$InfoBase$_.EventLogReduce";

    private static final class Generation {
        private final int reductionCode;
        private final Map<String, Map<Integer, Code>> codes = new HashMap<>();
        private final Map<Integer, Set<String>> events = new HashMap<>();

        private Generation(int reductionCode) {
            this.reductionCode = reductionCode;
        }
    }

    private final Path file;
    private final List<Generation> generations = new ArrayList<>();
    /** Последнее название объекта по uuid: у старого и нового кода одного объекта оно должно быть общим. */
    private final Map<String, String> names = new HashMap<>();
    private final Map<Integer, Set<String>> eventNames = new HashMap<>();
    /** Прежние значения элементов с кодом 1 после последнего события: если дальше сокращение, они уже из нового поколения. */
    private final Map<String, Optional<Code>> replaced = new HashMap<>();
    /** Поколения, к которым могут относиться читаемые сейчас записи. */
    private int from;
    private int to;
    private boolean inUse;
    private String journalId;
    private long offset;
    /** Последний прочитанный элемент: если он на месте, файл только дописан. */
    private byte[] lastElement = new byte[0];

    LgfCodes(Path file) {
        this.file = file;
    }

    /** @return были ли изменения */
    boolean refresh() throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            LgpReader.Header header = LgpReader.Header.read(channel);
            if (header == null) {
                throw new IOException("Journal file '" + file + "' has no header yet");
            }
            boolean appended = header.journalId().equals(journalId) && channel.size() >= offset
                    && Arrays.equals(lastElement, read(channel, offset - lastElement.length, lastElement.length));
            if (appended && channel.size() == offset) {
                return false;
            }
            if (!appended) {
                generations.clear();
                generations.add(new Generation(0));
                replaced.clear();
                from = 0;
                to = 0;
                inUse = false;
                names.clear();
                eventNames.clear();
                journalId = header.journalId();
                offset = header.length();
                lastElement = new byte[0];
            }
            return parse(read(channel, offset, (int) Math.min(channel.size() - offset, Integer.MAX_VALUE - 8))) || !appended;
        }
    }

    String journalId() {
        return journalId;
    }

    /** Сколько раз 1С начинала коды заново. */
    int restarts() {
        return generations.size() - 1;
    }

    /** Поколения выбраны и после этого файл не создавался заново. */
    boolean isInUse() {
        return inUse;
    }

    /** Может ли этот код означать сокращение, с которого начались новые коды. */
    boolean isReductionCode(int code) {
        return generations.stream().skip(1).anyMatch(generation -> generation.reductionCode == code);
    }

    /**
     * Какими кодами сделаны записи, которые читаются сейчас. Если поколение точно не известно, названия берутся
     * по последнему из возможных.
     *
     * @return изменились ли значения кодов
     */
    boolean use(int from, int to) {
        boolean changed = this.to != to;
        this.from = from;
        this.to = to;
        inUse = true;
        return changed;
    }

    @Override
    public List<Code> readCodes(String table, boolean withUuid) {
        Map<Integer, Code> codes = new TreeMap<>();
        for (Generation generation : generations.subList(0, to + 1)) {
            codes.putAll(generation.codes.getOrDefault(table, Map.of()));
        }
        return codes.values().stream()
                .map(code -> new Code(code.code(), names.getOrDefault(table + code.uuid(), code.name()), code.uuid()))
                .toList();
    }

    @Override
    public Set<String> eventNames(int code) {
        return eventNames.getOrDefault(code, Set.of());
    }

    /** Что код может означать в записях, которые читаются сейчас. Обычно значение одно; пусто - число неизвестно. */
    Set<String> possibleEventNames(int code) {
        Set<String> names = new LinkedHashSet<>();
        for (int last = from; last <= to; last++) {
            for (int i = last; i >= 0; i--) {
                Set<String> meanings = generations.get(i).events.get(code);
                if (meanings != null) {
                    names.addAll(meanings);
                    break;
                }
            }
        }
        return names;
    }

    /** Все записи прочитаны: в следующих действуют только последние значения кодов. */
    void allRecordsRead() {
        for (Generation generation : generations) {
            for (Set<String> meanings : generation.events.values()) {
                while (meanings.size() > 1) {
                    meanings.remove(meanings.iterator().next());
                }
            }
        }
    }

    private boolean parse(byte[] tail) {
        LgParser parser = new LgParser();
        int pos = 0;
        int done = 0;
        int damagedFrom = -1;
        while (pos < tail.length) {
            if (tail[pos] != '{') {
                pos++;
                continue;
            }
            LgParser.Status status = parser.parse(tail, pos, tail.length);
            if (status == LgParser.Status.COMPLETE) {
                if (damagedFrom >= 0) {
                    log.warn("Skipped {} damaged bytes of '{}' at offset {}.", pos - damagedFrom, file, offset + damagedFrom);
                    damagedFrom = -1;
                }
                add(parser);
                lastElement = Arrays.copyOfRange(tail, pos, parser.end());
                pos = parser.end();
                done = pos;
            } else {
                // Недописанный конец файла остается до следующего раза, испорченное место - до первой целой записи после него
                damagedFrom = damagedFrom < 0 ? pos : damagedFrom;
                pos = nextLine(tail, pos);
            }
        }
        offset += done;
        return done > 0;
    }

    private void add(LgParser parser) {
        String table = TABLES.get(parser.raw(0));
        int last = parser.count() - 1;
        if (table == null || last < 2 || !parser.isDigits(last)) {
            return; // серверы, порты и разделители не нужны
        }
        boolean hasUuid = last == 3;
        int name = hasUuid ? 2 : 1;
        if (parser.first(name) != '"') {
            return;
        }
        int code = Integer.parseInt(parser.raw(last));
        String uuid = hasUuid ? parser.raw(1) : null;
        if (hasUuid && !uuid.equals(DictionarySync.EMPTY_UUID)) {
            names.put(table + uuid, parser.string(name));
        }
        Code value = new Code(code, parser.string(name), uuid);
        if (table.equals("EventCodes")) {
            addEvent(value);
        } else {
            Code previous = put(generations.get(restarts()), table, value);
            if (code == 1) {
                replaced.putIfAbsent(table, Optional.ofNullable(previous));
            }
        }
    }

    private void addEvent(Code event) {
        String name = DictionarySync.eventName(event);
        if (REDUCTION.equals(name) && eventNames.containsKey(event.code())) {
            startGeneration(event.code());
        }
        replaced.clear();
        put(generations.get(restarts()), "EventCodes", event);
        String known = name == null ? DictionarySync.unknownEvent(event.code()) : name;
        for (Map<Integer, Set<String>> names : List.of(eventNames, generations.get(restarts()).events)) {
            Set<String> meanings = names.computeIfAbsent(event.code(), k -> new LinkedHashSet<>());
            meanings.remove(known); // последнее значение должно быть в конце
            meanings.add(known);
        }
    }

    /** Пользователь, компьютер и приложение самой записи о сокращении стоят в файле перед ее событием. */
    private void startGeneration(int reductionCode) {
        Generation previous = generations.get(restarts());
        Generation next = new Generation(reductionCode);
        replaced.forEach((table, old) -> {
            put(next, table, previous.codes.get(table).get(1));
            old.ifPresentOrElse(value -> put(previous, table, value), () -> previous.codes.get(table).remove(1));
        });
        generations.add(next);
    }

    private static Code put(Generation generation, String table, Code code) {
        return generation.codes.computeIfAbsent(table, t -> new HashMap<>()).put(code.code(), code);
    }

    private static int nextLine(byte[] bytes, int pos) {
        while (pos < bytes.length && bytes[pos] != '\n') {
            pos++;
        }
        return pos + 1;
    }

    private static byte[] read(FileChannel channel, long position, int length) throws IOException {
        ByteBuffer bytes = ByteBuffer.allocate(length);
        while (bytes.hasRemaining() && channel.read(bytes, position + bytes.position()) > 0) {
            // читаем до конца
        }
        return Arrays.copyOf(bytes.array(), bytes.position());
    }
}
