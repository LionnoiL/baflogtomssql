package ua.haponov.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.actuate.info.Info;
import org.springframework.boot.actuate.info.InfoContributor;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.info.BuildProperties;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Properties;

/** Какая сборка запущена: строка в логе, внизу страницы и /actuator/info. Значения записывает в jar Maven (см. pom.xml). */
@Slf4j
@Component
public class BuildInfo implements InfoContributor {

    static final String UNKNOWN = "unknown";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final String version;
    private final String commit;
    /** null - неизвестно: сборка не из git. */
    private final Boolean dirty;
    private final Instant time;

    /** При запуске из среды разработки сведений о сборке может не быть. */
    public BuildInfo(ObjectProvider<BuildProperties> properties) {
        BuildProperties build = properties.getIfAvailable(() -> new BuildProperties(new Properties()));
        version = value(build.getVersion());
        String given = property(build, "commit"); // из -Dbuild.commit
        commit = given.equals(UNKNOWN) ? property(build, "gitCommit") : given;
        String gitDirty = property(build, "gitDirty");
        dirty = gitDirty.equals("true") ? Boolean.TRUE : gitDirty.equals("false") ? Boolean.FALSE : null;
        time = build.getTime();
    }

    /** Перед значением стоит дефис (см. pom.xml), а незаданное свойство Maven оставляет как есть: ${...}. */
    private static String property(BuildProperties build, String name) {
        String value = value(build.get(name)).replaceFirst("^-", "").trim();
        return value.startsWith("${") ? UNKNOWN : value(value);
    }

    private static String value(String value) {
        return value == null || value.isBlank() ? UNKNOWN : value;
    }

    public String version() {
        return version;
    }

    /** Например: f4f5c56 или f4f5c56, modified */
    public String commit() {
        return commit + (Boolean.TRUE.equals(dirty) ? ", modified" : "");
    }

    /** Например: 1.2.0 (f4f5c56, modified), 2026-12-29 16:40 */
    public String text() {
        return version + " (" + commit() + ")"
                + (time == null ? "" : ", " + TIME.format(time.atZone(ZoneId.systemDefault())));
    }

    @EventListener(ApplicationReadyEvent.class)
    void report() {
        log.info("baf-log-to-mssql {} is running.", text());
    }

    @Override
    public void contribute(Info.Builder builder) {
        builder.withDetail("version", version)
                .withDetail("commit", commit)
                .withDetail("dirty", dirty == null ? UNKNOWN : dirty)
                .withDetail("buildTime", time == null ? UNKNOWN : time.toString());
    }
}
