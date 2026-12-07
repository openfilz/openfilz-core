package org.openfilz.dms.dto.integrity;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import org.openfilz.dms.enums.IntegrityOutcome;

import java.time.OffsetDateTime;
import java.util.UUID;

/** One incident recorded by a campaign: a document whose bytes changed, or could not be read. */
@Schema(description = "One incident recorded by an integrity campaign (MISMATCH or UNREADABLE)")
@JsonInclude(JsonInclude.Include.NON_NULL)
public record IntegrityFinding(
        UUID id,
        UUID campaignId,
        UUID documentId,
        String storagePath,
        IntegrityOutcome outcome,
        String expectedHash,
        String actualHash,
        String detail,
        OffsetDateTime detectedAt) {
}
