-- A completed check with unresolved days is a retry delay, never a synthetic quote.
CREATE TABLE benchmark_coverage_checks (
    benchmark VARCHAR(20) NOT NULL,
    from_date DATE NOT NULL,
    to_date DATE NOT NULL,
    missing_dates TEXT NOT NULL,
    checked_at TIMESTAMPTZ NOT NULL,
    retry_after TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (benchmark, from_date, to_date),
    CHECK (from_date <= to_date AND checked_at < retry_after)
);
