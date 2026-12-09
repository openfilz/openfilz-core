package org.openfilz.dms.exception;

/**
 * A campaign cannot start: one is already running, or campaigns are switched off on this
 * deployment. Mapped to HTTP 409.
 */
public class IntegrityCampaignConflictException extends RuntimeException {

    public IntegrityCampaignConflictException(String message) {
        super(message);
    }
}
