package ua.haponov.services;

import com.sun.security.auth.module.NTSystem;
import ua.haponov.bases.JournalPath;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Может ли сервис удалять записи из журнала SQLite: нужны права и на сам файл, и на папку, потому что SQLite создает
 * рядом с ним временный файл и потом удаляет его.
 */
final class SourceAccess {

    /**
     * @param code    ключ текста options.cleanup.denied.*
     * @param folder  папка журнала
     * @param account учетная запись, под которой работает сервис
     */
    record Problem(String code, String folder, String account) {
    }

    /** Имя постоянное: если создать файл можно, а удалить нельзя, лишних файлов не прибавится. */
    static final String PROBE = "baflog-access-check.tmp";

    private SourceAccess() {
    }

    /** Журнал при проверке не меняется и не блокируется. @return null, если прав достаточно */
    static Problem check(String journalPath) {
        Path file;
        try {
            file = JournalPath.of(journalPath).file().toAbsolutePath().normalize();
        } catch (IllegalStateException | InvalidPathException e) {
            return new Problem("unknown", journalPath, account());
        }
        Path folder = file.getParent();
        try {
            boolean fileDenied = !isFileWritable(file);
            boolean folderDenied = !isFolderWritable(folder);
            if (!fileDenied && !folderDenied) {
                return null;
            }
            return new Problem(fileDenied && folderDenied ? "both" : fileDenied ? "file" : "folder", folder.toString(), account());
        } catch (IOException e) {
            return new Problem("unknown", folder.toString(), account());
        }
    }

    private static boolean isFileWritable(Path file) throws IOException {
        if (!isWindows()) {
            Files.getLastModifiedTime(file); // нет файла - это не нехватка прав
            // Открывать файл нельзя: в POSIX его закрытие сняло бы блокировки, которые в этом процессе держит SQLite
            return Files.isWritable(file);
        }
        // В Windows права на общую папку видны только при открытии. Без записи файл не меняется
        try (FileChannel ignored = FileChannel.open(file, StandardOpenOption.WRITE)) {
            return true;
        } catch (AccessDeniedException e) {
            return false;
        }
    }

    private static boolean isFolderWritable(Path folder) throws IOException {
        Path probe = folder.resolve(PROBE);
        try {
            FileChannel.open(probe, StandardOpenOption.CREATE, StandardOpenOption.WRITE).close();
            Files.deleteIfExists(probe);
            return true;
        } catch (AccessDeniedException e) {
            return false;
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name").startsWith("Windows");
    }

    /** У службы Windows имя вида NT SERVICE\имя, в user.name домена нет. */
    static String account() {
        if (isWindows()) {
            try {
                NTSystem user = new NTSystem();
                if (user.getName() != null) {
                    return user.getDomain() == null ? user.getName() : user.getDomain() + "\\" + user.getName();
                }
            } catch (LinkageError | RuntimeException e) {
                // остается имя без домена
            }
        }
        return System.getProperty("user.name");
    }
}
