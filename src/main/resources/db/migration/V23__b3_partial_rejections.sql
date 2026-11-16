-- IM-064: audit rejected lines even when a different part of the same file was imported.
-- Keep the original evidence; resolution archives an item, never deletes it.
ALTER TABLE b3_import_rejected_attempts
    ADD COLUMN import_batch_id BIGINT REFERENCES b3_import_batches(id),
    ADD COLUMN resolution_status VARCHAR(16) NOT NULL DEFAULT 'OPEN'
        CHECK (resolution_status IN ('OPEN','RESOLVED')),
    ADD COLUMN resolved_at TIMESTAMPTZ,
    ADD COLUMN resolution_note TEXT;

ALTER TABLE b3_import_rejected_rows
    ADD COLUMN ticker VARCHAR(40),
    ADD COLUMN resolution_status VARCHAR(16) NOT NULL DEFAULT 'OPEN'
        CHECK (resolution_status IN ('OPEN','RESOLVED')),
    ADD COLUMN resolved_at TIMESTAMPTZ,
    ADD COLUMN resolution_note TEXT;

CREATE INDEX idx_b3_rejection_open
    ON b3_import_rejected_attempts(portfolio_id, user_id, resolution_status);
