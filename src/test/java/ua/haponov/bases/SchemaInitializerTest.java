package ua.haponov.bases;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import ua.haponov.MssqlTestBase;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
class SchemaInitializerTest extends MssqlTestBase {

    private static final String DATABASE = "Logs_Cyrillic_General_100_CI_AS";

    @BeforeAll
    static void createDatabase() throws Exception {
        useDatabaseWithCollation("Cyrillic_General_100_CI_AS");
    }

    @AfterEach
    void clear() {
        BaseContext.clear();
    }

    /** Предупреждение - один раз после запуска и только пока параметр выключен. */
    @Test
    void synchronousStatisticsAreReported(CapturedOutput output) {
        String command = "ALTER DATABASE [" + DATABASE + "] SET AUTO_UPDATE_STATISTICS_ASYNC ON";
        BaseContext.set(new InfoBase("main", "Main", "", ""));
        SchemaInitializer schema = new SchemaInitializer(jdbc.getDataSource());
        schema.ensureReady();
        schema.ensureReady();
        assertThat(output.getOut().split(java.util.regex.Pattern.quote(command), -1)).hasSize(2);

        jdbc.execute(command);
        new SchemaInitializer(jdbc.getDataSource()).ensureReady();
        assertThat(output.getOut().split(java.util.regex.Pattern.quote(command), -1)).hasSize(2);
    }
}
