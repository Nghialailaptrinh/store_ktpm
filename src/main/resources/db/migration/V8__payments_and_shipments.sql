-- Phase 3.5 & 3.6: External Payment, Shipping, and Legacy Order Integration metadata (Anti-Corruption Layer & Reconciliation)
CREATE TABLE payments (
    payment_id VARCHAR(36) NOT NULL PRIMARY KEY,
    order_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    amount DECIMAL(15,2) NOT NULL,
    currency VARCHAR(8) NOT NULL DEFAULT 'VND',
    status VARCHAR(24) NOT NULL,
    provider_tx_id VARCHAR(80) NULL,
    idempotency_key VARCHAR(120) NOT NULL UNIQUE,
    failure_reason VARCHAR(300) NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_payments_order FOREIGN KEY (order_id) REFERENCES orders(id) ON DELETE CASCADE,
    CONSTRAINT fk_payments_user FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE,
    CONSTRAINT chk_payments_amount CHECK (amount >= 0),
    INDEX idx_payments_order_created (order_id, created_at),
    INDEX idx_payments_status_updated (status, updated_at)
) ENGINE=InnoDB;

CREATE TABLE shipments (
    shipment_id VARCHAR(36) NOT NULL PRIMARY KEY,
    order_id BIGINT NOT NULL UNIQUE,
    order_code VARCHAR(32) NOT NULL UNIQUE,
    waybill_code VARCHAR(80) NOT NULL,
    shipping_fee DECIMAL(15,2) NOT NULL,
    currency VARCHAR(8) NOT NULL DEFAULT 'VND',
    status VARCHAR(24) NOT NULL,
    recipient_name VARCHAR(120) NOT NULL,
    recipient_phone VARCHAR(30) NOT NULL,
    shipping_address VARCHAR(500) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_shipments_order FOREIGN KEY (order_id) REFERENCES orders(id) ON DELETE CASCADE,
    CONSTRAINT chk_shipments_fee CHECK (shipping_fee >= 0),
    INDEX idx_shipments_status (status, updated_at)
) ENGINE=InnoDB;

CREATE TABLE legacy_order_imports (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    source_system VARCHAR(40) NOT NULL,
    source_order_code VARCHAR(64) NOT NULL,
    customer_name VARCHAR(120) NOT NULL,
    customer_phone VARCHAR(40) NULL,
    total_amount DECIMAL(15,2) NOT NULL,
    mapped_status VARCHAR(24) NOT NULL,
    imported_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT uk_legacy_source_code UNIQUE (source_system, source_order_code),
    CONSTRAINT chk_legacy_total CHECK (total_amount >= 0)
) ENGINE=InnoDB;
