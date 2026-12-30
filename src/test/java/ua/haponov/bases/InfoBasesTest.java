package ua.haponov.bases;

import org.junit.jupiter.api.Test;
import ua.haponov.bases.BasesProperties.Base;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InfoBasesTest {

    private static final SetupStore STORE = new SetupStore("target/no-such-config");
    private static final String URL = "jdbc:sqlserver://host:1433;databaseName=Logs1C;encrypt=false;";

    @Test
    void singleBaseIsConfiguredAsBefore() {
        InfoBases bases = new InfoBases(new BasesProperties(null), "/j/1Cv8.lgd", URL, "", "u", "p", false, STORE);
        assertThat(bases.all()).containsExactly(new InfoBase("main", "main", "/j/1Cv8.lgd", URL));
        assertThatThrownBy(() -> new InfoBases(new BasesProperties(null), "/j/1Cv8.lgd", URL, "", "", "", false, STORE))
                .hasMessageContaining("MSSQL_USER");
    }

    @Test
    void withoutSettingsTheListIsEmpty() {
        InfoBases bases = new InfoBases(new BasesProperties(null), "", URL, "", "", "", false, STORE);
        assertThat(bases.all()).isEmpty();
        assertThat(bases.isFromSettings()).isFalse();
    }

    @Test
    void eachBaseHasItsOwnDatabase() {
        InfoBases bases = create(new Base("shop", "Магазин", "/a.lgd", "LogsShop", null), new Base("hr", null, "/b.lgd", "Logs HR", null));
        assertThat(bases.find("shop").orElseThrow().mssqlUrl())
                .isEqualTo("jdbc:sqlserver://host:1433;encrypt=false;databaseName=LogsShop;");
        assertThat(bases.find("hr").orElseThrow().name()).isEqualTo("hr");
        assertThat(bases.find("other")).isEmpty();
    }

    @Test
    void dangerousConfigurationIsRefused() {
        Base first = new Base("a", "A", "/a.lgd", "LogsA", null);
        refused("used twice", first, new Base("a", "B", "/b.lgd", "LogsB", null));
        refused("used twice", first, new Base("b", "B", "/b.lgd", "logsa", null));
        refused("used twice", first, new Base("b", "B", "/x/../a.lgd", "LogsB", null));
        refused("id", new Base("a b", "A", "/a.lgd", "LogsA", null));
        refused("sqlite-path", new Base("a", "A", " ", "LogsA", null));
        refused("mssql-db", new Base("a", "A", "/a.lgd", null, null));
        refused("mssql-db", new Base("a", "A", "/a.lgd", "x;user=sa", null));
    }

    @Test
    void textJournalSettings() {
        assertThat(create(new Base("a", "A", "/a/1Cv8Log", "LogsA", " 2026-03-04 ")).all().get(0).startDate())
                .isEqualTo(LocalDate.of(2026, 3, 4));
        refused("start date", new Base("a", "A", "/a", "LogsA", "04.03.2026"));
        // Папка журнала и файл в ней - один журнал
        refused("used twice", new Base("a", "A", "/a/1Cv8Log", "LogsA", null), new Base("b", "B", "/a/1Cv8Log/1Cv8.lgf", "LogsB", null));
    }

    private static void refused(String message, Base... bases) {
        assertThatThrownBy(() -> create(bases)).isInstanceOf(IllegalStateException.class).hasMessageContaining(message);
    }

    private static InfoBases create(Base... bases) {
        return new InfoBases(new BasesProperties(List.of(bases)), "", URL, "", "u", "p", false, STORE);
    }
}
