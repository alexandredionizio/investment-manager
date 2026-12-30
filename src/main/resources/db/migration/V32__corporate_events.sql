CREATE TABLE corporate_events (
    id BIGSERIAL PRIMARY KEY,
    portfolio_id BIGINT NOT NULL REFERENCES portfolios(id) ON DELETE CASCADE,
    asset_id BIGINT NOT NULL REFERENCES assets(id),
    effective_date DATE NOT NULL,
    kind VARCHAR(24) NOT NULL,
    source_ticker VARCHAR(20) NOT NULL,
    destination VARCHAR(20),
    units NUMERIC(19,8) NOT NULL,
    cost NUMERIC(38,16) NOT NULL,
    flow NUMERIC(38,16) NOT NULL,
    source_filename TEXT NOT NULL,
    file_hash CHAR(64) NOT NULL,
    excel_row INTEGER NOT NULL,
    fingerprint CHAR(64) NOT NULL,
    evidence TEXT NOT NULL,
    user_id BIGINT NOT NULL REFERENCES users(id),
    applied_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    reversed_at TIMESTAMPTZ,
    reversed_by BIGINT REFERENCES users(id),
    reversal_reason TEXT,
    CHECK ((reversed_at IS NULL AND reversed_by IS NULL AND reversal_reason IS NULL)
        OR (reversed_at IS NOT NULL AND reversed_by IS NOT NULL AND reversal_reason IS NOT NULL))
);
CREATE UNIQUE INDEX corporate_effective ON corporate_events(portfolio_id, asset_id, effective_date)
    WHERE reversed_at IS NULL;
CREATE UNIQUE INDEX corporate_source ON corporate_events(portfolio_id, fingerprint)
    WHERE reversed_at IS NULL;
