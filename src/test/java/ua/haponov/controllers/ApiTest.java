package ua.haponov.controllers;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import ua.haponov.MssqlTestBase;
import ua.haponov.services.CleanupService;
import ua.haponov.services.LogMigrationService;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** API для внешних программ: доступ, порядок, поля ответа и ошибки. Ответы проверяются через настоящий HTTP. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@DirtiesContext
class ApiTest extends MssqlTestBase {

    private static final String TOKEN = "test-token-0123456789-0123456789-abcdef";
    /** Выражения в пароле не должны вычисляться. */
    private static final String READER_PASSWORD = "p#{1+1}${HOME}:пароль";
    private static final String READER = basic("reader", READER_PASSWORD);
    private static final String ADMIN = basic("admin", "test-password");
    private static final String GUID = "8c5f3e0a-1111-2222-3333-444455556666";

    @LocalServerPort
    private int port;
    @Autowired
    private MockMvc mvc;
    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping mappings;

    // Фоновые задачи в этом тесте не нужны
    @MockBean
    private LogMigrationService migrationService;
    @MockBean
    private CleanupService cleanupService;

    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    private final ObjectMapper json = new ObjectMapper();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        MSSQL.start();
        registry.add("app.mssql.url", MSSQL::getJdbcUrl);
        registry.add("app.mssql.username", MSSQL::getUsername);
        registry.add("app.mssql.password", MSSQL::getPassword);
        registry.add("app.security.username", () -> "admin");
        registry.add("app.security.password", () -> "test-password");
        registry.add("app.reader.username", () -> "reader");
        registry.add("app.reader.password", () -> READER_PASSWORD);
        registry.add("app.mcp.token", () -> TOKEN);
        registry.add("app.api.query-timeout-seconds", () -> 1);
        base(registry, 0, "shop", "Магазин", "master");
        base(registry, 1, "broken", "Сломанная", "NoSuchDatabase");
    }

    @BeforeEach
    void fill() {
        jdbc.update("INSERT INTO EventNames (event_id, event_code, event_human_name) VALUES (1, '_$Data$_.New', N'Данные. Добавление')");
        // У записей 2 и 3 одно время, порядок определяет номер
        jdbc.update("""
                INSERT INTO EventLogSync (row_id, event_date, transaction_date, session_id, transaction_id, event_id, severity,
                    comment, data, search_content)
                VALUES (1, '2026-03-04T12:00:00', '20260304', 7, 42, 1, 1, N'Реалізація ґудзиків', ?, N'Реалізація ґудзиків'),
                       (2, '2026-03-04T10:00:00', '20260304', 7, NULL, 1, 1, N'второй', N'{"S","секрет"}', N'второй'),
                       (3, '2026-03-04T10:00:00', '20260304', 7, NULL, NULL, NULL, N'третий', ?, N'третий'),
                       (4, '2026-03-04T23:59:59.500', '20260304', 7, NULL, 1, 1, N'конец дня', NULL, N'конец дня'),
                       (5, '2026-03-03T10:00:00', '20260303', 7, NULL, 1, 1, N'вчера', '', N'вчера')""",
                GUID, "секрет".repeat(6));
    }

    /** Адреса берутся из самого сервиса: новый адрес без разрешения читателю тест проверит сам. */
    @Test
    void accessMatrix() throws Exception {
        Set<String> paths = new TreeSet<>(List.of("/", "/unknown", "/error", "/api", "/api/unknown", "/api/logs/", "/api/logs/1",
                "/api/bases/1", "/api/dictionaries/unknown", "/actuator", "/actuator/info", "/actuator/metrics",
                "/actuator/health/bases", "/favicon.png", "/mcp"));
        mappings.getHandlerMethods().keySet().forEach(info -> info.getPatternValues().forEach(pattern ->
                paths.add(pattern.replace("{type}", "top-errors").replace("{key}", "unknown"))));
        assertThat(paths).contains("/logs", "/api/logs", "/api/settings", "/api/settings/unknown", "/api/status",
                "/api/journal/confirm", "/reports/fragment/top-errors", "/api/dictionaries/all");

        List<String> openToReader = new ArrayList<>();
        for (String path : paths) {
            for (HttpMethod method : HttpMethod.values()) {
                if (method == HttpMethod.TRACE) {
                    continue; // отклоняет сам сервер
                }
                String what = method + " " + path;
                boolean mcp = path.equals("/mcp");
                int reader = codeOf(method, path, user("reader").roles("READER"));
                if (reader != 403 && !(mcp && reader == 401)) {
                    openToReader.add(what);
                }
                assertThat(codeOf(method, path, user("admin").roles("ADMIN"))).as("admin " + what)
                        .satisfies(code -> assertThat(code == 401 || code == 403).isEqualTo(mcp));
                assertThat(codeOf(method, path, r -> r)).as("anonymous " + what).isIn(path.startsWith("/api/") ? List.of(401) : List.of(302, 401));
                if (!mcp) {
                    assertThat(codeOf(method, path, bearer())).as("MCP token " + what)
                            .isIn(path.startsWith("/api/") ? List.of(401) : List.of(302, 401));
                }
            }
        }
        assertThat(openToReader).containsExactlyInAnyOrder("GET /api/logs", "GET /api/bases", "GET /actuator/info",
                "GET /api/dictionaries/all", "GET /api/dictionaries/users", "GET /api/dictionaries/event-names",
                "GET /api/dictionaries/computers", "GET /api/dictionaries/applications", "GET /api/dictionaries/metadata",
                "GET /api/dictionaries/severity-levels", "GET /api/dictionaries/unknown");
    }

    @Test
    void healthDetailsAreOnlyForAdmin() throws Exception {
        assertThat(send("/actuator/health", ADMIN).body()).contains("components");
        assertThat(send("/actuator/health", READER).body()).contains("status").doesNotContain("components", "broken");
        assertThat(send("/actuator/health", null).body()).contains("status").doesNotContain("components", "broken");
    }

    /** По этому адресу скрипт обновления узнает, какая версия запустилась. */
    @Test
    void versionIsShownAfterLogin() throws Exception {
        for (String who : List.of(ADMIN, READER)) {
            JsonNode info = json.readTree(send("/actuator/info", who).body());
            assertThat(info.fieldNames()).toIterable().containsExactly("version", "commit", "dirty", "buildTime");
            assertThat(info.get("version").asText()).matches("\\d+\\.\\d+\\.\\d+");
            assertThat(info.get("commit").asText()).matches("[0-9a-f]{7}|unknown");
        }
        var anonymous = send("/actuator/info", null);
        assertThat(anonymous.statusCode()).isEqualTo(401);
        assertThat(anonymous.body()).doesNotContain("version", "commit");
        String version = "baf-log-to-mssql " + json.readTree(send("/actuator/info", ADMIN).body()).get("version").asText() + " (";
        assertThat(send("/logs?base=shop", ADMIN).body()).contains(version);
        assertThat(send("/logs?base=broken", ADMIN).body()).contains(version);
    }

    @Test
    void loginFormGivesReaderNothingMore() throws Exception {
        MockHttpSession session = (MockHttpSession) mvc.perform(post("/login").with(csrf())
                        .param("username", "reader").param("password", READER_PASSWORD))
                .andExpect(status().is3xxRedirection()).andReturn().getRequest().getSession();
        mvc.perform(get("/api/logs").session(session)).andExpect(status().isOk());
        mvc.perform(get("/logs").session(session)).andExpect(status().isForbidden());
        mvc.perform(get("/api/settings").session(session)).andExpect(status().isForbidden());
        mvc.perform(post("/api/settings/cleanup_days").session(session).with(csrf()).content("10"))
                .andExpect(status().isForbidden());
        assertThat(count("Settings")).isZero();
    }

    @Test
    void readerReadsLogsDictionariesAndBases() throws Exception {
        assertThat(ok("/api/bases").toString()).isEqualTo(
                "[{\"id\":\"shop\",\"name\":\"Магазин\"},{\"id\":\"broken\",\"name\":\"Сломанная\"}]");
        assertThat(ok("/api/dictionaries/event-names").at("/0/event_code").asText()).isEqualTo("_$Data$_.New");
        assertThat(ok("/api/logs?base=shop").get("totalElements").asInt()).isEqualTo(5);
    }

    @ParameterizedTest
    @CsvSource({"'', 5 2 3 1 4", "&order=asc, 5 2 3 1 4", "&order=desc, 4 1 3 2 5",
            "&order=asc&size=2&page=1, 3 1", "&order=desc&size=2&page=0, 4 1", "&order=desc&size=2&page=1, 3 2",
            "&order=desc&size=2&page=2, 5", "&order=desc&size=2&page=3, ''"})
    void orderAndPages(String params, String expected) throws Exception {
        JsonNode found = ok("/api/logs?base=shop" + params);
        assertThat(ids(found)).isEqualTo(expected);
        assertThat(found.get("totalElements").asInt()).isEqualTo(5);
    }

    @Test
    void orderWorksTogetherWithTextAndGuid() throws Exception {
        assertThat(ids(ok("/api/logs?order=desc&from=2026-03-04T00:00:00&search=" + encode("Т")))).isEqualTo("3 2");
        assertThat(ids(ok("/api/logs?order=desc&guid=" + GUID))).isEqualTo("1");
    }

    @Test
    void newFields() throws Exception {
        JsonNode rows = ok("/api/logs").get("content");
        JsonNode first = rows.get(3);
        assertThat(first.get("id").asInt()).isEqualTo(1);
        assertThat(first.get("data").asText()).isEqualTo(GUID);
        assertThat(first.get("eventCode").asText()).isEqualTo("_$Data$_.New");
        assertThat(first.get("eventName").asText()).isEqualTo("Данные. Добавление");
        assertThat(first.get("severityId").asInt()).isEqualTo(1);
        assertThat(first.get("session").asInt()).isEqualTo(7);
        assertThat(first.get("transactionId").asInt()).isEqualTo(42);

        // Не GUID, даже той же длины, не отдается; пустые значения - null, а не пропуск поля
        for (int i : new int[]{0, 1, 2, 4}) {
            assertThat(rows.get(i).get("data").isNull()).isTrue();
        }
        assertThat(rows.get(2).get("eventCode").isNull()).isTrue();
        assertThat(rows.get(2).get("severityId").isNull()).isTrue();
        assertThat(rows.toString()).doesNotContain("секрет");
    }

    @Test
    void cyrillicParametersAndLiteralEndOfPeriod() throws Exception {
        assertThat(ids(ok("/api/logs?search=" + encode("реалізація ґ")))).isEqualTo("1");
        assertThat(ids(ok("/api/logs?from=2026-03-04T00:00:00&to=2026-03-04T23:59:59"))).isEqualTo("2 3 1");
        assertThat(ids(ok("/api/logs?from=2026-03-04T00:00:00&to=2026-03-04T23:59:59.999"))).isEqualTo("2 3 1 4");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "/api/logs?from=2026-03-04          | 400 | Invalid value of parameter 'from': expected local date and time like 2026-03-04T10:00:00",
            "/api/logs?to=%2B12026-03-04T10:00:00 | 400 | Invalid value of parameter 'to': year must be from 1 to 9999",
            "/api/logs?order=down               | 400 | Invalid value of parameter 'order': expected asc or desc",
            "/api/logs?page=x                   | 400 | Invalid value of parameter 'page': expected an integer",
            "/api/logs?userIds=1,x              | 400 | Invalid value of parameter 'userIds': expected integers separated by commas",
            "/api/logs?base=%D0%9C%D0%B0%D0%B3  | 404 | Unknown base",
            "/api/logs?base=broken              | 503 | Database is unavailable",
            "/api/dictionaries/unknown          | 404 | No static resource api/dictionaries/unknown.",
            "/api/settings                      | 403 | Access is denied",
            "/api/unknown                       | 403 | Access is denied"})
    void errorsAreJson(String path, int code, String message) throws Exception {
        assertError(send(path, READER), code, message);
    }

    @Test
    void loginErrorsAreJson() throws Exception {
        assertError(send("/api/logs", null), 401, "Authentication is required");
        assertError(send("/api/logs", basic("reader", "wrong")), 401, "Wrong user name or password");
        // Пароль с вычисленным выражением не подходит
        assertThat(send("/api/logs", basic("reader", "p2${HOME}:пароль")).statusCode()).isEqualTo(401);
    }

    @Test
    void lockedTableGivesTimeout() throws Exception {
        try (Connection connection = jdbc.getDataSource().getConnection(); Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute("SELECT TOP 1 1 FROM EventLogSync WITH (TABLOCKX, HOLDLOCK)");
            assertError(send("/api/logs", READER), 504, "Query took too long, narrow the period or add filters");
            connection.rollback();
        }
        assertThat(send("/api/logs", READER).statusCode()).isEqualTo(200);
    }

    @Test
    void unexpectedErrorDoesNotShowSql() throws Exception {
        jdbc.execute("EXEC sp_rename 'EventLogSync', 'EventLogSyncRenamed'");
        try {
            assertError(send("/api/logs", READER), 500, "Internal error, see the service log");
        } finally {
            jdbc.execute("EXEC sp_rename 'EventLogSyncRenamed', 'EventLogSync'");
        }
    }

    private void assertError(HttpResponse<String> response, int code, String message) throws Exception {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(code);
        assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("application/json");
        JsonNode body = json.readTree(response.body());
        assertThat(body).hasSize(1);
        assertThat(body.get("error").asText()).isEqualTo(message);
    }

    private JsonNode ok(String path) throws Exception {
        HttpResponse<String> response = send(path, READER);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json.readTree(response.body());
    }

    private HttpResponse<String> send(String path, String authorization) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private int codeOf(HttpMethod method, String path, RequestPostProcessor who) throws Exception {
        MockHttpServletRequestBuilder request = request(method, path).param("base", "shop").with(csrf()).with(who);
        MockHttpServletResponse response = mvc.perform(request).andReturn().getResponse();
        return response.getStatus();
    }

    private static RequestPostProcessor bearer() {
        return request -> {
            request.addHeader("Authorization", "Bearer " + TOKEN);
            return request;
        };
    }

    private static String ids(JsonNode found) {
        return String.join(" ", found.get("content").findValuesAsText("id"));
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String basic(String user, String password) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    private static void base(DynamicPropertyRegistry registry, int index, String id, String name, String database) {
        String prefix = "app.bases[" + index + "].";
        registry.add(prefix + "id", () -> id);
        registry.add(prefix + "name", () -> name);
        registry.add(prefix + "sqlite-path", () -> "target/no-such-" + id + ".lgd");
        registry.add(prefix + "mssql-db", () -> database);
    }
}
