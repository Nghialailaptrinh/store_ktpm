-- Phase 3.1: Valet Key upload sessions, verified product images, and user avatars
CREATE TABLE upload_sessions (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    owner_user_id BIGINT NOT NULL,
    target_type VARCHAR(24) NOT NULL,
    target_id BIGINT NOT NULL,
    staging_object_key VARCHAR(255) NOT NULL UNIQUE,
    verified_object_key VARCHAR(255) NULL,
    original_filename VARCHAR(180) NOT NULL,
    content_type VARCHAR(64) NOT NULL,
    declared_size_bytes BIGINT NOT NULL,
    actual_size_bytes BIGINT NULL,
    status VARCHAR(24) NOT NULL,
    failure_reason VARCHAR(255) NULL,
    expires_at TIMESTAMP(6) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    completed_at TIMESTAMP(6) NULL,
    CONSTRAINT fk_upload_sessions_owner FOREIGN KEY (owner_user_id) REFERENCES users(id) ON DELETE CASCADE,
    CONSTRAINT chk_upload_sessions_size CHECK (declared_size_bytes > 0),
    INDEX idx_upload_sessions_status_expires (status, expires_at),
    INDEX idx_upload_sessions_target (target_type, target_id, created_at)
) ENGINE=InnoDB;

CREATE TABLE product_images (
    image_id VARCHAR(36) NOT NULL PRIMARY KEY,
    product_id BIGINT NOT NULL,
    upload_session_id VARCHAR(36) NULL,
    object_key VARCHAR(255) NOT NULL UNIQUE,
    content_type VARCHAR(64) NOT NULL,
    size_bytes BIGINT NOT NULL,
    display_order INT NOT NULL DEFAULT 0,
    is_primary BOOLEAN NOT NULL DEFAULT FALSE,
    uploaded_by_user_id BIGINT NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_product_images_product FOREIGN KEY (product_id) REFERENCES products(id) ON DELETE CASCADE,
    CONSTRAINT fk_product_images_session FOREIGN KEY (upload_session_id) REFERENCES upload_sessions(id) ON DELETE SET NULL,
    CONSTRAINT fk_product_images_uploader FOREIGN KEY (uploaded_by_user_id) REFERENCES users(id) ON DELETE CASCADE,
    CONSTRAINT chk_product_images_size CHECK (size_bytes > 0),
    INDEX idx_product_images_product_order (product_id, is_primary, display_order, created_at)
) ENGINE=InnoDB;

CREATE TABLE user_avatars (
    user_id BIGINT NOT NULL PRIMARY KEY,
    object_key VARCHAR(255) NOT NULL UNIQUE,
    content_type VARCHAR(64) NOT NULL,
    size_bytes BIGINT NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_user_avatars_user FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE,
    CONSTRAINT chk_user_avatars_size CHECK (size_bytes > 0)
) ENGINE=InnoDB;
