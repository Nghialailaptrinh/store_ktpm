package vn.edu.sales.infrastructure.storage;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * RFC-3986 & AWS Signature Version 4 (AWS4-HMAC-SHA256) signer for S3-compatible Object Storage (MinIO / Silo / AWS S3).
 * Signs presigned URLs directly against the browser-reachable publicEndpoint Host so zero post-signing URL mutation occurs.
 */
public final class S3SigV4Signer {
    private static final String ALGORITHM = "AWS4-HMAC-SHA256";
    private static final String SERVICE = "s3";
    private static final String TERMINATOR = "aws4_request";
    private static final String UNSIGNED_PAYLOAD = "UNSIGNED-PAYLOAD";

    private static final DateTimeFormatter AMZ_DATE_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DATE_STAMP_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);

    private final String accessKey;
    private final String secretKey;
    private final String region;

    public S3SigV4Signer(String accessKey, String secretKey, String region) {
        if (accessKey == null || accessKey.isBlank()) {
            throw new IllegalArgumentException("Object storage accessKey must not be blank");
        }
        if (secretKey == null || secretKey.isBlank()) {
            throw new IllegalArgumentException("Object storage secretKey must not be blank");
        }
        this.accessKey = accessKey;
        this.secretKey = secretKey;
        this.region = (region == null || region.isBlank()) ? "us-east-1" : region;
    }

    public String presignUrl(
            URI publicEndpoint,
            String method,
            String bucket,
            String objectKey,
            String requiredContentType,
            int expiresSeconds,
            Instant signingInstant
    ) {
        if (expiresSeconds < 1 || expiresSeconds > 604_800) {
            throw new IllegalArgumentException("Presigned URL TTL must be between 1 and 604800 seconds");
        }
        String amzDate = AMZ_DATE_FMT.format(signingInstant);
        String dateStamp = DATE_STAMP_FMT.format(signingInstant);
        String credentialScope = dateStamp + "/" + region + "/" + SERVICE + "/" + TERMINATOR;

        String canonicalPath = buildObjectPath(publicEndpoint, bucket, objectKey);
        String hostHeader = hostHeaderFor(publicEndpoint);

        TreeMap<String, String> signedHeadersMap = new TreeMap<>();
        signedHeadersMap.put("host", hostHeader);
        if (requiredContentType != null && !requiredContentType.isBlank()) {
            signedHeadersMap.put("content-type", requiredContentType.trim());
        }

        String signedHeadersNames = String.join(";", signedHeadersMap.keySet());
        StringBuilder canonicalHeaders = new StringBuilder();
        for (Map.Entry<String, String> entry : signedHeadersMap.entrySet()) {
            canonicalHeaders.append(entry.getKey()).append(':').append(entry.getValue().trim()).append('\n');
        }

        TreeMap<String, String> queryParams = new TreeMap<>();
        queryParams.put("X-Amz-Algorithm", ALGORITHM);
        queryParams.put("X-Amz-Credential", accessKey + "/" + credentialScope);
        queryParams.put("X-Amz-Date", amzDate);
        queryParams.put("X-Amz-Expires", String.valueOf(expiresSeconds));
        queryParams.put("X-Amz-SignedHeaders", signedHeadersNames);

        String canonicalQuery = buildCanonicalQueryString(queryParams);
        String canonicalRequest = method.toUpperCase(Locale.ROOT) + "\n"
                + canonicalPath + "\n"
                + canonicalQuery + "\n"
                + canonicalHeaders + "\n"
                + signedHeadersNames + "\n"
                + UNSIGNED_PAYLOAD;

        String stringToSign = ALGORITHM + "\n"
                + amzDate + "\n"
                + credentialScope + "\n"
                + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));

        byte[] signingKey = deriveSigningKey(secretKey, dateStamp, region, SERVICE);
        String signature = HexFormat.of().formatHex(hmacSha256(signingKey, stringToSign));

        return publicEndpoint.getScheme() + "://" + hostHeader + canonicalPath
                + "?" + canonicalQuery + "&X-Amz-Signature=" + signature;
    }

    public SignedHttpRequest signInternalRequest(
            URI internalEndpoint,
            String method,
            String bucket,
            String objectKey,
            Map<String, String> extraHeaders,
            byte[] payload,
            Instant signingInstant
    ) {
        String amzDate = AMZ_DATE_FMT.format(signingInstant);
        String dateStamp = DATE_STAMP_FMT.format(signingInstant);
        String credentialScope = dateStamp + "/" + region + "/" + SERVICE + "/" + TERMINATOR;

        String canonicalPath = buildObjectPath(internalEndpoint, bucket, objectKey);
        String hostHeader = hostHeaderFor(internalEndpoint);
        String payloadHash = payload == null ? sha256Hex(new byte[0]) : sha256Hex(payload);

        TreeMap<String, String> canonicalMap = new TreeMap<>();
        canonicalMap.put("host", hostHeader);
        canonicalMap.put("x-amz-content-sha256", payloadHash);
        canonicalMap.put("x-amz-date", amzDate);

        Map<String, String> outgoingHeaders = new LinkedHashMap<>();
        outgoingHeaders.put("x-amz-content-sha256", payloadHash);
        outgoingHeaders.put("x-amz-date", amzDate);

        if (extraHeaders != null) {
            for (Map.Entry<String, String> entry : extraHeaders.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    String lower = entry.getKey().toLowerCase(Locale.ROOT).trim();
                    String trimmed = entry.getValue().trim();
                    canonicalMap.put(lower, trimmed);
                    outgoingHeaders.put(entry.getKey(), trimmed);
                }
            }
        }

        String signedHeadersNames = String.join(";", canonicalMap.keySet());
        StringBuilder canonicalHeaders = new StringBuilder();
        for (Map.Entry<String, String> entry : canonicalMap.entrySet()) {
            canonicalHeaders.append(entry.getKey()).append(':').append(entry.getValue()).append('\n');
        }

        String canonicalRequest = method.toUpperCase(Locale.ROOT) + "\n"
                + canonicalPath + "\n"
                + "\n"
                + canonicalHeaders + "\n"
                + signedHeadersNames + "\n"
                + payloadHash;

        String stringToSign = ALGORITHM + "\n"
                + amzDate + "\n"
                + credentialScope + "\n"
                + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));

        byte[] signingKey = deriveSigningKey(secretKey, dateStamp, region, SERVICE);
        String signature = HexFormat.of().formatHex(hmacSha256(signingKey, stringToSign));

        String authorization = ALGORITHM
                + " Credential=" + accessKey + "/" + credentialScope
                + ", SignedHeaders=" + signedHeadersNames
                + ", Signature=" + signature;
        outgoingHeaders.put("Authorization", authorization);

        URI targetUri = URI.create(internalEndpoint.getScheme() + "://" + hostHeader + canonicalPath);
        return new SignedHttpRequest(targetUri, Collections.unmodifiableMap(outgoingHeaders));
    }

    public static String encodeS3KeyPath(String path) {
        if (path == null || path.isEmpty()) {
            return "";
        }
        String[] segments = path.split("/", -1);
        List<String> encoded = new ArrayList<>(segments.length);
        for (String segment : segments) {
            encoded.add(rfc3986Encode(segment));
        }
        return String.join("/", encoded);
    }

    public static String rfc3986Encode(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder(bytes.length + 16);
        for (byte b : bytes) {
            int ch = b & 0xFF;
            if ((ch >= 'A' && ch <= 'Z')
                    || (ch >= 'a' && ch <= 'z')
                    || (ch >= '0' && ch <= '9')
                    || ch == '-' || ch == '_' || ch == '.' || ch == '~') {
                out.append((char) ch);
            } else {
                out.append('%');
                out.append(Character.toUpperCase(Character.forDigit((ch >> 4) & 0xF, 16)));
                out.append(Character.toUpperCase(Character.forDigit(ch & 0xF, 16)));
            }
        }
        return out.toString();
    }

    private static String buildObjectPath(URI endpoint, String bucket, String objectKey) {
        String basePath = endpoint.getPath();
        String prefix = (basePath == null || basePath.isBlank() || "/".equals(basePath))
                ? ""
                : basePath.replaceAll("/+$", "");
        String cleanBucket = rfc3986Encode(bucket.replaceAll("^/+|/+$", ""));
        if (objectKey == null || objectKey.isBlank()) {
            return prefix + "/" + cleanBucket;
        }
        String cleanKey = objectKey.replaceAll("^/+", "");
        return prefix + "/" + cleanBucket + "/" + encodeS3KeyPath(cleanKey);
    }

    private static String hostHeaderFor(URI uri) {
        String host = uri.getHost();
        int port = uri.getPort();
        boolean isDefaultHttp = "http".equalsIgnoreCase(uri.getScheme()) && port == 80;
        boolean isDefaultHttps = "https".equalsIgnoreCase(uri.getScheme()) && port == 443;
        if (port == -1 || isDefaultHttp || isDefaultHttps) {
            return host;
        }
        return host + ":" + port;
    }

    private static String buildCanonicalQueryString(TreeMap<String, String> params) {
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (Map.Entry<String, String> entry : params.entrySet()) {
            if (!first) {
                sb.append('&');
            }
            first = false;
            sb.append(rfc3986Encode(entry.getKey()))
                    .append('=')
                    .append(rfc3986Encode(entry.getValue()));
        }
        return sb.toString();
    }

    private static byte[] deriveSigningKey(String secret, String dateStamp, String region, String service) {
        byte[] kSecret = ("AWS4" + secret).getBytes(StandardCharsets.UTF_8);
        byte[] kDate = hmacSha256(kSecret, dateStamp);
        byte[] kRegion = hmacSha256(kDate, region);
        byte[] kService = hmacSha256(kRegion, service);
        return hmacSha256(kService, TERMINATOR);
    }

    private static byte[] hmacSha256(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ex) {
            throw new IllegalStateException("HMAC-SHA256 signing failed", ex);
        }
    }

    private static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(data));
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 digest failed", ex);
        }
    }

    public record SignedHttpRequest(URI uri, Map<String, String> headers) {}
}
