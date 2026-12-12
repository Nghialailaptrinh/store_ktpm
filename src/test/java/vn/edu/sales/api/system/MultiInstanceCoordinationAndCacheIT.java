package vn.edu.sales.api.system;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import vn.edu.sales.application.port.out.ProductImageStore;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.application.service.ProductImageService;
import vn.edu.sales.domain.model.OutboxEventRecord;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.UploadSession;
import vn.edu.sales.domain.model.UploadSessionStatus;
import vn.edu.sales.domain.model.UploadTargetType;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;
import vn.edu.sales.infrastructure.persistence.messaging.JdbcOutboxEventStore;
import vn.edu.sales.infrastructure.security.RequestCorrelationFilter;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Multi-instance coordination & statelessness regression tests for Phase 3.11 (Section XIV.2–4):
 *   1. `X-Served-By` header emitted on business routes when `app.instance.id` is configured, never on `/api/health`.
 *   2. Multiple Outbox publishers (`api-1`, `api-2`, `api-3`) claiming concurrently from `outbox_events`
 *      obtain strictly disjoint event sets (zero duplicate claims).
 *   3. Multiple scheduled cleanup sweeps (`ProductImageService.cleanupExpiredUploads`) across instances
 *      claim each expired `PENDING` upload session at most once and never overwrite a `VERIFIED` session.
 */
@SpringBootTest(properties = {
        "app.instance.id=api-scale-test-1"
})
@AutoConfigureMockMvc
class MultiInstanceCoordinationAndCacheIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcOutboxEventStore outboxStore;

    @Autowired
    private ProductImageStore imageStore;

    @Autowired
    private ProductImageService productImageService;

    @Autowired
    private UserRepository users;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void emitsServedByInstanceHeaderOnBusinessEndpointsButOmitsFromPublicHealth() throws Exception {
        mockMvc.perform(get("/api/products?page=0&size=5"))
                .andExpect(status().isOk())
                .andExpect(header().string(RequestCorrelationFilter.SERVED_BY_HEADER, "api-scale-test-1"));

        mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist(RequestCorrelationFilter.SERVED_BY_HEADER));
    }

    @Test
    void concurrentOutboxPublishersAcrossThreeInstancesClaimDisjointEventsWithoutOverlap() throws Exception {
        jdbc.update("DELETE FROM outbox_events");
        int totalEvents = 30;
        for (int i = 0; i < totalEvents; i++) {
            outboxStore.enqueue(
                    "ProductUpdated",
                    "product.updated",
                    "PRODUCT",
                    String.valueOf(1000 + i),
                    1L,
                    Map.of("productId", 1000 + i)
            );
        }

        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            List<Callable<List<String>>> tasks = List.of(
                    () -> claimAllAvailable("api-1"),
                    () -> claimAllAvailable("api-2"),
                    () -> claimAllAvailable("api-3")
            );
            List<Future<List<String>>> futures = pool.invokeAll(tasks);

            List<String> allClaimed = new ArrayList<>();
            for (Future<List<String>> f : futures) {
                allClaimed.addAll(f.get());
            }
            Set<String> uniqueClaimed = new HashSet<>(allClaimed);
            assertThat(allClaimed).hasSize(totalEvents);
            assertThat(uniqueClaimed).hasSize(totalEvents);
        } finally {
            pool.shutdownNow();
            jdbc.update("DELETE FROM outbox_events");
        }
    }

    @Test
    void concurrentExpiredUploadCleanupsClaimEachExpiredSessionExactlyOnceAndPreserveVerifiedSessions() throws Exception {
        jdbc.update("DELETE FROM upload_sessions WHERE status = 'PENDING'");
        User admin = users.findByEmail("scale-cleanup-admin@example.test")
                .orElseGet(() -> users.save(new User(
                        null, "scale-cleanup-admin@example.test", "hash", "Scale Admin",
                        Role.ADMIN, UserStatus.ACTIVE, null
                )));

        Instant pastExpiry = Instant.now().minusSeconds(120);
        List<String> expiredIds = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            String sid = UUID.randomUUID().toString();
            expiredIds.add(sid);
            imageStore.createUploadSession(new UploadSession(
                    sid, admin.id(), UploadTargetType.USER_AVATAR, admin.id(),
                    "staging/avatars/" + sid + ".png", null, "avatar.png", "image/png",
                    1024L, null, UploadSessionStatus.PENDING, null,
                    pastExpiry, pastExpiry.minusSeconds(300), null
            ));
        }

        String verifiedId = UUID.randomUUID().toString();
        imageStore.createUploadSession(new UploadSession(
                verifiedId, admin.id(), UploadTargetType.USER_AVATAR, admin.id(),
                "staging/avatars/" + verifiedId + ".png", "avatars/" + verifiedId + ".png",
                "verified.png", "image/png", 1024L, 1024L, UploadSessionStatus.VERIFIED, null,
                pastExpiry, pastExpiry.minusSeconds(300), pastExpiry.minusSeconds(200)
        ));

        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<Integer>> sweeps = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                sweeps.add(() -> productImageService.cleanupExpiredUploads(20));
            }
            int totalCleaned = 0;
            for (Future<Integer> f : pool.invokeAll(sweeps)) {
                totalCleaned += f.get();
            }

            // Across 4 concurrent instance sweeps, the 6 expired PENDING sessions are claimed & cleaned ONCE total
            assertThat(totalCleaned).isEqualTo(6);
            for (String sid : expiredIds) {
                assertThat(imageStore.findUploadSession(sid)).isPresent()
                        .get().extracting(UploadSession::status).isEqualTo(UploadSessionStatus.EXPIRED);
            }
            // The VERIFIED session MUST remain VERIFIED even though its expires_at is in the past
            assertThat(imageStore.findUploadSession(verifiedId)).isPresent()
                    .get().extracting(UploadSession::status).isEqualTo(UploadSessionStatus.VERIFIED);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void expiredOwnerCannotOverwriteReclaimedEvent() {
        jdbc.update("DELETE FROM outbox_events");
        String id = outboxStore.enqueue("ProductUpdated", "product.updated", "PRODUCT", "1", 1, Map.of());
        var first = outboxStore.claimBatchForPublishing("same-instance", 1, Duration.ofSeconds(30)).getFirst();
        jdbc.update("UPDATE outbox_events SET claim_expires_at=? WHERE event_id=?",
                java.sql.Timestamp.from(Instant.now().minusSeconds(30)), id);
        var second = outboxStore.claimBatchForPublishing("same-instance", 1, Duration.ofSeconds(30)).getFirst();
        assertThat(outboxStore.markPublished(first, Instant.now())).isFalse();
        assertThat(outboxStore.markPublished(second, Instant.now())).isTrue();
        outboxStore.markPublishFailure(first, Instant.now(), "late failure", true);
        assertThat(jdbc.queryForObject("SELECT status FROM outbox_events WHERE event_id=?", String.class, id))
                .isEqualTo("PUBLISHED");
    }

    private List<String> claimAllAvailable(String publisherId) {
        List<String> ids = new ArrayList<>();
        while (true) {
            List<OutboxEventRecord> batch = outboxStore.claimBatchForPublishing(publisherId, 4, Duration.ofSeconds(30));
            if (batch.isEmpty()) {
                break;
            }
            for (OutboxEventRecord r : batch) {
                ids.add(r.eventId());
            }
        }
        return ids;
    }
}
