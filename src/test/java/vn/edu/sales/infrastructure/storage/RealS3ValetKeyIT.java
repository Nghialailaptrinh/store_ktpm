package vn.edu.sales.infrastructure.storage;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import vn.edu.sales.application.port.out.ObjectStoragePort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real S3-compatible Object Storage integration test against live MinIO / Silo container (`-Ds3.it.enabled=true`).
 * Verifies real AWS SigV4 presigned PUT/GET, expired URL 403, tampered signature 403, tampered object key 403,
 * anonymous private-bucket read denial 403, server-side COPY, Range read, and DELETE.
 */
@EnabledIfSystemProperty(named = "s3.it.enabled", matches = "true")
class RealS3ValetKeyIT {

    private static final byte[] SAMPLE_PNG = new byte[]{
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08
    };

    private MinioObjectStorageAdapter adapter;
    private HttpClient rawClient;
    private String endpoint;

    @BeforeEach
    void setUp() {
        endpoint = System.getProperty("s3.it.endpoint", "http://127.0.0.1:19098");
        String accessKey = System.getProperty("s3.it.accessKey", "storeadmin");
        String secretKey = System.getProperty("s3.it.secretKey",
                System.getenv("S3_IT_SECRET_KEY") != null ? System.getenv("S3_IT_SECRET_KEY") : "storesecret123");
        adapter = new MinioObjectStorageAdapter(
                endpoint,
                endpoint,
                accessKey,
                secretKey,
                "us-east-1",
                Duration.ofSeconds(3),
                Duration.ofSeconds(5)
        );
        rawClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    }

    @Test
    void verifiesValidPresignedPutExpiredUrlTamperedSignatureTamperedKeyPrivateBucketAndServerCopy() throws Exception {
        assertThat(adapter.isHealthy()).isTrue();

        String stagingBucket = "it-staging";
        String mediaBucket = "it-media";
        String key = "products/101/pending/" + UUID.randomUUID() + ".png";

        ObjectStoragePort.PresignedUpload presigned = adapter.presignUpload(
                stagingBucket, key, "image/png", Duration.ofSeconds(120)
        );

        // 1. Tampered signature -> 403 Forbidden from real S3 server
        String tamperedSigUrl = presigned.uploadUrl().substring(0, presigned.uploadUrl().length() - 2)
                + (presigned.uploadUrl().endsWith("aa") ? "bb" : "aa");
        HttpResponse<String> badSigResp = rawClient.send(
                HttpRequest.newBuilder(URI.create(tamperedSigUrl))
                        .header("Content-Type", "image/png")
                        .PUT(HttpRequest.BodyPublishers.ofByteArray(SAMPLE_PNG))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(badSigResp.statusCode()).isEqualTo(403);

        // 2. Tampered object key -> 403 Forbidden from real S3 server
        String tamperedKeyUrl = presigned.uploadUrl().replace(".png?", "-hijacked.png?");
        HttpResponse<String> badKeyResp = rawClient.send(
                HttpRequest.newBuilder(URI.create(tamperedKeyUrl))
                        .header("Content-Type", "image/png")
                        .PUT(HttpRequest.BodyPublishers.ofByteArray(SAMPLE_PNG))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(badKeyResp.statusCode()).isEqualTo(403);

        // 3. Tampered Content-Type header (signed with image/png, client sends application/x-msdownload) -> 403
        HttpResponse<String> badMimeHeaderResp = rawClient.send(
                HttpRequest.newBuilder(URI.create(presigned.uploadUrl()))
                        .header("Content-Type", "application/x-msdownload")
                        .PUT(HttpRequest.BodyPublishers.ofByteArray(SAMPLE_PNG))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(badMimeHeaderResp.statusCode()).isEqualTo(403);

        // 4. Valid direct Valet Key PUT -> 200 OK
        HttpResponse<String> okPut = rawClient.send(
                HttpRequest.newBuilder(URI.create(presigned.uploadUrl()))
                        .header("Content-Type", "image/png")
                        .PUT(HttpRequest.BodyPublishers.ofByteArray(SAMPLE_PNG))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(okPut.statusCode()).isEqualTo(200);

        // 5. Unverified file in staging bucket is NOT publicly accessible without a signed GET URL -> 403
        HttpResponse<String> anonGet = rawClient.send(
                HttpRequest.newBuilder(URI.create(endpoint + "/" + stagingBucket + "/" + key)).GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(anonGet.statusCode()).isEqualTo(403);

        // 6. Internal HEAD + Range prefix read + Server-side COPY to verified bucket + DELETE staging
        var meta = adapter.headObject(stagingBucket, key);
        assertThat(meta).isPresent();
        assertThat(meta.orElseThrow().sizeBytes()).isEqualTo(SAMPLE_PNG.length);

        byte[] prefix = adapter.readObjectPrefix(stagingBucket, key, 8);
        assertThat(prefix).hasSize(8);
        assertThat(prefix[0]).isEqualTo((byte) 0x89);

        String verifiedKey = "products/101/verified-" + UUID.randomUUID() + ".png";
        adapter.copyObject(stagingBucket, key, mediaBucket, verifiedKey);
        adapter.deleteObjectIfExists(stagingBucket, key);
        assertThat(adapter.headObject(stagingBucket, key)).isEmpty();

        // 7. Signed GET download URL reads exact verified bytes
        String signedGetUrl = adapter.presignDownload(mediaBucket, verifiedKey, Duration.ofSeconds(60));
        HttpResponse<byte[]> okGet = rawClient.send(
                HttpRequest.newBuilder(URI.create(signedGetUrl)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray()
        );
        assertThat(okGet.statusCode()).isEqualTo(200);
        assertThat(okGet.body()).isEqualTo(SAMPLE_PNG);

        // 8. Expired Valet Key PUT URL (1-second TTL, waited >1.5s) -> 403 Forbidden
        String expKey = "products/101/pending/exp-" + UUID.randomUUID() + ".png";
        ObjectStoragePort.PresignedUpload shortLived = adapter.presignUpload(
                stagingBucket, expKey, "image/png", Duration.ofSeconds(1)
        );
        Thread.sleep(2100L);
        HttpResponse<String> expiredResp = rawClient.send(
                HttpRequest.newBuilder(URI.create(shortLived.uploadUrl()))
                        .header("Content-Type", "image/png")
                        .PUT(HttpRequest.BodyPublishers.ofByteArray(SAMPLE_PNG))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(expiredResp.statusCode()).isEqualTo(403);

        adapter.deleteObjectIfExists(mediaBucket, verifiedKey);
    }
}
