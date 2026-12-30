package ua.haponov.bases;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;

/**
 * Подключение к MS SQL и базы, добавленные на странице сервиса: файл bases.json в папке настроек. Файл заменяется целиком
 * и атомарно, поэтому сбой посреди записи оставляет прежний. В нем есть пароль: папку должны защищать права доступа.
 */
@Slf4j
@Component
public class SetupStore {

    private static final String FILE = "bases.json";
    private static final int MOVE_ATTEMPTS = 5;

    /**
     * @param oldTls сервер не поддерживает TLS 1.2
     * @param ready  логин создан и проверен; false - создание не закончено
     * @param windows вход под учетной записью Windows, от имени которой работает сервис: login и password пусты.
     *                В файлах версий до 1.3 признака нет, это вход по логину SQL
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Connection(String server, Integer port, String login, String password, boolean oldTls, boolean ready,
                             boolean windows) {

        public Connection(String server, Integer port, String login, String password, boolean oldTls, boolean ready) {
            this(server, port, login, password, oldTls, ready, false);
        }

        public static Connection windows(String server, Integer port) {
            return new Connection(server, port, null, null, false, false, true);
        }

        public String url(String database) {
            return "jdbc:sqlserver://" + server + (port == null ? "" : ":" + port) + ";databaseName=" + database
                    + ";trustServerCertificate=true;" + (oldTls ? "encrypt=false;sslProtocol=TLSv1;" : "encrypt=true;sslProtocol=TLSv1.2;")
                    + (windows ? "integratedSecurity=true;" : "");
        }

        public Connection asReady() {
            return new Connection(server, port, login, password, oldTls, true, windows);
        }

        public Connection withOldTls() {
            return new Connection(server, port, login, password, true, ready, windows);
        }

        /** От чьего имени идет подключение. */
        public String account() {
            return windows ? WindowsLogin.account() : login;
        }

        @Override
        public String toString() {
            return account() + "@" + server;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Base(String id, String name, String journal, String database, String startDate) {
    }

    /**
     * Начальные настройки базы.
     *
     * @param keepDays      срок хранения; null - бессрочно
     * @param skippedEvents коды событий, которые не переносятся
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Options(Integer keepDays, List<String> skippedEvents) {
    }

    /**
     * Добавление базы, которое началось, но не закончилось.
     *
     * @param options null - настройки в базе MS SQL не менять
     * @param created базу MS SQL создал сервис
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Pending(Base base, Options options, boolean created) {
    }

    /** @param detached отключенные базы: их данные в MS SQL остались */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record State(Connection connection, List<Base> bases, List<Base> detached, Pending pending) {

        static final State EMPTY = new State(null, List.of(), List.of(), null);

        public State {
            bases = bases == null ? List.of() : List.copyOf(bases);
            detached = detached == null ? List.of() : List.copyOf(detached);
        }

        @JsonIgnore
        public boolean isConnected() {
            return connection != null && connection.ready();
        }

        public State withConnection(Connection connection) {
            return new State(connection, bases, detached, pending);
        }

        public State withPending(Pending pending) {
            return new State(connection, bases, detached, pending);
        }
    }

    private final Path dir;
    private final ObjectMapper json = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private volatile State state = State.EMPTY;
    private volatile boolean damaged;

    public SetupStore(@Value("${app.config.dir:config}") String dir) {
        this.dir = Path.of(dir.isBlank() ? "config" : dir.trim()).toAbsolutePath().normalize();
        try {
            state = json.readValue(Files.readAllBytes(file()), State.class);
            if (!state.isConnected() && !state.bases().isEmpty()) {
                throw new IOException("there are bases but no connection");
            }
        } catch (NoSuchFileException e) {
            log.debug("There is no {} yet.", file());
        } catch (IOException e) {
            damaged = true;
            state = State.EMPTY;
            // Текст ошибки разбора может содержать часть файла, а в нем пароль
            log.error("Cannot read '{}' ({}). Bases added on the web page are not available, and the file will not be changed. "
                    + "Check its access rights or restore it from a copy, then restart the service.", file(), e.getClass().getSimpleName());
        }
    }

    public Path dir() {
        return dir;
    }

    private Path file() {
        return dir.resolve(FILE);
    }

    public State state() {
        return state;
    }

    /** Файл есть, но прочитать его не удалось: заменять его новым нельзя. */
    public boolean isDamaged() {
        return damaged;
    }

    /** Проверка до любых изменений в MS SQL: иначе созданное там было бы некуда записать. */
    public boolean isWritable() {
        try {
            Files.createDirectories(dir);
            Path probe = Files.createTempFile(dir, "bases", ".tmp");
            Files.delete(probe);
            return !Files.exists(file()) || Files.isWritable(file());
        } catch (IOException | SecurityException e) {
            return false;
        }
    }

    public synchronized void save(State next) throws IOException {
        if (damaged) {
            throw new IOException("The configuration file is damaged");
        }
        Files.createDirectories(dir);
        // На POSIX такой файл доступен только владельцу, в Windows права наследуются от папки
        Path temp = Files.createTempFile(dir, "bases", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                ByteBuffer bytes = ByteBuffer.wrap(json.writeValueAsBytes(next));
                while (bytes.hasRemaining()) {
                    channel.write(bytes);
                }
                channel.force(true);
            }
            replace(temp);
        } finally {
            Files.deleteIfExists(temp);
        }
        state = next;
    }

    /** В Windows антивирус или резервное копирование может ненадолго занять файл. */
    private void replace(Path temp) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                Files.move(temp, file(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (AccessDeniedException e) {
                if (attempt == MOVE_ATTEMPTS) {
                    throw e;
                }
                try {
                    Thread.sleep(200);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }
}
