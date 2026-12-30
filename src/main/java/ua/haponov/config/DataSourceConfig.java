package ua.haponov.config;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.datasource.AbstractDataSource;
import ua.haponov.bases.BaseContext;
import ua.haponov.bases.BaseRemoved;
import ua.haponov.bases.BasesProperties;
import ua.haponov.bases.InfoBase;
import ua.haponov.bases.InfoBases;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Configuration
@EnableConfigurationProperties(BasesProperties.class)
public class DataSourceConfig {

    @Bean
    public BaseRoutingDataSource dataSource(InfoBases bases) {
        return new BaseRoutingDataSource(bases);
    }

    /**
     * Направляет запросы в базу MS SQL, выбранную в BaseContext. Базы по умолчанию нет намеренно.
     * Пул создается при первом обращении: базы добавляют и отключают на ходу.
     */
    public static class BaseRoutingDataSource extends AbstractDataSource implements AutoCloseable {

        private final InfoBases bases;
        private final Map<String, HikariDataSource> pools = new ConcurrentHashMap<>();

        BaseRoutingDataSource(InfoBases bases) {
            this.bases = bases;
        }

        @Override
        public Connection getConnection() throws SQLException {
            String id = BaseContext.currentId();
            if (id == null) {
                throw new IllegalStateException("No base is selected for the current thread");
            }
            HikariDataSource pool = pools.get(id);
            return (pool != null ? pool : pools.computeIfAbsent(id, this::create)).getConnection();
        }

        @Override
        public Connection getConnection(String username, String password) {
            throw new UnsupportedOperationException();
        }

        private HikariDataSource create(String id) {
            InfoBase base = bases.find(id).orElseThrow(() -> new CannotGetJdbcConnectionException("Base is disconnected"));
            HikariDataSource target = new HikariDataSource();
            target.setPoolName(id);
            target.setDriverClassName("com.microsoft.sqlserver.jdbc.SQLServerDriver");
            target.setJdbcUrl(base.mssqlUrl());
            // null при входе под учетной записью Windows: тогда драйвер не получает ни имени, ни пароля
            target.setUsername(bases.username());
            target.setPassword(bases.password());
            target.setMinimumIdle(1);
            target.setConnectionTimeout(5_000);
            target.setInitializationFailTimeout(-1); // недоступная база не мешает запуску
            return target;
        }

        /** К этому времени базы уже нет в списке, и новый пул не появится. */
        @EventListener
        public void remove(BaseRemoved base) {
            HikariDataSource pool = pools.remove(base.id());
            if (pool != null) {
                pool.close();
            }
        }

        @Override
        public void close() {
            pools.values().forEach(HikariDataSource::close);
        }
    }
}
