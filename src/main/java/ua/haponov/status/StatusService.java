package ua.haponov.status;

import lombok.RequiredArgsConstructor;
import org.springframework.context.MessageSource;
import org.springframework.stereotype.Service;
import ua.haponov.bases.BasesHealth;
import ua.haponov.bases.InfoBase;
import ua.haponov.bases.SetupStore;
import ua.haponov.config.BuildInfo;
import ua.haponov.services.JournalFilesCleanup;
import ua.haponov.services.TransferStatus;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Сводит состояние сервиса и баз из того, что уже собрано в памяти: к MS SQL и папкам журналов не обращается. */
@Service
@RequiredArgsConstructor
public class StatusService {

    private static final double GB = 1024.0 * 1024 * 1024;

    private final BuildInfo build;
    private final BasesHealth health;
    private final TransferStatus transfer;
    private final BaseStats stats;
    private final JournalFilesCleanup journalFiles;
    private final SetupStore store;
    private final MessageSource messages;

    private record Usage(DiskSpace space, List<String> usedFor) {
    }

    public StatusReport report(List<InfoBase> bases, Locale locale) {
        Map<Object, Usage> disks = new LinkedHashMap<>();
        List<StatusReport.UnknownDisk> unknown = new ArrayList<>();
        add(serviceDisk(), text(locale, "status.use.service"), disks, unknown, locale);
        for (InfoBase base : bases) {
            BaseStats.Snapshot snapshot = stats.of(base.id());
            for (BaseStats.Disk disk : snapshot.mssqlDisks()) {
                add(disk, text(locale, "status.use.mssql", base.name()), disks, unknown, locale);
            }
            if (snapshot.journalDisk() != null) {
                add(snapshot.journalDisk(), text(locale, "status.use.journal", base.name()), disks, unknown, locale);
            }
        }
        List<StatusReport.Disk> known = disks.values().stream().map(usage -> new StatusReport.Disk(usage.space().name(),
                usage.usedFor(), gb(usage.space().free()), gb(usage.space().total()), stats.isLow(usage.space()))).toList();
        List<String> warnings = known.stream().filter(StatusReport.Disk::low).map(disk -> text(locale, "status.low",
                disk.name(), String.valueOf(disk.freeGb()), String.valueOf(disk.totalGb()), String.join(", ", disk.usedFor()))).toList();
        return new StatusReport(service(), bases.stream().map(base -> base(base, locale)).toList(), known, unknown, warnings);
    }

    /** Почему состояние базы не UP; null, если все в порядке. */
    public String reason(InfoBase base, Locale locale) {
        String code = health.reason(base);
        return code == null ? null : error(code, transfer.of(base.id()).failure(), locale);
    }

    private StatusReport.Service service() {
        LocalDateTime started = LocalDateTime.ofInstant(
                Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().getStartTime()), ZoneId.systemDefault());
        return new StatusReport.Service(build.version(), build.commit(), seconds(started), seconds(LocalDateTime.now()));
    }

    private StatusReport.Base base(InfoBase base, Locale locale) {
        TransferStatus.State state = transfer.of(base.id());
        TransferStatus.Failure failure = state.failure();
        BaseStats.Snapshot snapshot = stats.of(base.id());
        BaseStats.Database database = snapshot.database();
        StatusReport.Error error = failure == null ? null
                : new StatusReport.Error(seconds(failure.time()), error(failure.code(), failure, locale), failure.count());
        String format = snapshot.text() == null ? null : snapshot.text() ? "text" : "sqlite";
        boolean known = database != null;
        return new StatusReport.Base(base.id(), base.name(), health.status(base).getCode(), reason(base, locale), format,
                state.phase().name(), seconds(state.lastSuccess()), error,
                known ? seconds(database.lastRecord()) : null, known ? database.records() : null,
                known ? database.data() >> 20 : null, known ? database.dataUsed() >> 20 : null,
                known ? database.log() >> 20 : null, known ? database.logUsed() >> 20 : null,
                known ? seconds(database.checkedAt()) : null, journal(base, locale));
    }

    private StatusReport.Journal journal(InfoBase base, Locale locale) {
        JournalFilesCleanup.Journal journal = journalFiles.journal(base.id());
        if (journal == null) {
            return null;
        }
        if (journal.files() == null) {
            return new StatusReport.Journal(mb(journal.size()), null, null, null, null, List.of(), null);
        }
        JournalFilesCleanup.Deleted deleted = journal.lastDeleted();
        JournalFilesCleanup.Problem problem = journalFiles.problem(base.id());
        return new StatusReport.Journal(mb(journal.size()), journal.files(), journal.notTransferred(), mb(journal.notTransferredSize()),
                deleted == null ? null : new StatusReport.DeletedFile(deleted.file(), mb(deleted.size()), deleted.firstDate(),
                        deleted.lastDate(), deleted.time()),
                journalFiles.kept(base.id()).stream().map(file -> new StatusReport.KeptFile(file.file(),
                        text(locale, "status.files.kept." + file.reason()))).toList(),
                problem == null ? null : text(locale, "status.files.problem." + problem.code(), problem.file()));
    }

    private static double mb(long bytes) {
        return Math.round(bytes / 1024.0 / 1024 * 10) / 10.0;
    }

    private String error(String code, TransferStatus.Failure failure, Locale locale) {
        Object number = failure == null || failure.sqlError() == null ? "" : String.valueOf(failure.sqlError());
        return text(locale, "status.error." + code, number);
    }

    /** Папка настроек: рядом с ней обычно и сам сервис, и его лог. */
    private BaseStats.Disk serviceDisk() {
        try {
            return new BaseStats.Disk(DiskSpace.of(store.dir(), false), null);
        } catch (IOException e) {
            return new BaseStats.Disk(null, "unreadable");
        }
    }

    private void add(BaseStats.Disk disk, String usedFor, Map<Object, Usage> disks,
                     List<StatusReport.UnknownDisk> unknown, Locale locale) {
        if (disk.space() == null) {
            unknown.add(new StatusReport.UnknownDisk(usedFor, text(locale, "status.disk." + disk.problem())));
        } else {
            disks.computeIfAbsent(disk.space().key(), key -> new Usage(disk.space(), new ArrayList<>())).usedFor().add(usedFor);
        }
    }

    private String text(Locale locale, String key, Object... args) {
        return messages.getMessage(key, args, locale);
    }

    private static double gb(long bytes) {
        return Math.round(bytes / GB * 10) / 10.0;
    }

    private static LocalDateTime seconds(LocalDateTime time) {
        return time == null ? null : time.truncatedTo(ChronoUnit.SECONDS);
    }
}
