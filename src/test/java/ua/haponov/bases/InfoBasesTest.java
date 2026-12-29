package ua.haponov.bases;

import org.junit.jupiter.api.Test;
import ua.haponov.bases.BasesProperties.Base;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InfoBasesTest {

    private static final String URL = "jdbc:sqlserver://host:1433;databaseName=Logs1C;encrypt=false;";

    @Test
    void singleBaseIsConfiguredAsBefore() {
        InfoBases bases = new InfoBases(new BasesProperties(null), "/j/1Cv8.lgd", URL);
        assertThat(bases.all()).containsExactly(new InfoBase("main", "main", "/j/1Cv8.lgd", URL));
        assertThatThrownBy(() -> new InfoBases(new BasesProperties(null), "", URL)).hasMessageContaining("SQLITE_PATH");
    }

    @Test
    void eachBaseHasItsOwnDatabase() {
        InfoBases bases = create(new Base("shop", "Магазин", "/a.lgd", "LogsShop"), new Base("hr", null, "/b.lgd", "Logs HR"));
        assertThat(bases.find("shop").orElseThrow().mssqlUrl())
                .isEqualTo("jdbc:sqlserver://host:1433;encrypt=false;databaseName=LogsShop;");
        assertThat(bases.find("hr").orElseThrow().name()).isEqualTo("hr");
        assertThat(bases.find("other")).isEmpty();
    }

    @Test
    void dangerousConfigurationIsRefused() {
        Base first = new Base("a", "A", "/a.lgd", "LogsA");
        refused("used twice", first, new Base("a", "B", "/b.lgd", "LogsB"));
        refused("used twice", first, new Base("b", "B", "/b.lgd", "logsa"));
        refused("used twice", first, new Base("b", "B", "/x/../a.lgd", "LogsB"));
        refused("id", new Base("a b", "A", "/a.lgd", "LogsA"));
        refused("sqlite-path", new Base("a", "A", " ", "LogsA"));
        refused("mssql-db", new Base("a", "A", "/a.lgd", null));
        refused("mssql-db", new Base("a", "A", "/a.lgd", "x;user=sa"));
    }

    private static void refused(String message, Base... bases) {
        assertThatThrownBy(() -> create(bases)).isInstanceOf(IllegalStateException.class).hasMessageContaining(message);
    }

    private static InfoBases create(Base... bases) {
        return new InfoBases(new BasesProperties(List.of(bases)), "", URL);
    }
}
