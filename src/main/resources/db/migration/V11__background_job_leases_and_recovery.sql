-- Phase 3 Hardening (F01): Leased execution ownership, fencing tokens, and bounded retry schedule for Background Jobs
ALTER TABLE background_jobs
    ADD COLUMN claim_token VARCHAR(96) NULL AFTER worker_id,
    ADD COLUMN lease_expires_at TIMESTAMP(6) NULL AFTER claim_token,
    ADD COLUMN last_heartbeat_at TIMESTAMP(6) NULL AFTER lease_expires_at,
    ADD COLUMN max_attempts INT NOT NULL DEFAULT 3 AFTER attempt_count,
    ADD COLUMN next_attempt_at TIMESTAMP(6) NULL AFTER max_attempts,
    ADD INDEX idx_bg_jobs_lease_recovery (status, lease_expires_at, next_attempt_at);
