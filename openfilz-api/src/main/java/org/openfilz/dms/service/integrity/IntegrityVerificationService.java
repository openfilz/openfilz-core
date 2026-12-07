package org.openfilz.dms.service.integrity;

import org.openfilz.dms.dto.integrity.IntegrityVerification;
import reactor.core.publisher.Mono;

import java.util.UUID;

/**
 * Checks one document against the append-only integrity ledger: reads its newest ledger entry,
 * recomputes the fingerprint from storage and compares the two.
 * <p>
 * This is the unit of work of a campaign, and it stands on its own: it is what an operator calls
 * when a single document is disputed. It only ever reads; it never changes a document, its
 * metadata or the ledger.
 */
public interface IntegrityVerificationService {

    /**
     * Verifies a file by id.
     *
     * @return the verification, or an error when no active file has this id
     */
    Mono<IntegrityVerification> verify(UUID documentId);

    /**
     * Verifies a file whose storage path the caller already holds (a campaign reads it with the
     * id). Never fails on the document's account: an object that cannot be read is an outcome,
     * not an error. An error here means the ledger itself could not be read.
     */
    Mono<IntegrityVerification> verify(UUID documentId, String storagePath);
}
