-- e-Sign: a replaced signing link must not read as "invalid or expired".
--
-- Every reminder, resend, link copy, sequential unlock and signer renewal mints a new token for the
-- recipient. The previous token's SHA-256 moves here, so its link can still tell its holder that a
-- newer link was sent (and when, and to which masked address) instead of answering 404. Hashes
-- only, never a raw token. Rows are purged once the envelope has been closed for longer than
-- openfilz.signature.link-renewal.retention (SignatureExpirySweeper.purgeRetiredLinks).
--
-- Idempotent like the other e-Sign migrations: the Enterprise databases share these tables.

CREATE TABLE IF NOT EXISTS signature_retired_token (
    token_hash    VARCHAR(64) PRIMARY KEY,
    recipient_id  UUID        NOT NULL REFERENCES signature_recipient(id) ON DELETE CASCADE,
    retired_at    TIMESTAMPTZ NOT NULL,
    retired_by    VARCHAR(16) NOT NULL    -- INVITATION | REMINDER | RESEND | COPY | RENEWAL
);
CREATE INDEX IF NOT EXISTS idx_sig_retired_recipient ON signature_retired_token(recipient_id);

-- When and why the current link was issued (null on rows older than this migration).
ALTER TABLE signature_recipient ADD COLUMN IF NOT EXISTS token_issued_at  TIMESTAMPTZ;
ALTER TABLE signature_recipient ADD COLUMN IF NOT EXISTS token_issued_by  VARCHAR(16);  -- INVITATION | REMINDER | RESEND | COPY | RENEWAL
-- Signer-requested renewals: throttle over the recipient's whole life, never reset by a new token.
ALTER TABLE signature_recipient ADD COLUMN IF NOT EXISTS link_renew_at    TIMESTAMPTZ;
ALTER TABLE signature_recipient ADD COLUMN IF NOT EXISTS link_renew_count INTEGER NOT NULL DEFAULT 0;
