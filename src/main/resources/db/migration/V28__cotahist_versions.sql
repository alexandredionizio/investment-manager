ALTER TABLE users ADD COLUMN cotahist_admin boolean NOT NULL DEFAULT false;

CREATE SEQUENCE cotahist_managed_stamp INCREMENT BY -1 START WITH -1;
CREATE TABLE cotahist_versions (
    archive_year integer NOT NULL,
    archive_stamp bigint NOT NULL,
    archive_size bigint NOT NULL CHECK (archive_size > 0),
    filename varchar(180) NOT NULL,
    sha256 varchar(64) UNIQUE CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    imported_at timestamptz NOT NULL DEFAULT now(),
    imported_by bigint REFERENCES users(id),
    active boolean NOT NULL DEFAULT false,
    sessions date[],
    PRIMARY KEY (archive_year, archive_stamp, archive_size)
);
CREATE UNIQUE INDEX cotahist_one_active ON cotahist_versions(archive_year) WHERE active;

-- Legacy markers identify snapshots, never proof of a content digest.
INSERT INTO cotahist_versions(archive_year, archive_stamp, archive_size, filename, imported_at, active)
SELECT archive_year, archive_stamp, archive_size, 'COTAHIST_A'||archive_year||'.ZIP',
       max(imported_at), row_number() OVER (PARTITION BY archive_year ORDER BY max(imported_at) DESC, max(id) DESC) = 1
FROM cotahist_imports GROUP BY archive_year, archive_stamp, archive_size;

CREATE TABLE cotahist_activity (
    id bigserial PRIMARY KEY,
    archive_year integer NOT NULL,
    filename varchar(180) NOT NULL,
    sha256 varchar(64),
    actor bigint NOT NULL REFERENCES users(id),
    occurred_at timestamptz NOT NULL DEFAULT now(),
    result varchar(32) NOT NULL,
    reason varchar(240)
);
CREATE INDEX cotahist_activity_year ON cotahist_activity(archive_year, id DESC);
