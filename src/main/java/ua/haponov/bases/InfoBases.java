package ua.haponov.bases;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Проверенный список баз. При ошибке в настройках сервис не запускается. */
@Component
public class InfoBases {

    private final List<InfoBase> all;

    public InfoBases(BasesProperties properties,
                     @Value("${app.sqlite.path:}") String sqlitePath,
                     @Value("${app.mssql.url}") String mssqlUrl,
                     @Value("${app.journal.start-date:}") String startDate) {
        if (properties.bases() == null || properties.bases().isEmpty()) {
            check(!isBlank(sqlitePath), "set SQLITE_PATH or list the bases in app.bases");
            all = List.of(new InfoBase("main", "main", sqlitePath, mssqlUrl, date(startDate)));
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
                        base.sqlitePath(), withDatabase(mssqlUrl, base.mssqlDb().trim()), date(base.startDate())))
                .toList();
    }

    public List<InfoBase> all() {
        return all;
    }

    public Optional<InfoBase> find(String id) {
        return all.stream().filter(base -> Objects.equals(base.id(), id)).findFirst();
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
