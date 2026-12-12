package vn.edu.sales.infrastructure.storage;

import vn.edu.sales.application.port.out.ObjectStoragePort;
import vn.edu.sales.domain.exception.StorageUnavailableException;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * S3-compatible Object Storage adapter for MinIO / Silo (Phase 3.1 Valet Key & Phase 3.4 Claim Check).
 * - Internal storage API calls (`HEAD`, `GET` range, server-side `COPY`, `DELETE`, `PUT`) go over `internalEndpoint`.
 * - Browser Valet Key presigned `PUT`/`GET` URLs are signed directly against `publicEndpoint`.
 */
public class MinioObjectStorageAdapter implements ObjectStoragePort {
    private final URI internalEndpoint;
    private final URI publicEndpoint;
    private final S3SigV4Signer signer;
    private final HttpClient httpClient;
    private final Duration requestTimeout;
    private final Clock clock;
    private final Set<String> initializedBuckets = ConcurrentHashMap.newKeySet();

    public MinioObjectStorageAdapter(
            String internalEndpointUrl,
            String publicEndpointUrl,
            String accessKey,
            String secretKey,
            String region,
            Duration connectTimeout,
            Duration requestTimeout
    ) {
        this(
                internalEndpointUrl,
                publicEndpointUrl,
                accessKey,
                secretKey,
                region,
                connectTimeout,
                requestTimeout,
                Clock.systemUTC()
        );
    }

    public MinioObjectStorageAdapter(
            String internalEndpointUrl,
            String publicEndpointUrl,
            String accessKey,
            String secretKey,
            String region,
            Duration connectTimeout,
            Duration requestTimeout,
            Clock clock
    ) {
        this.internalEndpoint = URI.create(internalEndpointUrl.replaceAll("/+$", ""));
        String pub = (publicEndpointUrl == null || publicEndpointUrl.isBlank())
                ? internalEndpointUrl
                : publicEndpointUrl;
        this.publicEndpoint = URI.create(pub.replaceAll("/+$", ""));
        this.signer = new S3SigV4Signer(accessKey, secretKey, region);
        this.requestTimeout = requestTimeout;
        this.clock = clock;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    @Override
    public PresignedUpload presignUpload(String bucket, String objectKey, String contentType, Duration ttl) {
        ensureBucketExists(bucket);
        int seconds = Math.max(1, (int) ttl.toSeconds());
        String url = signer.presignUrl(
                publicEndpoint,
                "PUT",
                bucket,
                objectKey,
                contentType,
                seconds,
                Instant.now(clock)
        );
        return new PresignedUpload(url, seconds, Map.of("Content-Type", contentType));
    }

    @Override
    public String presignDownload(String bucket, String objectKey, Duration ttl) {
        int seconds = Math.max(1, (int) ttl.toSeconds());
        return signer.presignUrl(
                publicEndpoint,
                "GET",
                bucket,
                objectKey,
                null,
                seconds,
                Instant.now(clock)
        );
    }

    @Override
    public Optional<StoredObjectMeta> headObject(String bucket, String objectKey) {
        ensureBucketExists(bucket);
        S3SigV4Signer.SignedHttpRequest signed = signer.signInternalRequest(
                internalEndpoint, "HEAD", bucket, objectKey, Map.of(), null, Instant.now(clock)
        );
        HttpResponse<Void> resp = send(
                buildRequest(signed, "HEAD", HttpRequest.BodyPublishers.noBody()),
                HttpResponse.BodyHandlers.discarding()
        );
        if (resp.statusCode() == 404) {
            return Optional.empty();
        }
        ensure2xx(resp.statusCode(), "HEAD", bucket, objectKey);
        long size = resp.headers().firstValueAsLong("content-length").orElse(0L);
        String ct = resp.headers().firstValue("content-type").orElse("application/octet-stream");
        String etag = resp.headers().firstValue("etag").orElse(null);
        return Optional.of(new StoredObjectMeta(size, ct, etag));
    }

    @Override
    public byte[] readObjectPrefix(String bucket, String objectKey, int maxBytes) {
        ensureBucketExists(bucket);
        int endByte = Math.max(0, maxBytes - 1);
        S3SigV4Signer.SignedHttpRequest signed = signer.signInternalRequest(
                internalEndpoint,
                "GET",
                bucket,
                objectKey,
                Map.of("Range", "bytes=0-" + endByte),
                null,
                Instant.now(clock)
        );
        HttpResponse<byte[]> resp = send(
                buildRequest(signed, "GET", HttpRequest.BodyPublishers.noBody()),
                HttpResponse.BodyHandlers.ofByteArray()
        );
        if (resp.statusCode() == 404) {
            throw new StorageUnavailableException("Không tìm thấy tệp trong kho lưu trữ: " + objectKey);
        }
        ensure2xx(resp.statusCode(), "GET(Range)", bucket, objectKey);
        return resp.body();
    }

    @Override
    public void putObject(String bucket, String objectKey, String contentType, byte[] data) {
        ensureBucketExists(bucket);
        byte[] body = data == null ? new byte[0] : data;
        S3SigV4Signer.SignedHttpRequest signed = signer.signInternalRequest(
                internalEndpoint,
                "PUT",
                bucket,
                objectKey,
                Map.of("Content-Type", contentType),
                body,
                Instant.now(clock)
        );
        HttpResponse<String> resp = send(
                buildRequest(signed, "PUT", HttpRequest.BodyPublishers.ofByteArray(body)),
                HttpResponse.BodyHandlers.ofString()
        );
        ensure2xx(resp.statusCode(), "PUT", bucket, objectKey);
    }

    @Override
    public InputStream openObjectStream(String bucket, String objectKey) {
        ensureBucketExists(bucket);
        S3SigV4Signer.SignedHttpRequest signed = signer.signInternalRequest(
                internalEndpoint, "GET", bucket, objectKey, Map.of(), null, Instant.now(clock)
        );
        HttpResponse<InputStream> resp = send(
                buildRequest(signed, "GET", HttpRequest.BodyPublishers.noBody()),
                HttpResponse.BodyHandlers.ofInputStream()
        );
        if (resp.statusCode() == 404) {
            closeQuietly(resp.body());
            throw new StorageUnavailableException("Không tìm thấy tệp trên Object Storage: " + objectKey);
        }
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            closeQuietly(resp.body());
            throw new StorageUnavailableException("Đọc tệp từ Object Storage thất bại (HTTP " + resp.statusCode() + ")");
        }
        return resp.body();
    }

    @Override
    public void copyObject(String sourceBucket, String sourceKey, String targetBucket, String targetKey) {
        ensureBucketExists(sourceBucket);
        ensureBucketExists(targetBucket);
        String copySource = "/" + S3SigV4Signer.rfc3986Encode(sourceBucket)
                + "/" + S3SigV4Signer.encodeS3KeyPath(sourceKey.replaceAll("^/+", ""));
        S3SigV4Signer.SignedHttpRequest signed = signer.signInternalRequest(
                internalEndpoint,
                "PUT",
                targetBucket,
                targetKey,
                Map.of("x-amz-copy-source", copySource),
                new byte[0],
                Instant.now(clock)
        );
        HttpResponse<String> resp = send(
                buildRequest(signed, "PUT", HttpRequest.BodyPublishers.noBody()),
                HttpResponse.BodyHandlers.ofString()
        );
        ensure2xx(resp.statusCode(), "COPY", targetBucket, targetKey);
    }

    @Override
    public void deleteObjectIfExists(String bucket, String objectKey) {
        ensureBucketExists(bucket);
        S3SigV4Signer.SignedHttpRequest signed = signer.signInternalRequest(
                internalEndpoint, "DELETE", bucket, objectKey, Map.of(), null, Instant.now(clock)
        );
        HttpResponse<Void> resp = send(
                buildRequest(signed, "DELETE", HttpRequest.BodyPublishers.noBody()),
                HttpResponse.BodyHandlers.discarding()
        );
        if (resp.statusCode() == 404 || resp.statusCode() == 204 || resp.statusCode() == 200) {
            return;
        }
        ensure2xx(resp.statusCode(), "DELETE", bucket, objectKey);
    }

    @Override
    public boolean isHealthy() {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(internalEndpoint + "/minio/health/live"))
                    .timeout(Duration.ofSeconds(2))
                    .GET()
                    .build();
            HttpResponse<Void> resp = httpClient.send(req, HttpResponse.BodyHandlers.discarding());
            return resp.statusCode() >= 200 && resp.statusCode() < 300;
        } catch (Exception ex) {
            return false;
        }
    }

    public void ensureBucketExists(String bucket) {
        if (initializedBuckets.contains(bucket)) {
            return;
        }
        S3SigV4Signer.SignedHttpRequest headReq = signer.signInternalRequest(
                internalEndpoint, "HEAD", bucket, null, Map.of(), null, Instant.now(clock)
        );
        HttpResponse<Void> headResp = send(
                buildRequest(headReq, "HEAD", HttpRequest.BodyPublishers.noBody()),
                HttpResponse.BodyHandlers.discarding()
        );
        if (headResp.statusCode() == 200) {
            initializedBuckets.add(bucket);
            return;
        }
        S3SigV4Signer.SignedHttpRequest putReq = signer.signInternalRequest(
                internalEndpoint, "PUT", bucket, null, Map.of(), new byte[0], Instant.now(clock)
        );
        HttpResponse<String> putResp = send(
                buildRequest(putReq, "PUT", HttpRequest.BodyPublishers.noBody()),
                HttpResponse.BodyHandlers.ofString()
        );
        if (putResp.statusCode() == 200 || putResp.statusCode() == 409) {
            initializedBuckets.add(bucket);
            return;
        }
        throw new StorageUnavailableException("Không thể khởi tạo bucket '" + bucket + "' (HTTP " + putResp.statusCode() + ")");
    }

    private HttpRequest buildRequest(
            S3SigV4Signer.SignedHttpRequest signed,
            String method,
            HttpRequest.BodyPublisher bodyPublisher
    ) {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(signed.uri())
                .timeout(requestTimeout)
                .method(method, bodyPublisher);
        for (Map.Entry<String, String> entry : signed.headers().entrySet()) {
            builder.header(entry.getKey(), entry.getValue());
        }
        return builder.build();
    }

    private <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
        try {
            return httpClient.send(request, handler);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new StorageUnavailableException("Kết nối Object Storage bị gián đoạn", ie);
        } catch (IOException ioe) {
            throw new StorageUnavailableException("Không thể kết nối dịch vụ Object Storage", ioe);
        }
    }

    private static void ensure2xx(int status, String op, String bucket, String key) {
        if (status < 200 || status >= 300) {
            throw new StorageUnavailableException(
                    "Thao tác Object Storage " + op + " thất bại trên " + bucket + "/" + key + " (HTTP " + status + ")"
            );
        }
    }

    private static void closeQuietly(InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }
}
