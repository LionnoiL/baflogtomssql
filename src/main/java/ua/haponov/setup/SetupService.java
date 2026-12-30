package ua.haponov.setup;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.stereotype.Service;
import ua.haponov.bases.BaseJobs;
import ua.haponov.bases.BaseRemoved;
import ua.haponov.bases.InfoBases;
import ua.haponov.bases.JournalPath;
import ua.haponov.bases.SchemaInitializer;
import ua.haponov.bases.SetupStore;
import ua.haponov.bases.SetupStore.Base;
import ua.haponov.bases.SetupStore.Options;
import ua.haponov.bases.SetupStore.Pending;
import ua.haponov.bases.SetupStore.State;
import ua.haponov.bases.WindowsLogin;
import ua.haponov.services.InvalidSettingException;
import ua.haponov.services.SettingsService;

import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Настройка сервиса на странице /setup: подключение к MS SQL, добавление и отключение баз.
 * О каждом действии на сервере MS SQL сначала делается запись в SetupStore: после сбоя видно, что доделать или убрать.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SetupService {

    private static final String SERVER = "[A-Za-z0-9._-]+(\\\\[A-Za-z0-9_$#]+)?";
    private static final String LOGIN = "[A-Za-z_][A-Za-z0-9_-]{0,62}";
    private static final String DATABASE = "[A-Za-z_][A-Za-z0-9_-]{0,99}";
    private static final String ID = "[A-Za-z0-9_-]{1,50}";
    private static final Set<String> SYSTEM_DATABASES = Set.of("master", "model", "msdb", "tempdb");
    /** Значение флажка "Служебные: транзакции" вместо кодов этих событий. */
    static final String TRANSACTIONS = "transactions";
    private static final int DEFAULT_PORT = 1433;
    private static final int MAX_NAME = 100;

    private final SetupStore store;
    private final InfoBases bases;
    private final BaseJobs jobs;
    private final MssqlServer mssql;
    private final ApplicationEventPublisher events;

    /** @param password не сохраняется и не попадает ни в лог, ни в тексты ошибок */
    public synchronized void connectAsAdministrator(String server, String port, String login, String password, String newLogin) {
        checkCanConnect();
        check(newLogin.matches(LOGIN), "login-name");
        SetupStore.Connection admin = open(server, port, login, password);

        SetupStore.Connection started = store.state().connection();
        boolean resume = started != null && started.server().equalsIgnoreCase(admin.server())
                && mssql.canConnect(started); // логин создан в прошлый раз, но сбой не дал закончить
        if (!resume) {
            if (mssql.loginExists(admin, newLogin)) {
                throw new SetupException("login-taken", newLogin);
            }
            started = new SetupStore.Connection(admin.server(), admin.port(), newLogin, MssqlServer.randomPassword(),
                    admin.oldTls(), false);
            save(store.state().withConnection(started));
            mssql.createLogin(admin, newLogin, started.password());
        }
        check(mssql.canConnect(started), "new-login-refused", started.login());
        save(store.state().withConnection(started.asReady()));
        log.info("MS SQL is connected: {}.", started);
    }

    public synchronized void connectWithReadyLogin(String server, String port, String login, String password) {
        checkCanConnect();
        SetupStore.Connection connection = open(server, port, login, password);
        if (mssql.isAdministrator(connection)) {
            throw new SetupException("login-is-admin", login);
        }
        save(store.state().withConnection(connection.asReady()));
        log.info("MS SQL is connected: {}.", connection);
    }

    /** Пароля нет: MS SQL узнает учетную запись Windows, под которой работает сервис. */
    public synchronized void connectWithWindowsAccount(String server, String port) {
        checkCanConnect();
        check(WindowsLogin.isAvailable(), "windows-not-supported");
        check(server.matches(SERVER), "server-name");
        SetupStore.Connection connection = mssql.detect(SetupStore.Connection.windows(server, port(server, port)));
        check(!mssql.isAdministrator(connection), "windows-is-admin", connection.account());
        save(store.state().withConnection(connection.asReady()));
        log.info("MS SQL is connected: {}.", connection);
    }

    /** Другой сервер можно выбрать, пока баз нет. Созданный логин остается на прежнем сервере. */
    public synchronized void forgetConnection() {
        checkEditable();
        check(store.state().bases().isEmpty() && store.state().pending() == null, "connection-in-use");
        save(new State(null, List.of(), List.of(), null));
    }

    private SetupStore.Connection open(String server, String port, String login, String password) {
        check(server.matches(SERVER), "server-name");
        check(!login.isEmpty() && !password.isEmpty(), "login-required");
        return mssql.detect(new SetupStore.Connection(server, port(server, port), login, password, false, false));
    }

    /** У именованного экземпляра порт сообщает сам сервер, если его не указали. */
    private static Integer port(String server, String port) {
        if (port.isEmpty()) {
            return server.contains("\\") ? null : DEFAULT_PORT;
        }
        check(port.matches("\\d{1,5}") && Integer.parseInt(port) >= 1 && Integer.parseInt(port) <= 65535, "port");
        return Integer.valueOf(port);
    }

    /**
     * Добавляет базу и сразу начинает перенос.
     *
     * @param confirmed имя существующей базы MS SQL, которую разрешили использовать: если имя в форме после этого
     *                  изменили, подтверждение не действует
     * @return null, если база добавлена; иначе база MS SQL уже есть и нужно подтверждение
     */
    public synchronized MssqlServer.Database add(BaseForm form, String confirmed) {
        checkConnected();
        check(store.state().pending() == null, "pending");
        BaseForm full = suggest(form);
        Base base = validate(full);
        Options options = options(full);

        MssqlServer.Database database = mssql.inspect(store.state().connection(), base.database());
        switch (database.content()) {
            case NO_ACCESS -> throw MssqlServer.noAccess(store.state().connection(), base.database());
            case FOREIGN -> throw new SetupException("database-taken", base.database());
            case EMPTY, SERVICE -> {
                if (!base.database().equalsIgnoreCase(confirmed)) {
                    return database;
                }
            }
            case ABSENT -> { }
        }
        begin(new Pending(base, options, database.content() == MssqlServer.Content.ABSENT));
        return null;
    }

    /** Возвращает отключенную базу с прежними настройками: перенос продолжится с сохраненного места. */
    public synchronized void reattach(String id) {
        checkConnected();
        check(store.state().pending() == null, "pending");
        Base base = store.state().detached().stream().filter(b -> b.id().equals(id)).findFirst()
                .orElseThrow(() -> new SetupException("unknown-base"));
        checkUnique(base);
        JournalInfo.read(base.journal());
        MssqlServer.Content content = mssql.inspect(store.state().connection(), base.database()).content();
        if (content == MssqlServer.Content.NO_ACCESS && store.state().connection().windows()) {
            throw MssqlServer.noAccess(store.state().connection(), base.database());
        }
        check(content == MssqlServer.Content.SERVICE, "database-missing", base.database());
        begin(new Pending(base, null, false));
    }

    private void begin(Pending pending) {
        save(store.state().withPending(pending));
        try {
            finish(pending);
        } catch (SetupException e) {
            if (Set.of("no-create-right", "database-taken").contains(e.getKey())) {
                save(store.state().withPending(null)); // создать базу не вышло: доделывать и убирать нечего
            }
            throw e;
        }
    }

    public synchronized void continuePending() {
        checkConnected();
        begin(pending());
    }

    /** Убирает начатое. База MS SQL удаляется, только если ее создал сервис и записей в ней нет. */
    public synchronized void cancelPending() {
        checkConnected();
        Pending pending = pending();
        if (pending.created()) {
            mssql.dropUnused(store.state().connection(), pending.base().database());
        }
        save(store.state().withPending(null));
        log.info("Adding of the base '{}' is cancelled.", pending.base().id());
    }

    private Pending pending() {
        Pending pending = store.state().pending();
        check(pending != null, "nothing-pending");
        return pending;
    }

    /** Каждый шаг можно повторить. Настройки записываются до начала переноса, иначе попали бы и ненужные события. */
    private void finish(Pending pending) {
        SetupStore.Connection service = store.state().connection();
        String database = pending.base().database();
        boolean absent = mssql.inspect(service, database).content() == MssqlServer.Content.ABSENT;
        if (pending.created()) {
            if (absent) {
                mssql.createDatabase(service, database);
            }
            mssql.configureDatabase(service, database);
        } else {
            check(!absent, "database-missing", database);
        }
        prepare(service, database, pending.options());

        State state = store.state();
        List<Base> next = new ArrayList<>(state.bases());
        next.add(pending.base());
        List<Base> detached = state.detached().stream().filter(base -> !base.id().equals(pending.base().id())
                && !base.database().equalsIgnoreCase(database)).toList();
        save(new State(state.connection(), next, detached, null));
        log.info("Base '{}' is added, its MS SQL database is '{}'.", pending.base().id(), database);
        jobs.start(bases.add(pending.base()));
    }

    private static void prepare(SetupStore.Connection service, String database, Options options) {
        try (Connection connection = MssqlServer.connect(service, database)) {
            SchemaInitializer.run(connection);
            if (options != null) {
                SettingsService settings = new SettingsService(
                        new JdbcTemplate(new SingleConnectionDataSource(connection, true)));
                settings.setSetting("skipped_events", String.join("\n", options.skippedEvents()));
                if (options.keepDays() != null) {
                    settings.setSetting("cleanup_days", String.valueOf(options.keepDays()));
                }
                settings.setSetting("cleanup_enabled", String.valueOf(options.keepDays() != null));
            }
        } catch (SQLException e) {
            throw MssqlServer.failed(service, database, e);
        } catch (DataAccessException e) {
            Throwable cause = NestedExceptionUtils.getMostSpecificCause(e);
            if (cause instanceof SQLException sql) {
                throw MssqlServer.failed(service, database, sql);
            }
            log.error("Cannot prepare the database", e);
            throw new SetupException("sql", cause.getMessage());
        }
    }

    /** Останавливает перенос, очистку и показ. Данные в MS SQL остаются. */
    public synchronized void detach(String id) {
        checkConnected();
        State state = store.state();
        Base base = state.bases().stream().filter(b -> b.id().equals(id)).findFirst()
                .orElseThrow(() -> new SetupException("unknown-base"));
        List<Base> detached = new ArrayList<>(state.detached().stream().filter(b -> !b.id().equals(id)).toList());
        detached.add(base);
        save(new State(state.connection(), state.bases().stream().filter(b -> !b.id().equals(id)).toList(),
                detached, state.pending()));
        bases.remove(id);
        jobs.stop(id);
        events.publishEvent(new BaseRemoved(id));
        log.info("Base '{}' is disconnected, its MS SQL database '{}' is kept.", id, base.database());
    }

    /** Подставляет свободные идентификатор и имя базы MS SQL, если их не указали. */
    BaseForm suggest(BaseForm form) {
        String id = form.id();
        if (id.isEmpty()) {
            String start = BaseForm.idFrom(form.name());
            String prefix = start.isEmpty() ? "base" : start;
            id = Stream.iterate(1, n -> n + 1).map(n -> n == 1 ? prefix : prefix + "-" + n)
                    .filter(candidate -> store.state().bases().stream().noneMatch(b -> b.id().equalsIgnoreCase(candidate)))
                    .findFirst().orElseThrow();
        }
        String database = form.database().isEmpty() ? "Logs_" + id.replace('-', '_') : form.database();
        return form.with(id, database);
    }

    private Base validate(BaseForm form) {
        check(!form.name().isEmpty() && form.name().length() <= MAX_NAME
                && form.name().chars().noneMatch(Character::isISOControl), "name");
        check(form.id().matches(ID), "id");
        check(form.database().matches(DATABASE)
                && !SYSTEM_DATABASES.contains(form.database().toLowerCase(Locale.ROOT)), "database-name");
        JournalInfo journal = JournalInfo.read(form.journal());
        String startDate = null;
        if (!form.startDate().isEmpty()) {
            check(journal.text(), "start-date-text-only");
            try {
                startDate = LocalDate.parse(form.startDate()).toString();
            } catch (DateTimeParseException e) {
                throw new SetupException("start-date");
            }
        }
        Base base = new Base(form.id(), form.name(), form.journal(), form.database(), startDate);
        checkUnique(base);
        return base;
    }

    private void checkUnique(Base base) {
        for (Base other : store.state().bases()) {
            check(!other.id().equalsIgnoreCase(base.id()), "id-taken", base.id());
            check(!other.database().equalsIgnoreCase(base.database()), "database-taken", base.database());
            check(!JournalPath.identity(other.journal()).equals(JournalPath.identity(base.journal())),
                    "journal-taken", other.name());
        }
    }

    private static Options options(BaseForm form) {
        try {
            String skipped = SettingsService.check("skipped_events", form.skipped().stream()
                    .flatMap(code -> code.equals(TRANSACTIONS) ? SettingsService.TRANSACTION_EVENTS.stream() : Stream.of(code))
                    .collect(Collectors.joining("\n")));
            Integer days = form.keepDays().isEmpty() ? null
                    : Integer.valueOf(SettingsService.check("cleanup_days", form.keepDays()));
            return new Options(days, skipped.lines().toList());
        } catch (InvalidSettingException e) {
            throw new SetupException("keep-days");
        }
    }

    /** Журнал уже переносится в одну из баз. */
    boolean isAdded(String journal) {
        try {
            return bases.all().stream().anyMatch(base ->
                    JournalPath.identity(base.sqlitePath()).equals(JournalPath.identity(journal)));
        } catch (InvalidPathException e) {
            return false;
        }
    }

    private void checkCanConnect() {
        checkEditable();
        check(!store.state().isConnected(), "already-connected");
    }

    private void checkConnected() {
        checkEditable();
        check(store.state().isConnected(), "not-connected");
    }

    /** Все проверяется до действий в MS SQL: иначе записать созданное было бы некуда. */
    private void checkEditable() {
        check(!bases.isFromSettings(), "from-settings");
        check(!store.isDamaged(), "config-damaged", store.dir().toString());
        check(store.isWritable(), "config-not-writable", store.dir().toString());
    }

    private void save(State state) {
        try {
            store.save(state);
        } catch (IOException e) {
            log.error("Cannot save the settings to '{}': {}", store.dir(), e.getClass().getSimpleName());
            throw new SetupException("config-not-writable", store.dir().toString());
        }
    }

    private static void check(boolean valid, String key, Object... args) {
        if (!valid) {
            throw new SetupException(key, args);
        }
    }
}
