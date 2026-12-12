package vn.edu.sales.application.service;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure Java binary magic-byte validator for uploaded image files (Phase 3.1 Security).
 * Rejects spoofed extensions/MIME headers (e.g. HTML, SVG, scripts, or executables renamed to .png/.jpg).
 */
public final class ImageSignatureValidator {
    private static final Set<String> ALLOWED_CONTENT_TYPES = Set.of(
            "image/png",
            "image/jpeg",
            "image/webp"
    );

    private static final Map<String, String> EXTENSION_BY_MIME = Map.of(
            "image/png", "png",
            "image/jpeg", "jpg",
            "image/webp", "webp"
    );

    private ImageSignatureValidator() {
    }

    public static String normalizeAllowedContentType(String rawContentType) {
        if (rawContentType == null || rawContentType.isBlank()) {
            throw new IllegalArgumentException("Content-Type ảnh không được để trống");
        }
        String normalized = rawContentType.trim().toLowerCase(Locale.ROOT);
        int semicolon = normalized.indexOf(';');
        if (semicolon >= 0) {
            normalized = normalized.substring(0, semicolon).trim();
        }
        if ("image/jpg".equals(normalized)) {
            normalized = "image/jpeg";
        }
        if (!ALLOWED_CONTENT_TYPES.contains(normalized)) {
            throw new IllegalArgumentException("Định dạng ảnh không được hỗ trợ (chỉ chấp nhận PNG, JPEG, WEBP): " + rawContentType);
        }
        return normalized;
    }

    public static String extensionFor(String normalizedContentType) {
        String ext = EXTENSION_BY_MIME.get(normalizedContentType);
        if (ext == null) {
            throw new IllegalArgumentException("Không hỗ trợ Content-Type: " + normalizedContentType);
        }
        return ext;
    }

    public static String detectActualMimeType(byte[] headerBytes) {
        if (headerBytes == null || headerBytes.length < 4) {
            return null;
        }
        // PNG: 89 50 4E 47 0D 0A 1A 0A
        if (headerBytes.length >= 8
                && (headerBytes[0] & 0xFF) == 0x89
                && (headerBytes[1] & 0xFF) == 0x50
                && (headerBytes[2] & 0xFF) == 0x4E
                && (headerBytes[3] & 0xFF) == 0x47
                && (headerBytes[4] & 0xFF) == 0x0D
                && (headerBytes[5] & 0xFF) == 0x0A
                && (headerBytes[6] & 0xFF) == 0x1A
                && (headerBytes[7] & 0xFF) == 0x0A) {
            return "image/png";
        }
        // JPEG: FF D8 FF
        if ((headerBytes[0] & 0xFF) == 0xFF
                && (headerBytes[1] & 0xFF) == 0xD8
                && (headerBytes[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        // WEBP: "RIFF" (0..3) .... "WEBP" (8..11)
        if (headerBytes.length >= 12
                && headerBytes[0] == 'R'
                && headerBytes[1] == 'I'
                && headerBytes[2] == 'F'
                && headerBytes[3] == 'F'
                && headerBytes[8] == 'W'
                && headerBytes[9] == 'E'
                && headerBytes[10] == 'B'
                && headerBytes[11] == 'P') {
            return "image/webp";
        }
        return null;
    }

    public static void verifyHeaderMatchesDeclaredMime(byte[] headerBytes, String declaredNormalizedMime) {
        String detected = detectActualMimeType(headerBytes);
        if (detected == null) {
            throw new IllegalArgumentException("Chữ ký nhị phân tệp không phải ảnh hợp lệ (PNG/JPEG/WEBP)");
        }
        if (!detected.equals(declaredNormalizedMime)) {
            throw new IllegalArgumentException(
                    "Định dạng thực tế của tệp (" + detected + ") không khớp Content-Type đã khai báo (" + declaredNormalizedMime + ")"
            );
        }
    }
}
