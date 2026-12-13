package vn.edu.sales.infrastructure.persistence;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import vn.edu.sales.application.port.out.BackgroundJobStore;
import vn.edu.sales.domain.model.BackgroundJob;
import vn.edu.sales.domain.model.BackgroundJobStatus;
import vn.edu.sales.domain.model.BackgroundJobType;
import vn.edu.sales.domain.model.JobPriority;
import vn.edu.sales.infrastructure.persistence.job.JdbcBackgroundJobStore;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real MySQL 8.4 multi-pool / multi-node background job lease and fencing test (F01.10):
 * simulates two independent JVM worker nodes (each with its own HikariCP pool and TransactionManager)
 * competing to claim, execute, reclaim after lease expiry, and fence stale updates on real InnoDB row locks.
 */
@EnabledIfSystemProperty(named = "mysql.it.enabled", matches = "true")
class MySqlBackgroundJobConcurrencyIT {

    private HikariDataSource poolNodeA;
    private HikariDataSource poolNodeB;
    private JdbcTemplate jdbcNodeA;
    private TransactionTemplate txNodeA;
    private TransactionTemplate txNodeB;
    private JdbcBackgroundJobStore storeNodeA;
    private JdbcBackgroundJobStore storeNodeB;
    private Long adminId;

    @BeforeEach
    void setUp() {
        String url = System.getProperty("mysql.it.url", System.getenv("DB_URL"));
        String user = System.getProperty("mysql.it.user",
                System.getenv("DB_USERNAME") != null ? System.getenv("DB_USERNAME") : "sales");
        String pass = System.getProperty("mysql.it.password",
                System.getenv("DB_PASSWORD") != null ? System.getenv("DB_PASSWORD") : "sales");

        Flyway.configure().dataSource(url, user, pass).load().migrate();

        poolNodeA = buildPool("mysql-job-node-a", url, user, pass);
        poolNodeB = buildPool("mysql-job-node-b", url, user, pass);

        jdbcNodeA = new JdbcTemplate(poolNodeA);
        txNodeA = new TransactionTemplate(new DataSourceTransactionManager(poolNodeA));
        txNodeB = new TransactionTemplate(new DataSourceTransactionManager(poolNodeB));

        storeNodeA = new JdbcBackgroundJobStore(jdbcNodeA);
        storeNodeB = new JdbcBackgroundJobStore(new JdbcTemplate(poolNodeB));

        String email = "mysql-job-admin-" + UUID.randomUUID() + "@example.test";
        jdbcNodeA.update("""
                INSERT INTO users (email, password_hash, full_name, role, status)
                VALUES (?, 'hash', 'MySQL Job Admin', 'ADMIN', 'ACTIVE')
                """, email);
        adminId = jdbcNodeA.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }

    @AfterEach
    void tearDown() {
        if (poolNodeA != null) poolNodeA.close();
        if (poolNodeB != null) poolNodeB.close();
    }

    @Test
    void competingSweepSkipsLockedRetryAndRollbackRestoresMarker() {
        Instant now = Instant.parse("2026-12-13T06:00:00Z");
        String id = queuedImport(now);
        txNodeA.executeWithoutResult(tx -> {
            var owner = storeNodeA.tryClaimForExecution(id, "worker", now, Duration.ofSeconds(30));
            assertThat(storeNodeA.releaseForRetry(id, owner.claimToken(), "retry", now)).isTrue();
        });
        txNodeA.executeWithoutResult(tx -> {
            assertThat(storeNodeA.claimDueRetries(now, 1)).extracting(BackgroundJob::jobId).containsExactly(id);
            txNodeB.executeWithoutResult(other -> assertThat(storeNodeB.claimDueRetries(now, 1)).isEmpty());
            tx.setRollbackOnly();
        });
        txNodeB.executeWithoutResult(tx ->
                assertThat(storeNodeB.claimDueRetries(now, 1)).extracting(BackgroundJob::jobId).containsExactly(id));
        txNodeA.executeWithoutResult(tx -> assertThat(storeNodeA.claimDueRetries(now, 1)).isEmpty());
    }

    private String queuedImport(Instant t0) {
        String jobId = UUID.randomUUID().toString();
        txNodeA.executeWithoutResult(st -> storeNodeA.insert(new BackgroundJob(
                jobId, BackgroundJobType.IMPORT_PRODUCTS, JobPriority.NORMAL, adminId,
                BackgroundJobStatus.QUEUED, "BATCH_PARTIAL_SUCCESS",
                "imports/admin-" + adminId + "/" + jobId + ".csv", null, null,
                100, 0, 0, 0, null, null, null,
                null, null, null, 0, 3, null,
                t0, null, null
        )));
        return jobId;
    }

    @Test
    void twoIndependentWorkerPoolsOnRealMySqlEnforceSingleLeasedOwnerAndStaleFencing() throws Exception {
        Instant t0 = Instant.parse("2026-12-13T06:00:00Z");
        String jobId = queuedImport(t0);
        CountDownLatch gate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<BackgroundJobStore.ClaimAttemptResult>> claims = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                final boolean useNodeA = (i % 2 == 0);
                final String workerName = (useNodeA ? "jvm-node-A-" : "jvm-node-B-") + i;
                claims.add(pool.submit(() -> {
                    assertThat(gate.await(5, TimeUnit.SECONDS)).isTrue();
                    TransactionTemplate tx = useNodeA ? txNodeA : txNodeB;
                    JdbcBackgroundJobStore store = useNodeA ? storeNodeA : storeNodeB;
                    return tx.execute(st -> store.tryClaimForExecution(jobId, workerName, t0, Duration.ofSeconds(30)));
                }));
            }
            gate.countDown();

            List<BackgroundJobStore.ClaimAttemptResult> winners = new ArrayList<>();
            int blockedByActiveLease = 0;
            for (Future<BackgroundJobStore.ClaimAttemptResult> f : claims) {
                BackgroundJobStore.ClaimAttemptResult r = f.get(10, TimeUnit.SECONDS);
                if (r.isClaimed()) {
                    winners.add(r);
                } else if (r.status() == BackgroundJobStore.ClaimStatus.ACTIVE_LEASE_HELD) {
                    blockedByActiveLease++;
                }
            }
            assertThat(winners).hasSize(1);
            assertThat(blockedByActiveLease).isEqualTo(3);

            String firstToken = winners.get(0).claimToken();

            // After lease expires at t0 + 35s, Node B reclaims; Node A's stale token is fenced on real MySQL!
            Instant tExpired = t0.plusSeconds(35);
            BackgroundJobStore.ClaimAttemptResult reclaimB = txNodeB.execute(st ->
                    storeNodeB.tryClaimForExecution(jobId, "jvm-node-B-recovery", tExpired, Duration.ofSeconds(30))
            );
            assertThat(reclaimB).isNotNull();
            assertThat(reclaimB.isClaimed()).isTrue();
            assertThat(reclaimB.job().attemptCount()).isEqualTo(2);

            Boolean staleProgressFromNodeA = txNodeA.execute(st ->
                    storeNodeA.updateProgress(jobId, firstToken, 100, 50, 50, 0, tExpired, tExpired.plusSeconds(30))
            );
            Boolean staleSuccessFromNodeA = txNodeA.execute(st ->
                    storeNodeA.markSucceeded(jobId, firstToken, 100, 100, 100, 0, "imports/stale.csv", tExpired)
            );
            assertThat(staleProgressFromNodeA).isFalse();
            assertThat(staleSuccessFromNodeA).isFalse();

            Boolean validSuccessFromNodeB = txNodeB.execute(st ->
                    storeNodeB.markSucceeded(jobId, reclaimB.claimToken(), 100, 100, 98, 2, "imports/valid.csv", tExpired.plusSeconds(2))
            );
            assertThat(validSuccessFromNodeB).isTrue();

            BackgroundJob finalRow = storeNodeA.findById(jobId).orElseThrow();
            assertThat(finalRow.status()).isEqualTo(BackgroundJobStatus.SUCCEEDED);
            assertThat(finalRow.workerId()).isEqualTo("jvm-node-B-recovery");
            assertThat(finalRow.resultObjectKey()).isEqualTo("imports/valid.csv");
            assertThat(finalRow.succeededItems()).isEqualTo(98);
        } finally {
            pool.shutdownNow();
        }
    }

    private static HikariDataSource buildPool(String name, String url, String user, String pass) {
        HikariConfig cfg = new HikariConfig();
        cfg.setPoolName(name);
        cfg.setJdbcUrl(url);
        cfg.setUsername(user);
        cfg.setPassword(pass);
        cfg.setMaximumPoolSize(4);
        return new HikariDataSource(cfg);
    }
}
