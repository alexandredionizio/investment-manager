-- Immutable, versioned observations extracted from official B3 archives.
CREATE TABLE cotahist_imports (
    id BIGSERIAL PRIMARY KEY,
    symbol VARCHAR(20) NOT NULL,
    archive_year INTEGER NOT NULL,
    archive_stamp BIGINT NOT NULL,
    archive_size BIGINT NOT NULL CHECK (archive_size > 0),
    source VARCHAR(20) NOT NULL DEFAULT 'B3_COTAHIST',
    imported_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (symbol, archive_year, archive_stamp, archive_size)
);

CREATE TABLE cotahist_quotes (
    import_id BIGINT NOT NULL REFERENCES cotahist_imports(id),
    quote_date DATE NOT NULL,
    close_price NUMERIC NOT NULL CHECK (close_price > 0),
    PRIMARY KEY (import_id, quote_date)
);

CREATE INDEX idx_cotahist_imports_year_symbol ON cotahist_imports (archive_year, symbol, imported_at DESC);
