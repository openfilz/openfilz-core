package org.openfilz.dms.enums;

/**
 * What comparing a document's stored bytes with its integrity ledger entry showed.
 * <p>
 * Four outcomes, and the last two are not noise around the first two. {@link #NOT_LEDGERED} is
 * neither a success nor a failure: nothing was ever promised about that document, so it is
 * counted on its own. Folding it into {@link #MATCH} would inflate a clean report with documents
 * nobody fingerprinted; folding it into {@link #MISMATCH} would bury real incidents under false
 * ones on any deployment older than the ledger.
 */
public enum IntegrityOutcome {
    /** The bytes are what the ledger says. */
    MATCH,
    /** The bytes changed under the ledger. An incident. */
    MISMATCH,
    /** The object is gone or storage refused it. An incident: a record that cannot be produced is lost. */
    UNREADABLE,
    /** No ledger entry: the document predates the ledger, or checksums were off when it was written. */
    NOT_LEDGERED;

    /** Whether this outcome is recorded as a finding and raised to the alert listener. */
    public boolean isIncident() {
        return this == MISMATCH || this == UNREADABLE;
    }
}
