package ua.haponov.config;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;
import ua.haponov.bases.BaseContext;
import ua.haponov.bases.BasesProperties;
import ua.haponov.bases.InfoBase;
import ua.haponov.bases.InfoBases;

import javax.sql.DataSource;
import java.util.LinkedHashMap;
import java.util.Map;

@Configuration
@EnableConfigurationProperties(BasesProperties.class)
public class DataSourceConfig {

    /** Направляет запросы в базу MS SQL, выбранную в BaseContext. Базы по умолчанию нет намеренно. */
    @Bean
    public DataSource dataSource(InfoBases bases,
                                 @Value("${app.mssql.username}") String username,
                                 @Value("${app.mssql.password}") String password) {
        Map<Object, Object> targets = new LinkedHashMap<>();
        for (InfoBase base : bases.all()) {
            HikariDataSource target = new HikariDataSource();
            target.setPoolName(base.id());
            target.setDriverClassName("com.microsoft.sqlserver.jdbc.SQLServerDriver");
            target.setJdbcUrl(base.mssqlUrl());
            target.setUsername(username);
            target.setPassword(password);
            target.setMinimumIdle(1);
            target.setConnectionTimeout(5_000);
            target.setInitializationFailTimeout(-1); // недоступная база не мешает запуску
            targets.put(base.id(), target);
        }
        return new BaseRoutingDataSource(targets);
    }

    private static class BaseRoutingDataSource extends AbstractRoutingDataSource implements AutoCloseable {

        BaseRoutingDataSource(Map<Object, Object> targets) {
            setTargetDataSources(targets);
        }

        @Override
        protected Object determineCurrentLookupKey() {
            return BaseContext.currentId();
        }

        @Override
        public void close() {
            getResolvedDataSources().values().forEach(target -> ((HikariDataSource) target).close());
        }
    }
}
