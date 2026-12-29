-- Correlate interruptions with the operation that owns a temporary file.
ALTER TABLE cotahist_activity
    ADD COLUMN operation_id uuid,
    ADD COLUMN version_key varchar(48),
    ADD COLUMN affected integer CHECK (affected >= 0),
    ADD COLUMN severity varchar(8) CHECK (severity IN ('INFO','WARNING','ERROR')),
    ADD COLUMN code varchar(48),
    ADD COLUMN terminal boolean;
CREATE UNIQUE INDEX cotahist_one_outcome ON cotahist_activity(operation_id) WHERE terminal;
CREATE INDEX cotahist_activity_operation ON cotahist_activity(operation_id, id DESC);
ALTER TABLE cotahist_versions ADD COLUMN integrity varchar(16)
    CHECK (integrity IN ('VERIFIED','MISMATCH','PENDING'));
