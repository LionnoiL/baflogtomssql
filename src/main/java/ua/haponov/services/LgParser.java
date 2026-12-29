package ua.haponov.services;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Разбор одного элемента {...} текстового журнала прямо в буфере байтов.
 * <p>
 * Разбор строгий: по нарушению правил видно, что запись испорчена, а не просто еще не дописана.
 * Внутри строк кавычка удвоена, а символы вне основной таблицы Юникода записаны как "\d83d - кавычка,
 * обратная черта и код.
 */
final class LgParser {

    enum Status {COMPLETE, INCOMPLETE, MALFORMED}

    private static final int MAX_DEPTH = 200;
    private static final int DATE_LENGTH = 14;
    /** Длина начала записи, по которому ее можно узнать. */
    static final int RECORD_START = DATE_LENGTH + 4;

    private byte[] buffer;
    private int start;
    private int pos;
    private int limit;
    private Status failure;

    private int[] starts = new int[32];
    private int[] ends = new int[32];
    private int count;

    /** Разбирает элемент, который начинается в start с "{". Поля верхнего уровня остаются доступны до следующего разбора. */
    Status parse(byte[] buffer, int start, int limit) {
        this.buffer = buffer;
        this.start = start;
        this.pos = start;
        this.limit = limit;
        this.failure = null;
        this.count = 0;
        return list(0, true) ? Status.COMPLETE : failure;
    }

    int start() {
        return start;
    }

    /** Позиция сразу после закрывающей скобки. */
    int end() {
        return pos;
    }

    int count() {
        return count;
    }

    char first(int field) {
        return (char) buffer[starts[field]];
    }

    int length(int field) {
        return ends[field] - starts[field];
    }

    /** Поле как записано в файле. */
    String raw(int field) {
        return new String(buffer, starts[field], length(field), StandardCharsets.UTF_8);
    }

    boolean isDigits(int field) {
        for (int i = starts[field]; i < ends[field]; i++) {
            if (buffer[i] < '0' || buffer[i] > '9') {
                return false;
            }
        }
        return length(field) > 0;
    }

    /** Значение строкового поля. */
    String string(int field) {
        return unquote(raw(field));
    }

    static String unquote(String raw) {
        String text = raw.substring(1, raw.length() - 1);
        if (text.indexOf('"') >= 0) {
            StringBuilder result = new StringBuilder(text.length());
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c != '"') {
                    result.append(c);
                } else if (text.charAt(i + 1) == '"') {
                    result.append('"');
                    i++;
                } else {
                    result.append((char) Integer.parseInt(text.substring(i + 2, i + 6), 16));
                    i += 5;
                }
            }
            text = result.toString();
        }
        return hasLoneLineFeed(text) ? text : text.replace("\r\n", "\n");
    }

    /**
     * 8.3.10 записывает каждый LF текста как CRLF, а 8.3.18 - как есть. Версию в файле не узнать, но отдельный LF
     * бывает только у новой. Если его нет, CRLF считается обычным переводом строки.
     */
    private static boolean hasLoneLineFeed(String text) {
        for (int i = text.indexOf('\n'); i >= 0; i = text.indexOf('\n', i + 1)) {
            if (i == 0 || text.charAt(i - 1) != '\r') {
                return true;
            }
        }
        return false;
    }

    private boolean list(int depth, boolean top) {
        if (pos >= limit) {
            return fail(Status.INCOMPLETE);
        }
        if (buffer[pos] != '{' || depth > MAX_DEPTH) {
            return fail(Status.MALFORMED);
        }
        // Запись журнала внутри другой записи означает, что первая оборвана
        if (depth > 0 && startsRecord(buffer, pos, limit)) {
            return fail(Status.MALFORMED);
        }
        pos++;
        if (!skipLineBreaks()) {
            return false;
        }
        if (buffer[pos] == '}') {
            pos++;
            return true;
        }
        while (true) {
            int start = pos;
            if (!value(depth)) {
                return false;
            }
            if (top) {
                addField(start, pos);
            }
            if (!skipLineBreaks()) {
                return false;
            }
            byte next = buffer[pos++];
            if (next == '}') {
                return true;
            }
            if (next != ',') {
                return fail(Status.MALFORMED);
            }
            if (!skipLineBreaks()) {
                return false;
            }
        }
    }

    private boolean value(int depth) {
        return switch (buffer[pos]) {
            case '{' -> list(depth + 1, false);
            case '"' -> quoted();
            default -> token();
        };
    }

    private boolean quoted() {
        pos++;
        while (true) {
            while (pos < limit && buffer[pos] != '"') {
                pos++;
            }
            if (pos + 1 >= limit) {
                return fail(Status.INCOMPLETE);
            }
            byte next = buffer[pos + 1];
            if (next == '"') {
                pos += 2;
            } else if (next == '\\') {
                if (pos + 6 > limit) {
                    return fail(Status.INCOMPLETE);
                }
                for (int i = pos + 2; i < pos + 6; i++) {
                    if (Character.digit(buffer[i], 16) < 0) {
                        return fail(Status.MALFORMED);
                    }
                }
                pos += 6;
            } else {
                pos++;
                return true;
            }
        }
    }

    private boolean token() {
        int start = pos;
        while (pos < limit) {
            byte c = buffer[pos];
            if (c == ',' || c == '}' || c == '\r' || c == '\n') {
                return pos > start || fail(Status.MALFORMED);
            }
            if (c == '"' || c == '{' || c >= 0 && c < ' ') {
                return fail(Status.MALFORMED);
            }
            pos++;
        }
        return fail(Status.INCOMPLETE);
    }

    /** false - буфер закончился. */
    private boolean skipLineBreaks() {
        while (pos < limit && (buffer[pos] == '\r' || buffer[pos] == '\n')) {
            pos++;
        }
        return pos < limit || fail(Status.INCOMPLETE);
    }

    private boolean fail(Status status) {
        failure = status;
        return false;
    }

    private void addField(int start, int end) {
        if (count == starts.length) {
            starts = Arrays.copyOf(starts, count * 2);
            ends = Arrays.copyOf(ends, count * 2);
        }
        starts[count] = start;
        ends[count++] = end;
    }

    /** Похоже ли это на начало записи: {ГГГГММДДччммсс,статус транзакции, */
    static boolean startsRecord(byte[] buffer, int pos, int limit) {
        if (pos + RECORD_START > limit || buffer[pos] != '{') {
            return false;
        }
        for (int i = pos + 1; i <= pos + DATE_LENGTH; i++) {
            if (buffer[i] < '0' || buffer[i] > '9') {
                return false;
            }
        }
        return buffer[pos + DATE_LENGTH + 1] == ',' && "NURC".indexOf(buffer[pos + DATE_LENGTH + 2]) >= 0
                && buffer[pos + DATE_LENGTH + 3] == ',';
    }
}
