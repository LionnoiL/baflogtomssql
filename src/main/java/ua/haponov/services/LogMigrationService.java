package ua.haponov.services;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import ua.haponov.bases.BaseContext;
import ua.haponov.bases.BaseRemoved;
import ua.haponov.bases.JournalPath;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.sql.*;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
public class LogMigrationService {

    static final Map<String, String> EVENT_NAME_MAP = Map.ofEntries(
            // --- ДОСТУП ---
            Map.entry("_$Access$_.Access", "Доступ. Доступ"),
            Map.entry("_$Access$_.AccessDenied", "Доступ. Отказ в доступе"),

            // --- ДАННЫЕ (Data) ---
            Map.entry("_$Data$_.New", "Данные. Добавление"),
            Map.entry("_$Data$_.Update", "Данные. Изменение"),
            Map.entry("_$Data$_.Delete", "Данные. Удаление"),
            Map.entry("_$Data$_.Post", "Данные. Проведение"),
            Map.entry("_$Data$_.Unpost", "Данные. Отмена проведения"),
            Map.entry("_$Data$_.NewPredefinedData", "Данные. Добавление предопределенных данных"),
            Map.entry("_$Data$_.UpdatePredefinedData", "Данные. Изменение предопределенных данных"),
            Map.entry("_$Data$_.DeletePredefinedData", "Данные. Удаление предопределенных данных"),
            Map.entry("_$Data$_.NewVersion", "Данные. Добавление версии"),
            Map.entry("_$Data$_.DeleteVersions", "Данные. Удаление версий"),
            Map.entry("_$Data$_.VersionCommentUpdate", "Данные. Изменение комментария версии"),
            Map.entry("_$Data$_.PredefinedDataInitialization", "Данные. Инициализация предопределенных данных"),
            Map.entry("_$Data$_.PredefinedDataInitializationDataNotFound", "Данные. Инициализация предопределенных данных (не найдены)"),
            Map.entry("_$Data$_.SetPredefinedDataInitialization", "Данные. Установка инициализации предопределенных данных"),
            Map.entry("_$Data$_.SetStandardODataInterfaceContent", "Данные. Изменение состава OData"),
            Map.entry("_$Data$_.TotalsMaxPeriodUpdate", "Данные. Изменение макс. периода итогов"),
            Map.entry("_$Data$_.TotalsMinPeriodUpdate", "Данные. Изменение мин. периода итогов"),

            // --- ИНФОРМАЦИОННАЯ БАЗА (InfoBase) ---
            Map.entry("_$InfoBase$_.ConfigUpdate", "ИБ. Изменение конфигурации"),
            Map.entry("_$InfoBase$_.DBConfigUpdate", "ИБ. Изменение конфигурации БД"),
            Map.entry("_$InfoBase$_.DBConfigUpdateStart", "ИБ. Запуск обновления конфигурации БД"),
            Map.entry("_$InfoBase$_.DBConfigUpdateError", "ИБ. Ошибка обновления конфигурации БД"),
            Map.entry("_$InfoBase$_.ConfigExtensionUpdate", "ИБ. Изменение расширения конфигурации"),
            Map.entry("_$InfoBase$_.DBConfigExtensionUpdate", "ИБ. Изменение расширения в БД"),
            Map.entry("_$InfoBase$_.DBConfigExtensionUpdateError", "ИБ. Ошибка изменения расширения в БД"),
            Map.entry("_$InfoBase$_.DBConfigBackgroundUpdateStart", "ИБ. Запуск фонового обновления БД"),
            Map.entry("_$InfoBase$_.DBConfigBackgroundUpdateFinish", "ИБ. Завершение фонового обновления БД"),
            Map.entry("_$InfoBase$_.DBConfigBackgroundUpdateCancel", "ИБ. Отмена фонового обновления БД"),
            Map.entry("_$InfoBase$_.DBConfigBackgroundUpdateResume", "ИБ. Продолжение фонового обновления БД"),
            Map.entry("_$InfoBase$_.DBConfigBackgroundUpdateSuspend", "ИБ. Пауза фонового обновления БД"),
            Map.entry("_$InfoBase$_.EventLogSettingsUpdate", "ИБ. Изменение параметров журнала регистрации"),
            Map.entry("_$InfoBase$_.EventLogSettingsUpdateError", "ИБ. Ошибка настройки журнала регистрации"),
            Map.entry("_$InfoBase$_.EventLogReduce", "ИБ. Сокращение журнала регистрации"),
            Map.entry("_$InfoBase$_.EventLogReduceError", "ИБ. Ошибка сокращения журнала регистрации"),
            Map.entry("_$InfoBase$_.DumpStart", "ИБ. Начало выгрузки в файл"),
            Map.entry("_$InfoBase$_.DumpFinish", "ИБ. Окончание выгрузки в файл"),
            Map.entry("_$InfoBase$_.DumpError", "ИБ. Ошибка выгрузки в файл"),
            Map.entry("_$InfoBase$_.RestoreStart", "ИБ. Начало загрузки из файла"),
            Map.entry("_$InfoBase$_.RestoreFinish", "ИБ. Окончание загрузки из файла"),
            Map.entry("_$InfoBase$_.RestoreError", "ИБ. Ошибка загрузки из файла"),
            Map.entry("_$InfoBase$_.ParametersUpdate", "ИБ. Изменение параметров ИБ"),
            Map.entry("_$InfoBase$_.ParametersUpdateError", "ИБ. Ошибка изменения параметров ИБ"),
            Map.entry("_$InfoBase$_.MasterNodeUpdate", "ИБ. Изменение главного узла"),
            Map.entry("_$InfoBase$_.PredefinedDataUpdate", "ИБ. Обновление предопределенных данных"),
            Map.entry("_$InfoBase$_.RegionalSettingsUpdate", "ИБ. Изменение региональных установок"),
            Map.entry("_$InfoBase$_.EraseData", "ИБ. Удаление данных ИБ"),
            Map.entry("_$InfoBase$_.AdditionalAuthenticationSettingsUpdate", "ИБ. Изменение настроек аутентификации"),
            Map.entry("_$InfoBase$_.SecondAuthenticationFactorTemplateNew", "ИБ. Добавление шаблона 2-го фактора"),
            Map.entry("_$InfoBase$_.SecondAuthenticationFactorTemplateUpdate", "ИБ. Изменение шаблона 2-го фактора"),
            Map.entry("_$InfoBase$_.SecondAuthenticationFactorTemplateDelete", "ИБ. Удаление шаблона 2-го фактора"),
            Map.entry("_$InfoBase$_.IntegrationServiceActiveUpdate", "ИБ. Изменение активности сервиса интеграции"),
            Map.entry("_$InfoBase$_.IntegrationServiceSettingsUpdate", "ИБ. Изменение настроек сервиса интеграции"),

            // --- ТЕСТИРОВАНИЕ И ИСПРАВЛЕНИЕ ---
            Map.entry("_$InfoBase$_.VerifyAndRepairInfo", "Тестирование и исправление. Сообщение"),
            Map.entry("_$InfoBase$_.VerifyAndRepairMessage", "Тестирование и исправление. Предупреждение"),
            Map.entry("_$InfoBase$_.VerifyAndRepairImportant", "Тестирование и исправление. Ошибка"),

            // --- ФОНОВЫЕ ЗАДАНИЯ (Jobs) ---
            Map.entry("_$Job$_.Start", "Фоновое задание. Запуск"),
            Map.entry("_$Job$_.Finish", "Фоновое задание. Завершение."),
            Map.entry("_$Job$_.Succeed", "Фоновое задание. Успешное завершение"),
            Map.entry("_$Job$_.Fail", "Фоновое задание. Ошибка выполнения"),
            Map.entry("_$Job$_.Error", "Фоновое задание. Ошибка (системная)"),
            Map.entry("_$Job$_.Cancel", "Фоновое задание. Отмена"),
            Map.entry("_$Job$_.Terminate", "Фоновое задание. Принудительное завершение"),

            // --- СЕАНСЫ (Sessions) ---
            Map.entry("_$Session$_.Start", "Сеанс. Начало"),
            Map.entry("_$Session$_.Finish", "Сеанс. Завершение"),
            Map.entry("_$Session$_.Authentication", "Сеанс. Аутентификация"),
            Map.entry("_$Session$_.AuthenticationError", "Сеанс. Ошибка аутентификации"),
            Map.entry("_$Session$_.AuthenticationFirstFactor", "Сеанс. Аутентификация (1-й фактор)"),
            Map.entry("_$Session$_.ConfigExtensionApplyError", "Сеанс. Ошибка применения расширения"),

            // --- ТРАНЗАКЦИИ ---
            Map.entry("_$Transaction$_.Begin", "Транзакция. Начало"),
            Map.entry("_$Transaction$_.Commit", "Транзакция. Фиксация"),
            Map.entry("_$Transaction$_.Rollback", "Транзакция. Отмена"),

            // --- ПОЛЬЗОВАТЕЛИ ---
            Map.entry("_$User$_.New", "Пользователи. Добавление"),
            Map.entry("_$User$_.Update", "Пользователи. Изменение"),
            Map.entry("_$User$_.Delete", "Пользователи. Удаление"),
            Map.entry("_$User$_.NewError", "Пользователи. Ошибка добавления"),
            Map.entry("_$User$_.UpdateError", "Пользователи. Ошибка изменения"),
            Map.entry("_$User$_.DeleteError", "Пользователи. Ошибка удаления"),
            Map.entry("_$User$_.AuthenticationLock", "Пользователи. Блокировка аутентификации"),
            Map.entry("_$User$_.AuthenticationUnlock", "Пользователи. Разблокировка аутентификации"),
            Map.entry("_$User$_.AuthenticationUnlockError", "Пользователи. Ошибка разблокировки"),

            // --- ПРОЧЕЕ ---
            Map.entry("_$PerformError$_", "Ошибка выполнения"),
            Map.entry("_$OpenIDProvider$_.PositiveAssertion", "OpenID. Подтверждено"),
            Map.entry("_$OpenIDProvider$_.NegativeAssertion", "OpenID. Отклонено")
    );

    private static final long TICKS_AT_EPOCH = 62135596800L;
    private static final long TICKS_PER_SECOND = 10_000L;
    private static final String INSERT_SQL = """
            INSERT INTO EventLogSync (row_id, event_date, user_id, event_id, computer_id, app_id, metadata_id,
                                      severity, comment, data_info, search_content, data, transaction_date,
                                      transaction_id, session_id)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private final int batchSize;
    private final DataSource dataSource;
    private final SettingsService settingsService;
    private final DictionaryService dictionaryService;
    private final JournalChangeService journalChangeService;
    private final TransferStatus status;
    private final SourceCleanupStatus deletions;
    private final Map<String, TextJournal.Memory> textJournals = new ConcurrentHashMap<>();
    /** Не final: в тестах ждать незачем. */
    Duration settleTime = Duration.ofSeconds(30);

    public LogMigrationService(@Value("${app.migration.batch-size}") int batchSize,
                               DataSource dataSource,
                               SettingsService settingsService,
                               DictionaryService dictionaryService,
                               JournalChangeService journalChangeService,
                               TransferStatus status,
                               SourceCleanupStatus deletions) {
        this.batchSize = batchSize;
        this.dataSource = dataSource;
        this.settingsService = settingsService;
        this.dictionaryService = dictionaryService;
        this.journalChangeService = journalChangeService;
        this.status = status;
        this.deletions = deletions;
    }

    @EventListener
    void forget(BaseRemoved base) {
        textJournals.keySet().removeIf(key -> key.startsWith(base.id() + "|"));
    }

    /** Переносит журнал в базу MS SQL, выбранную в BaseContext. */
    public void runMigration(String journalPath) {
        runMigration(journalPath, null);
    }

    /** @param startDate с какой даты начать первую загрузку текстового журнала; null - с начала */
    public void runMigration(String journalPath, LocalDate startDate) {

        log.info("Starting migration cycle...");

        try {
            JournalPath journal = JournalPath.of(journalPath);
            try (Connection mssqlConn = dataSource.getConnection()) {
                mssqlConn.setAutoCommit(false);
                try {
                    if (journal.text()) {
                        migrateText(journal.file(), startDate, mssqlConn);
                    } else {
                        migrateSqlite(journal.file().toString(), mssqlConn);
                    }
                } catch (Exception e) {
                    mssqlConn.rollback();
                    throw e;
                }
            }
        } catch (JournalChangedException e) {
            journalChangeService.report(e.change());
            status.failed(journalPath, e);
            log.error(e.getMessage());
        } catch (NoSuchFileException e) {
            status.failed(journalPath, e);
            log.error("Error during migration: journal file '{}' is not found", e.getMessage());
        } catch (Exception e) {
            status.failed(journalPath, e);
            log.error("Error during migration: {}", e.getMessage());
        }
    }

    private void migrateSqlite(String sqlitePath, Connection mssqlConn) throws SQLException {
        try (SourceLog source = SourceLog.openReadOnly(sqlitePath)) {
            migrateSqlite(sqlitePath, source, mssqlConn);
        }
    }

    private void migrateSqlite(String sqlitePath, SourceLog source, Connection mssqlConn) throws SQLException {
        TextPosition text = TextPosition.load(mssqlConn);
        SyncState state = SyncState.resolve(source, sqlitePath, mssqlConn);
        journalChangeService.resolved();
        DictionarySync dictionaries = new DictionarySync(source, mssqlConn,
                state.generation() == 0 ? DictionarySync.Matching.CODE : DictionarySync.Matching.VALUE);
        dictionaries.sync();
        EventFilter filter = new EventFilter();
        filter.setEvents(settingsService.getSkippedEvents());
        if (text != null && text.lastDate() != null) {
            state = skipTransferred(source, state, new TransferredEvents(text.lastDate(), mssqlConn),
                    filter, dictionaries, mssqlConn);
        }
        mssqlConn.commit();
        dictionaryService.refreshEventCache();

        SourceCleanup cleanup = new SourceCleanup(sqlitePath, mssqlConn, deletions);
        if (!settingsService.isCleanupSQLiteEnabled()) {
            deletions.notUsed();
        } else if (state.maxTicks() != null) {
            cleanup.deletePending(state.maxTicks()); // то, что не удалось удалить в прошлых циклах
        }

        long total = 0;
        boolean finished = false;
        while (!finished && !Thread.currentThread().isInterrupted()) {
            long startTime = System.currentTimeMillis();
            filter.setEvents(settingsService.getSkippedEvents());
            long offset = state.rowIdOffset();
            long firstId = 0;
            long read = 0;
            List<EventRow> events = new ArrayList<>();
            Set<Integer> skippedCodes = new TreeSet<>();
            while (!finished && events.size() < batchSize && read < (long) batchSize * TextJournal.READ_LIMIT) {
                int limit = readSize(batchSize, events.size());
                List<SourceLog.Row> rows = source.readAfter(state.lastSourceRowId(), limit);
                finished = rows.size() < limit;
                if (rows.isEmpty()) {
                    break;
                }
                for (SourceLog.Row row : rows) {
                    EventRow event = row.toEvent(row.rowId() + offset);
                    if (filter.skips(source.eventNames(row.eventCode()), event.date())) {
                        skippedCodes.add(row.eventCode());
                    } else {
                        events.add(event);
                    }
                }
                firstId = read == 0 ? rows.get(0).rowId() : firstId;
                read += rows.size();
                state = state.advance(rows);
            }
            if (read == 0) {
                break;
            }

            dictionaries.ensureKnown(events);
            insert(mssqlConn, events, dictionaries);
            state.save(mssqlConn);
            filter.save(mssqlConn);
            // Настройка перечитывается для каждой пачки: догоняющий перенос может идти долго
            boolean deleteFromSource = !events.isEmpty() && settingsService.isCleanupSQLiteEnabled();
            if (deleteFromSource) {
                cleanup.schedule(firstId, state.lastSourceRowId(), skippedCodes);
            }
            mssqlConn.commit();
            total += events.size();
            if (!events.isEmpty()) {
                logBatch(events.size(), startTime);
            }
            if (!finished) {
                status.loading();
            }

            if (deleteFromSource) {
                cleanup.deletePending(state.maxTicks());
            }
        }
        logCycle(total, filter);
        succeeded(true);
    }

    /** Прерванный при остановке цикл не считается: журнал прочитан не весь. */
    private void succeeded(boolean caughtUp) {
        if (!Thread.currentThread().isInterrupted()) {
            status.succeeded(caughtUp);
        }
    }

    /** Сколько записей прочитать, чтобы добрать пачку: по одной читать невыгодно, если большая часть пропускается. */
    static int readSize(int batchSize, int collected) {
        return Math.max(batchSize - collected, Math.min(batchSize, 100));
    }

    private static void logCycle(long total, EventFilter filter) {
        if (filter.skipped() > 0) {
            log.info("Skipped {} records of the events excluded from the transfer.", filter.skipped());
        }
        if (total == 0) {
            log.info("No new records found.");
        }
    }

    /**
     * После перехода с текстового журнала переносит из начала журнала только то, чего еще нет в MS SQL.
     * Фиксируется вместе с самим переходом: при сбое все повторится сначала.
     */
    private SyncState skipTransferred(SourceLog source, SyncState state, TransferredEvents transferred,
                                      EventFilter filter, DictionarySync dictionaries, Connection mssqlConn) throws SQLException {
        long offset = state.rowIdOffset();
        List<SourceLog.Row> rows;
        boolean finished = false;
        while (!finished && !(rows = source.readAfter(state.lastSourceRowId(), batchSize)).isEmpty()) {
            List<EventRow> events = new ArrayList<>();
            for (SourceLog.Row row : rows) {
                EventRow event = row.toEvent(row.rowId() + offset);
                finished = finished || transferred.isAfterWindow(event.date());
                Set<String> names = source.eventNames(event.eventCode());
                boolean old = !finished && transferred.contains(event, names);
                if (!old && !filter.skips(names, event.date()) && (finished || !transferred.wasSkipped(event, names))) {
                    events.add(event);
                }
            }
            dictionaries.ensureKnown(events);
            insert(mssqlConn, events, dictionaries);
            state = state.advance(rows);
        }
        state.save(mssqlConn);
        filter.save(mssqlConn);
        return state;
    }

    private void migrateText(Path lgf, LocalDate startDate, Connection mssqlConn) throws SQLException, IOException {
        TextJournal.Memory memory = textJournals.computeIfAbsent(
                BaseContext.currentId() + "|" + lgf, key -> new TextJournal.Memory(lgf));
        try (TextJournal journal = new TextJournal(lgf, memory, startDate == null ? null : startDate.atStartOfDay(), settleTime)) {
            deletions.notUsed();
            journal.resolve(mssqlConn);
            journalChangeService.resolved();
            DictionarySync dictionaries = new DictionarySync(journal.codes(), mssqlConn, DictionarySync.Matching.UUID);
            dictionaries.sync();
            mssqlConn.commit();
            dictionaryService.refreshEventCache();

            EventFilter filter = new EventFilter();
            long total = 0;
            while (!Thread.currentThread().isInterrupted()) {
                long startTime = System.currentTimeMillis();
                TextPosition before = journal.position();
                filter.setEvents(settingsService.getSkippedEvents());
                List<EventRow> rows = journal.nextBatch(batchSize, filter);
                if (!rows.isEmpty()) {
                    if (journal.codesChanged()) {
                        dictionaries.sync();
                    }
                    dictionaries.ensureKnown(rows);
                    insert(mssqlConn, rows, dictionaries);
                }
                boolean advanced = !Objects.equals(before, journal.position());
                if (advanced) {
                    journal.save(mssqlConn);
                    filter.save(mssqlConn);
                    mssqlConn.commit();
                    if (!journal.position().atEnd()) {
                        status.loading();
                    }
                }
                if (!rows.isEmpty()) {
                    total += rows.size();
                    logBatch(rows.size(), startTime);
                } else if (!advanced || journal.position().atEnd()) {
                    break;
                }
            }
            journal.finished();
            logCycle(total, filter);
            succeeded(!journal.isWaiting());
        }
    }

    private static void logBatch(int size, long startTime) {
        long duration = System.currentTimeMillis() - startTime;
        log.info("Successfully transferred {} records in {} ms (speed: {} rec/sec).",
                size, duration, size * 1000L / Math.max(duration, 1));
    }

    private void insert(Connection conn, List<EventRow> rows, DictionarySync dictionaries) throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement(INSERT_SQL)) {
            for (EventRow row : rows) {
                String searchContent = String.join(" ",
                        dictionaries.metadataName(row.metadataCode()),
                        row.comment() != null ? row.comment() : "",
                        row.dataInfo() != null ? row.dataInfo() : ""
                ).trim().replaceAll("\\s+", " ");

                stmt.setLong(1, row.rowId());
                stmt.setTimestamp(2, Timestamp.valueOf(row.date()));
                setOptionalInt(stmt, 3, dictionaries.userId(row.userCode()));
                setOptionalInt(stmt, 4, dictionaries.eventId(row.eventCode()));
                setOptionalInt(stmt, 5, dictionaries.computerId(row.computerCode()));
                setOptionalInt(stmt, 6, dictionaries.appId(row.appCode()));
                setOptionalInt(stmt, 7, dictionaries.metadataId(row.metadataCode()));
                stmt.setInt(8, row.severity());
                stmt.setString(9, row.comment());
                stmt.setString(10, row.dataInfo());
                stmt.setString(11, searchContent);
                stmt.setString(12, format1CGuid(row.data()));
                stmt.setTimestamp(13, Timestamp.valueOf(row.transactionDate()));
                stmt.setInt(14, row.transactionId());
                stmt.setInt(15, row.session());
                stmt.addBatch();
            }
            stmt.executeBatch();
        }
    }

    private void setOptionalInt(PreparedStatement stmt, int index, Integer value) throws SQLException {
        if (value == null) {
            stmt.setNull(index, Types.INTEGER);
        } else {
            stmt.setInt(index, value);
        }
    }

    /** Обратное к {@link #convertTicks}. */
    static long toTicks(LocalDateTime time) {
        return (time.atZone(ZoneId.systemDefault()).toEpochSecond() + TICKS_AT_EPOCH) * TICKS_PER_SECOND;
    }

    /** То же для текстового журнала: время в нем уже местное. */
    static LocalDateTime localTicks(long ticks) {
        long seconds = Math.floorDiv(ticks, TICKS_PER_SECOND) - TICKS_AT_EPOCH;
        return LocalDateTime.ofEpochSecond(seconds,
                (int) (Math.floorMod(ticks, TICKS_PER_SECOND) * (1_000_000_000L / TICKS_PER_SECOND)), ZoneOffset.UTC);
    }

    /** Время в журнале - десятитысячные доли секунды от 01.01.0001. */
    static LocalDateTime convertTicks(long ticks) {
        long seconds = Math.floorDiv(ticks, TICKS_PER_SECOND) - TICKS_AT_EPOCH;
        long nanos = Math.floorMod(ticks, TICKS_PER_SECOND) * (1_000_000_000L / TICKS_PER_SECOND);
        return LocalDateTime.ofInstant(Instant.ofEpochSecond(seconds, nanos), ZoneId.systemDefault());
    }

    /**
     * Преобразует UUID из формата SQLite журнала регистрации 1С
     * в стандартный строковый GUID с дефисами.
     */
    static String format1CGuid(String sqliteGuid) {
        if (sqliteGuid == null) {
            return null;
        }
        String rawGuid = sqliteGuid.contains(":") ? sqliteGuid.split(":", -1)[1] : sqliteGuid;

        if (rawGuid.length() != 32) {
            return sqliteGuid;
        }

        String part1 = rawGuid.substring(24, 32);
        String part2 = rawGuid.substring(20, 24);
        String part3 = rawGuid.substring(16, 20);
        String part4 = rawGuid.substring(0, 4);
        String part5 = rawGuid.substring(4, 16);

        return part1 + "-" + part2 + "-" + part3 + "-" + part4 + "-" + part5;
    }
}
