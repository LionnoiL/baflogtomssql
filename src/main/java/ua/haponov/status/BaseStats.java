package ua.haponov.status;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import ua.haponov.bases.BaseRemoved;
import ua.haponov.bases.InfoBase;
import ua.haponov.bases.JournalPath;

import javax.sql.DataSource;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Размеры базы MS SQL, последняя запись и место на дисках. Собирает фоновое задание, а страницы и MCP читают готовое:
 * сколько бы раз ни спрашивали состояние, нагрузка на MS SQL не растет.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BaseStats {

    private static final int QUERY_TIMEOUT_SECONDS = 10;
    private static final long WARNING_INTERVAL_NANOS = Duration.ofDays(1).toNanos();
    private static final int NETBIOS_NAME_LENGTH = 15;

    /** Размеры в байтах. */
    public record Database(LocalDateTime checkedAt, long records, LocalDateTime lastRecord,
                           long data, long dataUsed, long log, long logUsed) {
    }

    /** @param problem почему место неизвестно: ключ status.disk.*; null, если известно */
    public record Disk(DiskSpace space, String problem) {
    }

    /**
     * @param text формат журнала; null - узнать не удалось
     */
    public record Snapshot(Database database, Boolean text, List<Disk> mssqlDisks, Disk journalDisk) {
        static final Snapshot EMPTY = new Snapshot(null, null, List.of(), null);
    }

    private final DataSource dataSource;
    @Value("${app.disk.min-free-gb:5}")
    private double minFreeGb;

    private final Map<String, Snapshot> snapshots = new ConcurrentHashMap<>();
    private final Map<Object, Long> warnedAt = new ConcurrentHashMap<>();

    public Snapshot of(String baseId) {
        return snapshots.getOrDefault(baseId, Snapshot.EMPTY);
    }

    public boolean isLow(DiskSpace space) {
        return space.free() < minFreeGb * 1024 * 1024 * 1024;
    }

    @EventListener
    void forget(BaseRemoved base) {
        snapshots.remove(base.id());
    }

    /** Собирает сведения о базе, выбранной в BaseContext. Чего узнать не удалось, остается прежним. */
    public void collect(InfoBase base) {
        Snapshot last = of(base.id());
        Database database = last.database();
        List<Disk> mssqlDisks = last.mssqlDisks();
        try (Connection connection = dataSource.getConnection(); Statement stmt = connection.createStatement()) {
            stmt.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            Map<String, long[]> files = files(stmt);
            mssqlDisks = mssqlDisks(stmt, files);
            database = database(stmt, files);
        } catch (Exception e) {
            log.debug("Cannot collect the database sizes", e); // о недоступной базе сообщают остальные задания
        }
        snapshots.put(base.id(), new Snapshot(database, format(base, last.text()), mssqlDisks, journalDisk(base)));

        mssqlDisks.forEach(disk -> warnIfLow(disk.space()));
        warnIfLow(of(base.id()).journalDisk().space());
    }

    private static Boolean format(InfoBase base, Boolean last) {
        try {
            return JournalPath.of(base.sqlitePath()).text();
        } catch (IllegalStateException | InvalidPathException e) {
            return last;
        }
    }

    private static Disk journalDisk(InfoBase base) {
        try {
            return new Disk(DiskSpace.of(Path.of(base.sqlitePath()), false), null);
        } catch (IOException | InvalidPathException | SecurityException e) {
            return new Disk(null, "unreadable");
        }
    }

    /** Путь файла базы: журнал ли это транзакций (1 или 0), размер и занятая часть. */
    private static Map<String, long[]> files(Statement stmt) throws SQLException {
        Map<String, long[]> files = new LinkedHashMap<>();
        try (ResultSet rs = stmt.executeQuery("SELECT physical_name, type, CAST(size AS BIGINT) * 8192, "
                + "CAST(FILEPROPERTY(name, 'SpaceUsed') AS BIGINT) * 8192 FROM sys.database_files WHERE type IN (0, 1)")) {
            while (rs.next()) {
                files.put(rs.getString(1), new long[]{rs.getInt(2), rs.getLong(3), rs.getLong(4)});
            }
        }
        return files;
    }

    private static Database database(Statement stmt, Map<String, long[]> files) throws SQLException {
        long[][] sums = new long[2][2];
        for (long[] file : files.values()) {
            sums[(int) file[0]][0] += file[1];
            sums[(int) file[0]][1] += file[2];
        }
        long records;
        try (ResultSet rs = stmt.executeQuery("SELECT ISNULL(SUM(rows), 0) FROM sys.partitions "
                + "WHERE object_id = OBJECT_ID('EventLogSync') AND index_id IN (0, 1)")) {
            rs.next();
            records = rs.getLong(1);
        }
        LocalDateTime lastRecord = null;
        // Строки, которые сейчас записывает перенос, пропускаются, а не ждут его
        try (ResultSet rs = stmt.executeQuery("SELECT TOP 1 event_date FROM EventLogSync "
                + "WITH (READCOMMITTEDLOCK, READPAST, ROWLOCK) ORDER BY row_id DESC")) {
            if (rs.next()) {
                lastRecord = rs.getObject(1, LocalDateTime.class);
            }
        }
        return new Database(LocalDateTime.now(), records, lastRecord, sums[0][0], sums[0][1], sums[1][0], sums[1][1]);
    }

    /**
     * sys.dm_os_volume_stats требует права на весь сервер, которого у логина сервиса нет, поэтому если MS SQL на этом же
     * компьютере, место узнаем сами.
     */
    private static List<Disk> mssqlDisks(Statement stmt, Map<String, long[]> files) throws SQLException {
        if (isLocal(stmt)) {
            Map<Object, Disk> disks = new LinkedHashMap<>();
            for (String file : files.keySet()) {
                try {
                    DiskSpace space = DiskSpace.of(Path.of(file), true);
                    disks.put(space.key(), new Disk(space, null));
                } catch (IOException | InvalidPathException | SecurityException e) {
                    disks.put("", new Disk(null, "unreadable"));
                }
            }
            return List.copyOf(disks.values());
        }
        List<Disk> disks = new ArrayList<>();
        try (ResultSet rs = stmt.executeQuery("SELECT DISTINCT v.volume_mount_point, v.available_bytes, v.total_bytes, "
                + "CAST(SERVERPROPERTY('MachineName') AS NVARCHAR(128)) FROM sys.database_files f "
                + "CROSS APPLY sys.dm_os_volume_stats(DB_ID(), f.file_id) v")) {
            while (rs.next()) {
                String name = (rs.getString(4) + " " + Objects.requireNonNullElse(rs.getString(1), "")).trim(); // в Linux имени тома нет
                disks.add(new Disk(new DiskSpace(name, name, rs.getLong(2), rs.getLong(3)), null));
            }
        } catch (SQLException e) {
            log.debug("Cannot read the free space of the MS SQL server", e);
            return List.of(new Disk(null, "remote"));
        }
        return disks;
    }

    private static boolean isLocal(Statement stmt) throws SQLException {
        try (ResultSet rs = stmt.executeQuery("SELECT CAST(CONNECTIONPROPERTY('client_net_address') AS NVARCHAR(100)), "
                + "CAST(CONNECTIONPROPERTY('local_net_address') AS NVARCHAR(100)), "
                + "CAST(SERVERPROPERTY('MachineName') AS NVARCHAR(128))")) {
            rs.next();
            return isLocal(rs.getString(1), rs.getString(2), rs.getString(3), computerName());
        }
    }

    /** Одного адреса мало: через туннель и чужой сервер виден как 127.0.0.1. Имя MS SQL может быть обрезано до 15 знаков. */
    static boolean isLocal(String client, String server, String machine, String computer) {
        return client != null && client.equals(server) && machine != null && computer != null
                && shortName(machine).equalsIgnoreCase(shortName(computer));
    }

    private static String shortName(String name) {
        String host = name.split("\\.", 2)[0];
        return host.length() > NETBIOS_NAME_LENGTH ? host.substring(0, NETBIOS_NAME_LENGTH) : host;
    }

    private static String computerName() {
        String name = System.getenv("COMPUTERNAME");
        try {
            return name != null ? name : InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            return null;
        }
    }

    /** Об одном диске - не чаще раза в сутки, сколько бы баз на нем ни было. */
    void warnIfLow(DiskSpace space) {
        if (space == null || !isLow(space)) {
            return;
        }
        long now = System.nanoTime();
        Long previous = warnedAt.get(space.key());
        if (previous == null || now - previous >= WARNING_INTERVAL_NANOS) {
            warnedAt.put(space.key(), now);
            log.warn("Low disk space on {}: {} MB free of {} MB.", space.name(), space.free() >> 20, space.total() >> 20);
        }
    }
}
