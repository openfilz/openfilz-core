package org.openfilz.dms.service.integrity;

import org.openfilz.dms.dto.integrity.IntegrityCampaign;
import org.openfilz.dms.dto.integrity.IntegrityCampaignReport;
import org.openfilz.dms.dto.integrity.IntegrityVerification;
import reactor.core.publisher.Mono;

/**
 * Seam notified of what the integrity campaigns find.
 * <p>
 * A document whose bytes no longer match the ledger, or that can no longer be read, is an
 * incident and not a statistic. The default implementation, {@link LoggingIntegrityAlertListener},
 * logs it at a severity that says so; a deployment that has somewhere to raise an alarm
 * (notification, webhook, SIEM) supplies its own {@code @Primary} bean.
 * <p>
 * Implementations MUST NOT throw. A campaign treats a failing listener as non-fatal in any case:
 * the finding is written to the database before the listener is called, so an alert channel that
 * is down never loses it.
 */
public interface IntegrityAlertListener {

    /**
     * Called once per incident, as it is found: a {@code MISMATCH} or an {@code UNREADABLE}
     * document. Never called for {@code MATCH} or {@code NOT_LEDGERED}.
     *
     * @param campaign     the campaign that found it, {@code null} for a single-document check
     * @param verification the check, with both fingerprints when there are two
     */
    Mono<Void> onIncident(IntegrityCampaign campaign, IntegrityVerification verification);

    /**
     * Called when a campaign ends as {@code COMPLETED} or {@code PARTIAL}, with or without
     * incidents.
     *
     * @param report the campaign with its counters and the first of its findings
     */
    Mono<Void> onCampaignCompleted(IntegrityCampaignReport report);

    /**
     * Called when a campaign ends as {@code FAILED}. A verification that could not run is not a
     * clean verification: it must not pass silently.
     *
     * @param campaign the campaign, with what it had counted before failing
     * @param error    what stopped it, {@code null} when only the stored reason is known
     */
    Mono<Void> onCampaignFailed(IntegrityCampaign campaign, Throwable error);
}
