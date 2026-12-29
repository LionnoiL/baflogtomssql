package ua.haponov.setup;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Базы сервера 1С из файлов srvinfo/reg_порт/1CV8Clst.lst. В тех же файлах лежат параметры подключения 1С к СУБД,
 * поэтому наружу отдаются только имя и идентификатор базы, а содержимое файла не попадает ни в лог, ни в тексты ошибок.
 */
@Slf4j
@Component
public class ClusterBases {

    private static final String CLUSTER_FILE = "1CV8Clst.lst";
    private static final long MAX_FILE_SIZE = 64L * 1024 * 1024;
    /** Начало записи: идентификатор, имя и первый символ следующего поля. */
    private static final Pattern RECORD = Pattern.compile(
            "\\{\\s*([0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12})\\s*,\\s*\"((?:[^\"]|\"\")*+)\"\\s*,\\s*(.)", Pattern.DOTALL);

    public record ClusterBase(String uuid, String name, String journal) {
    }

    /** @param error ключ ошибки или null */
    public record Result(List<ClusterBase> bases, String error) {
    }

    private final String srvinfo;

    public ClusterBases(@Value("${app.onec.srvinfo:}") String srvinfo) {
        this.srvinfo = srvinfo.trim();
    }

    /** Нечитаемый файл одного кластера не скрывает базы остальных. */
    public Result find() {
        if (srvinfo.isEmpty()) {
            return new Result(List.of(), null);
        }
        List<ClusterBase> found = new ArrayList<>();
        String error = null;
        try (DirectoryStream<Path> clusters = Files.newDirectoryStream(Path.of(srvinfo), "reg_*")) {
            for (Path cluster : clusters) {
                Path file = cluster.resolve(CLUSTER_FILE);
                try {
                    if (Files.size(file) <= MAX_FILE_SIZE) {
                        found.addAll(parse(new String(Files.readAllBytes(file), StandardCharsets.UTF_8), cluster));
                    }
                } catch (IOException e) {
                    log.warn("Cannot read the list of 1C bases '{}': {}", file, e.getClass().getSimpleName());
                    error = "srvinfo-partial";
                }
            }
        } catch (IOException | InvalidPathException e) {
            log.warn("Cannot read the 1C server folder '{}': {}", srvinfo, e.getClass().getSimpleName());
            return new Result(List.of(), "srvinfo-unreadable");
        }
        found.sort(Comparator.comparing(ClusterBase::name, String.CASE_INSENSITIVE_ORDER));
        return new Result(found, error);
    }

    static List<ClusterBase> parse(String text, Path cluster) {
        List<ClusterBase> bases = new ArrayList<>();
        Matcher record = RECORD.matcher(text);
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"') {
                quoted = !quoted;
            } else if (c == '{' && !quoted && record.region(i, text.length()).lookingAt()) {
                Path folder = cluster.resolve(record.group(1));
                // Так же начинаются записи о самом кластере и его серверах, но дальше в них число, а папки базы нет
                if (record.group(3).equals("\"") || Files.isDirectory(folder)) {
                    bases.add(new ClusterBase(record.group(1), record.group(2).replace("\"\"", "\""),
                            folder.resolve("1Cv8Log").toString()));
                }
            }
        }
        return bases;
    }
}
