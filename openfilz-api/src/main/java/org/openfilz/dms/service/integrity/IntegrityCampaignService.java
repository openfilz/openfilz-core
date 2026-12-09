package org.openfilz.dms.service.integrity;

import org.openfilz.dms.dto.integrity.IntegrityCampaign;
import org.openfilz.dms.dto.integrity.IntegrityCampaignReport;
import org.openfilz.dms.dto.integrity.StartIntegrityCampaignRequest;
import org.openfilz.dms.enums.IntegrityCampaignTrigger;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.UUID;

/**
 * Integrity verification campaigns: walk a set of documents, check each against the integrity
 * ledger, keep a report, raise what is wrong.
 * <p>
 * One campaign at a time per deployment. A campaign reads documents and writes only its own
 * tables and one audit entry: it never changes a document.
 */
public interface IntegrityCampaignService {

    /** Whether campaigns are switched on for this deployment (read at call time). */
    boolean isActive();

    /**
     * Starts a campaign and returns as soon as it is registered; the work goes on in the
     * background.
     *
     * @param request scope, {@code null} for the configured defaults
     * @return the campaign, RUNNING; an error when campaigns are off, when one is already running,
     * or when the scope is not valid
     */
    Mono<IntegrityCampaign> start(IntegrityCampaignTrigger trigger, StartIntegrityCampaignRequest request);

    /** Same as {@link #start}, but completes when the campaign has ended, with its final state. */
    Mono<IntegrityCampaign> run(IntegrityCampaignTrigger trigger, StartIntegrityCampaignRequest request);

    /**
     * Takes over and finishes a campaign that an instance left RUNNING when it stopped, if there
     * is one. Empty when there is nothing to resume or campaigns are off.
     */
    Mono<IntegrityCampaign> resumeInterrupted();

    /** The most recent campaigns, newest first. */
    Flux<IntegrityCampaign> recent(int limit);

    /** A campaign with a page of its findings; an error when it does not exist. */
    Mono<IntegrityCampaignReport> report(UUID campaignId, int findingsLimit, long findingsOffset);
}
