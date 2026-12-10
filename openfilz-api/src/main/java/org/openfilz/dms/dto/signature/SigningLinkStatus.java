package org.openfilz.dms.dto.signature;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.openfilz.dms.enums.SignatureEnvelopeStatus;
import org.openfilz.dms.enums.SignatureLinkReason;
import org.openfilz.dms.enums.SignatureRecipientStatus;

import java.time.OffsetDateTime;

/**
 * Body of the answers a signing link gets when it can no longer act: {@code 410} for a replaced
 * link ({@link #LINK_REPLACED}) or one whose envelope is closed ({@link #ENVELOPE_CLOSED}), and
 * {@code 429} for a refused renewal ({@link #RENEW_COOLDOWN}, {@link #RENEW_EXHAUSTED}). Only the
 * fields of its reason are set: never the envelope title, the document, the fields, nor the
 * recipient's full address.
 *
 * @param replacedAt        when the link that replaced this one was issued
 * @param replacedBy        why it was issued
 * @param maskedEmail       the recipient's address, masked ({@code s•••@example.com})
 * @param renewable         whether {@code POST /renew} would send a new link
 * @param retryAfterSeconds seconds before a renewal is accepted again (0 = now)
 * @param senderEmail       the sender's address, set whenever the page has no renewal button
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SigningLinkStatus(
        String reason,
        SignatureEnvelopeStatus envelopeStatus,
        SignatureRecipientStatus recipientStatus,
        OffsetDateTime replacedAt,
        SignatureLinkReason replacedBy,
        String maskedEmail,
        Boolean renewable,
        Long retryAfterSeconds,
        String senderEmail
) {
    public static final String LINK_REPLACED = "LINK_REPLACED";
    public static final String ENVELOPE_CLOSED = "ENVELOPE_CLOSED";
    public static final String RENEW_COOLDOWN = "RENEW_COOLDOWN";
    public static final String RENEW_EXHAUSTED = "RENEW_EXHAUSTED";

    public static SigningLinkStatus closed(SignatureEnvelopeStatus envelopeStatus, SignatureRecipientStatus recipientStatus) {
        return new SigningLinkStatus(ENVELOPE_CLOSED, envelopeStatus, recipientStatus, null, null, null, null, null, null);
    }

    public static SigningLinkStatus replaced(OffsetDateTime replacedAt, SignatureLinkReason replacedBy, String maskedEmail,
                                             boolean renewable, long retryAfterSeconds, String senderEmail) {
        return new SigningLinkStatus(LINK_REPLACED, null, null, replacedAt, replacedBy, maskedEmail, renewable,
                retryAfterSeconds, senderEmail);
    }

    public static SigningLinkStatus cooldown(long retryAfterSeconds) {
        return new SigningLinkStatus(RENEW_COOLDOWN, null, null, null, null, null, null, retryAfterSeconds, null);
    }

    public static SigningLinkStatus exhausted(String senderEmail) {
        return new SigningLinkStatus(RENEW_EXHAUSTED, null, null, null, null, null, null, null, senderEmail);
    }
}
