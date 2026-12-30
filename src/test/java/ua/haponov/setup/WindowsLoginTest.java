package ua.haponov.setup;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.test.util.ReflectionTestUtils;
import ua.haponov.bases.BaseContext;
import ua.haponov.bases.BaseJobs;
import ua.haponov.bases.BasesProperties;
import ua.haponov.bases.InfoBases;
import ua.haponov.bases.SetupStore;
import ua.haponov.bases.WindowsLogin;
import ua.haponov.config.DataSourceConfig;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Вход под учетной записью Windows - все, что можно проверить без Windows. Саму систему изображает os.name. */
class WindowsLoginTest {

    private static final String URL = "jdbc:sqlserver://host:1433;databaseName=Logs1C;encrypt=false;";
    private static final SetupStore.Connection WINDOWS = SetupStore.Connection.windows("srv\\SQL", null);

    @TempDir
    private Path dir;
    private final String os = System.getProperty("os.name");
    private final MssqlServer mssql = mock(MssqlServer.class);

    @BeforeEach
    void windows() {
        System.setProperty("os.name", "Windows Server 2022");
    }

    @AfterEach
    void restore() {
        System.setProperty("os.name", os);
        BaseContext.clear();
    }

    @Test
    void urlHasNoNameOrPasswordAndSqlLoginIsUnchanged() {
        assertThat(WINDOWS.url("Logs")).isEqualTo("jdbc:sqlserver://srv\\SQL;databaseName=Logs;trustServerCertificate=true;"
                + "encrypt=true;sslProtocol=TLSv1.2;integratedSecurity=true;");
        assertThat(WINDOWS.withOldTls().asReady().url("Logs")).endsWith("encrypt=false;sslProtocol=TLSv1;integratedSecurity=true;");
        assertThat(WINDOWS.toString()).isEqualTo(System.getProperty("user.name") + "@srv\\SQL");
        assertThat(new SetupStore.Connection("srv", 1433, "u", "p", false, true).url("Logs"))
                .isEqualTo("jdbc:sqlserver://srv:1433;databaseName=Logs;trustServerCertificate=true;encrypt=true;sslProtocol=TLSv1.2;");
    }

    @Test
    void oldFileMeansSqlLogin() throws Exception {
        Files.writeString(dir.resolve("bases.json"), """
                {"connection":{"server":"srv","port":1433,"login":"baflog","password":"secret","oldTls":false,"ready":true},
                 "bases":[{"id":"a","name":"A","journal":"/a.lgd","database":"LogsA"}]}""");
        InfoBases bases = fromStore(new SetupStore(dir.toString()));
        assertThat(bases.username()).isEqualTo("baflog");
        assertThat(bases.password()).isEqualTo("secret");
        assertThat(bases.all().get(0).mssqlUrl()).doesNotContain("integratedSecurity");
    }

    @Test
    void connectionIsStoredWithoutSecretsAndSurvivesRestart() throws Exception {
        when(mssql.detect(any())).thenAnswer(call -> call.getArgument(0));
        SetupStore store = new SetupStore(dir.toString());
        setup(store).connectWithWindowsAccount("srv\\SQL", "");
        assertThat(Files.readString(dir.resolve("bases.json"))).contains("\"windows\" : true", "\"login\" : null", "\"password\" : null");

        store.save(new SetupStore.State(store.state().connection(),
                List.of(new SetupStore.Base("a", "A", "/a.lgd", "LogsA", null)), null, null));
        InfoBases bases = fromStore(new SetupStore(dir.toString()));
        assertThat(bases.all().get(0).mssqlUrl()).isEqualTo(WINDOWS.url("LogsA"));
        assertThat(bases.username()).isNull();
        assertThat(bases.password()).isNull();
    }

    @Test
    void administratorAndOtherSystemsAreRefused() {
        when(mssql.detect(any())).thenAnswer(call -> call.getArgument(0));
        when(mssql.isAdministrator(any())).thenReturn(true);
        SetupStore store = new SetupStore(dir.toString());
        assertThatThrownBy(() -> setup(store).connectWithWindowsAccount("srv", "")).hasMessage("windows-is-admin");
        System.setProperty("os.name", "Linux");
        assertThatThrownBy(() -> setup(store).connectWithWindowsAccount("srv", "")).hasMessage("windows-not-supported");
        assertThat(store.state().connection()).isNull();
    }

    @Test
    void settingsFileDoesNotNeedNameAndPassword() {
        for (InfoBases bases : List.of(fromSettings(URL, "", "", true), fromSettings(URL, "ignored", "ignored", true),
                fromSettings(URL + "integratedSecurity=false;", "", "", true), fromSettings(URL + "integratedSecurity=true", "", "", false))) {
            assertThat(bases.all().get(0).mssqlUrl()).isEqualTo(URL + "integratedSecurity=true;");
            assertThat(bases.username()).isNull();
            assertThat(bases.password()).isNull();
        }
        InfoBases sql = fromSettings(URL, "u", "p", false);
        assertThat(sql.all().get(0).mssqlUrl()).isEqualTo(URL);
        assertThat(sql.username()).isEqualTo("u");
        assertThatThrownBy(() -> fromSettings(URL, "", "", false)).hasMessageContaining("MSSQL_WINDOWS_AUTH");
    }

    @Test
    void poolGetsNoNameOrPassword() {
        InfoBases bases = fromSettings(URL.replace("host:1433", "127.0.0.1:1"), "", "", true);
        try (var source = new DataSourceConfig().dataSource(bases)) {
            BaseContext.set(bases.all().get(0));
            assertThatThrownBy(source::getConnection).isInstanceOf(SQLException.class);
            @SuppressWarnings("unchecked")
            Map<String, HikariDataSource> pools = (Map<String, HikariDataSource>) ReflectionTestUtils.getField(source, "pools");
            HikariDataSource pool = pools.get("main");
            assertThat(pool.getUsername()).isNull();
            assertThat(pool.getPassword()).isNull();
            assertThat(pool.getJdbcUrl()).contains("integratedSecurity=true");
        }
    }

    @Test
    void refusalsNameTheAccountAndTheCommand() {
        assertThat(text(18456, "Login failed for user 'DOMAIN\\HOST$'. ClientConnectionId:1"))
                .contains("DOMAIN\\HOST$", "CREATE LOGIN [DOMAIN\\HOST$] FROM WINDOWS;", "ALTER ROLE db_owner ADD MEMBER [DOMAIN\\HOST$];");
        assertThat(text(18456, "Login failed for user 'NT AUTHORITY\\ANONYMOUS LOGON'."))
                .doesNotContain("ANONYMOUS").contains("[" + System.getProperty("user.name") + "]");
        assertThat(text(18452, "Login failed. The login is from an untrusted domain.")).contains("не доверяет");
        assertThat(text(0, "The TCP/IP connection to the host has failed.")).contains("Не удалось связаться");

        SQLException refused = new SQLException("CREATE TABLE permission denied", "S0001", 262);
        assertThat(text(MssqlServer.failed(WINDOWS, "Logs]1", refused))).contains("USE [Logs]]1]; CREATE USER [");
        assertThat(text(MssqlServer.noAccess("D\\u", "Logs")))
                .contains("USE [Logs]; CREATE USER [D\\u] FOR LOGIN [D\\u]; ALTER ROLE db_owner ADD MEMBER [D\\u];");
        SetupStore.Connection sql = new SetupStore.Connection("srv", 1, "u", "p", false, true);
        assertThat(MssqlServer.failed(sql, "Logs", refused).getKey()).isEqualTo("sql");
        assertThat(MssqlServer.noAccess(sql, "Logs").getKey()).isEqualTo("database-taken");
    }

    @Test
    void missingLibraryIsNotAConnectionFailure() {
        SQLException failure = new SQLException("not configured", "08S01", 0,
                new UnsatisfiedLinkError("Unable to load authentication DLL mssql-jdbc_auth-13.2.1.x64"));
        assertThat(WindowsLogin.missingLibrary(failure)).isEqualTo("mssql-jdbc_auth-13.2.1.x64.dll");
        assertThat(text(MssqlServer.refused(WINDOWS, failure))).contains("mssql-jdbc_auth-13.2.1.x64.dll", "java.library.path");
        assertThat(MssqlServer.failed(failure).getKey()).isEqualTo("windows-library");
        assertThat(WindowsLogin.missingLibrary(new SQLException("closed"))).isNull();
    }

    private static String text(int code, String message) {
        return text(MssqlServer.refused(WINDOWS, new SQLException(message, "S0001", code)));
    }

    private static String text(SetupException e) {
        ResourceBundleMessageSource messages = new ResourceBundleMessageSource();
        messages.setBasename("messages");
        messages.setDefaultEncoding("UTF-8");
        String uk = messages.getMessage("setup.error." + e.getKey(), e.getArgs(), Locale.ROOT);
        assertThat(uk).doesNotContain("{0}", "{1}", "{2}");
        return messages.getMessage("setup.error." + e.getKey(), e.getArgs(), Locale.forLanguageTag("ru"));
    }

    private SetupService setup(SetupStore store) {
        return new SetupService(store, fromStore(store), mock(BaseJobs.class), mssql, mock(ApplicationEventPublisher.class));
    }

    private static InfoBases fromStore(SetupStore store) {
        return new InfoBases(new BasesProperties(null), "", URL, "", "", "", false, store);
    }

    private InfoBases fromSettings(String url, String username, String password, boolean windows) {
        return new InfoBases(new BasesProperties(null), "/a.lgd", url, "", username, password, windows, new SetupStore(dir.toString()));
    }
}
