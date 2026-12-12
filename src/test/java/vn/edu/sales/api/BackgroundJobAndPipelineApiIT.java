package vn.edu.sales.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import vn.edu.sales.application.port.out.ObjectStoragePort;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.application.port.out.TokenProvider;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.application.service.BackgroundJobService;
import vn.edu.sales.domain.model.BackgroundJob;
import vn.edu.sales.domain.model.BackgroundJobStatus;
import vn.edu.sales.domain.model.BackgroundJobType;
import vn.edu.sales.domain.model.JobPriority;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductStatus;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;
import vn.edu.sales.application.port.out.BackgroundJobStore;

import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:bg-jobs-api-it;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.seed.enabled=false",
        "app.messaging.enabled=false",
        "app.jobs.max-active-jobs=4",
        "app.jobs.import-batch-size=2"
})
@AutoConfigureMockMvc
class BackgroundJobAndPipelineApiIT {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired ProductRepository products;
    @Autowired TokenProvider tokens;
    @Autowired ObjectStoragePort storage;
    @Autowired BackgroundJobStore jobStore;

    private User adminA;
    private User adminB;
    private User customer;
    private String adminAToken;
    private String adminBToken;
    private String customerToken;

    @BeforeEach
    void setUp() {
        for (String table : List.of(
                "import_job_committed_skus", "import_job_row_errors", "background_jobs",
                "activity_audit_logs", "notifications", "consumer_aggregate_versions", "processed_events", "outbox_events",
                "product_images", "user_avatars", "upload_sessions",
                "order_idempotency", "inventory_movements", "cart_items", "order_items", "orders", "products", "users"
        )) {
            jdbc.update("DELETE FROM " + table);
        }
        adminA = users.save(new User(null, "admin-a-job@example.test", "hash", "Admin A", Role.ADMIN, UserStatus.ACTIVE, null));
        adminB = users.save(new User(null, "admin-b-job@example.test", "hash", "Admin B", Role.ADMIN, UserStatus.ACTIVE, null));
        customer = users.save(new User(null, "cust-job@example.test", "hash", "Customer", Role.CUSTOMER, UserStatus.ACTIVE, null));

        adminAToken = "Bearer " + tokens.generate(adminA.email(), Role.ADMIN);
        adminBToken = "Bearer " + tokens.generate(adminB.email(), Role.ADMIN);
        customerToken = "Bearer " + tokens.generate(customer.email(), Role.CUSTOMER);

        products.save(new Product(
                null, "PRE-EXIST-01", "Sản phẩm sẵn có", "Desc",
                new BigDecimal("450000.00"), 12, ProductStatus.ACTIVE, null
        ));
    }

    @Test
    void enforcesRbacClaimCheckOwnershipOpeningBalanceMovementsRowErrorReportAndNotifications() throws Exception {
        // 1. Customer cannot access admin job APIs
        mvc.perform(get("/api/admin/jobs").header("Authorization", customerToken))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/admin/report-jobs")
                        .header("Authorization", customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reportType\":\"REVENUE\"}"))
                .andExpect(status().isForbidden());

        // 2. Admin A requests Valet Key CSV upload intent (Claim Check)
        String csv = "sku,name,description,price,stockQuantity,status\n"
                + "imp-lap-01,Laptop KTPM 14,Nhôm nguyên khối,18900000,8,ACTIVE\n"
                + "imp-zero-02,Phụ kiện đặt trước,Chưa nhập kho,290000,0,ACTIVE\n"
                + "pre-exist-01,Trùng DB,Desc,100000,5,ACTIVE\n"
                + "BAD SKU,Sai SKU,Desc,100000,5,ACTIVE\n";
        byte[] csvBytes = csv.getBytes(StandardCharsets.UTF_8);

        MvcResult intentRes = mvc.perform(post("/api/admin/import-jobs/upload-intents")
                        .header("Authorization", adminAToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileName\":\"batch.csv\",\"sizeBytes\":" + csvBytes.length + "}"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode intentJson = json.readTree(intentRes.getResponse().getContentAsString());
        String objectKey = intentJson.get("objectKey").asText();
        assertThat(objectKey).startsWith("imports/admin-" + adminA.id() + "/");

        // Upload CSV directly to staging bucket (Claim Check storage)
        storage.putObject("store-staging", objectKey, "text/csv", csvBytes);

        // 3. Admin B cannot hijack Admin A's Claim Check objectKey -> 403 Forbidden
        mvc.perform(post("/api/admin/import-jobs")
                        .header("Authorization", adminBToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"objectKey\":\"" + objectKey + "\"}"))
                .andExpect(status().isForbidden());

        // 4. Admin A submits Claim Check import job with SHA-256 checksum -> 202 Accepted
        String sha = BackgroundJobService.sha256Hex(csvBytes);
        MvcResult submitRes = mvc.perform(post("/api/admin/import-jobs")
                        .header("Authorization", adminAToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"objectKey\":\"" + objectKey + "\",\"checksum\":\"" + sha + "\"}"))
                .andExpect(status().isAccepted())
                .andReturn();
        JsonNode accepted = json.readTree(submitRes.getResponse().getContentAsString());
        String jobId = accepted.get("jobId").asText();
        assertThat(accepted.get("status").asText()).isEqualTo("QUEUED");

        // Wait for async worker completion
        JsonNode completedJob = awaitJobTerminal(jobId);
        assertThat(completedJob.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(completedJob.get("totalItems").asInt()).isEqualTo(4);
        assertThat(completedJob.get("succeededItems").asInt()).isEqualTo(2);
        assertThat(completedJob.get("failedItems").asInt()).isEqualTo(2);
        assertThat(completedJob.get("downloadUrl").asText()).isNotBlank();

        // 5. Verify OPENING_BALANCE inventory movement recorded for IMP-LAP-01 (stock 8)
        Integer movementCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM inventory_movements m JOIN products p ON p.id = m.product_id "
                        + "WHERE p.sku = 'IMP-LAP-01' AND m.movement_type = 'OPENING_BALANCE' AND m.stock_after = 8",
                Integer.class
        );
        assertThat(movementCount).isEqualTo(1);

        // 6. Verify row-level errors endpoint
        MvcResult errRes = mvc.perform(get("/api/admin/import-jobs/" + jobId + "/errors")
                        .header("Authorization", adminAToken))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode errPage = json.readTree(errRes.getResponse().getContentAsString());
        assertThat(errPage.get("totalElements").asInt()).isEqualTo(2);

        // 7. Verify Admin A received IMPORT_COMPLETED notification
        Integer notifCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM notifications WHERE recipient_user_id = ? AND category = 'IMPORT_COMPLETED'",
                Integer.class,
                adminA.id()
        );
        assertThat(notifCount).isEqualTo(1);
    }

    @Test
    void exportsAllFourReportTypesToObjectStorageAndEnforcesBackpressureAndCancellationPolicy() throws Exception {
        for (String reportType : List.of("REVENUE", "ORDERS", "INVENTORY", "TOP_PRODUCTS")) {
            MvcResult r = mvc.perform(post("/api/admin/report-jobs")
                            .header("Authorization", adminAToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"reportType\":\"" + reportType + "\"}"))
                    .andExpect(status().isAccepted())
                    .andReturn();
            String jobId = json.readTree(r.getResponse().getContentAsString()).get("jobId").asText();
            JsonNode detail = awaitJobTerminal(jobId);
            assertThat(detail.get("status").asText()).isEqualTo("SUCCEEDED");
            String resultKey = detail.get("resultObjectKey").asText();
            try (InputStream in = storage.openObjectStream("store-media", resultKey)) {
                String exportedCsv = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                assertThat(exportedCsv).contains(",");
            }
        }

        // Cannot cancel an already SUCCEEDED job -> 409 Conflict
        String finishedId = jobStore.findRecent(0, 1).get(0).jobId();
        mvc.perform(post("/api/admin/jobs/" + finishedId + "/cancel").header("Authorization", adminAToken))
                .andExpect(status().isConflict());

        // Seed 4 QUEUED jobs in DB (matching app.jobs.max-active-jobs=4) to test controlled backpressure
        for (int i = 0; i < 4; i++) {
            jobStore.insert(new BackgroundJob(
                    "queued-bp-" + i,
                    BackgroundJobType.EXPORT_SALES_REPORT,
                    JobPriority.LOW,
                    adminA.id(),
                    BackgroundJobStatus.QUEUED,
                    "REPORT_SNAPSHOT",
                    null, null, "REVENUE",
                    1, 0, 0, 0,
                    null, null, null, 0,
                    Instant.now().minusSeconds(5), null, null
            ));
        }

        // LOW report job is rejected with HTTP 429 + Retry-After header (never silently dropped!)
        mvc.perform(post("/api/admin/report-jobs")
                        .header("Authorization", adminAToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reportType\":\"REVENUE\",\"priority\":\"LOW\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"));

        // HIGH priority urgent alert job still gets admitted using emergency 25% headroom (ceil(4 * 1.25) = 5)
        MvcResult highRes = mvc.perform(post("/api/admin/priority-jobs")
                        .header("Authorization", adminAToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jobType\":\"SEND_NOTIFICATION\",\"priority\":\"HIGH\",\"parameter\":\"Khẩn cấp\"}"))
                .andExpect(status().isAccepted())
                .andReturn();
        String highId = json.readTree(highRes.getResponse().getContentAsString()).get("jobId").asText();
        assertThat(awaitJobTerminal(highId).get("status").asText()).isEqualTo("SUCCEEDED");

        // Queued job can be explicitly cancelled -> status transitions to CANCELLED
        MvcResult cancelRes = mvc.perform(post("/api/admin/jobs/queued-bp-0/cancel")
                        .header("Authorization", adminAToken))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(json.readTree(cancelRes.getResponse().getContentAsString()).get("status").asText())
                .isEqualTo("CANCELLED");

        // Telemetry reflects oldestQueuedJobAgeMs > 0 for remaining queued jobs
        MvcResult telRes = mvc.perform(get("/api/admin/jobs/queue-telemetry")
                        .header("Authorization", adminAToken))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode tel = json.readTree(telRes.getResponse().getContentAsString());
        assertThat(tel.get("activeJobsInDb").asLong()).isGreaterThanOrEqualTo(3L);
        assertThat(tel.get("oldestQueuedJobAgeMs").asLong()).isGreaterThan(0L);
    }

    private JsonNode awaitJobTerminal(String jobId) throws Exception {
        long deadline = System.currentTimeMillis() + 5_000L;
        while (System.currentTimeMillis() < deadline) {
            MvcResult res = mvc.perform(get("/api/admin/jobs/" + jobId)
                            .header("Authorization", adminAToken))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode node = json.readTree(res.getResponse().getContentAsString());
            String st = node.get("status").asText();
            if ("SUCCEEDED".equals(st) || "FAILED".equals(st) || "CANCELLED".equals(st)) {
                return node;
            }
            Thread.sleep(40L);
        }
        throw new AssertionError("Job did not reach terminal state in time: " + jobId);
    }
}
