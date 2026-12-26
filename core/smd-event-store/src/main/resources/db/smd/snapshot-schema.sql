CREATE TABLE IF NOT EXISTS smd_aggregate_snapshot
(
    subject_type    VARCHAR(255) NOT NULL,
    subject_id      VARCHAR(500) NOT NULL,
    revision        INTEGER      NOT NULL CHECK (revision > 0),
    subject_version BIGINT       NOT NULL CHECK (subject_version > 0),
    last_event_id   UUID         NOT NULL,
    state           JSONB        NOT NULL,
    PRIMARY KEY (subject_type, subject_id, revision)
);
