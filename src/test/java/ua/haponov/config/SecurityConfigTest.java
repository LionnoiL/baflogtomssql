package ua.haponov.config;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.Status;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import ua.haponov.MssqlTestBase;
import ua.haponov.bases.BasesHealth;
import ua.haponov.mcp.McpConfig;
import ua.haponov.services.CleanupService;
import ua.haponov.services.LogMigrationService;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrlPattern;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class SecurityConfigTest extends MssqlTestBase {

    @Autowired
    private MockMvc mvc;
    @Autowired
    private ApplicationContext context;

    // Фоновые задачи в этом тесте не нужны
    @MockBean
    private LogMigrationService migrationService;
    @MockBean
    private CleanupService cleanupService;
    @MockBean(name = "bases")
    private BasesHealth basesHealth;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        MSSQL.start();
        registry.add("app.mssql.url", MSSQL::getJdbcUrl);
        registry.add("app.mssql.username", MSSQL::getUsername);
        registry.add("app.mssql.password", MSSQL::getPassword);
        registry.add("app.sqlite.path", () -> "target/no-such-journal.lgd");
        registry.add("app.security.username", () -> "admin");
        registry.add("app.security.password", () -> "test-password");
        registry.add("app.mcp.token", () -> " ");
    }

    @BeforeEach
    void healthIsKnown() {
        when(basesHealth.status(any())).thenReturn(Status.UP);
    }

    @Test
    void anonymousIsRejected() throws Exception {
        mvc.perform(get("/api/settings")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/logs")).andExpect(status().isUnauthorized());
        mvc.perform(get("/logs").accept(MediaType.TEXT_HTML))
                .andExpect(status().is3xxRedirection()).andExpect(redirectedUrlPattern("**/login"));
        mvc.perform(post("/api/settings/cleanup_days").with(csrf()).content("10"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/settings").with(httpBasic("admin", "wrong"))).andExpect(status().isUnauthorized());
        assertThat(count("Settings")).isZero();
    }

    /** Пустой токен выключает MCP: адреса /mcp нет, пустой Bearer никуда не пускает. */
    @Test
    void mcpIsOffWithoutToken() throws Exception {
        assertThat(context.getBeanNamesForType(McpConfig.class)).isEmpty();
        mvc.perform(post("/mcp").with(csrf()).header("Authorization", "Bearer ").content("{}"))
                .andExpect(result -> assertThat(result.getResponse().getStatus()).isIn(302, 401));
        mvc.perform(post("/mcp").with(csrf()).with(httpBasic("admin", "test-password")).content("{}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void requestWithoutCsrfTokenDoesNotChangeSettings() throws Exception {
        mvc.perform(post("/api/settings/cleanup_days").with(httpBasic("admin", "test-password")).content("10"))
                .andExpect(status().isForbidden());
        assertThat(count("Settings")).isZero();
    }

    /** Повторяет то, что делает страница: вход через форму, токен из meta, сохранение. */
    @Test
    void logsPageCanSaveSettings() throws Exception {
        MockHttpSession session = (MockHttpSession) mvc.perform(post("/login").with(csrf())
                        .param("username", "admin").param("password", "test-password"))
                .andExpect(status().is3xxRedirection()).andReturn().getRequest().getSession();

        String html = mvc.perform(get("/logs").session(session))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        mvc.perform(post("/api/settings/cleanup_excluded_event_ids").session(session)
                        .header(meta(html, "csrf-header"), meta(html, "csrf-token"))
                        .contentType(MediaType.TEXT_PLAIN).content("1, 5"))
                .andExpect(status().isOk());

        assertThat(jdbc.queryForObject("SELECT setting_value FROM Settings", String.class)).isEqualTo("1,5");
    }

    @ParameterizedTest
    @CsvSource({
            "unknown_key, 1", "cleanup_days, 0", "cleanup_days, -1", "cleanup_days, abc", "cleanup_days, ''",
            "cleanup_enabled, yes", "cleanup_excluded_event_ids, '1,x'", "cleanup_excluded_event_ids, '1,,2'",
            "journal_files_days, 6", "journal_files_days, ''", "journal_files_cleanup_enabled, 1", "journal_files_cleanup_enabled, true",
            "weekend_days, 8", "night_start_time, 25:00", "night_end_time, abc", "skipped_events, 'a\"b'"
    })
    void invalidSettingsAreRejected(String key, String value) throws Exception {
        save(key, value, 400);
        assertThat(count("Settings")).isZero();
    }

    @ParameterizedTest
    @CsvSource({
            "journal_files_days, 7", "journal_files_cleanup_enabled, false", "cleanup_days, 1", "cleanup_enabled, true", "cleanup_sqlite_enabled, false",
            "cleanup_excluded_event_ids, ''", "weekend_days, '6,7'", "night_start_time, 23:00:00", "night_end_time, ''",
            "skipped_events, '_$Transaction$_.Begin\nОбмен, загрузка'", "skipped_events, ''"
    })
    void validSettingsAreSaved(String key, String value) throws Exception {
        save(key, value, 200);
        assertThat(jdbc.queryForObject("SELECT setting_value FROM Settings WHERE setting_key = ?", String.class, key))
                .isEqualTo(value);
    }

    @Test
    void reportsWarnAboutSkippedEvents() throws Exception {
        jdbc.update("INSERT INTO SkippedEvents VALUES ('_$Job$_.Start', GETDATE()), ('_$Job$_.Old', '2020-01-01')");
        jdbc.update("INSERT INTO Settings VALUES ('skipped_events', '_$Session$_.Finish')");
        for (var report : java.util.Map.of("auth-audit", "_$Session$_.Finish", "current-users", "_$Session$_.Finish",
                "integrations", "_$Job$_.Start", "load-graph", "_$Job$_.Start, _$Session$_.Finish").entrySet()) {
            mvc.perform(get("/reports/fragment/" + report.getKey()).param("lang", "ru").with(httpBasic("admin", "test-password")))
                    .andExpect(status().isOk())
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().string(org.hamcrest.Matchers.containsString("записей " + report.getValue() + ".")));
        }
        mvc.perform(get("/reports/fragment/administrative-action").with(httpBasic("admin", "test-password")))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("alert-warning"))));
        mvc.perform(get("/api/settings/known-events").with(httpBasic("admin", "test-password")))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().string(org.hamcrest.Matchers.containsString("_$Transaction$_.Begin")));
    }

    @Test
    void backgroundTasksReportShowsStatus() throws Exception {
        jdbc.update("INSERT INTO EventNames (event_id, event_code) VALUES (1, '_$Job$_.Start'), (2, '_$Job$_.Fail')");
        jdbc.update("INSERT INTO EventLogSync (row_id, event_date, transaction_date, session_id, event_id) VALUES "
                + "(1, '20260304 10:00', '20260304', 1, 1), (2, '20260304 10:01', '20260304', 1, 2)");
        String html = mvc.perform(get("/reports/fragment/integrations").with(httpBasic("admin", "test-password"))
                        .param("from", "2026-03-04").param("to", "2026-03-04").param("lang", "ru"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("Ошибка выполнения");
    }

    @Test
    void limitedReportWarnsOnThePage() throws Exception {
        jdbc.update("INSERT INTO EventNames (event_id, event_code) VALUES (1, '_$Job$_.Start')");
        jdbc.update("INSERT INTO EventLogSync (row_id, event_date, transaction_date, session_id, event_id) "
                + "SELECT TOP (1001) ROW_NUMBER() OVER (ORDER BY (SELECT 1)), '20260304 10:00', '20260304', "
                + "ROW_NUMBER() OVER (ORDER BY (SELECT 1)), 1 FROM sys.all_columns");
        assertThat(integrationsReport()).contains("Показаны только последние").containsPattern("1.?000 строк");
        jdbc.update("DELETE FROM EventLogSync WHERE row_id > 5");
        assertThat(integrationsReport()).doesNotContain("Показаны только последние").contains("Выполняется");
    }

    private String integrationsReport() throws Exception {
        return mvc.perform(get("/reports/fragment/integrations").with(httpBasic("admin", "test-password"))
                        .param("from", "2026-03-04").param("to", "2026-03-04").param("lang", "ru"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    @Test
    void pagePeriodIncludesTheWholeLastSecond() throws Exception {
        jdbc.update("INSERT INTO EventLogSync (row_id, event_date, transaction_date, comment) VALUES "
                + "(1, '2026-03-04T23:59:59.900', '20260304', 'last-moment'), (2, '2026-03-05T00:00:00', '20260305', 'next-day')");
        String html = mvc.perform(get("/logs").with(httpBasic("admin", "test-password"))
                        .param("from", "2026-03-04T00:00:00").param("to", "2026-03-04T23:59:59"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("last-moment").doesNotContain("next-day");
    }

    /** Общий статус собирается вместе с ping и diskSpace, которые всегда UP. */
    @ParameterizedTest
    @CsvSource({"UNKNOWN, 200", "DEGRADED, 200", "DOWN, 503", "UP, 200"})
    void overallHealthStatusFollowsBases(String basesStatus, int httpStatus) throws Exception {
        when(basesHealth.health()).thenReturn(Health.status(basesStatus).build());
        when(basesHealth.getHealth(anyBoolean())).thenCallRealMethod();
        mvc.perform(get("/actuator/health")).andExpect(status().is(httpStatus))
                .andExpect(jsonPath("$.status").value(basesStatus));
    }

    @Test
    void emptyCredentialsAreRefused() {
        SecurityConfig config = new SecurityConfig();
        assertThatThrownBy(() -> config.userDetailsService("admin", " ", config.passwordEncoder(), new StandardEnvironment()))
                .isInstanceOf(IllegalStateException.class);
    }

    private void save(String key, String value, int expectedStatus) throws Exception {
        mvc.perform(post("/api/settings/" + key).with(httpBasic("admin", "test-password")).with(csrf())
                .contentType(MediaType.TEXT_PLAIN).content(value)).andExpect(status().is(expectedStatus));
    }

    private static String meta(String html, String name) {
        Matcher matcher = Pattern.compile("<meta name=\"" + name + "\" content=\"([^\"]+)\"").matcher(html);
        assertThat(matcher.find()).as("meta " + name).isTrue();
        return matcher.group(1);
    }
}
