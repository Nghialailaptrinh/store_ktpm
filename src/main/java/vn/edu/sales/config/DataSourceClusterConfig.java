package vn.edu.sales.config;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.flyway.FlywayDataSource;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;
import vn.edu.sales.infrastructure.persistence.DataSourceTelemetryRecorder;
import vn.edu.sales.infrastructure.persistence.ReadWriteRoutingDataSource;
import vn.edu.sales.infrastructure.persistence.ReplicaHealthMonitor;

import javax.sql.DataSource;
import java.util.Map;

/**
 * Primary-Replica Database Cluster configuration (F03, F04, H02, H07):
 * - Single-DB mode: when REPLICA_DB_URL is blank and DB_CLUSTER_REQUIRED=false, uses a single Primary pool.
 * - Cluster mode: fails fast on startup if DB_CLUSTER_REQUIRED=true without a valid REPLICA_DB_URL;
 *   binds Flyway strictly to Primary (@FlywayDataSource) and instruments Primary/Replica Hikari pools
 *   separately while running ReplicaHealthMonitor probes on the unwrapped replica pool so internal probes
 *   never inflate application SQL counters (H05).
 */
@Configuration
public class DataSourceClusterConfig {

    @Bean
    public InitializingBean clusterModeFailFastValidator(
            @Value("${app.datasource.cluster-required:${DB_CLUSTER_REQUIRED:false}}") boolean clusterRequired,
            @Value("${app.datasource.replica.url:}") String replicaUrl
    ) {
        return () -> {
            if (clusterRequired && (replicaUrl == null || replicaUrl.isBlank())) {
                throw new IllegalStateException(
                        "DB_CLUSTER_REQUIRED=true nhưng chưa cấu hình app.datasource.replica.url (REPLICA_DB_URL)");
            }
        };
    }

    @Configuration
    @ConditionalOnExpression("!'${app.datasource.replica.url:}'.trim().isEmpty()")
    static class ClusterRoutingBeans {

        @Bean("primaryDataSource")
        @FlywayDataSource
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
            ds.setConnectionTimeout(3_000L);
            ds.setPoolName("single-store-replica-hikari");
            return ds;
        }

        @Bean
        public ReplicaHealthMonitor replicaHealthMonitor(
                @Qualifier("replicaDataSource") DataSource replicaDataSource,
                @Value("${app.datasource.replica.max-lag-seconds:10}") long maxLagSeconds,
                @Value("${app.datasource.replica.probe-interval-ms:5000}") long probeIntervalMillis
        ) {
            return new ReplicaHealthMonitor(replicaDataSource, maxLagSeconds, probeIntervalMillis, null);
        }

        @Bean("routingDataSource")
        public ReadWriteRoutingDataSource routingDataSource(
                @Qualifier("primaryDataSource") HikariDataSource primary,
                @Qualifier("replicaDataSource") HikariDataSource replica,
                ReplicaHealthMonitor replicaHealthMonitor,
                @Autowired(required = false) DataSourceTelemetryRecorder telemetryRecorder
        ) {
            DataSource instrumentedPrimary = telemetryRecorder != null
                    ? telemetryRecorder.wrapPrimary(primary, replicaHealthMonitor)
                    : primary;
            DataSource instrumentedReplica = telemetryRecorder != null
                    ? telemetryRecorder.wrapReplica(replica)
                    : replica;

            ReadWriteRoutingDataSource routing = new ReadWriteRoutingDataSource(replicaHealthMonitor::isReplicaHealthy);
            routing.setDefaultTargetDataSource(instrumentedPrimary);
            routing.setTargetDataSources(Map.of(
                    ReadWriteRoutingDataSource.Role.PRIMARY, instrumentedPrimary,
                    ReadWriteRoutingDataSource.Role.REPLICA, instrumentedReplica
            ));
            routing.afterPropertiesSet();
            return routing;
        }

        @Bean("dataSource")
        @Primary
        public DataSource dataSource(@Qualifier("routingDataSource") DataSource routingDataSource) {
            return new LazyConnectionDataSourceProxy(routingDataSource);
        }
    }

    @Bean
    @ConditionalOnMissingBean(ReplicaHealthMonitor.class)
    public ReplicaHealthMonitor singleDbReplicaHealthMonitor() {
        return new ReplicaHealthMonitor(null);
    }
}
