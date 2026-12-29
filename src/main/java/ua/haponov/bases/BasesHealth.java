package ua.haponov.bases;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.actuate.health.Status;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import ua.haponov.services.JournalChangeService;
import ua.haponov.services.TransferStatus;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Состояние баз для /actuator/health. Подключение проверяет фоновое задание, а запрос только читает
 * последний результат: адрес открыт без входа и не должен ждать недоступный сервер.
 */
@Component("bases")
@RequiredArgsConstructor
public class BasesHealth implements HealthIndicator {

    /** Сервис установлен, но баз еще нет: их добавляют на странице /setup. */
    static final Status SETUP = new Status("SETUP");
    static final Status DEGRADED = new Status("DEGRADED");

    private final InfoBases bases;
    private final SetupStore store;
    private final DataSource dataSource;
    private final JournalChangeService journalChangeService;
    private final TransferStatus transfer;
    private final Map<String, Status> database = new ConcurrentHashMap<>();

    /** Проверяет базу, выбранную в {@link BaseContext}. */
    void probe() {
        Status status;
        try (Connection connection = dataSource.getConnection()) {
            status = connection.isValid(3) ? Status.UP : Status.DOWN;
        } catch (Exception e) {
            status = Status.DOWN;
        }
        database.put(BaseContext.currentId(), status);
    }

    @Override
    public Health health() {
        if (bases.all().isEmpty()) {
            return Health.status(store.isDamaged() ? Status.DOWN : SETUP).build();
        }
        Health.Builder health = Health.unknown();
        List<Status> statuses = new ArrayList<>();
        for (InfoBase base : bases.all()) {
            Status status = status(base);
            statuses.add(status);
            health.withDetail(base.id(), status.getCode());
            String reason = reason(base);
            if (reason != null) {
                health.withDetail(base.id() + ".reason", reason); // точки в идентификаторе базы быть не может
            }
        }
        return health.status(overall(statuses)).build();
    }

    @EventListener
    void forget(BaseRemoved base) {
        database.remove(base.id());
    }

    /** Последний известный результат, без обращения к базе. */
    public Status status(InfoBase base) {
        Status status = database.getOrDefault(base.id(), Status.UNKNOWN);
        return status.equals(Status.UP) && (journalChangeService.isPending(base.id()) || transfer.isFailing(base.id()))
                ? DEGRADED : status;
    }

    /** Почему состояние DOWN или DEGRADED: ключ текста status.error.*; null, если все в порядке. */
    public String reason(InfoBase base) {
        Status status = status(base);
        if (status.equals(Status.DOWN)) {
            return "mssql-unavailable";
        }
        if (!status.equals(DEGRADED)) {
            return null;
        }
        TransferStatus.Failure failure = transfer.of(base.id()).failure();
        return journalChangeService.isPending(base.id()) || failure == null ? "journal-changed" : failure.code();
    }

    static Status overall(List<Status> statuses) {
        if (statuses.stream().allMatch(Status.DOWN::equals)) {
            return Status.DOWN;
        }
        if (statuses.contains(Status.DOWN) || statuses.contains(DEGRADED)) {
            return DEGRADED;
        }
        return statuses.contains(Status.UNKNOWN) ? Status.UNKNOWN : Status.UP;
    }
}
