package vn.edu.sales.config;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;
import vn.edu.sales.infrastructure.persistence.ReadWriteRoutingDataSource;

import javax.sql.DataSource;
import java.util.Map;

/**
 * Activates Primary-Replica Database Cluster Read/Write Splitting only when
 * app.datasource.replica.url (REPLICA_DB_URL) is configured.
 * Falls back transparently to Spring Boot's single DataSource when blank.
 */
@Configuration
@ConditionalOnExpression("!'${app.datasource.replica.url:}'.trim().isEmpty()")
public class DataSourceClusterConfig {

    @Bean("primaryDataSource")
    @ConfigurationProperties("spring.datasource.hikari")
    public HikariDataSource primaryDataSource(DataSourceProperties properties) {
        HikariDataSource ds = properties.initializeDataSourceBuilder()
                .type(HikariDataSource.class)
                .build();
        ds.setPoolName("single-store-primary-hikari");
        return ds;
    }

    @Bean("replicaDataSource")
    public HikariDataSource replicaDataSource(
            DataSourceProperties baseProperties,
            @Value("${app.datasource.replica.url}") String replicaUrl,
            @Value("${app.datasource.replica.username:}") String replicaUsername,
            @Value("${app.datasource.replica.password:}") String replicaPassword,
            @Value("${app.datasource.replica.maximum-pool-size:20}") int maxPoolSize
    ) {
        HikariDataSource ds = new HikariDataSource();
        ds.setDriverClassName(baseProperties.determineDriverClassName());
        ds.setJdbcUrl(replicaUrl);
        ds.setUsername(replicaUsername.isBlank() ? baseProperties.determineUsername() : replicaUsername);
        ds.setPassword(replicaPassword.isBlank() ? baseProperties.determinePassword() : replicaPassword);
        ds.setMaximumPoolSize(maxPoolSize);
        ds.setMinimumIdle(Math.min(4, maxPoolSize));
        ds.setReadOnly(true);
        ds.setPoolName("single-store-replica-hikari");
        return ds;
    }

    @Bean("routingDataSource")
    public ReadWriteRoutingDataSource routingDataSource(
            @Qualifier("primaryDataSource") DataSource primary,
            @Qualifier("replicaDataSource") DataSource replica
    ) {
        ReadWriteRoutingDataSource routing = new ReadWriteRoutingDataSource();
        routing.setDefaultTargetDataSource(primary);
        routing.setTargetDataSources(Map.of(
                ReadWriteRoutingDataSource.Role.PRIMARY, primary,
                ReadWriteRoutingDataSource.Role.REPLICA, replica
        ));
        routing.afterPropertiesSet();
        return routing;
    }

    @Bean("dataSource")
    @Primary
    public DataSource dataSource(@Qualifier("routingDataSource") DataSource routingDataSource) {
        // LazyConnectionDataSourceProxy defers connection acquisition until after
        // Spring sets TransactionSynchronizationManager.isCurrentTransactionReadOnly().
        return new LazyConnectionDataSourceProxy(routingDataSource);
    }
}
