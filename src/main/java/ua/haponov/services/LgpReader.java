package ua.haponov.services;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntPredicate;
import java.util.regex.Pattern;

/**
 * Последовательное чтение одного файла .lgp. В памяти держится только текущая часть файла.
 * FileChannel в Windows открывает файл с полным совместным доступом: 1С может писать, переименовать и удалить его.
 */
@Slf4j
final class LgpReader implements AutoCloseable {

    /** @param start начало записи в файле, @param end позиция сразу после нее */
    record Record(long start, long end, LocalDateTime date, int userCode, int eventCode, int computerCode, int appCode,
                  int metadataCode, int severity, String comment, String dataInfo, String data,
                  LocalDateTime transactionDate, int transactionId, int session) {

        /** Похожа ли запись на сокращение журнала; у входа, у которого может быть тот же код, параметры - строки. */
        boolean isReduction() {
            return data.startsWith("{\"P\",") && REDUCTION_DATA.matcher(data).matches();
        }

        EventRow toRow(long rowId) {
            return new EventRow(rowId, date, userCode, eventCode, computerCode, appCode, metadataCode, severity,
                    comment, dataInfo, data, transactionDate, transactionId, session);
        }
    }

    static final int INITIAL_BUFFER = 256 * 1024;
    private static final int MAX_RECORD = 128 * 1024 * 1024;
    /** До этого размера неполная запись считается обычной длинной, если файл еще не кончился. */
    private static final int SEARCH_FROM = 4 * 1024 * 1024;
    private static final int MAX_HEADER = 200;
    private static final int STATUS_POSITION = 16;

    private static final Pattern REDUCTION_DATA = Pattern.compile("\\{\"P\",[^\"]*\\{\"D\",\\d{14}}[^\"]*}");
    private static final byte[] PARAMETERS = "{\"P\",".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] DATE = "\"D\",".getBytes(StandardCharsets.US_ASCII);
    /** С запасом: у записи о сокращении нет ни комментария, ни данных. */
    private static final int REDUCTION_LENGTH = 1024;

    private static final AtomicBoolean METADATA_REPORTED = new AtomicBoolean();

    private final Path file;
    private final FileChannel channel;
    private final LgParser parser = new LgParser();
    private byte[] buffer = new byte[INITIAL_BUFFER];
    private int pos;
    private int limit;
    /** Позиция в файле, которой соответствует buffer[0]. */
    private long bufferOffset;
    private boolean damaged;
    private boolean skipped;
    /** До этой позиции в файле целая запись уже искалась. */
    private long searched;

    private String journalId;
    private long firstRecordOffset;

    private LgpReader(Path file, FileChannel channel) {
        this.file = file;
        this.channel = channel;
    }

    /** @return null, если шапка файла еще не дописана */
    static LgpReader open(Path file) throws IOException {
        LgpReader reader = new LgpReader(file, FileChannel.open(file, StandardOpenOption.READ));
        try {
            Header header = Header.read(reader.channel);
            if (header == null) {
                reader.close();
                return null;
            }
            reader.journalId = header.journalId();
            reader.firstRecordOffset = header.length();
            reader.seek(header.length());
            return reader;
        } catch (IOException | RuntimeException e) {
            reader.close();
            throw e;
        }
    }

    /** Шапка у .lgf и .lgp одинаковая: версия формата и идентификатор журнала. */
    record Header(String journalId, int length) {

        static Header read(FileChannel channel) throws IOException {
            ByteBuffer start = ByteBuffer.allocate(MAX_HEADER);
            while (start.hasRemaining() && channel.read(start, start.position()) > 0) {
                // читаем, пока есть что
            }
            String text = new String(start.array(), 0, start.position(), StandardCharsets.ISO_8859_1);
            int version = text.indexOf('\n');
            int id = version < 0 ? -1 : text.indexOf('\n', version + 1);
            if (id < 0) {
                if (start.position() == MAX_HEADER) {
                    throw new IOException("This is not a 1C text journal");
                }
                return null;
            }
            if (!text.substring(0, version).trim().matches("(\u00ef\u00bb\u00bf)?1CV8LOG\\(ver 2\\.\\d+\\)")) {
                throw new IOException("Unsupported format of the 1C text journal");
            }
            return new Header(text.substring(version + 1, id).trim(), id + 1);
        }
    }

    String journalId() {
        return journalId;
    }

    long firstRecordOffset() {
        return firstRecordOffset;
    }

    long size() throws IOException {
        return channel.size();
    }

    void seek(long offset) {
        bufferOffset = offset;
        pos = 0;
        limit = 0;
    }

    /** Есть ли после последней прочитанной записи что-то, кроме разделителя: недописанная или испорченная запись. */
    boolean hasTail() {
        return pos < limit;
    }

    /** В непрочитанном остатке файла есть нарушение формата, а целых записей после него пока нет. */
    boolean isDamaged() {
        return damaged;
    }

    /**
     * Следующая целая запись. Испорченные записи пропускаются, если после них есть целая.
     *
     * @return null, если целых записей пока нет. После дописывания файла метод можно вызвать снова
     */
    Record next() throws IOException {
        damaged = false;
        searched = 0;
        int searchAt = SEARCH_FROM;
        while (true) {
            while (pos < limit && (buffer[pos] == ',' || buffer[pos] == '\r' || buffer[pos] == '\n')) {
                pos++;
            }
            if (pos == limit) {
                if (!fill()) {
                    return null;
                }
                continue;
            }
            LgParser.Status status = parser.parse(buffer, pos, limit);
            if (status == LgParser.Status.COMPLETE) {
                Record record = toRecord();
                if (record != null) {
                    pos = parser.end();
                    return record;
                }
                status = LgParser.Status.MALFORMED;
            }
            boolean incomplete = status == LgParser.Status.INCOMPLETE;
            if (incomplete && limit - pos < searchAt && fill()) {
                continue;
            }
            // Потерянная кавычка превращает остаток файла в одну "недописанную" строку, поэтому целую запись
            // ищем и тогда, когда нарушения формата не видно
            int intact = findIntact();
            if (intact >= 0) {
                skipTo(intact);
            } else if (limit - pos >= MAX_RECORD) {
                skipTo(Math.max(pos + 1, (int) (searched - bufferOffset)));
            } else if (!fill()) {
                damaged = !incomplete;
                return null;
            }
            searchAt = Math.max(SEARCH_FROM, (limit - pos) * 2);
        }
    }

    /** Были ли в прочитанной части испорченные места. */
    boolean hasSkipped() {
        return skipped;
    }

    private void skipTo(int next) {
        skipped = true;
        log.warn("Skipped {} damaged bytes of the journal file '{}' at offset {}.", next - pos, file, bufferOffset + pos);
        pos = next;
    }

    /** Ближайшая целая запись после текущей позиции в прочитанной части файла или -1. */
    private int findIntact() {
        int from = Math.max(pos + 1, (int) (searched - bufferOffset));
        int unfinished = -1;
        int candidate = from;
        for (; candidate + LgParser.RECORD_START <= limit; candidate++) {
            if (!LgParser.startsRecord(buffer, candidate, limit)) {
                continue;
            }
            LgParser.Status status = parser.parse(buffer, candidate, limit);
            if (status == LgParser.Status.COMPLETE && toRecord() != null) {
                return candidate;
            }
            if (status == LgParser.Status.INCOMPLETE && unfinished < 0) {
                unfinished = candidate;
            }
        }
        searched = bufferOffset + (unfinished >= 0 ? unfinished : candidate);
        return -1;
    }

    /** Дочитывает файл в буфер, сохраняя непрочитанную часть. */
    private boolean fill() throws IOException {
        if (pos > 0) {
            System.arraycopy(buffer, pos, buffer, 0, limit - pos);
            bufferOffset += pos;
            limit -= pos;
            pos = 0;
        }
        if (limit == buffer.length) {
            buffer = Arrays.copyOf(buffer, buffer.length * 2);
        }
        int read = channel.read(ByteBuffer.wrap(buffer, limit, buffer.length - limit), bufferOffset + limit);
        if (read <= 0) {
            return false;
        }
        limit += read;
        return true;
    }

    /**
     * Поля записи: 0 дата, 1 статус транзакции, 2 {дата, номер транзакции}, 3 пользователь, 4 компьютер, 5 приложение,
     * 6 соединение, 7 событие, 8 важность, 9 комментарий, 10 метаданные, 11 данные, 12 представление данных,
     * 13 сервер, 14 и 15 порты, 16 сеанс.
     *
     * @return null, если поля не похожи на запись журнала
     */
    private Record toRecord() {
        LgParser p = parser;
        if (p.count() < 17 || p.length(0) != 14 || !p.isDigits(0) || p.length(1) != 1 || p.length(8) != 1
                || p.first(2) != '{' || p.first(9) != '"' || p.first(11) != '{' || p.first(12) != '"') {
            return null;
        }
        int severity = "NIWE".indexOf(p.first(8));
        if (severity < 0 || "NURC".indexOf(p.first(1)) < 0) {
            return null;
        }
        try {
            String date = p.raw(0);
            String[] transaction = p.raw(2).replaceAll("[{}\\s]", "").split(",");
            long transactionTicks = Long.parseUnsignedLong(transaction[0], 16);
            return new Record(bufferOffset + p.end() - recordLength(), bufferOffset + p.end(),
                    LocalDateTime.of(number(date, 0, 4), number(date, 4, 6), number(date, 6, 8),
                            number(date, 8, 10), number(date, 10, 12), number(date, 12, 14)),
                    integer(3), integer(7), integer(4), integer(5), metadataCode(), severity,
                    p.string(9), p.string(12), data(p.raw(11)),
                    transactionTicks == 0 ? LogMigrationService.convertTicks(0) : LogMigrationService.localTicks(transactionTicks),
                    (int) Long.parseUnsignedLong(transaction[1], 16), integer(16));
        } catch (DateTimeException | NumberFormatException | IndexOutOfBoundsException e) {
            return null;
        }
    }

    private int recordLength() {
        return parser.end() - parser.start();
    }

    private static int number(String text, int from, int to) {
        return Integer.parseInt(text, from, to, 10);
    }

    private int integer(int field) {
        return Integer.parseInt(parser.raw(field));
    }

    /**
     * Если метаданных несколько, берется первое - так же читается список кодов из журнала SQLite.
     * Незнакомый вид поля не должен останавливать перенос записи.
     */
    private int metadataCode() {
        if (parser.isDigits(10)) {
            return integer(10);
        }
        String raw = parser.raw(10);
        String[] codes = raw.replaceAll("[{}\"\\s]", "").split(",");
        try {
            // Перед списком может стоять количество
            boolean counted = codes.length > 1 && Integer.parseInt(codes[0]) == codes.length - 1;
            return Integer.parseInt(codes[counted ? 1 : 0]);
        } catch (NumberFormatException e) {
            if (!METADATA_REPORTED.getAndSet(true)) {
                log.warn("Unexpected metadata field in the journal file '{}': {}. Such records are loaded without metadata.",
                        file, raw.substring(0, Math.min(raw.length(), 200)));
            }
            return 0;
        }
    }

    /** Приводит данные к виду, в котором их хранит журнал SQLite: у простых типов - только значение. */
    static String data(String raw) {
        if (raw.length() > 5 && raw.startsWith("{\"") && raw.charAt(3) == '"' && raw.charAt(4) == ','
                && "SRNBD".indexOf(raw.charAt(2)) >= 0) {
            return raw.substring(5, raw.length() - 1);
        }
        return raw.equals("{\"U\"}") || raw.equals("{\"L\"}") ? "" : raw;
    }

    /**
     * Отпечаток записи. Статус транзакции в него не входит: 1С меняет его в уже записанном начале транзакции.
     *
     * @return null, если такого места в файле нет
     */
    String hash(long start, long end) throws IOException {
        if (end > channel.size() || end - start > MAX_RECORD * 2L) {
            return null;
        }
        ByteBuffer bytes = ByteBuffer.allocate((int) (end - start));
        while (bytes.hasRemaining()) {
            if (channel.read(bytes, start + bytes.position()) <= 0) {
                return null;
            }
        }
        if (bytes.capacity() > STATUS_POSITION) {
            bytes.put(STATUS_POSITION, (byte) '-');
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.array()));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Начала записей о сокращении журнала. Единственный параметр такой записи - дата, до которой сокращен журнал.
     * Ищется сразу по байтам, без разбора остальных записей: просматривать приходится весь журнал.
     */
    List<Long> findReductions(long from, IntPredicate isReductionCode) throws IOException {
        List<Long> found = new ArrayList<>();
        byte[] bytes = new byte[4 * 1024 * 1024];
        long offset = Math.max(from, firstRecordOffset);
        int kept = 0;
        int read;
        while ((read = channel.read(ByteBuffer.wrap(bytes, kept, bytes.length - kept), offset + kept)) > 0) {
            int end = kept + read;
            int last = Math.max(end - REDUCTION_LENGTH, 0); // начало из остатка будет проверено вместе с продолжением
            for (int i = 0; i < end - PARAMETERS.length; i++) {
                if (bytes[i + 2] != 'P' || !startsWith(bytes, i, PARAMETERS)) {
                    continue;
                }
                if (i >= last && channel.size() > offset + end) {
                    break;
                }
                if (!isDateFirst(bytes, i + PARAMETERS.length, end)) {
                    continue; // параметры есть у миллионов записей, разбирать каждую слишком долго
                }
                int start = i - 1;
                while (start >= 0 && i - start < REDUCTION_LENGTH && !LgParser.startsRecord(bytes, start, end)) {
                    start--;
                }
                if (start < 0 || i - start >= REDUCTION_LENGTH) {
                    continue;
                }
                seek(offset + start);
                Record record = next();
                if (record != null && record.start() == offset + start && record.isReduction()
                        && isReductionCode.test(record.eventCode()) && (found.isEmpty() || found.get(found.size() - 1) < record.start())) {
                    found.add(record.start());
                }
            }
            kept = Math.min(end, 2 * REDUCTION_LENGTH);
            System.arraycopy(bytes, end - kept, bytes, 0, kept);
            offset += end - kept;
        }
        return found;
    }

    /** Первое значение параметров - дата: до него могут быть только скобки, количество и переводы строк. */
    private static boolean isDateFirst(byte[] bytes, int from, int end) {
        int i = from;
        while (i < end && bytes[i] != '"') {
            if ("{,\r\n 0123456789".indexOf(bytes[i]) < 0) {
                return false;
            }
            i++;
        }
        return i + DATE.length <= end && startsWith(bytes, i, DATE);
    }

    private static boolean startsWith(byte[] bytes, int from, byte[] prefix) {
        return Arrays.equals(bytes, from, from + prefix.length, prefix, 0, prefix.length);
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }
}
