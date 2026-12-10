package org.openfilz.dms.scheduler;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.openfilz.dms.config.SignatureProperties;
import org.openfilz.dms.service.SignatureService;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Flips SENT → EXPIRED for e-Sign envelopes past their deadline. Defensive: the public
 * endpoints also reject expired envelopes, but the sweeper makes the status column converge
 * (listings, metrics, audit, webhooks). Self-guards on {@code openfilz.signature.active} at
 * runtime — never a bean condition (native image).
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class SignatureExpirySweeper {

    private final SignatureService service;
    private final SignatureProperties props;

    @Scheduled(cron = "${openfilz.signature.sweep.cron:0 0 * * * ?}")
    public void sweep() {
        if (!props.isActive()) return;
        service.sweepExpired()
                .doOnNext(n -> {
                    if (n > 0) log.info("[e-sign] sweeper expired {} envelope(s)", n);
                })
                .doOnError(err -> log.error("[e-sign] expiry sweeper failed", err))
                .subscribe();
    }

    /**
     * Once a day: forgets the replaced links of envelopes closed (or past their deadline) for
     * longer than {@code openfilz.signature.link-renewal.retention}. Past that, an old link answers
     * like an unknown one. Separate from {@link #sweep}, which runs every few minutes.
     */
    @Scheduled(cron = "${openfilz.signature.link-renewal.purge-cron:0 30 3 * * ?}")
    public void purgeRetiredLinks() {
        if (!props.isActive()) return;
        service.purgeRetiredLinks()
                .doOnNext(n -> {
                    if (n > 0) log.info("[e-sign] purged {} replaced signing link(s)", n);
                })
                .doOnError(err -> log.error("[e-sign] replaced-link purge failed", err))
                .subscribe();
    }
}
