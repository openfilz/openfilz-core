-- C3 - integrity verification campaigns.
--
-- A campaign walks documents, recomputes each fingerprint from storage and compares it with the
-- newest entry of the append-only ledger (document_integrity, V1_13). Three tables:
--
--   integrity_campaign      one row per run; counters move while it runs, so it is not immutable
--   integrity_finding       one row per incident (MISMATCH / UNREADABLE); evidence, append-only
--   integrity_verification  one row per document: when it was last checked. Scheduling state,
--                           not evidence - it is what lets a sample pick the documents that have
--                           waited longest, and what lets an interrupted campaign resume.

CREATE TABLE IF NOT EXISTS integrity_campaign
(
    id              UUID PRIMARY KEY,
    started_at      TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    finished_at     TIMESTAMP WITH TIME ZONE,
    trigger         VARCHAR(16)  NOT NULL,   -- SCHEDULED | MANUAL
    mode            VARCHAR(16)  NOT NULL,   -- FULL | SAMPLE | FOLDER
    scope_folder_id UUID,
    status          VARCHAR(16)  NOT NULL,   -- RUNNING | COMPLETED | PARTIAL | FAILED
    max_documents   BIGINT,                  -- NULL = no cap on the number of documents
    checked         BIGINT NOT NULL DEFAULT 0,
    matched         BIGINT NOT NULL DEFAULT 0,
    mismatched      BIGINT NOT NULL DEFAULT 0,
    unreadable      BIGINT NOT NULL DEFAULT 0,
    not_ledgered    BIGINT NOT NULL DEFAULT 0,
    failure_reason  TEXT,
    requested_by    VARCHAR(255),
    -- Which API instance is running it, and when it last gave a sign of life. A RUNNING row whose
    -- heartbeat has gone stale belongs to an instance that died: another one takes it over.
    runner_id       UUID,
    heartbeat_at    TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_integrity_campaign_started ON integrity_campaign (started_at DESC);

-- At most one campaign runs at a time, whatever the number of API instances: enforced here, not
-- by an in-memory flag.
CREATE UNIQUE INDEX uq_integrity_campaign_running ON integrity_campaign (status) WHERE status = 'RUNNING';

CREATE TABLE IF NOT EXISTS integrity_finding
(
    id            UUID PRIMARY KEY,
    campaign_id   UUID NOT NULL REFERENCES integrity_campaign (id),
    -- Deliberately NO foreign key to documents(id), like audit_logs.resource_id and
    -- document_integrity.document_id: a finding must outlive the document it is about.
    document_id   UUID NOT NULL,
    storage_path  VARCHAR(1024),
    outcome       VARCHAR(16) NOT NULL,      -- MISMATCH | UNREADABLE
    expected_hash VARCHAR(128),
    actual_hash   VARCHAR(128),
    detail        TEXT,
    detected_at   TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_integrity_finding_campaign ON integrity_finding (campaign_id, detected_at, id);
CREATE INDEX idx_integrity_finding_document ON integrity_finding (document_id);

-- Same treatment as document_integrity: INSERT only, for anyone.
CREATE OR REPLACE FUNCTION prevent_integrity_finding_mutation() RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'Integrity findings are immutable and cannot be modified or deleted';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER integrity_finding_immutable
    BEFORE UPDATE OR DELETE ON integrity_finding
    FOR EACH ROW EXECUTE FUNCTION prevent_integrity_finding_mutation();

CREATE TABLE IF NOT EXISTS integrity_verification
(
    document_id       UUID PRIMARY KEY,
    last_verified_at  TIMESTAMP WITH TIME ZONE NOT NULL,
    last_outcome      VARCHAR(16) NOT NULL,
    last_campaign_id  UUID
);

-- "Oldest verified first" is an index range scan, not a sort of the whole table.
CREATE INDEX idx_integrity_verification_oldest ON integrity_verification (last_verified_at, document_id);
