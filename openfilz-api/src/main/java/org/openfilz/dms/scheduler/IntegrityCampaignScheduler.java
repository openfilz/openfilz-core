package org.openfilz.dms.scheduler;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.openfilz.dms.enums.IntegrityCampaignTrigger;
import org.openfilz.dms.exception.IntegrityCampaignConflictException;
import org.openfilz.dms.service.integrity.IntegrityCampaignService;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * Starts the scheduled integrity campaign, and resumes one that a stopped instance left behind.
 * <p>
 * No bean condition: the component is always there and each tick asks the service whether
 * campaigns are on. A bean condition would be settled when a native image is built, and the
 * switch could then not be flipped per deployment. When campaigns are off a tick is one boolean
 * test: no query, no storage read.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class IntegrityCampaignScheduler {

    private final IntegrityCampaignService campaignService;

    @Scheduled(cron = "${openfilz.integrity.campaign.cron:0 30 2 * * *}")
    public void runScheduledCampaign() {
        if (!campaignService.isActive()) {
            return;
        }
        campaignService.run(IntegrityCampaignTrigger.SCHEDULED, null)
                .onErrorResume(IntegrityCampaignConflictException.class, conflict -> {
                    // Another instance took this tick, or a long campaign is still going: both fine.
                    log.info("Scheduled integrity campaign not started: {}", conflict.getMessage());
                    return Mono.empty();
                })
                .subscribe(null, error -> log.error("Scheduled integrity campaign could not start - the "
                        + "integrity of the documents is UNKNOWN until a campaign completes", error));
    }

    @Scheduled(initialDelayString = "${openfilz.integrity.campaign.recovery-interval:PT5M}",
            fixedDelayString = "${openfilz.integrity.campaign.recovery-interval:PT5M}")
    public void resumeInterruptedCampaign() {
        if (!campaignService.isActive()) {
            return;
        }
        campaignService.resumeInterrupted()
                .subscribe(null, error -> log.error("Could not look for an interrupted integrity campaign", error));
    }
}
