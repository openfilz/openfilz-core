package org.openfilz.dms.dto.integrity;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import org.openfilz.dms.enums.IntegrityOutcome;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * The result of checking one document against its integrity ledger entry.
 *
 * @param documentId   the document checked
 * @param storagePath  the object that was read
 * @param outcome      what the comparison showed
 * @param expectedHash the newest ledger fingerprint, {@code null} when the document has none
 * @param actualHash   the fingerprint recomputed from storage, {@code null} when nothing was read
 * @param detail       why the object could not be read, or a note on the comparison
 * @param verifiedAt   when the check ran
 */
@Schema(description = "Result of checking one document against its integrity ledger entry")
@JsonInclude(JsonInclude.Include.NON_NULL)
public record IntegrityVerification(
        UUID documentId,
        String storagePath,
        IntegrityOutcome outcome,
        String expectedHash,
        String actualHash,
        String detail,
        OffsetDateTime verifiedAt) {
}
