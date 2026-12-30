package ua.haponov.status;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Состояние сервиса и баз для страниц и MCP. Тексты уже на нужном языке.
 *
 * @param disks        каждый диск один раз, даже если нужен нескольким базам
 * @param unknownDisks для чего место узнать не удалось
 */
public record StatusReport(Service service, List<Base> bases, List<Disk> disks, List<UnknownDisk> unknownDisks,
                           List<String> warnings) {

    public record Service(String version, String commit, LocalDateTime startedAt, LocalDateTime now) {
    }

    /**
     * @param state     как в /actuator/health
     * @param reason    почему состояние не UP, иначе null
     * @param transfer  STARTING, LOADING, UP_TO_DATE или FAILED
     * @param checkedAt когда собраны число записей и размеры
     */
    public record Base(String id, String name, String state, String reason, String journalFormat, String transfer,
                       LocalDateTime lastSuccessfulCycle, Error lastError, LocalDateTime lastRecord, Long records,
                       Long dataMb, Long dataUsedMb, Long transactionLogMb, Long transactionLogUsedMb, LocalDateTime checkedAt,
                       DeletionError journalDeletionError) {
    }

    /**
     * Почему записи не удаляются из журнала SQLite самой 1С. На перенос и state не влияет.
     *
     * @param pendingRanges сколько диапазонов перенесенных записей ждет удаления
     */
    public record DeletionError(LocalDateTime time, String text, int pendingRanges) {
    }

    /** @param failedCycles сколько циклов не удалось подряд */
    public record Error(LocalDateTime time, String text, int failedCycles) {
    }

    public record Disk(String name, List<String> usedFor, double freeGb, double totalGb, boolean low) {
    }

    public record UnknownDisk(String usedFor, String reason) {
    }
}
