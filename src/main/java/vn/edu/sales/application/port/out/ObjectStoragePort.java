package vn.edu.sales.application.port.out;

import java.io.InputStream;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

public interface ObjectStoragePort {

    PresignedUpload presignUpload(String bucket, String objectKey, String contentType, Duration ttl);

    String presignDownload(String bucket, String objectKey, Duration ttl);

    Optional<StoredObjectMeta> headObject(String bucket, String objectKey);

    byte[] readObjectPrefix(String bucket, String objectKey, int maxBytes);

    void putObject(String bucket, String objectKey, String contentType, byte[] data);

    InputStream openObjectStream(String bucket, String objectKey);

    void copyObject(String sourceBucket, String sourceKey, String targetBucket, String targetKey);

    void deleteObjectIfExists(String bucket, String objectKey);

    boolean isHealthy();

    record PresignedUpload(
            String uploadUrl,
            int expiresInSeconds,
            Map<String, String> requiredHeaders
    ) {}

    record StoredObjectMeta(
            long sizeBytes,
            String contentType,
            String etag
    ) {}
}
