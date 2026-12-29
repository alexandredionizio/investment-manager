-- No inferred classifications for historical credits.
CREATE TABLE b3_income_classification (
    income_id bigint PRIMARY KEY REFERENCES incomes(id) ON DELETE CASCADE,
    actor bigint NOT NULL REFERENCES users(id),
    excel_row integer NOT NULL CHECK (excel_row >= 2),
    movement varchar(200) NOT NULL,
    recorded_ticker varchar(20) NOT NULL,
    asset_class varchar(30) NOT NULL,
    selected_type varchar(32) NOT NULL,
    reviewed boolean NOT NULL,
    classified_at timestamptz NOT NULL DEFAULT now(),
    CHECK ((asset_class='STOCK' AND selected_type IN ('DIVIDEND','JCP'))
        OR (asset_class='FII' AND selected_type='FII_INCOME'))
);
