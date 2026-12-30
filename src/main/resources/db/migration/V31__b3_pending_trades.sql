-- Existing rows lack trade details. Only a verified original can supply them.
ALTER TABLE b3_import_rejected_rows
    ADD COLUMN source_trade JSONB,
    ADD COLUMN resolved_by BIGINT REFERENCES users(id),
    ADD COLUMN resolved_transaction_id BIGINT REFERENCES transactions(id);

ALTER TABLE b3_import_rejected_attempts
    ADD COLUMN resolved_by BIGINT REFERENCES users(id);

CREATE INDEX idx_b3_resolution_trade ON b3_import_rejected_rows(resolved_transaction_id)
    WHERE resolved_transaction_id IS NOT NULL;
