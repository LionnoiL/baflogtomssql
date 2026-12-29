package ua.haponov.services;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import ua.haponov.bases.BaseContext;
import ua.haponov.bases.BaseRemoved;
import ua.haponov.dto.*;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
@RequiredArgsConstructor
public class DictionaryService {

    private final JdbcTemplate jdbcTemplate;

    private record EventIds(List<Integer> infoBase, List<Integer> session) {
    }

    /** У каждой базы свои коды событий. */
    private final Map<String, EventIds> eventIds = new ConcurrentHashMap<>();

    public void refreshEventCache() {
        eventIds.put(cacheKey(), loadEventIds());
    }

    public List<Integer> getInfoBaseEventIds() {
        return cachedEventIds().infoBase();
    }

    public List<Integer> getSessionEventIds() {
        return cachedEventIds().session();
    }

    private EventIds cachedEventIds() {
        EventIds cached = eventIds.get(cacheKey());
        if (cached == null || cached.infoBase().isEmpty() || cached.session().isEmpty()) {
            cached = loadEventIds();
            eventIds.put(cacheKey(), cached);
        }
        return cached;
    }

    private EventIds loadEventIds() {
        return new EventIds(findEventIds("%InfoBase%"), findEventIds("%Session%"));
    }

    private List<Integer> findEventIds(String codePattern) {
        return jdbcTemplate.queryForList(
                "SELECT event_id FROM EventNames WHERE event_code LIKE ?", Integer.class, codePattern);
    }

    @EventListener
    void forget(BaseRemoved base) {
        eventIds.remove(base.id());
    }

    private static String cacheKey() {
        return Objects.requireNonNullElse(BaseContext.currentId(), "");
    }

    public List<User> getUsers() {
        return jdbcTemplate.query(
                "SELECT user_id as id, user_name as name FROM Users ORDER BY name",
                new BeanPropertyRowMapper<>(User.class)
        );
    }

    public List<Event> getEventNames() {
        return jdbcTemplate.query(
                "SELECT event_id as id, event_code as code, event_human_name as name FROM EventNames ORDER BY name",
                new BeanPropertyRowMapper<>(Event.class)
        );
    }

    /**
     * События для выбора в настройках: из справочника базы и стандартные, чтобы выбрать их можно было до первой загрузки.
     */
    public List<Event> getKnownEvents() {
        Map<String, Event> events = new TreeMap<>();
        standardEvents().forEach(event -> events.put(event.getCode(), event));
        for (Event event : getEventNames()) {
            if (!event.getCode().startsWith(DictionarySync.UNKNOWN_EVENT)) {
                events.put(event.getCode(), event);
            }
        }
        return List.copyOf(events.values());
    }

    /** Стандартные события платформы по порядку кодов. */
    public static List<Event> standardEvents() {
        return new TreeMap<>(LogMigrationService.EVENT_NAME_MAP).entrySet().stream()
                .map(entry -> event(null, entry.getKey(), entry.getValue())).toList();
    }

    private static Event event(Integer id, String code, String name) {
        Event event = new Event();
        event.setId(id);
        event.setCode(code);
        event.setName(name);
        return event;
    }

    public List<Computer> getComputers() {
        return jdbcTemplate.query("SELECT computer_id as id, computer_name as name FROM Computers ORDER BY computer_name",
                new BeanPropertyRowMapper<>(Computer.class)
        );
    }

    public List<Application> getApplications() {
        return jdbcTemplate.query("SELECT app_id as id, app_name as name FROM Applications ORDER BY app_name",
                new BeanPropertyRowMapper<>(Application.class)
        );
    }

    public List<Metadata> getMetadata() {
        return jdbcTemplate.query("SELECT metadata_id as id, metadata_name as name FROM Metadata ORDER BY metadata_name",
                new BeanPropertyRowMapper<>(Metadata.class));
    }

    public List<SeverityLevel> getSeverityLevels() {
        return jdbcTemplate.query(
                "SELECT severity_id as id, severity_name as name, severity_color as color FROM SeverityLevels ORDER BY severity_id",
                new BeanPropertyRowMapper<>(SeverityLevel.class)
        );
    }
}
