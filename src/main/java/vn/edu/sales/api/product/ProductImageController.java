package vn.edu.sales.api.product;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.sales.application.service.ProductImageService;

import java.time.Instant;
import java.util.List;
import java.util.Map;

@RestController
public class ProductImageController {
    private final ProductImageService productImages;

    public ProductImageController(ProductImageService productImages) {
        this.productImages = productImages;
    }

    @GetMapping("/api/products/{productId}/images")
    public List<ProductImageResponse> listPublicImages(@PathVariable Long productId) {
        return productImages.listPublicProductImages(productId).stream()
                .map(ProductImageResponse::from)
                .toList();
    }

    @GetMapping("/api/admin/products/{productId}/images")
    public AdminProductImagesResponse listAdminImages(
            Authentication authentication,
            @PathVariable Long productId
    ) {
        ProductImageService.AdminProductImagesOverview overview =
                productImages.listAdminProductImages(authentication.getName(), productId);
        return new AdminProductImagesResponse(
                overview.images().stream().map(ProductImageResponse::from).toList(),
                overview.uploadSessions().stream().map(UploadSessionResponse::from).toList()
        );
    }

    @PostMapping("/api/admin/products/{productId}/images/upload-intents")
    @ResponseStatus(HttpStatus.CREATED)
    public UploadIntentResponse createUploadIntent(
            Authentication authentication,
            @PathVariable Long productId,
            @Valid @RequestBody UploadIntentRequest request
    ) {
        ProductImageService.UploadIntentResult result = productImages.createProductUploadIntent(
                authentication.getName(),
                productId,
                request.fileName(),
                request.contentType(),
                request.sizeBytes()
        );
        return UploadIntentResponse.from(result);
    }

    @PostMapping("/api/admin/products/{productId}/images/{imageId}/complete")
    public ProductImageResponse completeUpload(
            Authentication authentication,
            @PathVariable Long productId,
            @PathVariable String imageId,
            @Valid @RequestBody CompleteUploadRequest request
    ) {
        ProductImageService.ProductImageView verified = productImages.completeProductUpload(
                authentication.getName(),
                productId,
                imageId,
                request != null ? request.primary() : null,
                request != null ? request.displayOrder() : null
        );
        return ProductImageResponse.from(verified);
    }

    @PatchMapping("/api/admin/products/{productId}/images/{imageId}")
    public ProductImageResponse updateImage(
            Authentication authentication,
            @PathVariable Long productId,
            @PathVariable String imageId,
            @Valid @RequestBody UpdateProductImageRequest request
    ) {
        ProductImageService.ProductImageView updated = productImages.updateProductImage(
                authentication.getName(),
                productId,
                imageId,
                request.primary(),
                request.displayOrder()
        );
        return ProductImageResponse.from(updated);
    }

    @DeleteMapping("/api/admin/products/{productId}/images/{imageId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteImage(
            Authentication authentication,
            @PathVariable Long productId,
            @PathVariable String imageId
    ) {
        productImages.deleteProductImage(authentication.getName(), productId, imageId);
    }

    public record UploadIntentRequest(
            @NotBlank @Size(max = 160) String fileName,
            @NotBlank @Size(max = 64) String contentType,
            @NotNull @Min(1) Long sizeBytes
    ) {}

    public record CompleteUploadRequest(
            Boolean primary,
            @Min(0) Integer displayOrder
    ) {}

    public record UpdateProductImageRequest(
            Boolean primary,
            @Min(0) Integer displayOrder
    ) {}

    public record UploadIntentResponse(
            String imageId,
            String uploadUrl,
            String objectKey,
            int expiresInSeconds,
            Map<String, String> requiredHeaders,
            String status
    ) {
        public static UploadIntentResponse from(ProductImageService.UploadIntentResult r) {
            return new UploadIntentResponse(
                    r.imageId(),
                    r.uploadUrl(),
                    r.objectKey(),
                    r.expiresInSeconds(),
                    r.requiredHeaders(),
                    r.status()
            );
        }
    }

    public record ProductImageResponse(
            String imageId,
            Long productId,
            String objectKey,
            String url,
            String contentType,
            long sizeBytes,
            int displayOrder,
            boolean primary,
            Instant createdAt
    ) {
        public static ProductImageResponse from(ProductImageService.ProductImageView v) {
            return new ProductImageResponse(
                    v.imageId(),
                    v.productId(),
                    v.objectKey(),
                    v.url(),
                    v.contentType(),
                    v.sizeBytes(),
                    v.displayOrder(),
                    v.primary(),
                    v.createdAt()
            );
        }
    }

    public record UploadSessionResponse(
            String imageId,
            String originalFilename,
            String contentType,
            long declaredSizeBytes,
            Long actualSizeBytes,
            String status,
            String failureReason,
            Instant expiresAt,
            Instant createdAt,
            Instant completedAt
    ) {
        public static UploadSessionResponse from(ProductImageService.UploadSessionView s) {
            return new UploadSessionResponse(
                    s.imageId(),
                    s.originalFilename(),
                    s.contentType(),
                    s.declaredSizeBytes(),
                    s.actualSizeBytes(),
                    s.status(),
                    s.failureReason(),
                    s.expiresAt(),
                    s.createdAt(),
                    s.completedAt()
            );
        }
    }

    public record AdminProductImagesResponse(
            List<ProductImageResponse> images,
            List<UploadSessionResponse> uploadSessions
    ) {}
}
