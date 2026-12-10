package org.openfilz.dms.repository;

import org.openfilz.dms.entity.SignatureRecipient;
import org.openfilz.dms.enums.SignatureRecipientStatus;
import org.springframework.data.r2dbc.repository.Modifying;
import org.springframework.data.r2dbc.repository.Query;
import org.springframework.data.repository.reactive.ReactiveCrudRepository;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.UUID;

public interface SignatureRecipientRepository extends ReactiveCrudRepository<SignatureRecipient, UUID> {

    Flux<SignatureRecipient> findByEnvelopeIdOrderByOrderIndexAscSortOrderAscIdAsc(UUID envelopeId);

    /** Every recipient of a page of envelopes, in one statement — see {@code SignatureServiceImpl.loadDtos}. */
    Flux<SignatureRecipient> findByEnvelopeIdInOrderByOrderIndexAscSortOrderAscIdAsc(Collection<UUID> envelopeIds);

    /** Token lookup: the only authenticator for tokenized links (revoked tokens are refused by the service). */
    Mono<SignatureRecipient> findByTokenHash(String tokenHash);

    /**
     * Reserves one OTP verification attempt atomically: the increment and the cap check are a
     * single conditional UPDATE, so parallel guesses can never exceed {@code max} together —
     * each of them either gets a slot (1 row) or is refused (0 rows). Runs in its own
     * statement, outside the caller's transaction, so a wrong guess keeps its slot consumed.
     */
    @Modifying
    @Query("""
           UPDATE signature_recipient
              SET otp_attempts = otp_attempts + 1
            WHERE id = :id AND otp_hash IS NOT NULL AND otp_attempts < :max
           """)
    Mono<Integer> reserveOtpAttempt(UUID id, int max);

    /**
     * Issues a new one-time code under the request throttle in one conditional UPDATE: no code
     * is written when the lifetime cap ({@code maxRequests}) is reached or when the previous
     * code was issued after {@code notBefore} (cooldown). 0 rows = refused.
     */
    @Modifying
    @Query("""
           UPDATE signature_recipient
              SET otp_hash = :otpHash, otp_expires_at = :expiresAt, otp_attempts = 0, otp_verified_at = NULL,
                  otp_requested_at = :now, otp_request_count = otp_request_count + 1
            WHERE id = :id AND otp_request_count < :maxRequests
              AND (otp_requested_at IS NULL OR otp_requested_at <= :notBefore)
           """)
    Mono<Integer> issueOtp(UUID id, String otpHash, OffsetDateTime expiresAt, OffsetDateTime now,
                           OffsetDateTime notBefore, int maxRequests);

    /**
     * Keeps the hash of a link that a newer one replaced, so the old link can say so instead of
     * answering 404. {@code ON CONFLICT DO NOTHING}: two concurrent rotations of the same recipient
     * retire the same hash, and the second one must not fail its transaction on the primary key.
     */
    @Modifying
    @Query("""
           INSERT INTO signature_retired_token (token_hash, recipient_id, retired_at, retired_by)
           VALUES (:tokenHash, :recipientId, :retiredAt, :retiredBy)
           ON CONFLICT (token_hash) DO NOTHING
           """)
    Mono<Integer> retireToken(String tokenHash, UUID recipientId, OffsetDateTime retiredAt, String retiredBy);

    /** The recipient a replaced (retired) link belonged to. Never used to authorise an action. */
    @Query("""
           SELECT r.* FROM signature_recipient r
             JOIN signature_retired_token t ON t.recipient_id = r.id
            WHERE t.token_hash = :tokenHash
           """)
    Mono<SignatureRecipient> findByRetiredTokenHash(String tokenHash);

    /**
     * Reserves one signer-requested link renewal under its throttle, in one conditional UPDATE
     * (same pattern as {@link #issueOtp}): refused (0 rows) when the lifetime cap is reached or the
     * previous renewal happened after {@code notBefore}. Runs on its own, outside the caller's
     * transaction: a renewal that fails afterwards stays counted. The only writer of the two
     * columns: {@code save} leaves them alone (read-only on the entity).
     */
    @Modifying
    @Query("""
           UPDATE signature_recipient
              SET link_renew_at = :now, link_renew_count = link_renew_count + 1
            WHERE id = :id AND link_renew_count < :max
              AND (link_renew_at IS NULL OR link_renew_at <= :notBefore)
           """)
    Mono<Integer> reserveLinkRenewal(UUID id, int max, OffsetDateTime notBefore, OffsetDateTime now);

    /**
     * Forgets the replaced links of envelopes closed (or past their deadline) before {@code cutoff}:
     * one statement, no row loaded. Safe to run from several replicas at once.
     */
    @Modifying
    @Query("""
           DELETE FROM signature_retired_token t
            USING signature_recipient r, signature_envelope e
            WHERE t.recipient_id = r.id AND r.envelope_id = e.id
              AND ((e.status <> 'SENT' AND e.updated_at < :cutoff)
                   OR (e.status = 'SENT' AND e.expires_at < :cutoff))
           """)
    Mono<Long> purgeRetiredTokens(OffsetDateTime cutoff);

    /** Kills every signing link of an envelope — called when it reaches a terminal state. */
    @Modifying
    @Query("UPDATE signature_recipient SET token_revoked = TRUE WHERE envelope_id = :envelopeId")
    Mono<Integer> revokeTokens(UUID envelopeId);

    /** "Waiting for my signature" — matched by email so it works for internal and external users alike. */
    Flux<SignatureRecipient> findByRecipientEmailAndStatusInOrderByIdDesc(
            String recipientEmail, Collection<SignatureRecipientStatus> statuses);
}
