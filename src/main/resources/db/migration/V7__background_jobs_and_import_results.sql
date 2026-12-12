-- Phase 3.3 & 3.4: Background Jobs metadata (Load Leveling, Priority Queue, Competing Consumers) and CSV Import Row Diagnostics
CREATE TABLE background_jobs (
    job_id VARCHAR(36) NOT NULL PRIMARY KEY,
    job_type VARCHAR(40) NOT NULL,
    priority VARCHAR(16) NOT NULL,
    owner_user_id BIGINT NOT NULL,
    status VARCHAR(24) NOT NULL,
    policy VARCHAR(32) NOT NULL DEFAULT 'BATCH_PARTIAL_SUCCESS',
    input_object_key VARCHAR(255) NULL,
    input_checksum VARCHAR(64) NULL,
    parameters_json VARCHAR(1000) NULL,
    total_items INT NOT NULL DEFAULT 0,
    processed_items INT NOT NULL DEFAULT 0,
    succeeded_items INT NOT NULL DEFAULT 0,
    failed_items INT NOT NULL DEFAULT 0,
    error_summary VARCHAR(500) NULL,
    result_object_key VARCHAR(255) NULL,
    worker_id VARCHAR(80) NULL,
    attempt_count INT NOT NULL DEFAULT 0,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    started_at TIMESTAMP(6) NULL,
    completed_at TIMESTAMP(6) NULL,
    CONSTRAINT fk_bg_jobs_owner FOREIGN KEY (owner_user_id) REFERENCES users(id) ON DELETE CASCADE,
    INDEX idx_bg_jobs_status_prio_created (status, priority, created_at),
    INDEX idx_bg_jobs_owner_created (owner_user_id, created_at)
) ENGINE=InnoDB;

CREATE TABLE import_job_row_errors (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    job_id VARCHAR(36) NOT NULL,
    line_number INT NOT NULL,
    raw_sku VARCHAR(120) NULL,
    error_code VARCHAR(48) NOT NULL,
    error_message VARCHAR(300) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_import_errors_job FOREIGN KEY (job_id) REFERENCES background_jobs(job_id) ON DELETE CASCADE,
    INDEX idx_import_errors_job_line (job_id, line_number)
) ENGINE=InnoDB;

CREATE TABLE import_job_committed_skus (
    job_id VARCHAR(36) NOT NULL,
    sku VARCHAR(64) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (job_id, sku),
    CONSTRAINT fk_import_committed_job FOREIGN KEY (job_id) REFERENCES background_jobs(job_id) ON DELETE CASCADE
) ENGINE=InnoDB;
