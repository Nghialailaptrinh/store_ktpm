package vn.edu.sales.infrastructure.storage;

import org.junit.jupiter.api.Test;
import java.net.URI;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class S3SigV4SignerTest {
    @Test
    void matchesAwsPublishedPresignedGetVector() {
        var signer = new S3SigV4Signer("AKIAIOSFODNN7EXAMPLE",
                "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY", "us-east-1");
        // The AWS example signs GET /test.txt on this host with no additional path segment.
        String url = signer.presignUrl(URI.create("https://examplebucket.s3.amazonaws.com"), "GET",
                "test.txt", null, null, 86400, Instant.parse("2013-05-24T00:00:00Z"));
        assertThat(url).endsWith("X-Amz-Signature=aeeed9bbccd4d02ee5c0109b86d86835f995330da4c265957d157751f604d404");
    }

    @Test
    void encodesUtf8WithoutChangingSlashSeparators() {
        assertThat(S3SigV4Signer.encodeS3KeyPath("ảnh/a +%#.png"))
                .isEqualTo("%E1%BA%A3nh/a%20%2B%25%23.png");
    }
}
