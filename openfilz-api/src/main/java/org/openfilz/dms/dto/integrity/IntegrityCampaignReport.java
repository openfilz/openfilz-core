package org.openfilz.dms.dto.integrity;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/**
 * A campaign with a page of its findings.
 *
 * @param campaign          the campaign and its counters
 * @param findings          a page of incidents, oldest first
 * @param findingsTruncated {@code true} when the campaign has more findings than this page holds
 */
@Schema(description = "An integrity campaign with a page of its findings")
public record IntegrityCampaignReport(
        IntegrityCampaign campaign,
        List<IntegrityFinding> findings,
        boolean findingsTruncated) {
}
