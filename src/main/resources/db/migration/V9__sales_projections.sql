-- Phase 3.12: CQRS Admin Dashboard Read-Model Projections & Per-Order Idempotency/Ordering Ledger
CREATE TABLE daily_sales_summary (
    sales_date DATE NOT NULL PRIMARY KEY,
    orders_count BIGINT NOT NULL DEFAULT 0,
    cancelled_count BIGINT NOT NULL DEFAULT 0,
    completed_count BIGINT NOT NULL DEFAULT 0,
    gross_ordered_amount DECIMAL(17,2) NOT NULL DEFAULT 0.00,
    completed_revenue DECIMAL(17,2) NOT NULL DEFAULT 0.00,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB;

CREATE TABLE product_sales_summary (
    product_id BIGINT NOT NULL PRIMARY KEY,
    product_name VARCHAR(160) NOT NULL,
    units_ordered BIGINT NOT NULL DEFAULT 0,
    units_cancelled BIGINT NOT NULL DEFAULT 0,
    units_completed BIGINT NOT NULL DEFAULT 0,
    completed_revenue DECIMAL(17,2) NOT NULL DEFAULT 0.00,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    INDEX idx_proj_prod_revenue (completed_revenue DESC, units_completed DESC)
) ENGINE=InnoDB;

CREATE TABLE order_status_summary (
    status VARCHAR(24) NOT NULL PRIMARY KEY,
    order_count BIGINT NOT NULL DEFAULT 0,
    total_amount DECIMAL(17,2) NOT NULL DEFAULT 0.00,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB;

CREATE TABLE projected_order_states (
    order_id BIGINT NOT NULL PRIMARY KEY,
    sales_date DATE NOT NULL,
    applied_status VARCHAR(24) NOT NULL,
    applied_version BIGINT NOT NULL,
    total_amount DECIMAL(15,2) NOT NULL,
    items_json TEXT NOT NULL,
    revenue_counted TINYINT(1) NOT NULL DEFAULT 0,
    cancelled_counted TINYINT(1) NOT NULL DEFAULT 0,
    items_ordered_counted TINYINT(1) NOT NULL DEFAULT 0,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    INDEX idx_proj_orders_date (sales_date)
) ENGINE=InnoDB;

CREATE TABLE projection_checkpoints (
    projection_name VARCHAR(64) NOT NULL PRIMARY KEY,
    active_products_count BIGINT NOT NULL DEFAULT 0,
    last_event_id VARCHAR(36) NULL,
    last_event_at TIMESTAMP(6) NULL,
    last_rebuilt_at TIMESTAMP(6) NULL,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB;
