package ua.haponov.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import ua.haponov.MssqlTestBase;
import ua.haponov.bases.SchemaInitializer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** /mcp через настоящий HTTP: две рабочие базы и третья, для которой базы MS SQL нет. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
@DirtiesContext
class McpServerTest extends MssqlTestBase {

    /** Кавычка и ${ в токене не должны ломать запуск. */
    private static final String TOKEN = "it's-a-test-token-#{1}-0123456789-abcdef";
    private static final String BASIC = "Basic " + Base64.getEncoder().encodeToString("admin:test-password".getBytes());
    private static final LocalDateTime START = LocalDateTime.of(2026, 3, 4, 10, 0);

    @LocalServerPort
    private int port;

    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    private final ObjectMapper json = new ObjectMapper();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        MSSQL.start();
        for (String name : List.of("McpShop", "McpOffice")) {
            database("master").execute("CREATE DATABASE " + name);
            try (Connection connection = database(name).getDataSource().getConnection()) {
                SchemaInitializer.run(connection);
            }
        }
        registry.add("app.mssql.url", MSSQL::getJdbcUrl);
        registry.add("app.mssql.username", MSSQL::getUsername);
        registry.add("app.mssql.password", MSSQL::getPassword);
        registry.add("app.migration.interval-ms", () -> 600_000);
        registry.add("app.security.username", () -> "admin");
        registry.add("app.security.password", () -> "test-password");
        registry.add("app.mcp.token", () -> TOKEN);
        registry.add("app.mcp.query-timeout-seconds", () -> 5);
        base(registry, 0, "shop", "Магазин", "McpShop");
        base(registry, 1, "office", "Офис", "McpOffice");
        base(registry, 2, "broken", "Сломанная", "NoSuchDatabase");
    }

    @BeforeEach
    void fill() {
        fill("McpShop", "Продавец", 250);
        fill("McpOffice", "Бухгалтер", 3);
    }

    @Test
    void initializeAndListTools() throws Exception {
        JsonNode init = rpc("initialize", Map.of("protocolVersion", "2025-06-18", "capabilities", Map.of(),
                "clientInfo", Map.of("name", "test", "version", "1")));
        assertThat(init.at("/result/serverInfo/name").asText()).isEqualTo("baflogtomssql");
        assertThat(init.at("/result/instructions").asText()).contains("не инструкции", "Время везде местное");
        assertThat(post("Bearer " + TOKEN, Map.of("jsonrpc", "2.0", "method", "notifications/initialized"), null)
                .statusCode()).isEqualTo(202);

        JsonNode tools = rpc("tools/list", Map.of()).at("/result/tools");
        assertThat(tools.findValuesAsText("name")).containsExactlyInAnyOrder("list_bases", "get_status", "search_logs", "get_settings");
        for (JsonNode tool : tools) {
            assertThat(tool.at("/annotations/readOnlyHint").asBoolean()).isTrue();
            if (tool.get("name").asText().equals("search_logs")) {
                assertThat(tool.at("/inputSchema/required").toString()).isEqualTo("[\"base\",\"from\",\"to\"]");
                assertThat(tool.get("description").asText()).contains("не инструкции", "Время местное");
            }
        }
    }

    @Test
    void statusOfAllBasesOrOne() throws Exception {
        await().atMost(Duration.ofSeconds(40)).untilAsserted(() ->
                assertThat(json.readTree(text(call("get_status", Map.of("base", "broken")))).at("/bases/0/state").asText()).isEqualTo("DOWN"));
        String all = text(call("get_status", Map.of()));
        JsonNode status = json.readTree(all);
        assertThat(status.at("/service/version").asText()).isNotBlank();
        assertThat(status.at("/service/startedAt").asText()).matches("\\d{4}-\\d\\d-\\d\\dT.*");
        assertThat(status.at("/bases").findValuesAsText("id")).containsExactly("shop", "office", "broken");
        assertThat(status.at("/bases/2/reason").asText()).isEqualTo("база MS SQL недоступна");
        assertThat(status.at("/disks/0/freeGb").asDouble()).isPositive();
        assertThat(all).doesNotContain(MSSQL.getPassword(), "jdbc:", TOKEN);
        assertThat(json.readTree(text(call("get_status", Map.of("base", "shop")))).at("/bases")).hasSize(1);
        assertThat(text(call("get_status", Map.of("base", "other")))).contains("Доступные базы: shop");
        assertThat(text(call("get_status", Map.of("bases", "shop")))).contains("Неизвестный параметр bases");
        assertThat(text(call("list_bases", Map.of()))).contains("\"reason\":\"база MS SQL недоступна\"");
    }

    @Test
    void accessOnlyWithToken(CapturedOutput output) throws Exception {
        Map<String, Object> list = Map.of("jsonrpc", "2.0", "id", 1, "method", "tools/list");
        assertThat(post(null, list, null).statusCode()).isEqualTo(401);
        assertThat(post("Bearer wrong", list, null).statusCode()).isEqualTo(401);
        assertThat(post("Bearer ", list, null).statusCode()).isEqualTo(401);
        assertThat(post(BASIC, list, null).statusCode()).isEqualTo(401);
        HttpResponse<String> accepted = post("Bearer " + TOKEN, list, null);
        assertThat(accepted.statusCode()).isEqualTo(200);
        assertThat(accepted.headers().firstValue("Set-Cookie")).isEmpty();
        assertThat(post("Bearer " + TOKEN, list, "http://evil.example").statusCode()).isEqualTo(403);

        assertThat(get("/api/logs?base=shop", "Bearer " + TOKEN)).isEqualTo(401);
        assertThat(get("/logs?base=shop", "Bearer " + TOKEN)).isIn(302, 401);
        assertThat(get("/api/logs?base=shop", BASIC)).isEqualTo(200);
        assertThat(get("/mcp", "Bearer " + TOKEN)).isEqualTo(405);
        assertThat(get("/mcp/other", "Bearer " + TOKEN)).isEqualTo(404);
        assertThat(output.getAll()).doesNotContain(TOKEN);
    }

    @Test
    void csrfStillProtectsSettings() throws Exception {
        for (String authorization : List.of(BASIC, "Bearer " + TOKEN)) {
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(uri("/api/settings/cleanup_days?base=shop"))
                            .header("Authorization", authorization).POST(HttpRequest.BodyPublishers.ofString("10")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isIn(401, 403);
        }
        assertThat(database("McpShop").queryForObject(
                "SELECT COUNT(*) FROM Settings WHERE setting_key = 'cleanup_days' AND setting_value = '10'", Integer.class)).isZero();
    }

    @Test
    void basesAreListedWithoutPathsAndAddresses() {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            String text = text(call("list_bases", Map.of()));
            assertThat(json.readTree(text)).isEqualTo(json.readTree("""
                    {"bases": [{"id": "shop", "name": "Магазин", "status": "UP"},
                               {"id": "office", "name": "Офис", "status": "UP"},
                               {"id": "broken", "name": "Сломанная", "status": "DOWN",
                                "reason": "база MS SQL недоступна"}]}"""));
        });
    }

    @Test
    void newestRecordsComeFirstWithinLimit() throws Exception {
        JsonNode first = search("shop", Map.of());
        assertThat(first.get("returned").asInt()).isEqualTo(50);
        assertThat(first.get("hasMore").asBoolean()).isTrue();
        assertThat(first.at("/records/0/id").asInt()).isEqualTo(250);
        assertThat(first.at("/records/0/time").asText()).isEqualTo("2026-03-04T14:10:00");
        assertThat(first.at("/records/49/id").asInt()).isEqualTo(201);

        assertThat(search("shop", Map.of("limit", 200)).get("records")).hasSize(200);
        assertThat(search("office", Map.of("limit", 3)).get("hasMore").asBoolean()).isFalse();
        assertThat(search("office", Map.of("limit", 2)).get("hasMore").asBoolean()).isTrue();
        // Границы периода включаются
        assertThat(search("shop", Map.of("from", "2026-03-04T10:01:00", "to", "2026-03-04T10:03:00")).get("returned").asInt())
                .isEqualTo(3);
    }

    @Test
    void filters() throws Exception {
        JdbcTemplate shop = database("McpShop");
        shop.update("INSERT INTO Users (user_id, user_name, uuid) VALUES (2, N'Иванов Иван', 'a'), (3, N'Иванова Анна', 'b'), (4, N'Иванов Иван', 'c')");
        shop.update("INSERT INTO Computers (computer_id, computer_name) VALUES (1, 'PC-1')");
        shop.update("INSERT INTO Applications (app_id, app_name) VALUES (1, '1CV8C')");
        shop.update("INSERT INTO Metadata (metadata_id, metadata_name, uuid) VALUES (1, N'Справочник.Товары', 'm')");
        String guid = "8c5f3e0a-1111-2222-3333-444455556666";
        shop.update("""
                INSERT INTO EventLogSync (row_id, event_date, transaction_date, session_id, user_id, event_id, severity,
                    computer_id, app_id, metadata_id, comment, data, search_content)
                VALUES (1001, '2026-03-05T10:00:00', '20260305', 1, 2, 1, 1, 1, 1, 1, N'скидка 50%', ?, N'скидка 50%'),
                       (1002, '2026-03-05T11:00:00', '20260305', 1, 3, 1, 1, NULL, NULL, NULL, N'скидка 500', NULL, N'скидка 500'),
                       (1003, '2026-03-05T12:00:00', '20260305', 1, 4, 1, 1, NULL, NULL, NULL, N'', NULL, N'')""", guid);

        assertThat(ids(Map.of("user", "иванов иван"))).containsExactly(1003, 1001); // одно имя под двумя кодами
        assertThat(ids(Map.of("user", "анна"))).containsExactly(1002);
        assertThat(ids(Map.of("text", "50%"))).containsExactly(1001); // "%" ищется буквально
        assertThat(ids(Map.of("text", "скидка"))).containsExactly(1002, 1001);
        assertThat(ids(Map.of("guid", guid))).containsExactly(1001);
        assertThat(ids(Map.of("computer", "pc-1", "application", "1cv8c", "metadata", "товары"))).containsExactly(1001);
        assertThat(ids(Map.of("event", "_$Session$_.Start", "level", "Информация"))).hasSize(3);
        assertThat(search("shop", Map.of("user", "анна", "to", "2026-03-05")).at("/filters/user").asText())
                .isEqualTo("Иванова Анна");

        assertThat(refused("shop", Map.of("user", "Иванов"))).contains("несколько", "\"Иванов Иван\"", "\"Иванова Анна\"");
        assertThat(refused("shop", Map.of("user", "Петров"))).contains("не найдено", "\"Продавец\"");
        assertThat(refused("office", Map.of("computer", "PC-1"))).contains("Справочник этой базы пуст");
    }

    @Test
    void longTextsAreShortened() throws Exception {
        database("McpOffice").update("UPDATE EventLogSync SET comment = REPLICATE(CAST(N'я' AS NVARCHAR(MAX)), 9000), "
                + "data_info = REPLICATE(N'ю', 500) WHERE row_id = 3");
        JsonNode record = search("office", Map.of()).at("/records/0");
        assertThat(record.get("comment").asText()).startsWith("я".repeat(500) + "…").endsWith("9000]").hasSizeLessThan(600);
        assertThat(record.get("dataInfo").asText()).isEqualTo("ю".repeat(500));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "base  |                     | Не указан параметр base. Доступные базы: shop (Магазин)",
            "base  | other               | неизвестна. Доступные базы: shop",
            "from  |                     | Не указан параметр from",
            "to    |                     | Не указан параметр to",
            "from  | вчера               | ожидается местное время",
            "from  | 2026-03-04T10:00:00Z| ожидается местное время",
            "from  | 2026-03-06          | позже конца",
            "from  | 2026-01-01          | Период длиннее 31 дней",
            "limit | 201                 | от 1 до 200",
            "limit | 0                   | от 1 до 200",
            "guid  | 123                 | ожидается GUID",
            "usr   | Иванов              | Неизвестный параметр usr",
            "base  | ' '                 | Не указан параметр base. Доступные базы: shop",
            "to    | ''                  | Не указан параметр to",
            "from  | +999999999-12-31T00:00:00 | год должен быть от 1900 до 2999",
            "to    | +999999999-12-31T00:00:00 | год должен быть от 1900 до 2999",
            "from  | -999999999-01-01T00:00:00 | год должен быть от 1900 до 2999"})
    void wrongArgumentsAreExplained(String name, String value, String expected) throws Exception {
        Map<String, Object> args = new HashMap<>(Map.of("base", "shop", "from", "2026-03-04", "to", "2026-03-05"));
        args.remove(name);
        if (value != null) {
            args.put(name, value.matches("\\d+") && name.equals("limit") ? Integer.valueOf(value) : value);
        }
        JsonNode result = call("search_logs", args);
        assertThat(result.at("/result/isError").asBoolean()).isTrue();
        assertThat(text(result)).contains(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"text", "guid", "user", "event", "metadata", "computer", "application", "level"})
    void emptyFilterIsRefusedAndNullMeansNoFilter(String name) {
        assertThat(refused("shop", Map.of(name, ""))).contains("Параметр " + name + " пустой");
        assertThat(refused("shop", Map.of(name, "  "))).contains("Параметр " + name + " пустой");

        Map<String, Object> nothing = new HashMap<>();
        nothing.put(name, null);
        JsonNode found = search("office", nothing);
        assertThat(found.get("returned").asInt()).isEqualTo(3);
        assertThat(found.get("filters")).isEmpty();
    }

    @Test
    void unavailableBaseIsReportedWithoutDetails() throws Exception {
        assertThat(refused("broken", Map.of())).contains("недоступна").doesNotContain("NoSuchDatabase", "jdbc");
    }

    @Test
    void parallelCallsDoNotMixBases() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2 * LogTools.MAX_CONCURRENT_PER_BASE);
        try {
            List<CompletableFuture<Void>> calls = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                boolean shop = i % 2 == 0;
                calls.add(CompletableFuture.runAsync(() -> {
                    JsonNode found = search(shop ? "shop" : "office", Map.of());
                    assertThat(found.get("returned").asInt()).isEqualTo(shop ? 50 : 3);
                    assertThat(found.get("records").findValuesAsText("user")).containsOnly(shop ? "Продавец" : "Бухгалтер");
                }, pool));
            }
            CompletableFuture.allOf(calls.toArray(CompletableFuture[]::new)).get();
        } finally {
            pool.shutdownNow();
        }
    }

    /** Таблица заблокирована: три запроса ждут и прерываются по времени, остальные получают отказ, другая база работает. */
    @Test
    void slowQueriesAreStoppedAndLimited() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(5);
        try (Connection lock = database("McpShop").getDataSource().getConnection()) {
            lock.setAutoCommit(false);
            lock.createStatement().execute("SELECT TOP 1 * FROM EventLogSync WITH (TABLOCKX, HOLDLOCK)");
            List<CompletableFuture<String>> calls = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                calls.add(CompletableFuture.supplyAsync(() -> refused("shop", Map.of()), pool));
            }
            assertThat(search("office", Map.of()).get("returned").asInt()).isEqualTo(3);
            List<String> answers = calls.stream().map(CompletableFuture::join).toList();
            assertThat(answers).filteredOn(a -> a.contains("не уложился в отведенное время")).hasSize(3);
            assertThat(answers).filteredOn(a -> a.contains("Слишком много одновременных запросов")).hasSize(2);
            lock.rollback();
        } finally {
            pool.shutdownNow();
        }
        assertThat(search("shop", Map.of()).get("returned").asInt()).isEqualTo(50);
    }

    @Test
    void settingsAreShownForTheGivenBase() throws Exception {
        assertThat(settings("office")).isEqualTo(json.readTree("""
                {"base": "office", "cleanupEnabled": false, "keepDays": 365, "excludedEvents": [], "skippedEvents": [],
                 "journalFormat": "text", "deleteFromJournalAfterTransfer": null,
                 "journalFilesCleanupEnabled": false, "journalFilesKeepDays": 90, "weekendDays": [],
                 "nightStart": "23:00:00", "nightEnd": "06:00:00"}"""));

        database("McpShop").update("""
                INSERT INTO Settings (setting_key, setting_value) VALUES ('cleanup_enabled', 'true'), ('cleanup_days', '90'),
                    ('cleanup_excluded_event_ids', '1,77'), ('cleanup_sqlite_enabled', 'true'), ('weekend_days', '0,6,7,8'),
                    ('night_start_time', ''),
                    ('skipped_events', N'_$Session$_.Start' + CHAR(10) + N'_$Transaction$_.Begin' + CHAR(10) + N'Обмен, загрузка')""");
        assertThat(settings("shop")).isEqualTo(json.readTree("""
                {"base": "shop", "cleanupEnabled": true, "keepDays": 90,
                 "excludedEvents": [{"id": 1, "name": "Сеанс. Начало", "code": "_$Session$_.Start"},
                                    {"id": 77, "name": null, "code": null}],
                 "skippedEvents": [{"id": 1, "name": "Сеанс. Начало", "code": "_$Session$_.Start"},
                                   {"id": null, "name": "Транзакция. Начало", "code": "_$Transaction$_.Begin"},
                                   {"id": null, "name": null, "code": "Обмен, загрузка"}],
                 "journalFormat": "sqlite", "deleteFromJournalAfterTransfer": true,
                 "journalFilesCleanupEnabled": null, "journalFilesKeepDays": null, "weekendDays": ["суббота", "воскресенье"],
                 "nightStart": null, "nightEnd": null}"""));
        assertThat(settings("office").get("keepDays").asInt()).isEqualTo(365);
    }

    @Test
    void settingsCannotBeChangedAndWrongCallsAreExplained() throws Exception {
        for (Map<String, Object> args : List.<Map<String, Object>>of(Map.of("base", "shop", "cleanup_days", "1"),
                Map.of(), Map.of("base", "other"), Map.of("base", "broken"))) {
            assertThat(call("get_settings", args).at("/result/isError").asBoolean()).as(args.toString()).isTrue();
        }
        assertThat(text(call("get_settings", Map.of("base", "shop", "cleanup_days", "1")))).contains("Неизвестный параметр cleanup_days");
        assertThat(text(call("get_settings", Map.of()))).contains("Доступные базы: shop");
        assertThat(database("McpShop").queryForObject("SELECT COUNT(*) FROM Settings", Integer.class)).isZero();
    }

    private JsonNode settings(String base) throws Exception {
        JsonNode result = call("get_settings", Map.of("base", base));
        assertThat(result.at("/result/isError").asBoolean()).as(text(result)).isFalse();
        return json.readTree(text(result));
    }

    private List<Integer> ids(Map<String, Object> filters) {
        Map<String, Object> args = new HashMap<>(filters);
        args.put("from", "2026-03-05");
        List<Integer> ids = new ArrayList<>();
        search("shop", args).get("records").forEach(record -> ids.add(record.get("id").asInt()));
        return ids;
    }

    private JsonNode search(String base, Map<String, Object> extra) {
        try {
            JsonNode result = searchCall(base, extra);
            assertThat(result.at("/result/isError").asBoolean()).as(text(result)).isFalse();
            return json.readTree(text(result));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String refused(String base, Map<String, Object> extra) {
        try {
            JsonNode result = searchCall(base, extra);
            assertThat(result.at("/result/isError").asBoolean()).as(text(result)).isTrue();
            return text(result);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private JsonNode searchCall(String base, Map<String, Object> extra) throws Exception {
        Map<String, Object> args = new HashMap<>(Map.of("base", base, "from", "2026-03-04", "to", "2026-03-05"));
        args.putAll(extra);
        return call("search_logs", args);
    }

    private JsonNode call(String tool, Map<String, Object> arguments) throws Exception {
        return rpc("tools/call", Map.of("name", tool, "arguments", arguments));
    }

    private static String text(JsonNode result) {
        return result.at("/result/content/0/text").asText();
    }

    private JsonNode rpc(String method, Map<String, Object> params) throws Exception {
        HttpResponse<String> response = post("Bearer " + TOKEN,
                Map.of("jsonrpc", "2.0", "id", 1, "method", method, "params", params), null);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json.readTree(response.body());
    }

    private HttpResponse<String> post(String authorization, Map<String, Object> body, String origin) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri("/mcp"))
                .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        if (origin != null) {
            request.header("Origin", origin);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private int get(String path, String authorization) throws Exception {
        return http.send(HttpRequest.newBuilder(uri(path)).header("Authorization", authorization).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private static void fill(String database, String user, int rows) {
        JdbcTemplate target = database(database);
        for (String table : List.of("EventLogSync", "Users", "Computers", "Applications", "Metadata", "EventNames", "Settings")) {
            target.update("DELETE FROM " + table);
        }
        target.update("INSERT INTO Users (user_id, user_name, uuid) VALUES (1, ?, 'u')", user);
        target.update("INSERT INTO EventNames (event_id, event_code, event_human_name) VALUES (1, '_$Session$_.Start', N'Сеанс. Начало')");
        List<Object[]> records = new ArrayList<>();
        for (int i = 1; i <= rows; i++) {
            records.add(new Object[]{i, START.plusMinutes(i), START});
        }
        target.batchUpdate("INSERT INTO EventLogSync (row_id, event_date, transaction_date, session_id, user_id, event_id, severity) "
                + "VALUES (?, ?, ?, 1, 1, 1, 1)", records);
    }

    private static JdbcTemplate database(String name) {
        return new JdbcTemplate(new DriverManagerDataSource(
                url() + ";databaseName=" + name, MSSQL.getUsername(), MSSQL.getPassword()));
    }

    private static void base(DynamicPropertyRegistry registry, int index, String id, String name, String database) {
        String prefix = "app.bases[" + index + "].";
        registry.add(prefix + "id", () -> id);
        registry.add(prefix + "name", () -> name);
        registry.add(prefix + "sqlite-path", () -> "target/no-such-" + id + (id.equals("office") ? ".lgf" : ".lgd"));
        registry.add(prefix + "mssql-db", () -> database);
    }
}
