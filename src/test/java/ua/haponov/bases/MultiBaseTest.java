package ua.haponov.bases;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.health.Status;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import ua.haponov.MssqlTestBase;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Сервис целиком: две рабочие базы и третья, для которой базы MS SQL нет. */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext
class MultiBaseTest extends MssqlTestBase {

    @TempDir
    private static Path dir;

    @Autowired
    private MockMvc mvc;
    @Autowired
    private JdbcTemplate routed;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        MSSQL.start();
        JdbcTemplate master = database("master");
        master.execute("CREATE DATABASE LogsShop");
        master.execute("CREATE DATABASE LogsOffice");
        journal("shop", "Продавец", 5);
        journal("office", "Бухгалтер", 3);
        master.execute("CREATE DATABASE LogsMoved");
        master.execute("CREATE DATABASE LogsText");
        journal("moved", "Кладовщик", 2);

        registry.add("app.mssql.url", MSSQL::getJdbcUrl);
        registry.add("app.mssql.username", MSSQL::getUsername);
        registry.add("app.mssql.password", MSSQL::getPassword);
        registry.add("app.migration.interval-ms", () -> 300);
        registry.add("app.security.username", () -> "admin");
        registry.add("app.security.password", () -> "test-password");
        base(registry, 0, "broken", "Сломанная", "NoSuchDatabase");
        base(registry, 1, "shop", "Магазин", "LogsShop");
        base(registry, 2, "office", "Офис", "LogsOffice");
        base(registry, 3, "moved", "Склад", "LogsMoved");
        registry.add("app.bases[4].id", () -> "text");
        registry.add("app.bases[4].name", () -> "Текстовая");
        registry.add("app.bases[4].sqlite-path", () -> Path.of("src/test/resources/journal/p18").toString());
        registry.add("app.bases[4].mssql-db", () -> "LogsText");
    }

    @Test
    void everyBaseIsMigratedToItsOwnDatabaseDespiteTheBrokenOne() throws Exception {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            assertThat(users("LogsShop")).isEqualTo("Продавец:5");
            assertThat(users("LogsOffice")).isEqualTo("Бухгалтер:3");
        });

        mvc.perform(asAdmin(get("/api/logs?base=shop"))).andExpect(jsonPath("$.totalElements").value(5));
        mvc.perform(asAdmin(get("/api/logs?base=office"))).andExpect(jsonPath("$.totalElements").value(3));
        mvc.perform(asAdmin(get("/logs?base=office"))).andExpect(status().isOk())
                .andExpect(content().string(containsString("Бухгалтер")))
                .andExpect(content().string(containsString("name=\"base-id\" content=\"office\"")));
    }

    @Test
    void textJournalWorksTogetherWithSqliteOnes() throws Exception {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(database("LogsText")
                .queryForObject("SELECT COUNT(*) FROM EventLogSync", Integer.class)).isEqualTo(61));
        mvc.perform(asAdmin(get("/api/logs?base=text&search=українська"))).andExpect(jsonPath("$.totalElements").value(1));
        mvc.perform(asAdmin(get("/logs?base=text&lang=ru"))).andExpect(status().isOk())
                .andExpect(content().string(containsString("у этой базы текстовый журнал")));
        mvc.perform(asAdmin(get("/logs?base=office&lang=ru"))).andExpect(status().isOk())
                .andExpect(content().string(not(containsString("у этой базы текстовый журнал"))));
    }

    @Test
    void settingsAreChangedOnlyInTheGivenBase() throws Exception {
        mvc.perform(asAdmin(post("/api/settings/cleanup_days?base=shop").with(csrf()).content("10")))
                .andExpect(status().isOk());
        mvc.perform(asAdmin(get("/api/settings?base=shop"))).andExpect(jsonPath("$.cleanup_days").value("10"));
        mvc.perform(asAdmin(get("/api/settings?base=office"))).andExpect(jsonPath("$.cleanup_days").value("365"));

        mvc.perform(asAdmin(post("/api/settings/cleanup_days").with(csrf()).content("20")))
                .andExpect(status().isBadRequest());
        mvc.perform(asAdmin(post("/api/settings/cleanup_days?base=other").with(csrf()).content("20")))
                .andExpect(status().isNotFound());
    }

    @Test
    void unavailableBaseIsReportedAndOthersCanBeChosen() throws Exception {
        mvc.perform(asAdmin(get("/api/logs?base=broken"))).andExpect(status().isServiceUnavailable());
        mvc.perform(asAdmin(get("/logs"))).andExpect(status().isServiceUnavailable())
                .andExpect(content().string(containsString("/logs?base=office")));
        mvc.perform(asAdmin(get("/api/bases"))).andExpect(jsonPath("$[1].id").value("shop"))
                .andExpect(jsonPath("$[1].mssqlUrl").doesNotExist());
        String serviceLog = mvc.perform(asAdmin(get("/api/status"))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(serviceLog).contains("[Сломанная] MS SQL database");
    }

    @Test
    void changedJournalIsShownAndConfirmedOnThePage() throws Exception {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(users("LogsMoved")).isEqualTo("Кладовщик:2"));
        database("LogsMoved").update("UPDATE SyncState SET source_path = '/old/1Cv8.lgd', last_row_ticks = 1");
        String path = dir.resolve("moved.lgd").toString();

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                mvc.perform(asAdmin(get("/logs?base=moved"))).andExpect(content().string(containsString("/old/1Cv8.lgd")))
                        .andExpect(content().string(containsString("data-path=\"" + path + "\""))));
        mvc.perform(asAdmin(get("/logs?base=office"))).andExpect(content().string(not(containsString("data-path"))));

        mvc.perform(asAdmin(post("/api/journal/confirm?base=office").with(csrf()).content(path)))
                .andExpect(status().isConflict());
        mvc.perform(asAdmin(post("/api/journal/confirm?base=moved").with(csrf()).content(path)))
                .andExpect(status().isOk());
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(database("LogsMoved")
                .queryForObject("SELECT generation FROM SyncState WHERE source_path = ?", Integer.class, path)).isEqualTo(1));
    }

    @Test
    void healthAnswersFromCacheAndIsDegradedWhenOneBaseIsDown() throws Exception {
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                mvc.perform(get("/actuator/health")).andExpect(status().isOk())
                        .andExpect(jsonPath("$.status").value("DEGRADED"))
                        .andExpect(jsonPath("$.components").doesNotExist()));
        mvc.perform(asAdmin(get("/actuator/health")))
                .andExpect(jsonPath("$.components.bases.details.broken").value("DOWN"))
                .andExpect(jsonPath("$.components.bases.details.shop").value("UP"))
                .andExpect(jsonPath("$.components.db").doesNotExist());

        long start = System.nanoTime();
        for (int i = 0; i < 50; i++) {
            mvc.perform(get("/actuator/health"));
        }
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
    }

    @Test
    void overallHealth() {
        assertThat(BasesHealth.overall(List.of(Status.UP, Status.UP))).isEqualTo(Status.UP);
        assertThat(BasesHealth.overall(List.of(Status.UP, Status.DOWN))).isEqualTo(BasesHealth.DEGRADED);
        assertThat(BasesHealth.overall(List.of(Status.DOWN, Status.DOWN))).isEqualTo(Status.DOWN);
        assertThat(BasesHealth.overall(List.of(Status.UP, Status.UNKNOWN))).isEqualTo(Status.UNKNOWN);
    }

    @Test
    void queryWithoutSelectedBaseFails() {
        assertThat(BaseContext.current()).isNull();
        assertThatThrownBy(() -> routed.queryForObject("SELECT 1", Integer.class))
                .isInstanceOfAny(DataAccessException.class, IllegalStateException.class);
    }

    private static MockHttpServletRequestBuilder asAdmin(MockHttpServletRequestBuilder request) {
        return request.with(user("admin").roles("ADMIN"));
    }

    private static String users(String database) {
        return database(database).queryForObject(
                "SELECT CONCAT(MAX(user_name), ':', COUNT(*)) FROM ViewEventLog", String.class);
    }

    private static JdbcTemplate database(String name) {
        return new JdbcTemplate(new DriverManagerDataSource(
                url() + ";databaseName=" + name, MSSQL.getUsername(), MSSQL.getPassword()));
    }

    private static void base(DynamicPropertyRegistry registry, int index, String id, String name, String database) {
        String prefix = "app.bases[" + index + "].";
        registry.add(prefix + "id", () -> id);
        registry.add(prefix + "name", () -> name);
        registry.add(prefix + "sqlite-path", () -> dir.resolve(id + ".lgd").toString());
        registry.add(prefix + "mssql-db", () -> database);
    }

    /** Коды в обоих журналах одинаковые, а пользователи под ними разные. */
    private static void journal(String id, String user, int rows) {
        JdbcTemplate journal = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:sqlite:" + dir.resolve(id + ".lgd") + "?synchronous=OFF"));
        journal.execute("""
                CREATE TABLE EventLog (rowID INTEGER PRIMARY KEY AUTOINCREMENT, severity INTEGER, date INTEGER,
                    session INTEGER, transactionDate INTEGER, transactionID INTEGER, userCode INTEGER,
                    computerCode INTEGER, appCode INTEGER, eventCode INTEGER, comment TEXT, metadataCodes TEXT,
                    data TEXT, dataPresentation TEXT)
                """);
        for (String table : new String[]{"UserCodes", "MetadataCodes", "ComputerCodes", "AppCodes", "EventCodes"}) {
            journal.execute("CREATE TABLE " + table + " (code INTEGER PRIMARY KEY, name TEXT, uuid TEXT)");
        }
        journal.update("INSERT INTO UserCodes VALUES (1, ?, 'u')", user);
        for (int i = 0; i < rows; i++) {
            journal.update("INSERT INTO EventLog (severity, date, transactionDate, userCode, comment) VALUES (1, ?, 0, 1, '')",
                    (62135596800L + System.currentTimeMillis() / 1000) * 10_000 + i);
        }
    }
}
