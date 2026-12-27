CREATE TABLE provider_pause (
    scope varchar(40) PRIMARY KEY,
    reason varchar(32) NOT NULL,
    until_at timestamptz NOT NULL
);

CREATE TABLE hg_daily_budget (
    billing_day date PRIMARY KEY,
    attempts integer NOT NULL CHECK (attempts BETWEEN 1 AND 30)
);
