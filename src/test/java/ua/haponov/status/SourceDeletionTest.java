package ua.haponov.status;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import ua.haponov.Main;
import ua.haponov.MssqlTestBase;
import ua.haponov.bases.WindowsLogin;
import ua.haponov.bases.BaseContext;
import ua.haponov.bases.BasesHealth;
import ua.haponov.bases.InfoBase;
import ua.haponov.bases.InfoBases;
import ua.haponov.controllers.SettingsController;
import ua.haponov.services.InvalidSettingException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** Включение удаления из журнала SQLite и сбои удаления в работающем сервисе с несколькими базами. */
class SourceDeletionTest extends MssqlTestBase {

    private static final Locale RU = Locale.forLanguageTag("ru");

    @TempDir
    private Path root;
    private ConfigurableApplicationContext app;

    @Test
    void failureInOneBaseIsShownAndDoesNotAffectTheOther() throws Exception {
        List<String> args = new ArrayList<>(List.of("--server.port=0", "--app.security.username=admin",
                "--app.security.password=test-password", "--app.config.dir=" + root.resolve("config"), "--app.mssql.url=" + url(),
                "--app.mssql.username=sa", "--app.mssql.password=" + MSSQL.getPassword(), "--app.migration.interval-ms=300"));
        String[] ids = {"a", "b", "text"};
        for (int i = 0; i < ids.length; i++) {
            jdbc.execute("CREATE DATABASE Deletion" + ids[i]);
            if (i < 2) {
                Files.createDirectory(root.resolve(ids[i]));
                Files.copy(Path.of("src/test/resources/journal/lgd/1Cv8.lgd"), file(ids[i]));
            }
            args.add("--app.bases[" + i + "].id=" + ids[i]);
            args.add("--app.bases[" + i + "].name=" + ids[i]);
            args.add("--app.bases[" + i + "].sqlite-path=" + (i < 2 ? file(ids[i]) : Path.of("src/test/resources/journal/p18")));
            args.add("--app.bases[" + i + "].mssql-db=Deletion" + ids[i]);
        }
        Path folder = root.resolve("a");
        assertThat(file("a").toFile().setWritable(false)).isTrue();
        assertThat(folder.toFile().setWritable(false)).isTrue();
        app = new SpringApplicationBuilder(Main.class).run(args.toArray(String[]::new));
        try {
            for (String id : ids) {
                await().atMost(Duration.ofSeconds(40)).until(() -> base(id).state().equals("UP") && base(id).transfer().equals("UP_TO_DATE"));
            }
            assertThatThrownBy(() -> enable("a")).isInstanceOf(InvalidSettingException.class)
                    .hasMessageContaining("Удаление не включено").hasMessageContaining(folder.toString())
                    .hasMessageContaining(WindowsLogin.account());
            assertThatThrownBy(() -> enable("text")).isInstanceOf(InvalidSettingException.class).hasMessageContaining("текстовый журнал");
            assertThat(settings("a")).isZero();
            assertThat(settings("text")).isZero();

            // Права есть при включении, но потом пропадают
            assertThat(folder.toFile().setWritable(true)).isTrue();
            assertThat(file("a").toFile().setWritable(true)).isTrue();
            enable("a");
            enable("b");
            assertThat(folder.toFile().setWritable(false)).isTrue();
            assertThat(file("a").toFile().setWritable(false)).isTrue();
            addRecord("b");
            database("a").update("INSERT INTO PendingSourceDelete (first_id, last_id) VALUES (1, 3)");
            await().atMost(Duration.ofSeconds(20)).until(() -> base("a").journalDeletionError() != null);
            StatusReport.Base failed = base("a");
            assertThat(failed.journalDeletionError().text()).isEqualTo("у службы нет прав на изменение журнала или его папки");
            assertThat(failed.journalDeletionError().pendingRanges()).isEqualTo(1);
            assertThat(failed.state()).isEqualTo("UP");
            assertThat(failed.lastError()).isNull();
            assertThat(app.getBean(BasesHealth.class).health().getStatus().getCode()).isEqualTo("UP");
            enable("a"); // страница сохраняет все настройки сразу: уже включенное не мешает сохранить остальные

            await().atMost(Duration.ofSeconds(20)).until(() -> base("b").lastSuccessfulCycle() != null && journalRows("b") == 71);
            assertThat(base("b").journalDeletionError()).isNull();

            assertThat(folder.toFile().setWritable(true)).isTrue();
            assertThat(file("a").toFile().setWritable(true)).isTrue();
            await().atMost(Duration.ofSeconds(20)).until(() -> base("a").journalDeletionError() == null);
            assertThat(database("a").queryForObject("SELECT COUNT(*) FROM PendingSourceDelete", Integer.class)).isZero();
        } finally {
            folder.toFile().setWritable(true);
            file("a").toFile().setWritable(true);
            app.close();
        }
    }

    private Path file(String id) {
        return root.resolve(id).resolve("1Cv8.lgd");
    }

    private void addRecord(String id) {
        journal(id).update("INSERT INTO EventLog (severity, date, session, transactionDate, transactionID, userCode, computerCode, "
                + "appCode, eventCode, comment, metadataCodes, data, dataPresentation) SELECT severity, MAX(date) + 10000, session, "
                + "0, 0, userCode, computerCode, appCode, eventCode, 'new', metadataCodes, data, dataPresentation FROM EventLog");
    }

    private int journalRows(String id) {
        return journal(id).queryForObject("SELECT COUNT(*) FROM EventLog", Integer.class)
                + (database(id).queryForObject("SELECT COUNT(*) FROM EventLogSync WHERE comment = 'new'", Integer.class) == 1 ? 0 : -1000);
    }

    private JdbcTemplate journal(String id) {
        return new JdbcTemplate(new DriverManagerDataSource("jdbc:sqlite:" + file(id)));
    }

    private int settings(String id) {
        return database(id).queryForObject("SELECT COUNT(*) FROM Settings WHERE setting_key = 'cleanup_sqlite_enabled'", Integer.class);
    }

    private JdbcTemplate database(String id) {
        return new JdbcTemplate(new DriverManagerDataSource(url() + ";databaseName=Deletion" + id, "sa", MSSQL.getPassword()));
    }

    private void enable(String id) {
        BaseContext.set(info(id));
        LocaleContextHolder.setLocale(RU);
        try {
            app.getBean(SettingsController.class).updateSetting("cleanup_sqlite_enabled", "true");
        } finally {
            LocaleContextHolder.resetLocaleContext();
            BaseContext.clear();
        }
    }

    private InfoBase info(String id) {
        return app.getBean(InfoBases.class).all().stream().filter(base -> base.id().equals(id)).findFirst().orElseThrow();
    }

    private StatusReport.Base base(String id) {
        return app.getBean(StatusService.class).report(List.of(info(id)), RU).bases().get(0);
    }
}
