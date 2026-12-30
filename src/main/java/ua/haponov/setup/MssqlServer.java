package ua.haponov.setup;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import ua.haponov.bases.SetupStore;
import ua.haponov.bases.WindowsLogin;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Base64;
import java.util.HashSet;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Действия на сервере MS SQL во время настройки. Имена и пароли передаются параметрами и экранируются на самом сервере
 * через QUOTENAME: в тексте запроса, а значит и в логе, их нет.
 */
@Slf4j
@Component
public class MssqlServer {

    private static final int LOGIN_TIMEOUT_SECONDS = 8;
    private static final int NO_PERMISSION = 262;
    private static final int DATABASE_EXISTS = 1801;
    private static final int LOGIN_EXISTS = 15025;
    private static final Set<Integer> LOGIN_REFUSED = Set.of(18456, 18470, 18486, 18487, 18488);
    private static final int WINDOWS_LOGIN_ONLY = 18452;
    /** Нет прав создавать таблицы, читать или войти в базу. */
    private static final Set<Integer> DATABASE_REFUSED = Set.of(NO_PERMISSION, 229, 916, 2760, 4060);
    private static final String MASTER = "master";
    /** Все, что создает schema.sql. */
    private static final Set<String> TABLES = Set.of("SeverityLevels", "Users", "Computers", "Applications", "Metadata",
            "EventNames", "ViewEventLog", "SyncState", "TextJournalState", "PendingSourceDelete", "SkippedEvents", "Settings", "EventLogSync");

    public enum Content { ABSENT, NO_ACCESS, EMPTY, SERVICE, FOREIGN }

    /**
     * @param journal      из какого журнала загружена база, если это база сервиса
     * @param fullRecovery журнал транзакций растет, пока не сделана его резервная копия
     */
    public record Database(Content content, String journal, boolean fullRecovery) {
    }

    /** Подбирает способ шифрования: TLS 1.2, а если сервер его не поддерживает - TLS 1.0. */
    SetupStore.Connection detect(SetupStore.Connection modern) {
        SetupStore.Connection old = modern.withOldTls();
        SQLException failure = attempt(modern);
        if (failure == null) {
            return modern;
        }
        if (failure.getErrorCode() == 0 && !WindowsLogin.failedLocally(failure)) { // ошибка не от сервера: не договорились о шифровании или нет связи
            SQLException second = attempt(old);
            if (second == null) {
                return old;
            }
            failure = second.getErrorCode() == 0 ? failure : second;
        }
        throw refused(modern, failure);
    }

    private static SQLException attempt(SetupStore.Connection connection) {
        try (Connection ignored = connect(connection, MASTER)) {
            return null;
        } catch (SQLException e) {
            return e;
        }
    }

    static SetupException refused(SetupStore.Connection connection, SQLException e) {
        // Текст ошибки входа содержит имя логина, но не пароль
        log.warn("Cannot connect to MS SQL: error {}, {}", e.getErrorCode(), e.getMessage());
        if (connection.windows()) {
            SetupException library = missingLibrary(e);
            if (library != null) {
                return library;
            }
            if (WindowsLogin.failedLocally(e)) {
                return new SetupException("windows-failed", e.getMessage());
            }
            if (LOGIN_REFUSED.contains(e.getErrorCode()) || e.getErrorCode() == WINDOWS_LOGIN_ONLY) {
                String account = WindowsLogin.refusedAccount(e.getMessage());
                return new SetupException(e.getErrorCode() == WINDOWS_LOGIN_ONLY ? "windows-untrusted" : "windows-login-refused",
                        account, quoted(account));
            }
            return new SetupException("server-unreachable");
        }
        if (e.getErrorCode() == WINDOWS_LOGIN_ONLY) {
            return new SetupException("windows-only");
        }
        return LOGIN_REFUSED.contains(e.getErrorCode()) ? new SetupException("login-refused")
                : new SetupException("server-unreachable");
    }

    static Connection connect(SetupStore.Connection connection, String database) throws SQLException {
        Properties properties = new Properties();
        if (!connection.windows()) {
            properties.setProperty("user", connection.login());
            properties.setProperty("password", connection.password());
        }
        properties.setProperty("loginTimeout", String.valueOf(LOGIN_TIMEOUT_SECONDS));
        properties.setProperty("connectRetryCount", "0");
        return DriverManager.getConnection(connection.url(database), properties);
    }

    boolean canConnect(SetupStore.Connection connection) {
        return attempt(connection) == null;
    }

    /** Права администратора сервера: пароль такого логина сервис хранить не должен. */
    boolean isAdministrator(SetupStore.Connection connection) {
        return query(connection, "SELECT CASE WHEN IS_SRVROLEMEMBER('sysadmin') = 1 "
                + "OR HAS_PERMS_BY_NAME(NULL, NULL, 'CONTROL SERVER') = 1 THEN 1 ELSE 0 END") == 1;
    }

    boolean loginExists(SetupStore.Connection admin, String login) {
        return query(admin, "SELECT COUNT(*) FROM sys.server_principals WHERE name = ?", login) > 0;
    }

    /** Логин без ролей, только с правом создавать базы: в своих базах он владелец, к чужим доступа нет. */
    void createLogin(SetupStore.Connection admin, String login, String password) {
        try (Connection connection = connect(admin, MASTER)) {
            connection.setAutoCommit(false); // без права на базы логин не нужен
            execute(connection, "DECLARE @sql NVARCHAR(MAX) = N'CREATE LOGIN ' + QUOTENAME(?) + N' WITH PASSWORD = N' "
                    + "+ QUOTENAME(?, '''') + N', CHECK_EXPIRATION = OFF'; EXEC (@sql)", login, password);
            grantCreateDatabase(connection, login);
            connection.commit();
        } catch (SQLException e) {
            throw e.getErrorCode() == LOGIN_EXISTS ? new SetupException("login-taken", login)
                    : new SetupException("login-not-created", describe(e, password));
        }
    }

    void grantCreateDatabase(SetupStore.Connection admin, String login) {
        try (Connection connection = connect(admin, MASTER)) {
            grantCreateDatabase(connection, login);
        } catch (SQLException e) {
            throw new SetupException("login-not-created", describe(e, null));
        }
    }

    private static void grantCreateDatabase(Connection connection, String login) throws SQLException {
        execute(connection, "DECLARE @sql NVARCHAR(MAX) = N'GRANT CREATE ANY DATABASE TO ' + QUOTENAME(?); EXEC (@sql)", login);
    }

    static String randomPassword() {
        byte[] bytes = new byte[30];
        new SecureRandom().nextBytes(bytes);
        return "aA1-" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); // виды символов для политики паролей
    }

    Database inspect(SetupStore.Connection service, String database) {
        if (query(service, "SELECT COUNT(*) FROM sys.databases WHERE name = ?", database) == 0) {
            return new Database(Content.ABSENT, null, false);
        }
        if (query(service, "SELECT ISNULL(HAS_DBACCESS(?), 0)", database) != 1) {
            return new Database(Content.NO_ACCESS, null, false);
        }
        boolean fullRecovery = query(service, "SELECT COUNT(*) FROM sys.databases WHERE name = ? AND recovery_model <> 3", database) > 0;
        try (Connection connection = connect(service, database); Statement stmt = connection.createStatement()) {
            Set<String> tables = new HashSet<>();
            try (ResultSet rs = stmt.executeQuery("SELECT name FROM sys.objects WHERE is_ms_shipped = 0 "
                    + "AND type IN ('U', 'V', 'P', 'FN', 'IF', 'TF')")) {
                while (rs.next()) {
                    tables.add(rs.getString(1).toLowerCase(Locale.ROOT));
                }
            }
            if (tables.isEmpty()) {
                return new Database(Content.EMPTY, null, fullRecovery);
            }
            if (!tables.containsAll(Set.of("eventlogsync", "settings", "severitylevels", "eventnames"))) {
                return new Database(Content.FOREIGN, null, fullRecovery);
            }
            boolean known = tables.contains("syncstate") // в старых базах колонки может не быть
                    && count(connection, "SELECT ISNULL(COL_LENGTH('SyncState', 'source_path'), 0)") > 0;
            String journal = null;
            if (known) {
                try (ResultSet rs = stmt.executeQuery("SELECT source_path FROM SyncState WHERE id = 1")) {
                    journal = rs.next() ? rs.getString(1) : null;
                }
            }
            return new Database(Content.SERVICE, journal, fullRecovery);
        } catch (SQLException e) {
            throw failed(service, database, e);
        }
    }

    void createDatabase(SetupStore.Connection service, String database) {
        try (Connection connection = connect(service, MASTER)) {
            execute(connection, "DECLARE @sql NVARCHAR(MAX) = N'CREATE DATABASE ' + QUOTENAME(?); EXEC (@sql)", database);
        } catch (SQLException e) {
            if (e.getErrorCode() == NO_PERMISSION) {
                throw new SetupException("no-create-right", account(service));
            }
            throw e.getErrorCode() == DATABASE_EXISTS ? new SetupException("database-taken", database) : failed(e);
        }
    }

    /** Только для баз, которые создал сам сервис. */
    void configureDatabase(SetupStore.Connection service, String database) {
        try (Connection connection = connect(service, MASTER)) {
            for (String option : new String[]{"RECOVERY SIMPLE", "AUTO_UPDATE_STATISTICS_ASYNC ON"}) {
                execute(connection, "DECLARE @sql NVARCHAR(MAX) = N'ALTER DATABASE ' + QUOTENAME(?) + N' SET " + option
                        + "'; EXEC (@sql)", database);
            }
        } catch (SQLException e) {
            throw failed(e);
        }
    }

    /** Убирает базу, добавление которой отменили. Если в ней есть записи журнала или что-то чужое, не трогает. */
    void dropUnused(SetupStore.Connection service, String database) {
        Content content = inspect(service, database).content();
        if (content == Content.ABSENT) {
            return;
        }
        if (content == Content.NO_ACCESS) {
            throw new SetupException("database-not-empty", database);
        }
        try {
            try (Connection connection = connect(service, database)) {
                String own = TABLES.stream().map(table -> "'" + table + "'").collect(Collectors.joining(", "));
                if (count(connection, "SELECT COUNT(*) FROM sys.objects WHERE is_ms_shipped = 0 AND parent_object_id = 0 "
                        + "AND name NOT IN (" + own + ")") > 0
                        || count(connection, "SELECT ISNULL(OBJECT_ID('EventLogSync'), 0)") != 0
                        && count(connection, "SELECT COUNT(*) FROM (SELECT TOP 1 row_id FROM EventLogSync) t") > 0) {
                    throw new SetupException("database-not-empty", database);
                }
            }
            try (Connection connection = connect(service, MASTER)) {
                execute(connection, "DECLARE @sql NVARCHAR(MAX) = N'DROP DATABASE ' + QUOTENAME(?); EXEC (@sql)", database);
            }
        } catch (SQLException e) {
            throw failed(e);
        }
    }

    /** Нет прав в базе: администратору показывается готовая команда. */
    static SetupException failed(SetupStore.Connection service, String database, SQLException e) {
        return service.windows() && DATABASE_REFUSED.contains(e.getErrorCode()) ? noAccess(service, database) : failed(e);
    }

    static SetupException noAccess(SetupStore.Connection service, String database) {
        return service.windows() ? noAccess(account(service), database) : new SetupException("database-taken", database);
    }

    static SetupException noAccess(String account, String database) {
        String user = quoted(account);
        return new SetupException("windows-no-access", account, database, "USE " + quoted(database) + "; CREATE USER " + user
                + " FOR LOGIN " + user + "; ALTER ROLE db_owner ADD MEMBER " + user + ";");
    }

    /** Имя, под которым сервис видит сам MS SQL. */
    private static String account(SetupStore.Connection service) {
        if (!service.windows()) {
            return service.login();
        }
        try (Connection connection = connect(service, MASTER); Statement stmt = connection.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT SUSER_SNAME()")) {
            return rs.next() && rs.getString(1) != null ? rs.getString(1) : service.account();
        } catch (SQLException e) {
            return service.account();
        }
    }

    static String quoted(String name) {
        return "[" + name.replace("]", "]]") + "]";
    }

    private static SetupException missingLibrary(SQLException e) {
        String library = WindowsLogin.missingLibrary(e);
        return library == null ? null : new SetupException("windows-library", library, System.getProperty("java.library.path"));
    }

    static SetupException failed(SQLException e) {
        log.error("MS SQL error {} during the setup: {}", e.getErrorCode(), e.getMessage());
        SetupException library = missingLibrary(e);
        if (library != null) {
            return library;
        }
        return e.getErrorCode() == 0 ? new SetupException("server-unreachable") : new SetupException("sql", e.getMessage());
    }

    private static String describe(SQLException e, String secret) {
        String message = secret == null ? e.getMessage() : e.getMessage().replace(secret, "***");
        log.error("Cannot create the MS SQL login: error {}, {}", e.getErrorCode(), message);
        return message;
    }

    private static int query(SetupStore.Connection target, String sql, String... args) {
        try (Connection connection = connect(target, MASTER)) {
            return count(connection, sql, args);
        } catch (SQLException e) {
            throw failed(e);
        }
    }

    private static int count(Connection connection, String sql, String... args) throws SQLException {
        try (PreparedStatement stmt = connection.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                stmt.setNString(i + 1, args[i]);
            }
            try (ResultSet rs = stmt.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private static void execute(Connection connection, String sql, String... args) throws SQLException {
        try (PreparedStatement stmt = connection.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                stmt.setNString(i + 1, args[i]);
            }
            stmt.execute();
        }
    }
}
