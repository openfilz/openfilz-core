package org.openfilz.dms.enums;

/** Why a recipient's signing link was (re-)issued. Stored on the recipient and on each retired token. */
public enum SignatureLinkReason {
    /** First link: envelope sent, or a sequential recipient's turn came. */
    INVITATION,
    /** Scheduled reminder ({@code SignatureService.sendDueReminders}). */
    REMINDER,
    /** The sender resent the link. */
    RESEND,
    /** The sender copied a fresh link (no e-mail). */
    COPY,
    /** The signer asked for a new link from a replaced one. */
    RENEWAL
}
