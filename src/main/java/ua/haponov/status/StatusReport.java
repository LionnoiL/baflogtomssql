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
                       Journal journal) {
    }

    /**
     * Журнал самой 1С. Число файлов и сведения об удалении есть только у текстового.
     *
     * @param notTransferredFiles файлы до места, где остановился перенос, прочитанные не целиком: сервис их не удаляет
     * @param keptFiles           файлы старше срока хранения, которые сервис оставил, и почему
     * @param deletionProblem     почему не удалось последнее удаление, иначе null
     */
    public record Journal(double sizeMb, Integer files, Integer notTransferredFiles, Double notTransferredMb,
                          DeletedFile lastDeleted, List<KeptFile> keptFiles, String deletionProblem) {
    }

    public record DeletedFile(String file, double sizeMb, LocalDateTime firstRecord, LocalDateTime lastRecord, LocalDateTime time) {
    }

    public record KeptFile(String file, String reason) {
    }

    /** @param failedCycles сколько циклов не удалось подряд */
    public record Error(LocalDateTime time, String text, int failedCycles) {
    }

    public record Disk(String name, List<String> usedFor, double freeGb, double totalGb, boolean low) {
    }

    public record UnknownDisk(String usedFor, String reason) {
    }
}
