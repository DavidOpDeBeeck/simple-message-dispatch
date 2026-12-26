CREATE TABLE IF NOT EXISTS smd_aggregate_state
(
    subject_type VARCHAR(255) NOT NULL,
    subject_id   VARCHAR(500) NOT NULL,
    version      BIGINT       NOT NULL CHECK (version > 0),
    state        JSONB        NOT NULL,
    PRIMARY KEY (subject_type, subject_id)
);
