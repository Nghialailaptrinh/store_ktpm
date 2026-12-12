package vn.edu.sales.api.product;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import vn.edu.sales.api.product.ProductImageController.ProductImageResponse;
import vn.edu.sales.application.service.ProductImageService;

import java.io.IOException;

/**
 * Isolated Mode A upload endpoint (Backend receives multipart bytes and transfers to Object Storage).
 * Registered ONLY when `app.storage.benchmark-multipart-enabled=true` for BM-P3-01 A/B benchmarking (Section IV.10).
 */
@RestController
@ConditionalOnProperty(name = "app.storage.benchmark-multipart-enabled", havingValue = "true")
public class BenchmarkImageTransferEndpoint {
    private final ProductImageService productImages;

    public BenchmarkImageTransferEndpoint(ProductImageService productImages) {
        this.productImages = productImages;
    }

    @PostMapping(
            path = "/api/internal/benchmark/products/{productId}/images/multipart",
            consumes = MediaType.MULTIPART_FORM_DATA_VALUE
    )
    @ResponseStatus(HttpStatus.CREATED)
    public ProductImageResponse directTransfer(
            Authentication authentication,
            @PathVariable Long productId,
            @RequestParam("file") MultipartFile file
    ) throws IOException {
        String actor = authentication != null ? authentication.getName() : null;
        return ProductImageResponse.from(productImages.benchmarkDirectTransferUpload(
                actor,
                productId,
                file.getOriginalFilename(),
                file.getContentType(),
                file.getBytes()
        ));
    }
}
