package ua.haponov.bases;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/** Список баз app.bases. Если он не задан, база одна: SQLITE_PATH и MSSQL_DB. */
@ConfigurationProperties("app")
public record BasesProperties(List<Base> bases) {

    public record Base(String id, String name, String sqlitePath, String mssqlDb, String startDate) {
    }
}
