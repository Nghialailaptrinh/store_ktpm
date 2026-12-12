package vn.edu.sales.infrastructure.storage;

import vn.edu.sales.application.port.out.ObjectStoragePort;
import vn.edu.sales.domain.exception.StorageUnavailableException;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Deterministic in-memory ObjectStoragePort used ONLY when `app.storage.mode=memory` (local H2 unit/MockMvc tests).
 * Production and MySQL/Docker deployments explicitly set `app.storage.mode=s3` (`MinioObjectStorageAdapter`).
 */
public class InMemoryObjectStorageAdapter implements ObjectStoragePort {
    private final String publicBaseUrl;
    private final ConcurrentHashMap<String, StoredBytes> objects = new ConcurrentHashMap<>();
    private volatile boolean healthy = true;

    public InMemoryObjectStorageAdapter(String publicBaseUrl) {
        this.publicBaseUrl = (publicBaseUrl == null || publicBaseUrl.isBlank())
                ? "http://127.0.0.1:19000"
                : publicBaseUrl.replaceAll("/+$", "");
    }

    @Override
    public PresignedUpload presignUpload(String bucket, String objectKey, String contentType, Duration ttl) {
        ensureAvailable();
        int seconds = Math.max(1, (int) ttl.toSeconds());
        String encodedPath = S3SigV4Signer.encodeS3KeyPath(objectKey);
        String url = publicBaseUrl + "/" + bucket + "/" + encodedPath + "?X-Amz-Expires=" + seconds;
        return new PresignedUpload(url, seconds, Map.of("Content-Type", contentType));
    }

    @Override
    public String presignDownload(String bucket, String objectKey, Duration ttl) {
        int seconds = Math.max(1, (int) ttl.toSeconds());
        String encodedPath = S3SigV4Signer.encodeS3KeyPath(objectKey);
        return publicBaseUrl + "/" + bucket + "/" + encodedPath + "?X-Amz-Expires=" + seconds;
    }

    @Override
    public Optional<StoredObjectMeta> headObject(String bucket, String objectKey) {
        ensureAvailable();
        StoredBytes stored = objects.get(key(bucket, objectKey));
        if (stored == null) {
            return Optional.empty();
        }
        return Optional.of(new StoredObjectMeta(stored.bytes().length, stored.contentType(), stored.etag()));
    }

    @Override
    public byte[] readObjectPrefix(String bucket, String objectKey, int maxBytes) {
        ensureAvailable();
        StoredBytes stored = objects.get(key(bucket, objectKey));
        if (stored == null) {
            throw new StorageUnavailableException("Object not found: " + bucket + "/" + objectKey);
        }
        int len = Math.min(maxBytes, stored.bytes().length);
        return Arrays.copyOf(stored.bytes(), len);
    }

    @Override
    public void putObject(String bucket, String objectKey, String contentType, byte[] data) {
        ensureAvailable();
        byte[] copy = data == null ? new byte[0] : Arrays.copyOf(data, data.length);
        objects.put(key(bucket, objectKey), new StoredBytes(copy, contentType, sha256(copy)));
    }

    @Override
    public InputStream openObjectStream(String bucket, String objectKey) {
        ensureAvailable();
        StoredBytes stored = objects.get(key(bucket, objectKey));
        if (stored == null) {
            throw new StorageUnavailableException("Object not found: " + bucket + "/" + objectKey);
        }
        return new ByteArrayInputStream(stored.bytes());
    }

    @Override
    public void copyObject(String sourceBucket, String sourceKey, String targetBucket, String targetKey) {
        ensureAvailable();
        StoredBytes src = objects.get(key(sourceBucket, sourceKey));
        if (src == null) {
            throw new StorageUnavailableException("Source object not found: " + sourceBucket + "/" + sourceKey);
        }
        objects.put(key(targetBucket, targetKey), new StoredBytes(
                Arrays.copyOf(src.bytes(), src.bytes().length), src.contentType(), src.etag()
        ));
    }

    @Override
    public void deleteObjectIfExists(String bucket, String objectKey) {
        ensureAvailable();
        objects.remove(key(bucket, objectKey));
    }

    @Override
    public boolean isHealthy() {
        return healthy;
    }

    public void setHealthy(boolean healthy) {
        this.healthy = healthy;
    }

    public void clear() {
        objects.clear();
    }

    private void ensureAvailable() {
        if (!healthy) {
            throw new StorageUnavailableException("In-memory Object Storage marked unavailable");
        }
    }

    private static String key(String bucket, String objectKey) {
        return bucket + "/" + objectKey;
    }

    private static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception ex) {
            return Integer.toHexString(Arrays.hashCode(data));
        }
    }

    private record StoredBytes(byte[] bytes, String contentType, String etag) {}
}
