package ua.haponov.bases;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;

/**
 * Журнал регистрации по пути из настроек: файл SQLite (.lgd) либо текстовый журнал (1Cv8.lgf и файлы .lgp рядом).
 *
 * @param file файл .lgd или 1Cv8.lgf
 */
public record JournalPath(Path file, boolean text) {

    private static final String SQLITE = "1Cv8.lgd";
    private static final String TEXT = "1Cv8.lgf";

    /**
     * @param path файл .lgd, файл 1Cv8.lgf или папка 1Cv8Log
     * @throws IllegalStateException если в папке нет журнала или есть оба формата
     */
    public static JournalPath of(String path) {
        Path given = Path.of(path);
        if (!Files.isDirectory(given)) {
            return new JournalPath(given, isText(given));
        }
        Path sqlite = given.resolve(SQLITE);
        Path text = given.resolve(TEXT);
        boolean hasSqlite = Files.exists(sqlite);
        boolean hasText = Files.exists(text);
        if (hasSqlite && hasText) {
            throw new IllegalStateException("Both " + SQLITE + " and " + TEXT + " are found in '" + given
                    + "': specify the file that 1C is using now");
        }
        if (!hasSqlite && !hasText) {
            throw new IllegalStateException("No 1C journal is found in '" + given + "': neither " + SQLITE + " nor " + TEXT);
        }
        return hasText ? new JournalPath(text, true) : new JournalPath(sqlite, false);
    }

    /** Для показа в настройках: ошибка пути не должна ломать страницу. */
    public static boolean isTextJournal(String path) {
        try {
            return of(path).text();
        } catch (IllegalStateException | InvalidPathException e) {
            return false;
        }
    }

    /** Одинаков для папки журнала и для файлов в ней: один журнал нельзя переносить дважды. */
    public static Path identity(String path) {
        Path normalized = Path.of(path).toAbsolutePath().normalize();
        String name = String.valueOf(normalized.getFileName());
        return name.equalsIgnoreCase(SQLITE) || name.equalsIgnoreCase(TEXT) ? normalized.getParent() : normalized;
    }

    private static boolean isText(Path file) {
        return String.valueOf(file.getFileName()).toLowerCase(java.util.Locale.ROOT).endsWith(".lgf");
    }
}
