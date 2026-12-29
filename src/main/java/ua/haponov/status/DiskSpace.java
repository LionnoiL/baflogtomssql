package ua.haponov.status;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;

/**
 * Диск и место на нем.
 *
 * @param key  одинаков у путей на одном диске
 * @param name буква диска в Windows, устройство в Linux
 * @param free сколько может записать обычный пользователь, байт
 */
public record DiskSpace(Object key, String name, long free, long total) {

    /**
     * @param mustExist false - пути может еще не быть, тогда подходит диск ближайшей существующей папки
     * @throws NoSuchFileException если пути нет
     */
    static DiskSpace of(Path path, boolean mustExist) throws IOException {
        for (Path current = path.toAbsolutePath().normalize(); ; current = current.getParent()) {
            try {
                FileStore store = Files.getFileStore(current);
                Path root = current.getRoot();
                return new DiskSpace(store, root.toString().equals("/") ? store.name() : root.toString(),
                        store.getUsableSpace(), store.getTotalSpace());
            } catch (AccessDeniedException e) { // папка данных MS SQL закрыта от службы, но диск виден по родительской
                if (current.getParent() == null) {
                    throw e;
                }
            } catch (NoSuchFileException e) {
                if (mustExist || current.getParent() == null) {
                    throw e;
                }
            }
        }
    }
}
