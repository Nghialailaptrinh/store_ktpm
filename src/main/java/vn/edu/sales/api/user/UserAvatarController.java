package vn.edu.sales.api.user;

import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.sales.api.product.ProductImageController.UploadIntentRequest;
import vn.edu.sales.api.product.ProductImageController.UploadIntentResponse;
import vn.edu.sales.application.service.ProductImageService;

import java.time.Instant;

@RestController
@RequestMapping("/api/users/me/avatar")
public class UserAvatarController {
    private final ProductImageService productImages;

    public UserAvatarController(ProductImageService productImages) {
        this.productImages = productImages;
    }

    @GetMapping
    public UserAvatarResponse getMyAvatar(Authentication authentication) {
        return UserAvatarResponse.from(productImages.getMyAvatar(authentication.getName()));
    }

    @PostMapping("/upload-intents")
    @ResponseStatus(HttpStatus.CREATED)
    public UploadIntentResponse createAvatarUploadIntent(
            Authentication authentication,
            @Valid @RequestBody UploadIntentRequest request
    ) {
        return UploadIntentResponse.from(productImages.createAvatarUploadIntent(
                authentication.getName(),
                request.fileName(),
                request.contentType(),
                request.sizeBytes()
        ));
    }

    @PostMapping("/{imageId}/complete")
    public UserAvatarResponse completeAvatarUpload(
            Authentication authentication,
            @PathVariable String imageId
    ) {
        return UserAvatarResponse.from(productImages.completeAvatarUpload(authentication.getName(), imageId));
    }

    @DeleteMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteMyAvatar(Authentication authentication) {
        productImages.deleteMyAvatar(authentication.getName());
    }

    public record UserAvatarResponse(
            Long userId,
            String objectKey,
            String url,
            long sizeBytes,
            Instant updatedAt
    ) {
        public static UserAvatarResponse from(ProductImageService.AvatarView v) {
            return new UserAvatarResponse(v.userId(), v.objectKey(), v.url(), v.sizeBytes(), v.updatedAt());
        }
    }
}
