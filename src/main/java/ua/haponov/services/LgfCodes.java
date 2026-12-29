package ua.haponov.services;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Справочники текстового журнала (1Cv8.lgf). Файл дописывается, поэтому читается только его новая часть.
 * Код может повториться: после переименования объекта или когда 1С начала коды заново. Действует последнее значение.
 */
@Slf4j
final class LgfCodes implements JournalCodes {

    /** Вид записи .lgf -> таблица справочника в журнале SQLite. */
    private static final Map<String, String> TABLES = Map.of("1", "UserCodes", "2", "ComputerCodes", "3", "AppCodes",
            "4", "EventCodes", "5", "MetadataCodes");

    private final Path file;
    private final Map<String, Map<Integer, Code>> codes = new TreeMap<>();
    /** Последнее название объекта по uuid: у старого и нового кода одного объекта оно должно быть общим. */
    private final Map<String, String> names = new HashMap<>();
    private final Map<Integer, Set<String>> eventNames = new HashMap<>();
    /** То же, но без названий, которые в еще не прочитанных записях встретиться не могут. */
    private final Map<Integer, Set<String>> possibleEventNames = new HashMap<>();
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
                codes.clear();
                names.clear();
                eventNames.clear();
                possibleEventNames.clear();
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

    @Override
    public List<Code> readCodes(String table, boolean withUuid) {
        return codes.getOrDefault(table, Map.of()).values().stream()
                .map(code -> new Code(code.code(), names.getOrDefault(table + code.uuid(), code.name()), code.uuid()))
                .toList();
    }

    @Override
    public Set<String> eventNames(int code) {
        return eventNames.getOrDefault(code, Set.of());
    }

    /**
     * Что код может означать в записях, которые читаются сейчас. После сокращения 1С начинает коды заново, и по старым
     * записям не видно, какое из значений верное. Поэтому возвращаются все, пока журнал не прочитан до конца.
     */
    Set<String> possibleEventNames(int code) {
        return possibleEventNames.getOrDefault(code, Set.of());
    }

    /** Все записи прочитаны: в следующих действуют только последние значения кодов. */
    void allRecordsRead() {
        for (Set<String> meanings : possibleEventNames.values()) {
            while (meanings.size() > 1) {
                meanings.remove(meanings.iterator().next());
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
        codes.computeIfAbsent(table, t -> new TreeMap<>())
                .put(code, new Code(code, parser.string(name), uuid));
        if (table.equals("EventCodes")) {
            String event = DictionarySync.eventName(new Code(code, parser.string(name), null));
            for (Map<Integer, Set<String>> known : List.of(eventNames, possibleEventNames)) {
                Set<String> meanings = known.computeIfAbsent(code, k -> new LinkedHashSet<>());
                meanings.remove(event); // последнее значение должно быть в конце
                meanings.add(event == null ? DictionarySync.unknownEvent(code) : event);
            }
        }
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
