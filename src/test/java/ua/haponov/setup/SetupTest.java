package ua.haponov.setup;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import ua.haponov.Main;
import ua.haponov.MssqlTestBase;
import ua.haponov.bases.WindowsLogin;

import java.io.IOException;
import java.net.CookieManager;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Настройка через страницу: настоящий сервис с перезапусками, запросы по HTTP и настоящий MS SQL. */
@ExtendWith(OutputCaptureExtension.class)
class SetupTest extends MssqlTestBase {

    private static final String JOURNAL = Path.of("src/test/resources/journal/p18").toAbsolutePath().toString();
    private static final String LGD = Path.of("src/test/resources/journal/lgd/1Cv8.lgd").toAbsolutePath().toString();
    private static final int ALL = 61;
    private static final int TRANSACTIONS = 11; // Begin и Commit; отмена (Rollback) переносится

    @TempDir
    private Path dir;
    private Path config;
    private ConfigurableApplicationContext app;
    private HttpClient client;
    private String login;

    @BeforeEach
    void names() {
        config = dir.resolve("config");
        login = "svc" + System.nanoTime();
    }

    @AfterEach
    void stop() {
        if (app != null) {
            app.close();
        }
    }

    @Test
    void cleanServiceStartsAndLeadsToTheSetupPage() throws Exception {
        start("--app.mcp.token=0123456789012345678901234567890123456789");
        assertThat(client.send(request("/actuator/health").build(), HttpResponse.BodyHandlers.ofString()))
                .satisfies(health -> assertThat(health.statusCode()).isEqualTo(200))
                .satisfies(health -> assertThat(health.body()).contains("\"status\":\"SETUP\""));
        assertThat(get("/api/bases").body()).isEqualTo("[]");
        assertThat(get("/api/logs").statusCode()).isEqualTo(409);
        assertThat(get("/api/logs").body()).contains("/setup");
        assertThat(get("/logs").uri().getPath()).isEqualTo("/setup");
        assertThat(get("/").uri().getPath()).isEqualTo("/setup");
        assertThat(get("/setup").body()).contains("Підключення до MS SQL").doesNotContain("??");
        assertThat(get("/setup?lang=ru").body()).contains("Подключение к MS SQL").doesNotContain("??");

        HttpResponse<String> mcp = client.send(request("/mcp")
                .header("Authorization", "Bearer 0123456789012345678901234567890123456789")
                .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                        + "\"params\":{\"name\":\"list_bases\",\"arguments\":{}}}")).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(mcp.statusCode()).isEqualTo(200);
        assertThat(mcp.body()).contains("bases").doesNotContain("\"isError\":true");
    }

    @Test
    void wholePathToTheFirstRecordRestartDetachAndReturn(CapturedOutput output) throws Exception {
        start();
        HttpResponse<String> connected = connect(login);
        assertThat(connected.statusCode()).isEqualTo(200);
        assertThat(connected.body()).contains(login).contains("Додати базу");

        JdbcTemplate server = database("master");
        assertThat(server.queryForObject("SELECT COUNT(*) FROM sys.server_role_members m JOIN sys.server_principals p "
                + "ON p.principal_id = m.member_principal_id WHERE p.name = ?", Integer.class, login)).isZero();
        assertThat(server.queryForList("SELECT permission_name FROM sys.server_permissions r JOIN sys.server_principals p "
                + "ON p.principal_id = r.grantee_principal_id WHERE p.name = ? ORDER BY 1", String.class, login))
                .containsExactly("CONNECT SQL", "CREATE ANY DATABASE");

        String database = "Logs_" + login;
        HttpResponse<String> added = add(Map.of("name", "Моя база", "id", "my", "database", database, "journal", JOURNAL,
                "keepDays", "30000", "skipped", "transactions"));
        assertThat(added.statusCode()).isEqualTo(200);
        assertThat(added.body()).contains("Моя база");
        awaitRecords(database, ALL - TRANSACTIONS);
        assertThat(database(database).queryForList("SELECT e.event_code FROM EventLogSync l JOIN EventNames e ON e.event_id = l.event_id "
                + "WHERE e.event_code LIKE '%Transaction%'", String.class)).containsExactly("_$Transaction$_.Rollback");
        assertThat(database(database).queryForObject("SELECT setting_value FROM Settings WHERE setting_key = 'skipped_events'", String.class))
                .isEqualTo("_$Transaction$_.Begin\n_$Transaction$_.Commit");
        assertThat(get("/logs?base=my").body()).contains("data-events=\"_$Transaction$_.Begin _$Transaction$_.Commit\"");
        assertThat(server.queryForMap("SELECT recovery_model_desc AS recovery, is_auto_update_stats_async_on AS async, "
                + "SUSER_SNAME(owner_sid) AS owner FROM sys.databases WHERE name = ?", database))
                .containsEntry("recovery", "SIMPLE").containsEntry("async", true).containsEntry("owner", login);
        assertThat(get("/api/settings?base=my").body()).contains("\"cleanup_enabled\":\"true\"", "\"cleanup_days\":\"30000\"");
        assertThat(get("/api/bases").body()).contains("\"id\":\"my\"");
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                assertThat(get("/actuator/health").body()).contains("\"status\":\"UP\""));

        app.close();
        start();
        assertThat(get("/api/logs?base=my").body()).contains("\"totalElements\":" + (ALL - TRANSACTIONS));

        assertThat(post("/setup/bases/detach", Map.of("id", "my")).body()).contains("Відключені бази");
        assertThat(get("/api/bases").body()).isEqualTo("[]");
        assertThat(get("/actuator/health").body()).contains("SETUP");
        assertThat(get("/api/logs?base=my").statusCode()).isEqualTo(409);
        assertThat(records(database)).isEqualTo(ALL - TRANSACTIONS);

        app.close();
        start();
        assertThat(get("/api/bases").body()).isEqualTo("[]");
        database(database).update("DELETE FROM EventLogSync WHERE row_id = 1"); // повторная загрузка вернула бы и ее
        assertThat(post("/setup/bases/reattach", Map.of("id", "my")).statusCode()).isEqualTo(200);
        assertThat(get("/api/logs?base=my").body()).contains("\"totalElements\":" + (ALL - TRANSACTIONS - 1));
        Thread.sleep(1500); // несколько циклов переноса
        assertThat(records(database)).isEqualTo(ALL - TRANSACTIONS - 1);
        assertThat(get("/api/settings?base=my").body()).contains("\"cleanup_days\":\"30000\"");

        assertPasswordIsNowhere(output, connected, added);
        String own = servicePassword();
        assertThat(output.getAll()).doesNotContain(own);
        assertThat(get("/setup").body()).doesNotContain(own);
    }

    @Test
    void refusedConnectionsLeaveNothingBehind(CapturedOutput output) throws Exception {
        start();
        String before = logins();
        HttpResponse<String> wrong = post("/setup/connection", Map.of("mode", "admin", "server", MSSQL.getHost(),
                "port", port(), "login", "sa", "password", "Wrong-secret-123", "newLogin", login));
        assertThat(wrong.statusCode()).isEqualTo(400);
        assertThat(wrong.body()).contains("не прийняв логін", "value=\"sa\"").doesNotContain("Wrong-secret-123");
        assertThat(output.getAll()).doesNotContain("Wrong-secret-123");

        assertThat(connect("sa").body()).contains("уже є на сервері");
        assertThat(connect("x];DROP").body()).contains("Назва нового логіна");
        assertThat(post("/setup/connection", Map.of("mode", "admin", "server", "x;user=sa", "login", "sa",
                "password", "p", "newLogin", login)).body()).contains("Неправильна адреса");
        HttpResponse<String> admin = post("/setup/connection", Map.of("mode", "ready", "server", MSSQL.getHost(),
                "port", port(), "login", "sa", "password", MSSQL.getPassword()));
        assertThat(admin.body()).contains("має права адміністратора");

        HttpResponse<String> proxied = send("/setup/connection", connection(login), "X-Forwarded-For", "10.0.0.5");
        assertThat(proxied.statusCode()).isEqualTo(400);
        assertThat(proxied.body()).contains("без шифрування");

        assertThat(logins()).isEqualTo(before);
        assertThat(config.resolve("bases.json")).doesNotExist();
        assertPasswordIsNowhere(output, wrong, admin, proxied);
    }

    /** На Linux вход Windows доходит до загрузки библиотеки: TLS уже согласован, сервер отвечает. */
    @Test
    void windowsAccountNeedsWindowsAndTheLibrary() throws Exception {
        start();
        Map<String, String> form = Map.of("mode", "windows", "server", MSSQL.getHost(), "port", port());
        assertThat(get("/setup").body()).doesNotContain("modeWindows");
        assertThat(alert(post("/setup/connection", form).body())).contains("лише якщо сервіс працює на Windows");

        String os = System.getProperty("os.name");
        System.setProperty("os.name", "Windows Server 2022");
        try {
            assertThat(get("/setup").body()).contains("modeWindows", "Зараз це " + WindowsLogin.account()).doesNotContain("??");
            // Пароля нет, поэтому незашифрованное соединение не мешает
            assertThat(alert(send("/setup/connection", form, "X-Forwarded-For", "10.0.0.5").body()))
                    .contains("mssql-jdbc_auth-13.2.1", ".dll", "-Djava.library.path");
        } finally {
            System.setProperty("os.name", os);
        }
        assertThat(config.resolve("bases.json")).doesNotExist();
    }

    @Test
    void unwritableConfigurationIsReportedBeforeAnythingIsCreated() throws Exception {
        Files.createDirectories(config);
        assertThat(config.toFile().setWritable(false)).isTrue();
        start();
        String before = logins();
        HttpResponse<String> response = connect(login);
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains("Немає права запису");
        assertThat(logins()).isEqualTo(before);
    }

    @Test
    void loginCreationContinuesAfterCrash() throws Exception {
        // Сбой до создания логина
        write(connectionJson("Aa1-" + login, false), "");
        start();
        assertThat(get("/setup").body()).contains("Підключення до MS SQL");
        assertThat(connect(login).statusCode()).isEqualTo(200);
        String password = servicePassword();

        // Сбой после создания логина, но до отметки о готовности
        app.close();
        write(connectionJson(password, false), "");
        start();
        assertThat(connect(login).statusCode()).isEqualTo(200);
        assertThat(servicePassword()).isEqualTo(password);
    }

    @Test
    void addingContinuesAfterCrashAtEveryStep() throws Exception {
        start();
        connect(login);
        String connection = connectionJson(servicePassword(), true);
        app.close();

        for (String step : List.of("nothing", "empty", "tables")) {
            String name = "Crash_" + step + "_" + login;
            JdbcTemplate service = serviceDatabase("master");
            if (!step.equals("nothing")) {
                service.execute("CREATE DATABASE " + name);
            }
            if (step.equals("tables")) {
                serviceDatabase(name).execute("CREATE TABLE Settings (setting_key NVARCHAR(100) PRIMARY KEY, setting_value NVARCHAR(MAX))");
            }
            write(connection, pendingJson(name));
            start();
            String page = get("/setup").body();
            assertThat(page).contains("додано не до кінця").doesNotContain("id=\"add\"");
            assertThat(get("/api/bases").body()).isEqualTo("[]");
            assertThat(post("/setup/pending/continue", Map.of()).statusCode()).as(step).isEqualTo(200);
            awaitRecords(name, ALL - TRANSACTIONS);
            assertThat(database("master").queryForObject("SELECT recovery_model_desc FROM sys.databases WHERE name = ?",
                    String.class, name)).isEqualTo("SIMPLE");
            app.close();

            String cancelled = "Cancel_" + step + "_" + login;
            if (!step.equals("nothing")) {
                service.execute("CREATE DATABASE " + cancelled);
            }
            write(connection, pendingJson(cancelled));
            start();
            assertThat(post("/setup/pending/cancel", Map.of()).statusCode()).as(step).isEqualTo(200);
            assertThat(databases()).doesNotContain(cancelled);
            app.close();
        }
    }

    @Test
    void cancellingNeverDropsDatabaseWithData() throws Exception {
        start();
        connect(login);
        String connection = connectionJson(servicePassword(), true);
        app.close();
        String name = "Precious_" + login;
        serviceDatabase("master").execute("CREATE DATABASE " + name);
        serviceDatabase(name).execute("CREATE TABLE Orders (id INT)");
        write(connection, pendingJson(name));
        start();
        assertThat(post("/setup/pending/cancel", Map.of()).statusCode()).isEqualTo(400);
        assertThat(databases()).contains(name);
    }

    @Test
    void existingDatabasesAreNotTakenSilently() throws Exception {
        start();
        connect(login);
        String foreign = "Foreign_" + login;
        String empty = "Empty_" + login;
        String hidden = "Hidden_" + login;
        database("master").execute("CREATE DATABASE " + hidden); // владелец - sa, у сервиса доступа нет
        serviceDatabase("master").execute("CREATE DATABASE " + foreign);
        serviceDatabase("master").execute("CREATE DATABASE " + empty);
        serviceDatabase(foreign).execute("CREATE TABLE Orders (id INT)");

        assertThat(add(form(foreign)).body()).contains("уже зайнята");
        assertThat(add(form(hidden)).body()).contains("уже зайнята");
        assertThat(add(form("master")).body()).contains("Системні бази");
        assertThat(add(form("x];DROP DATABASE y")).statusCode()).isEqualTo(400);

        HttpResponse<String> question = add(form(empty));
        assertThat(question.body()).contains("уже існує, вона порожня", "name=\"confirmed\"");
        assertThat(get("/api/bases").body()).isEqualTo("[]");
        assertThat(serviceDatabase(empty).queryForObject("SELECT COUNT(*) FROM sys.tables", Integer.class)).isZero();
        Map<String, String> other = new HashMap<>(form(empty));
        other.put("confirmed", foreign); // подтверждали другую базу
        assertThat(add(other).body()).contains("name=\"confirmed\"");
        other.put("confirmed", empty);
        assertThat(add(other).statusCode()).isEqualTo(200);
        awaitRecords(empty, ALL); // события не отмечены - переносится все

        assertThat(add(form("Second_" + login)).body()).contains("уже використовується"); // тот же идентификатор
        Map<String, String> same = new HashMap<>(form("Second_" + login));
        same.put("id", "second");
        assertThat(add(same).body()).contains("Цей журнал уже переноситься");
        assertThat(databases()).doesNotContain("Second_" + login);

        same.put("journal", LGD);
        same.put("startDate", "2026-01-01");
        assertThat(add(same).body()).contains("лише для журналу lgf/lgp");
        same.put("startDate", "");
        assertThat(add(same).statusCode()).isEqualTo(200); // вторая база начинает работать рядом с первой
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(records("Second_" + login)).isPositive());
    }

    @Test
    void readyLoginWithoutRightToCreateDatabases() throws Exception {
        JdbcTemplate server = database("master");
        server.execute("CREATE LOGIN " + login + " WITH PASSWORD = 'Ready-login-1!'");
        start();
        assertThat(post("/setup/connection", Map.of("mode", "ready", "server", MSSQL.getHost(), "port", port(),
                "login", login, "password", "Ready-login-1!")).statusCode()).isEqualTo(200);
        HttpResponse<String> refused = add(form("New_" + login));
        assertThat(refused.statusCode()).isEqualTo(400);
        assertThat(refused.body()).contains("не має права створювати бази", "id=\"add\"").doesNotContain("додано не до кінця");

        server.execute("CREATE DATABASE Ready_" + login);
        server.execute("ALTER AUTHORIZATION ON DATABASE::Ready_" + login + " TO " + login);
        Map<String, String> ready = new HashMap<>(form("Ready_" + login));
        assertThat(add(ready).body()).contains("ростиме, доки не займе весь диск");
        ready.put("confirmed", "Ready_" + login);
        assertThat(add(ready).statusCode()).isEqualTo(200);
        awaitRecords("Ready_" + login, ALL);
        assertThat(server.queryForObject("SELECT recovery_model_desc FROM sys.databases WHERE name = ?", String.class, "Ready_" + login))
                .isEqualTo("FULL");
    }

    @Test
    void journalPathRevealsNothingAboutOtherFiles() throws Exception {
        start();
        connect(login);
        Path secret = Files.writeString(dir.resolve("secret.lgf"), "TOP-SECRET-CONTENT");
        List<String> answers = new ArrayList<>();
        for (String path : List.of(secret.toString(), dir.resolve("absent.lgf").toString(), "/etc/passwd", dir.toString(), "relative")) {
            Map<String, String> form = new HashMap<>(form("Any_" + login));
            form.put("journal", path);
            HttpResponse<String> response = add(form);
            assertThat(response.statusCode()).isEqualTo(400);
            assertThat(response.body()).doesNotContain("TOP-SECRET-CONTENT");
            answers.add(alert(response.body()));
        }
        assertThat(answers).containsOnly("Журнал реєстрації не знайдено");
    }

    @Test
    void serverBasesAreListedWithoutConnectionParameters(CapturedOutput output) throws Exception {
        Path cluster = Files.createDirectories(dir.resolve("srvinfo/reg_1541"));
        String uuid = "11111111-2222-3333-4444-555555555555";
        copy(Path.of(JOURNAL), Files.createDirectories(cluster.resolve(uuid).resolve("1Cv8Log")));
        Files.createDirectory(cluster.resolve("22222222-2222-3333-4444-555555555555"));
        Files.writeString(cluster.resolve("1CV8Clst.lst"), "\uFEFF{0,{aaaaaaaa-2222-3333-4444-555555555555,\"Кластер\",1541,\"host\"},\n{2,\n{"
                + uuid + ",\"Торгівля\",\"\",\"MSSQLServer\",\"dbhost\",\"dbname\",\"dbuser\",\"DB-SECRET\"},\n"
                + "{22222222-2222-3333-4444-555555555555,\"Без журналу\",\"\",\"MSSQLServer\",\"dbhost\",\"x\",\"dbuser\",\"DB-SECRET\"},\n"
                + "{33333333-2222-3333-4444-555555555555,\"Менеджер\",\"\",\"host\"}}}");
        start("--app.onec.srvinfo=" + dir.resolve("srvinfo"));
        connect(login);
        String page = get("/setup").body();
        assertThat(page).contains("Торгівля", "lgf/lgp", "Без журналу", "Журнал реєстрації не знайдено")
                .doesNotContain("Кластер", "Менеджер", "dbhost", "dbuser", "DB-SECRET");
        String chosen = get("/setup?name=" + encode("Торгівля") + "&journal=" + encode(cluster.resolve(uuid).resolve("1Cv8Log").toString())).body();
        assertThat(chosen).contains("value=\"torhivlia\"", "value=\"Logs_torhivlia\"");
        assertThat(output.getAll()).doesNotContain("dbhost", "dbuser", "DB-SECRET");
    }

    @Test
    void readerSeesNothingAndSettingsFileKeepsWorking() throws Exception {
        start("--app.reader.username=reader", "--app.reader.password=reader-password",
                "--app.sqlite.path=" + JOURNAL, "--app.mssql.url=" + url(),
                "--app.mssql.username=sa", "--app.mssql.password=" + MSSQL.getPassword());
        HttpResponse<String> reader = client.send(request("/setup").header("Authorization", basic("reader", "reader-password")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(reader.statusCode()).isEqualTo(403);
        assertThat(get("/api/bases").body()).contains("\"id\":\"main\"");
        assertThat(get("/setup").body()).contains("Бази задано у файлі налаштувань", "main").doesNotContain("id=\"add\"", "/setup/bases/detach");
        assertThat(connect(login).body()).contains("Бази задано у файлі налаштувань, змінити");
        assertThat(post("/setup/bases/detach", Map.of("id", "main")).statusCode()).isEqualTo(400);

        HttpResponse<String> withoutToken = client.send(request("/setup/bases/detach").header("Authorization", basic("admin", "test-password"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("id=main")).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(withoutToken.statusCode()).isEqualTo(403);
    }

    @Test
    void damagedConfigurationDoesNotStopTheServiceAndIsKept(CapturedOutput output) throws Exception {
        Files.createDirectories(config);
        Files.writeString(config.resolve("bases.json"), "{\"connection\":{\"password\":\"OWN-SECRET\", oops");
        start();
        assertThat(get("/setup").body()).contains("не вдалося прочитати");
        assertThat(connect(login).statusCode()).isEqualTo(400);
        assertThat(Files.readString(config.resolve("bases.json"))).contains("oops");
        assertThat(output.getAll()).doesNotContain("OWN-SECRET");
    }

    // ---- Сервис

    private void start(String... args) {
        List<String> all = new ArrayList<>(List.of("--server.port=0", "--app.security.username=admin",
                "--app.security.password=test-password", "--app.config.dir=" + config, "--app.migration.interval-ms=300"));
        all.addAll(List.of(args));
        app = new SpringApplicationBuilder(Main.class).run(all.toArray(String[]::new));
        client = HttpClient.newBuilder().cookieHandler(new CookieManager()).followRedirects(HttpClient.Redirect.NORMAL).build();
    }

    private HttpRequest.Builder request(String path) {
        int port = ((ServletWebServerApplicationContext) app).getWebServer().getPort();
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(request(path).header("Authorization", basic("admin", "test-password")).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
        return send(path, form, "X-Test", "1");
    }

    private HttpResponse<String> send(String path, Map<String, String> form, String header, String value) throws Exception {
        Matcher token = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"").matcher(get("/setup").body());
        assertThat(token.find()).isTrue();
        String body = Stream.concat(form.entrySet().stream(), Map.of("_csrf", token.group(1)).entrySet().stream())
                .map(e -> encode(e.getKey()) + "=" + encode(e.getValue())).collect(Collectors.joining("&"));
        return client.send(request(path).header("Authorization", basic("admin", "test-password")).header(header, value)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> connect(String newLogin) throws Exception {
        return post("/setup/connection", connection(newLogin));
    }

    private static Map<String, String> connection(String newLogin) {
        return Map.of("mode", "admin", "server", MSSQL.getHost(), "port", port(), "login", "sa",
                "password", MSSQL.getPassword(), "newLogin", newLogin);
    }

    private HttpResponse<String> add(Map<String, String> form) throws Exception {
        return post("/setup/bases", form);
    }

    private static Map<String, String> form(String database) {
        return Map.of("name", "База", "id", "base", "database", database, "journal", JOURNAL);
    }

    private static String basic(String user, String password) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String alert(String html) {
        Matcher alert = Pattern.compile("role=\"alert\">([^<]*)<").matcher(html);
        return alert.find() ? alert.group(1) : null;
    }

    // ---- Файл настроек и MS SQL

    private void write(String connection, String rest) throws IOException {
        Files.createDirectories(config);
        Files.writeString(config.resolve("bases.json"), "{" + connection + rest + "}");
    }

    private String connectionJson(String password, boolean ready) {
        return "\"connection\":{\"server\":\"" + MSSQL.getHost() + "\",\"port\":" + port() + ",\"login\":\"" + login
                + "\",\"password\":\"" + password + "\",\"oldTls\":false,\"ready\":" + ready + "}";
    }

    private static String pendingJson(String database) {
        return ",\"pending\":{\"base\":{\"id\":\"b\",\"name\":\"Б\",\"journal\":\"" + JOURNAL + "\",\"database\":\"" + database
                + "\"},\"options\":{\"skippedEvents\":[\"_$Transaction$_.Begin\",\"_$Transaction$_.Commit\"]},"
                + "\"created\":true}";
    }

    private String servicePassword() throws IOException {
        Matcher password = Pattern.compile("\"password\" : \"([^\"]+)\"").matcher(Files.readString(config.resolve("bases.json")));
        assertThat(password.find()).isTrue();
        return password.group(1);
    }

    private JdbcTemplate serviceDatabase(String name) throws IOException {
        return new JdbcTemplate(new DriverManagerDataSource(url() + ";databaseName=" + name, login, servicePassword()));
    }

    private static JdbcTemplate database(String name) {
        return new JdbcTemplate(new DriverManagerDataSource(url() + ";databaseName=" + name, MSSQL.getUsername(), MSSQL.getPassword()));
    }

    private static String logins() {
        return String.join(",", database("master").queryForList("SELECT name FROM sys.server_principals ORDER BY name", String.class));
    }

    private static List<String> databases() {
        return database("master").queryForList("SELECT name FROM sys.databases", String.class);
    }

    private static int records(String database) {
        return database(database).queryForObject("SELECT COUNT(*) FROM EventLogSync", Integer.class);
    }

    private static void awaitRecords(String database, int expected) {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(records(database)).isEqualTo(expected));
    }

    private static String port() {
        return String.valueOf(MSSQL.getMappedPort(1433));
    }

    private static void copy(Path from, Path to) throws IOException {
        try (Stream<Path> files = Files.list(from)) {
            for (Path file : files.toList()) {
                Files.copy(file, to.resolve(file.getFileName()));
            }
        }
    }

    @SafeVarargs
    private void assertPasswordIsNowhere(CapturedOutput output, HttpResponse<String>... responses) throws IOException {
        String password = MSSQL.getPassword();
        assertThat(output.getAll()).doesNotContain(password);
        for (HttpResponse<String> response : responses) {
            assertThat(response.body()).doesNotContain(password);
        }
        try (Stream<Path> files = Files.walk(dir)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                assertThat(new String(Files.readAllBytes(file), StandardCharsets.UTF_8)).doesNotContain(password);
            }
        }
    }
}
