-- Phase 3.2: Transactional Outbox, Idempotent Consumer tracking, Aggregate Version guard, Notifications, and Audit Log
CREATE TABLE outbox_events (
    event_id VARCHAR(36) NOT NULL PRIMARY KEY,
    event_type VARCHAR(64) NOT NULL,
    routing_key VARCHAR(80) NOT NULL,
    schema_version INT NOT NULL DEFAULT 1,
    aggregate_type VARCHAR(40) NOT NULL,
    aggregate_id VARCHAR(64) NOT NULL,
    aggregate_version BIGINT NOT NULL,
    correlation_id VARCHAR(64) NULL,
    payload TEXT NOT NULL,
    status VARCHAR(24) NOT NULL,
    claimed_by VARCHAR(80) NULL,
    claim_expires_at TIMESTAMP(6) NULL,
    attempt_count INT NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    last_error VARCHAR(500) NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    published_at TIMESTAMP(6) NULL,
    INDEX idx_outbox_dispatch (status, next_attempt_at, created_at),
    INDEX idx_outbox_claim_exp (status, claim_expires_at)
) ENGINE=InnoDB;

CREATE TABLE processed_events (
    consumer_name VARCHAR(64) NOT NULL,
    event_id VARCHAR(36) NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    aggregate_id VARCHAR(64) NOT NULL,
    aggregate_version BIGINT NOT NULL,
    processed_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (consumer_name, event_id),
    INDEX idx_processed_events_agg (consumer_name, aggregate_id, aggregate_version),
    INDEX idx_processed_events_time (processed_at)
) ENGINE=InnoDB;

CREATE TABLE consumer_aggregate_versions (
    consumer_name VARCHAR(64) NOT NULL,
    aggregate_type VARCHAR(40) NOT NULL,
    aggregate_id VARCHAR(64) NOT NULL,
    last_version BIGINT NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (consumer_name, aggregate_type, aggregate_id)
) ENGINE=InnoDB;

CREATE TABLE notifications (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    recipient_user_id BIGINT NOT NULL,
    category VARCHAR(40) NOT NULL,
    title VARCHAR(180) NOT NULL,
    message VARCHAR(600) NOT NULL,
    reference_type VARCHAR(40) NULL,
    reference_id VARCHAR(64) NULL,
    source_event_id VARCHAR(36) NULL,
    dedup_key VARCHAR(120) NULL UNIQUE,
    is_read BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    read_at TIMESTAMP(6) NULL,
    CONSTRAINT fk_notifications_recipient FOREIGN KEY (recipient_user_id) REFERENCES users(id) ON DELETE CASCADE,
    INDEX idx_notifications_user_read_created (recipient_user_id, is_read, created_at, id),
    INDEX idx_notifications_user_created (recipient_user_id, created_at, id)
) ENGINE=InnoDB;

CREATE TABLE activity_audit_logs (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    event_id VARCHAR(36) NOT NULL UNIQUE,
    event_type VARCHAR(64) NOT NULL,
    aggregate_type VARCHAR(40) NOT NULL,
    aggregate_id VARCHAR(64) NOT NULL,
    aggregate_version BIGINT NOT NULL,
    correlation_id VARCHAR(64) NULL,
    summary VARCHAR(500) NOT NULL,
    occurred_at TIMESTAMP(6) NOT NULL,
    recorded_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    INDEX idx_audit_agg (aggregate_type, aggregate_id, recorded_at)
) ENGINE=InnoDB;
