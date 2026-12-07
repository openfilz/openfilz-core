package org.openfilz.dms.service.integrity;

import lombok.extern.slf4j.Slf4j;
import org.openfilz.dms.dto.integrity.IntegrityCampaign;
import org.openfilz.dms.dto.integrity.IntegrityCampaignReport;
import org.openfilz.dms.dto.integrity.IntegrityVerification;
import org.openfilz.dms.enums.IntegrityOutcome;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

/**
 * Default {@link IntegrityAlertListener}: logs each event at the severity it deserves, with what
 * to do next. A deployment with a real alerting channel overrides it with a {@code @Primary} bean.
 */
@Slf4j
@Service
public class LoggingIntegrityAlertListener implements IntegrityAlertListener {

    @Override
    public Mono<Void> onIncident(IntegrityCampaign campaign, IntegrityVerification verification) {
        return Mono.fromRunnable(() -> {
            Object source = campaign == null ? "single check" : "campaign " + campaign.id();
            if (verification.outcome() == IntegrityOutcome.MISMATCH) {
                // ERROR, not WARN: the stored bytes are not the ones that were fingerprinted.
                log.error("DOCUMENT INTEGRITY VIOLATION ({}): document {} at '{}' no longer matches its "
                                + "ledger entry (expected {}, actual {}{}). Treat as a security incident: keep "
                                + "the stored object and the database as they are, restore the document from "
                                + "a backup taken before the change, and find out who can write to storage.",
                        source, verification.documentId(), verification.storagePath(),
                        verification.expectedHash(), verification.actualHash(),
                        verification.detail() == null ? "" : "; " + verification.detail());
            } else {
                log.error("DOCUMENT UNREADABLE ({}): document {} at '{}' could not be read back from "
                                + "storage ({}). A record that cannot be produced is lost: check that the "
                                + "object exists and that storage answers, and restore it from a backup "
                                + "if it is gone.",
                        source, verification.documentId(), verification.storagePath(), verification.detail());
            }
        });
    }

    @Override
    public Mono<Void> onCampaignCompleted(IntegrityCampaignReport report) {
        return Mono.fromRunnable(() -> {
            IntegrityCampaign c = report.campaign();
            if (c.hasIncidents()) {
                log.error("Integrity campaign {} ({} {}) ended {} WITH INCIDENTS: {} checked, {} match, "
                                + "{} MISMATCH, {} UNREADABLE, {} not ledgered. The findings are listed by "
                                + "GET /api/v1/audit/integrity/campaigns/{}.",
                        c.id(), c.trigger(), c.mode(), c.status(), c.checked(), c.matched(),
                        c.mismatched(), c.unreadable(), c.notLedgered(), c.id());
            } else {
                log.info("Integrity campaign {} ({} {}) ended {}: {} checked, {} match, {} not ledgered",
                        c.id(), c.trigger(), c.mode(), c.status(), c.checked(), c.matched(), c.notLedgered());
            }
        });
    }

    @Override
    public Mono<Void> onCampaignFailed(IntegrityCampaign campaign, Throwable error) {
        return Mono.fromRunnable(() ->
                // A campaign that could not run verified nothing: not a warning.
                log.error("Integrity campaign {} FAILED after {} documents ({}). The integrity of the "
                                + "documents it did not reach is UNKNOWN until a campaign completes.",
                        campaign.id(), campaign.checked(), campaign.failureReason(), error));
    }
}
