package org.openfilz.dms.enums;

public enum IntegrityCampaignStatus {
    RUNNING,
    /** Went through its whole scope (or its whole sample). */
    COMPLETED,
    /** Stopped on a limit (duration or number of documents) before the end of its scope. */
    PARTIAL,
    /** Could not go on: database error, or storage that stopped answering. */
    FAILED
}
