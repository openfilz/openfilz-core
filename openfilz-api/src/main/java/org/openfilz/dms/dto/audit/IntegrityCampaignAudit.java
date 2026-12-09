package org.openfilz.dms.dto.audit;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonTypeName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.util.UUID;

/**
 * What an integrity campaign found, written to the audit trail when it ends: the verification is
 * itself part of the tamper-evident record, not only a row in a table of its own.
 */
@JsonTypeName(AuditLogDetails.INTEGRITY_CAMPAIGN)
@Getter
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(description = AuditLogDetails.DISCRIMINATOR + "=" + AuditLogDetails.INTEGRITY_CAMPAIGN)
public class IntegrityCampaignAudit extends AuditLogDetails {

    @Schema(description = "SCHEDULED or MANUAL")
    private String trigger;

    @Schema(description = "FULL, SAMPLE or FOLDER")
    private String mode;

    @Schema(description = "Folder the campaign was limited to, for FOLDER")
    private UUID scopeFolderId;

    @Schema(description = "COMPLETED, PARTIAL or FAILED")
    private String status;

    @Schema(description = "Documents looked at")
    private long checked;

    @Schema(description = "Documents whose bytes match the ledger")
    private long matched;

    @Schema(description = "Documents whose bytes differ from the ledger")
    private long mismatched;

    @Schema(description = "Documents whose bytes could not be read")
    private long unreadable;

    @Schema(description = "Documents with no ledger entry, not verified")
    private long notLedgered;

    @Schema(description = "Why the campaign failed, when it did")
    private String failureReason;
}
