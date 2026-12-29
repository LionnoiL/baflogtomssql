package ua.haponov.setup;

import ua.haponov.bases.JournalPath;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Locale;

/**
 * Что известно о журнале, не читая его записей.
 *
 * @param size      размер всех файлов журнала, байт
 * @param lastWrite время последней записи в файл
 */
public record JournalInfo(boolean text, long size, LocalDateTime lastWrite) {

    private static final byte[] SQLITE_HEADER = "SQLite format 3\0".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] TEXT_HEADER = "1CV8LOG".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] BOM = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

    /**
     * Путь вводит пользователь, поэтому подходит только журнал 1С: о любом другом файле ответ одинаков
     * и ничего о нем не сообщает.
     */
    static JournalInfo read(String path) {
        try {
            Path given = Path.of(path);
            if (!given.isAbsolute()) {
                throw new SetupException("journal-not-found");
            }
            if (Files.isDirectory(given)) {
                try (DirectoryStream<Path> files = Files.newDirectoryStream(given)) {
                    files.iterator().hasNext(); // без прав на папку здесь ошибка, а не "журнала нет"
                }
                if (Files.exists(given.resolve("1Cv8.lgd")) && Files.exists(given.resolve("1Cv8.lgf"))) {
                    throw new SetupException("journal-both");
                }
            }
            JournalPath journal = JournalPath.of(path);
            String name = String.valueOf(journal.file().getFileName()).toLowerCase(Locale.ROOT);
            if (!name.endsWith(".lgd") && !name.endsWith(".lgf")) {
                throw new SetupException("journal-not-found");
            }
            checkHeader(journal);
            return journal.text() ? textJournal(journal.file()) : of(false, journal.file());
        } catch (AccessDeniedException e) {
            throw new SetupException("journal-no-access");
        } catch (IOException | IllegalStateException | InvalidPathException e) {
            throw new SetupException("journal-not-found");
        }
    }

    private static void checkHeader(JournalPath journal) throws IOException {
        byte[] start;
        try (InputStream in = Files.newInputStream(journal.file())) {
            start = in.readNBytes(SQLITE_HEADER.length);
        }
        int from = Arrays.equals(start, 0, Math.min(3, start.length), BOM, 0, 3) ? 3 : 0;
        byte[] expected = journal.text() ? TEXT_HEADER : SQLITE_HEADER;
        if (start.length < from + expected.length
                || !Arrays.equals(start, from, from + expected.length, expected, 0, expected.length)) {
            throw new NoSuchFileException(journal.file().toString());
        }
    }

    private static JournalInfo of(boolean text, Path file) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
        return new JournalInfo(text, attributes.size(), time(attributes.lastModifiedTime().toMillis()));
    }

    private static JournalInfo textJournal(Path lgf) throws IOException {
        long size = 0;
        long last = 0;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(lgf.toAbsolutePath().getParent(), "*.{lgf,lgp}")) {
            for (Path file : files) {
                try {
                    BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
                    size += attributes.size();
                    last = Math.max(last, attributes.lastModifiedTime().toMillis());
                } catch (NoSuchFileException e) {
                    // 1С удалила файл при сокращении журнала
                }
            }
        }
        return new JournalInfo(true, size, time(last));
    }

    private static LocalDateTime time(long millis) {
        return LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(millis), ZoneId.systemDefault());
    }

    /** Размер для показа. */
    public String sizeText() {
        if (size < 1024 * 1024) {
            return (size + 1023) / 1024 + " KB";
        }
        double mb = size / 1024.0 / 1024.0;
        return mb < 1024 ? String.format(Locale.ROOT, "%.0f MB", mb) : String.format(Locale.ROOT, "%.1f GB", mb / 1024);
    }
}
