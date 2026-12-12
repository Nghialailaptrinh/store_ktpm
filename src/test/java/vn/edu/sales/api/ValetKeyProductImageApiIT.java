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
import vn.edu.sales.application.port.out.ObjectStoragePort;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.application.port.out.TokenProvider;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.application.service.ImageSignatureValidator;
import vn.edu.sales.application.service.ProductImageService;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductStatus;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:valet-key-it;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.seed.enabled=false",
        "app.storage.mode=memory",
        "app.storage.max-image-bytes=10240"
})
@AutoConfigureMockMvc
class ValetKeyProductImageApiIT {

    private static final byte[] VALID_PNG = new byte[]{
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01
    };

    private static final byte[] VALID_JPEG = new byte[]{
            (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0,
            0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01
    };

    private static final byte[] VALID_WEBP = new byte[]{
            'R', 'I', 'F', 'F', 0x24, 0x00, 0x00, 0x00,
            'W', 'E', 'B', 'P', 'V', 'P', '8', ' '
    };

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired ProductRepository products;
    @Autowired TokenProvider tokens;
    @Autowired ObjectStoragePort storage;
    @Autowired ProductImageService productImageService;

    private String adminAToken;
    private String adminBToken;
    private String customerAToken;
    private String customerBToken;
    private Product laptop;

    @BeforeEach
    void setUp() {
        for (String table : List.of(
                "product_images", "user_avatars", "upload_sessions",
                "order_idempotency", "inventory_movements", "cart_items", "order_items", "orders", "products", "users"
        )) {
            jdbc.update("DELETE FROM " + table);
        }
        productImageService.clearPrimaryImageCache();

        String adminA = "admin-a-" + UUID.randomUUID() + "@example.test";
        String adminB = "admin-b-" + UUID.randomUUID() + "@example.test";
        String custA = "cust-a-" + UUID.randomUUID() + "@example.test";
        String custB = "cust-b-" + UUID.randomUUID() + "@example.test";

        users.save(new User(null, adminA, "hash", "Admin A", Role.ADMIN, UserStatus.ACTIVE, null));
        users.save(new User(null, adminB, "hash", "Admin B", Role.ADMIN, UserStatus.ACTIVE, null));
        users.save(new User(null, custA, "hash", "Customer A", Role.CUSTOMER, UserStatus.ACTIVE, null));
        users.save(new User(null, custB, "hash", "Customer B", Role.CUSTOMER, UserStatus.ACTIVE, null));

        adminAToken = "Bearer " + tokens.generate(adminA, Role.ADMIN);
        adminBToken = "Bearer " + tokens.generate(adminB, Role.ADMIN);
        customerAToken = "Bearer " + tokens.generate(custA, Role.CUSTOMER);
        customerBToken = "Bearer " + tokens.generate(custB, Role.CUSTOMER);

        laptop = products.save(new Product(
                null, "VK-LAPTOP-01", "ThinkPad X1", "Ultrabook",
                new BigDecimal("35000000.00"), 12, ProductStatus.ACTIVE, null
        ));
    }

    @Test
    void binarySignatureValidatorDetectsPngJpegWebpAndRejectsSpoofedFiles() {
        ImageSignatureValidator.verifyHeaderMatchesDeclaredMime(VALID_PNG, "image/png");
        ImageSignatureValidator.verifyHeaderMatchesDeclaredMime(VALID_JPEG, "image/jpeg");
        ImageSignatureValidator.verifyHeaderMatchesDeclaredMime(VALID_WEBP, "image/webp");

        byte[] htmlPayload = "<script>alert(1)</script>".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> ImageSignatureValidator.verifyHeaderMatchesDeclaredMime(htmlPayload, "image/png"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ImageSignatureValidator.verifyHeaderMatchesDeclaredMime(VALID_JPEG, "image/png"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void fullMultiImageLifecyclePrimaryPromotionReorderDeleteAndCacheRefresh() throws Exception {
        // 1. Upload first image -> automatically becomes primary
        String img1Id = uploadAndVerifyProductImage(laptop.id(), "front.png", "image/png", VALID_PNG);
        String img2Id = uploadAndVerifyProductImage(laptop.id(), "side.jpg", "image/jpeg", VALID_JPEG);

        var detailRes = mvc.perform(get("/api/products/" + laptop.id()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode detailJson = json.readTree(detailRes.getResponse().getContentAsString());
        assertThat(detailJson.get("primaryImageUrl").asText()).contains(img1Id);

        // 2. Promote img2 to primary & update displayOrder via PATCH
        mvc.perform(patch("/api/admin/products/" + laptop.id() + "/images/" + img2Id)
                        .header("Authorization", adminAToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"primary\":true,\"displayOrder\":0}"))
                .andExpect(status().isOk());

        var afterPromote = json.readTree(
                mvc.perform(get("/api/products/" + laptop.id())).andExpect(status().isOk()).andReturn()
                        .getResponse().getContentAsString()
        );
        assertThat(afterPromote.get("primaryImageUrl").asText()).contains(img2Id);

        // 3. Delete active primary image (img2) -> img1 is automatically promoted back to primary and S3 object deleted!
        String deletedKey = jdbc.queryForObject("SELECT object_key FROM product_images WHERE image_id=?", String.class, img2Id);
        assertThat(storage.headObject("store-media", deletedKey)).isPresent();
        mvc.perform(delete("/api/admin/products/" + laptop.id() + "/images/" + img2Id)
                        .header("Authorization", adminAToken))
                .andExpect(status().isNoContent());

        assertThat(storage.headObject("store-media", deletedKey)).isEmpty();

        var publicGallery = json.readTree(
                mvc.perform(get("/api/products/" + laptop.id() + "/images"))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString()
        );
        assertThat(publicGallery.size()).isEqualTo(1);
        assertThat(publicGallery.get(0).get("imageId").asText()).isEqualTo(img1Id);
        assertThat(publicGallery.get(0).get("primary").asBoolean()).isTrue();
    }

    @Test
    void enforcesRbacSessionOwnershipMissingUploadBadSignatureSizeCapAndOrphanCleanup() throws Exception {
        // 1. Customer cannot request product upload intent -> 403
        mvc.perform(post("/api/admin/products/" + laptop.id() + "/images/upload-intents")
                        .header("Authorization", customerAToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileName\":\"hack.png\",\"contentType\":\"image/png\",\"sizeBytes\":120}"))
                .andExpect(status().isForbidden());

        // 2. Oversized declared upload (> 10240 bytes) -> 400
        mvc.perform(post("/api/admin/products/" + laptop.id() + "/images/upload-intents")
                        .header("Authorization", adminAToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileName\":\"huge.png\",\"contentType\":\"image/png\",\"sizeBytes\":99999}"))
                .andExpect(status().isBadRequest());

        // 3. Complete before file uploaded -> 409 BUSINESS_CONFLICT
        JsonNode pendingIntent = createIntent(adminAToken, laptop.id(), "not-uploaded.png", "image/png", 128);
        String pendingId = pendingIntent.get("imageId").asText();
        mvc.perform(post("/api/admin/products/" + laptop.id() + "/images/" + pendingId + "/complete")
                        .header("Authorization", adminAToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict());

        // 4. Another Admin cannot complete Admin A's upload session -> 403 FORBIDDEN (ownership check)
        storage.putObject("store-staging", pendingIntent.get("objectKey").asText(), "image/png", VALID_PNG);
        mvc.perform(post("/api/admin/products/" + laptop.id() + "/images/" + pendingId + "/complete")
                        .header("Authorization", adminBToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden());

        // 5. Spoofed non-image bytes with image/png Content-Type -> 400 + staging object deleted + session FAILED
        JsonNode spoofIntent = createIntent(adminAToken, laptop.id(), "spoof.png", "image/png", 64);
        String spoofKey = spoofIntent.get("objectKey").asText();
        storage.putObject("store-staging", spoofKey, "image/png", "MZ-FAKE-EXE-BINARY".getBytes(StandardCharsets.UTF_8));
        mvc.perform(post("/api/admin/products/" + laptop.id() + "/images/" + spoofIntent.get("imageId").asText() + "/complete")
                        .header("Authorization", adminAToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest());
        assertThat(storage.headObject("store-staging", spoofKey)).isEmpty();

        // 6. Undeclared oversized upload (declares 100 bytes, uploads 15000 bytes > 10240 max) -> 400 + staging deleted
        JsonNode sneakIntent = createIntent(adminAToken, laptop.id(), "sneak.png", "image/png", 100);
        String sneakKey = sneakIntent.get("objectKey").asText();
        byte[] oversizedPng = new byte[15_000];
        System.arraycopy(VALID_PNG, 0, oversizedPng, 0, VALID_PNG.length);
        storage.putObject("store-staging", sneakKey, "image/png", oversizedPng);
        mvc.perform(post("/api/admin/products/" + laptop.id() + "/images/" + sneakIntent.get("imageId").asText() + "/complete")
                        .header("Authorization", adminAToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest());
        assertThat(storage.headObject("store-staging", sneakKey)).isEmpty();

        // 7. Orphaned expired session cleanup deletes staging object and marks EXPIRED
        JsonNode orphanIntent = createIntent(adminAToken, laptop.id(), "orphan.png", "image/png", 64);
        String orphanId = orphanIntent.get("imageId").asText();
        String orphanKey = orphanIntent.get("objectKey").asText();
        storage.putObject("store-staging", orphanKey, "image/png", VALID_PNG);
        jdbc.update(
                "UPDATE upload_sessions SET expires_at = ? WHERE id = ?",
                Timestamp.from(Instant.now().minusSeconds(120)),
                orphanId
        );

        int swept = productImageService.cleanupExpiredUploads(20);
        assertThat(swept).isGreaterThanOrEqualTo(1);
        assertThat(storage.headObject("store-staging", orphanKey)).isEmpty();
        String statusAfterSweep = jdbc.queryForObject(
                "SELECT status FROM upload_sessions WHERE id = ?", String.class, orphanId
        );
        assertThat(statusAfterSweep).isEqualTo("EXPIRED");
    }

    @Test
    void customerManagesOwnAvatarAndCannotHijackAnotherCustomersAvatarSession() throws Exception {
        var intentRes = mvc.perform(post("/api/users/me/avatar/upload-intents")
                        .header("Authorization", customerAToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileName\":\"me.png\",\"contentType\":\"image/png\",\"sizeBytes\":64}"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode intent = json.readTree(intentRes.getResponse().getContentAsString());
        String uploadId = intent.get("imageId").asText();
        String stagingKey = intent.get("objectKey").asText();
        storage.putObject("store-staging", stagingKey, "image/png", VALID_PNG);

        // Customer B attempts IDOR completion on Customer A's avatar session -> 403 FORBIDDEN
        mvc.perform(post("/api/users/me/avatar/" + uploadId + "/complete")
                        .header("Authorization", customerBToken))
                .andExpect(status().isForbidden());

        // Customer A completes own avatar -> 200 OK
        var completeRes = mvc.perform(post("/api/users/me/avatar/" + uploadId + "/complete")
                        .header("Authorization", customerAToken))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode avatar = json.readTree(completeRes.getResponse().getContentAsString());
        assertThat(avatar.get("url").asText()).contains("avatars/");
        assertThat(storage.headObject("store-staging", stagingKey)).isEmpty();

        // Re-upload replaces previous avatar and removes old object from store-media
        String firstAvatarKey = avatar.get("objectKey").asText();
        var secondIntent = json.readTree(
                mvc.perform(post("/api/users/me/avatar/upload-intents")
                                .header("Authorization", customerAToken)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"fileName\":\"me2.jpg\",\"contentType\":\"image/jpeg\",\"sizeBytes\":64}"))
                        .andExpect(status().isCreated())
                        .andReturn().getResponse().getContentAsString()
        );
        storage.putObject("store-staging", secondIntent.get("objectKey").asText(), "image/jpeg", VALID_JPEG);
        mvc.perform(post("/api/users/me/avatar/" + secondIntent.get("imageId").asText() + "/complete")
                        .header("Authorization", customerAToken))
                .andExpect(status().isOk());
        assertThat(storage.headObject("store-media", firstAvatarKey)).isEmpty();

        // Delete avatar -> 204
        mvc.perform(delete("/api/users/me/avatar").header("Authorization", customerAToken))
                .andExpect(status().isNoContent());
    }

    private String uploadAndVerifyProductImage(Long productId, String name, String mime, byte[] bytes) throws Exception {
        JsonNode intent = createIntent(adminAToken, productId, name, mime, bytes.length);
        String imageId = intent.get("imageId").asText();
        String objectKey = intent.get("objectKey").asText();
        storage.putObject("store-staging", objectKey, mime, bytes);

        mvc.perform(post("/api/admin/products/" + productId + "/images/" + imageId + "/complete")
                        .header("Authorization", adminAToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk());
        return imageId;
    }

    private JsonNode createIntent(String token, Long productId, String fileName, String mime, int size) throws Exception {
        var res = mvc.perform(post("/api/admin/products/" + productId + "/images/upload-intents")
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(String.format(
                                "{\"fileName\":\"%s\",\"contentType\":\"%s\",\"sizeBytes\":%d}",
                                fileName, mime, size
                        )))
                .andExpect(status().isCreated())
                .andReturn();
        return json.readTree(res.getResponse().getContentAsString());
    }
}
