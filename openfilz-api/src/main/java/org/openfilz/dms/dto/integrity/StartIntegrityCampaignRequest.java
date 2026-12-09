package org.openfilz.dms.dto.integrity;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Min;
import org.openfilz.dms.enums.IntegrityCampaignMode;

import java.util.UUID;

/**
 * What to verify in a campaign started by hand. Every field is optional: with none, the campaign
 * runs in the configured default mode.
 */
@Schema(description = "Scope of an integrity campaign started by hand")
public record StartIntegrityCampaignRequest(
        @Schema(description = "FULL, SAMPLE or FOLDER. Defaults to the configured mode, or FOLDER when folderId is given")
        IntegrityCampaignMode mode,
        @Schema(description = "Folder to verify, sub-folders included. Required by, and only used with, FOLDER")
        UUID folderId,
        @Schema(description = "Stop after this many documents. Defaults to the configured sample size for SAMPLE, no cap otherwise")
        @Min(1)
        Long maxDocuments) {
}
