package ua.haponov.bases;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.actuate.health.Status;
import org.springframework.stereotype.Component;
import ua.haponov.services.JournalChangeService;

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

    static final Status DEGRADED = new Status("DEGRADED");

    private final InfoBases bases;
    private final DataSource dataSource;
    private final JournalChangeService journalChangeService;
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
        Health.Builder health = Health.unknown();
        List<Status> statuses = new ArrayList<>();
        for (InfoBase base : bases.all()) {
            Status status = status(base);
            statuses.add(status);
            health.withDetail(base.id(), status.getCode());
        }
        return health.status(overall(statuses)).build();
    }

    /** Последний известный результат, без обращения к базе. */
    public Status status(InfoBase base) {
        Status status = database.getOrDefault(base.id(), Status.UNKNOWN);
        return status.equals(Status.UP) && journalChangeService.isPending(base.id()) ? DEGRADED : status;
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
