package org.openfilz.dms.scheduler;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.openfilz.dms.enums.IntegrityCampaignTrigger;
import org.openfilz.dms.exception.IntegrityCampaignConflictException;
import org.openfilz.dms.service.integrity.IntegrityCampaignService;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class IntegrityCampaignSchedulerTest {

    @Mock
    private IntegrityCampaignService campaignService;

    private IntegrityCampaignScheduler scheduler;

    @BeforeEach
    void setUp() {
        scheduler = new IntegrityCampaignScheduler(campaignService);
    }

    @Test
    void whenCampaignsAreOffATickDoesNothing() {
        when(campaignService.isActive()).thenReturn(false);

        scheduler.runScheduledCampaign();
        scheduler.resumeInterruptedCampaign();

        verify(campaignService, never()).run(any(), any());
        verify(campaignService, never()).resumeInterrupted();
    }

    @Test
    void whenOnTheTickRunsAScheduledCampaignWithTheConfiguredDefaults() {
        when(campaignService.isActive()).thenReturn(true);
        when(campaignService.run(IntegrityCampaignTrigger.SCHEDULED, null)).thenReturn(Mono.empty());

        scheduler.runScheduledCampaign();

        verify(campaignService).run(IntegrityCampaignTrigger.SCHEDULED, null);
    }

    @Test
    void aCampaignAlreadyRunningOrAnErrorNeverEscapesTheTick() {
        when(campaignService.isActive()).thenReturn(true);
        when(campaignService.run(IntegrityCampaignTrigger.SCHEDULED, null))
                .thenReturn(Mono.error(new IntegrityCampaignConflictException("already running")))
                .thenReturn(Mono.error(new IllegalStateException("database down")));
        when(campaignService.resumeInterrupted()).thenReturn(Mono.error(new IllegalStateException("database down")));

        assertThatCode(() -> {
            scheduler.runScheduledCampaign();
            scheduler.runScheduledCampaign();
            scheduler.resumeInterruptedCampaign();
        }).doesNotThrowAnyException();
    }
}
