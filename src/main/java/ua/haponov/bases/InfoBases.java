package ua.haponov.bases;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Проверенный список баз. Базы заданы либо в файле настроек (app.bases или SQLITE_PATH), тогда список неизменен
 * и при ошибке сервис не запускается, либо на странице сервиса (см. SetupStore), тогда он меняется на ходу и может быть пуст.
 */
@Slf4j
@Component
public class InfoBases {

    private static final Pattern WINDOWS_LOGIN = Pattern.compile("(?i);\\s*integratedSecurity\\s*=\\s*(true|sspi)\\s*(;|$)");

    private final SetupStore store;
    private final boolean fromSettings;
    private final String username;
    private final String password;
    private volatile List<InfoBase> all;

    public InfoBases(BasesProperties properties,
                     @Value("${app.sqlite.path:}") String sqlitePath,
                     @Value("${app.mssql.url}") String mssqlUrl,
                     @Value("${app.journal.start-date:}") String startDate,
                     @Value("${app.mssql.username:}") String username,
                     @Value("${app.mssql.password:}") String password,
                     @Value("${app.mssql.windows-auth:false}") boolean windowsAuth,
                     SetupStore store) {
        this.store = store;
        boolean windows = windowsAuth || WINDOWS_LOGIN.matcher(mssqlUrl).find();
        this.username = windows ? null : username;
        this.password = windows ? null : password;
        boolean noList = properties.bases() == null || properties.bases().isEmpty();
        fromSettings = !noList || !isBlank(sqlitePath);
        if (!fromSettings) {
            SetupStore.Connection connection = store.state().connection();
            checkWindows(connection != null && connection.windows());
            all = store.state().bases().stream().map(base -> toInfoBase(store.state(), base)).toList();
            if (all.isEmpty()) {
                log.info("No bases are configured yet. Add them on the /setup page.");
            }
            return;
        }
        check(windows || !isBlank(username) && !isBlank(password),
                "set MSSQL_USER and MSSQL_PASS, or MSSQL_WINDOWS_AUTH=true to use the Windows account of the service");
        checkWindows(windows);
        if (windows && !isBlank(username)) {
            log.warn("MSSQL_USER and MSSQL_PASS are ignored: the Windows account '{}' is used for MS SQL.", WindowsLogin.account());
        }
        String url = windows ? withWindowsLogin(mssqlUrl) : mssqlUrl;
        if (noList) {
            all = List.of(new InfoBase("main", "main", sqlitePath, url, date(startDate)));
            return;
        }

        Set<String> ids = new HashSet<>();
        Set<String> databases = new HashSet<>();
        Set<Path> journals = new HashSet<>();
        for (BasesProperties.Base base : properties.bases()) {
            check(base.id() != null && base.id().matches("[A-Za-z0-9_-]+"),
                    "id '" + base.id() + "' must consist of latin letters, digits, '-' and '_'");
            check(!isBlank(base.sqlitePath()), "sqlite-path is not set for " + base.id());
            check(base.mssqlDb() != null && base.mssqlDb().matches("[^;{}=]*[^;{}=\\s][^;{}=]*"),
                    "mssql-db is not set or is invalid for " + base.id());
            check(ids.add(base.id()), "id " + base.id() + " is used twice");
            // Два журнала в одной базе MS SQL перемешались бы, один журнал в двух сервис удалял бы дважды
            check(databases.add(base.mssqlDb().trim().toLowerCase(Locale.ROOT)),
                    "mssql-db " + base.mssqlDb() + " is used twice");
            check(journals.add(JournalPath.identity(base.sqlitePath())),
                    "sqlite-path " + base.sqlitePath() + " is used twice");
        }
        all = properties.bases().stream()
                .map(base -> new InfoBase(base.id(), isBlank(base.name()) ? base.id() : base.name(),
                        base.sqlitePath(), withDatabase(url, base.mssqlDb().trim()), date(base.startDate())))
                .toList();
    }

    /** Базы заданы в файле настроек, на странице их менять нельзя. */
    public boolean isFromSettings() {
        return fromSettings;
    }

    /** null - вход под учетной записью Windows. */
    public String username() {
        return fromSettings ? username : store.state().connection().login();
    }

    public String password() {
        return fromSettings ? password : store.state().connection().password();
    }

    static InfoBase toInfoBase(SetupStore.State state, SetupStore.Base base) {
        return new InfoBase(base.id(), base.name(), base.journal(), state.connection().url(base.database()), date(base.startDate()));
    }

    /** Вызывается, когда база уже подготовлена и записана в SetupStore. */
    public synchronized InfoBase add(SetupStore.Base base) {
        InfoBase added = toInfoBase(store.state(), base);
        List<InfoBase> next = new ArrayList<>(all);
        next.add(added);
        all = List.copyOf(next);
        return added;
    }

    public synchronized void remove(String id) {
        all = all.stream().filter(base -> !base.id().equals(id)).toList();
    }

    public List<InfoBase> all() {
        return all;
    }

    public Optional<InfoBase> find(String id) {
        return all.stream().filter(base -> Objects.equals(base.id(), id)).findFirst();
    }

    static String withWindowsLogin(String url) {
        String rest = url.replaceAll("(?i);\\s*integratedSecurity\\s*=[^;]*", "");
        return rest + (rest.endsWith(";") ? "" : ";") + "integratedSecurity=true;";
    }

    /** Не останавливает запуск: страница и лог должны остаться доступны. */
    private static void checkWindows(boolean used) {
        if (used && !WindowsLogin.isAvailable()) {
            log.error("MS SQL is configured to use the Windows account of the service, but this is not Windows. Bases will be unavailable.");
        }
    }

    static String withDatabase(String url, String database) {
        String rest = url.replaceAll("(?i);\\s*databaseName=[^;]*", "");
        return rest + (rest.endsWith(";") ? "" : ";") + "databaseName=" + database + ";";
    }

    private static LocalDate date(String value) {
        try {
            return isBlank(value) ? null : LocalDate.parse(value.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalStateException("Invalid base configuration: start date '" + value + "' must look like 2026-03-04");
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static void check(boolean valid, String message) {
        if (!valid) {
            throw new IllegalStateException("Invalid base configuration: " + message);
        }
    }
}
