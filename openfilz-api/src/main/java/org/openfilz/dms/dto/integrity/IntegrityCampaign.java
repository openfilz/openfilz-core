package org.openfilz.dms.dto.integrity;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import org.openfilz.dms.enums.IntegrityCampaignMode;
import org.openfilz.dms.enums.IntegrityCampaignStatus;
import org.openfilz.dms.enums.IntegrityCampaignTrigger;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * One integrity campaign and its counters.
 * <p>
 * {@code checked = matched + mismatched + unreadable + notLedgered}. {@code notLedgered} is its
 * own column on purpose: those documents were not verified, and a reader must not take them for
 * documents found intact.
 */
@Schema(description = "An integrity verification campaign and its counters")
@JsonInclude(JsonInclude.Include.NON_NULL)
public record IntegrityCampaign(
        UUID id,
        OffsetDateTime startedAt,
        OffsetDateTime finishedAt,
        IntegrityCampaignTrigger trigger,
        IntegrityCampaignMode mode,
        UUID scopeFolderId,
        IntegrityCampaignStatus status,
        @Schema(description = "Cap on the number of documents, absent when there is none")
        Long maxDocuments,
        long checked,
        long matched,
        long mismatched,
        long unreadable,
        @Schema(description = "Documents with no ledger entry: not verified, and not counted as intact")
        long notLedgered,
        String failureReason,
        String requestedBy) {

    /** Whether the campaign recorded at least one incident. */
    public boolean hasIncidents() {
        return mismatched > 0 || unreadable > 0;
    }
}
