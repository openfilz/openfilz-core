package org.openfilz.dms.service.integrity;

import lombok.extern.slf4j.Slf4j;
import org.openfilz.dms.config.IntegrityCampaignProperties;
import org.openfilz.dms.dto.audit.IntegrityCampaignAudit;
import org.openfilz.dms.dto.integrity.IntegrityCampaign;
import org.openfilz.dms.dto.integrity.IntegrityCampaignReport;
import org.openfilz.dms.dto.integrity.IntegrityVerification;
import org.openfilz.dms.dto.integrity.StartIntegrityCampaignRequest;
import org.openfilz.dms.enums.AuditAction;
import org.openfilz.dms.enums.DocumentType;
import org.openfilz.dms.enums.IntegrityCampaignMode;
import org.openfilz.dms.enums.IntegrityCampaignStatus;
import org.openfilz.dms.enums.IntegrityCampaignTrigger;
import org.openfilz.dms.enums.IntegrityOutcome;
import org.openfilz.dms.exception.DocumentNotFoundException;
import org.openfilz.dms.exception.IntegrityCampaignConflictException;
import org.openfilz.dms.repository.DocumentRepository;
import org.openfilz.dms.security.WormPolicy;
import org.openfilz.dms.service.AuditService;
import org.openfilz.dms.service.integrity.IntegrityCampaignStore.Candidate;
import org.openfilz.dms.utils.UserInfoService;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Default {@link IntegrityCampaignService}.
 *
 * <h2>How a run stays bounded</h2>
 * Documents are taken a batch at a time ({@code batch-size}) by keyset queries, checked with a
 * small fixed concurrency, and each check is written in its own short transaction; the runner
 * then pauses ({@code batch-pause}) before the next batch. Nothing is ever held for the whole
 * holding: no list of all documents, no long transaction. A run stops on {@code max-duration},
 * on its document cap, or when storage stops answering.
 *
 * <h2>Order, and why a restart loses nothing</h2>
 * Every mode takes the files never verified first, then the files verified longest ago, and only
 * those last verified before the campaign started. The position of a campaign is therefore not a
 * cursor to save: it is the content of {@code integrity_verification}, which each check updates.
 * A campaign interrupted by a restart is still RUNNING in the database with a heartbeat that goes
 * stale; an instance takes it over ({@link #resumeInterrupted()}) and the same queries hand it
 * exactly the documents it had not reached. A FULL campaign that ends PARTIAL is continued the
 * same way by the next one.
 */
@Slf4j
@Service
public class IntegrityCampaignServiceImpl implements IntegrityCampaignService, UserInfoService {

    /** Findings handed to the alert listener with the report; the rest stay readable through the API. */
    static final int REPORT_FINDINGS = 100;

    private static final int MAX_REASON_LENGTH = 1000;

    private final IntegrityCampaignStore store;
    private final IntegrityVerificationService verificationService;
    private final IntegrityAlertListener alertListener;
    private final AuditService auditService;
    private final DocumentRepository documentRepository;
    private final WormPolicy wormPolicy;
    private final IntegrityCampaignProperties properties;

    /** Identifies this API instance as the owner of the campaigns it runs. */
    private final UUID runnerId = UUID.randomUUID();

    public IntegrityCampaignServiceImpl(IntegrityCampaignStore store,
                                        IntegrityVerificationService verificationService,
                                        IntegrityAlertListener alertListener,
                                        AuditService auditService,
                                        DocumentRepository documentRepository,
                                        WormPolicy wormPolicy,
                                        IntegrityCampaignProperties properties) {
        this.store = store;
        this.verificationService = verificationService;
        this.alertListener = alertListener;
        this.auditService = auditService;
        this.documentRepository = documentRepository;
        this.wormPolicy = wormPolicy;
        this.properties = properties;
    }

    @Override
    public boolean isActive() {
        return properties.isActive(wormPolicy.isEnforced());
    }

    @Override
    public Mono<IntegrityCampaign> start(IntegrityCampaignTrigger trigger, StartIntegrityCampaignRequest request) {
        return register(trigger, request)
                .doOnNext(campaign -> execute(campaign)
                        // execute() never errors; this is the last line of defence, not a path.
                        .subscribe(null, error -> log.error("Integrity campaign {} ended unexpectedly", campaign.id(), error)));
    }

    @Override
    public Mono<IntegrityCampaign> run(IntegrityCampaignTrigger trigger, StartIntegrityCampaignRequest request) {
        return register(trigger, request).flatMap(this::execute);
    }

    @Override
    public Mono<IntegrityCampaign> resumeInterrupted() {
        if (!isActive()) {
            return Mono.empty();
        }
        return store.claimStale(properties.getStaleAfter(), runnerId)
                .doOnNext(campaign -> log.warn("Resuming integrity campaign {} left running by a stopped instance "
                        + "({} documents already checked)", campaign.id(), campaign.checked()))
                .flatMap(this::execute);
    }

    @Override
    public Flux<IntegrityCampaign> recent(int limit) {
        return store.findRecent(limit);
    }

    @Override
    public Mono<IntegrityCampaignReport> report(UUID campaignId, int findingsLimit, long findingsOffset) {
        return store.findById(campaignId)
                .switchIfEmpty(Mono.error(() -> new DocumentNotFoundException("Integrity campaign not found : " + campaignId)))
                .flatMap(campaign -> toReport(campaign, findingsLimit, findingsOffset));
    }

    private Mono<IntegrityCampaignReport> toReport(IntegrityCampaign campaign, int limit, long offset) {
        // One row more than asked: enough to say whether there is a next page.
        return store.findFindings(campaign.id(), limit + 1, offset).collectList()
                .map(findings -> findings.size() > limit
                        ? new IntegrityCampaignReport(campaign, List.copyOf(findings.subList(0, limit)), true)
                        : new IntegrityCampaignReport(campaign, findings, false));
    }

    // ------------------------------------------------------------------ registration

    private Mono<IntegrityCampaign> register(IntegrityCampaignTrigger trigger, StartIntegrityCampaignRequest request) {
        if (!isActive()) {
            return Mono.error(new IntegrityCampaignConflictException("Integrity campaigns are not enabled on this server"));
        }
        UUID folderId = request == null ? null : request.folderId();
        IntegrityCampaignMode mode = request == null || request.mode() == null
                ? (folderId != null ? IntegrityCampaignMode.FOLDER : defaultMode())
                : request.mode();
        if (mode == IntegrityCampaignMode.FOLDER && folderId == null) {
            return Mono.error(new IllegalArgumentException("folderId is required for a FOLDER campaign"));
        }
        if (mode != IntegrityCampaignMode.FOLDER && folderId != null) {
            return Mono.error(new IllegalArgumentException("folderId is only accepted for a FOLDER campaign"));
        }
        Long requestedCap = request == null ? null : request.maxDocuments();
        if (requestedCap != null && requestedCap < 1) {
            return Mono.error(new IllegalArgumentException("maxDocuments must be at least 1"));
        }
        Long maxDocuments = requestedCap != null ? requestedCap
                : mode == IntegrityCampaignMode.SAMPLE ? Long.valueOf(Math.max(1, properties.getMaxDocuments()))
                : null;

        Mono<Void> scopeExists = folderId == null ? Mono.empty()
                : documentRepository.existsByIdAndTypeAndActive(folderId, DocumentType.FOLDER, true)
                .flatMap(exists -> exists ? Mono.<Void>empty()
                        : Mono.error(new DocumentNotFoundException(DocumentType.FOLDER, folderId)));

        return scopeExists.then(Mono.defer(() -> trigger == IntegrityCampaignTrigger.MANUAL
                        ? getConnectedUserEmail() : Mono.just("scheduler")))
                .flatMap(requestedBy -> store.create(UUID.randomUUID(), trigger, mode, folderId, maxDocuments, requestedBy, runnerId))
                .doOnNext(campaign -> log.info("Integrity campaign {} started ({} {}{}{})", campaign.id(), trigger, mode,
                        folderId == null ? "" : ", folder " + folderId,
                        maxDocuments == null ? "" : ", at most " + maxDocuments + " documents"));
    }

    /** The configured mode; FOLDER needs a folder, so it cannot be a default. */
    private IntegrityCampaignMode defaultMode() {
        IntegrityCampaignMode mode = properties.getMode();
        return mode == null || mode == IntegrityCampaignMode.FOLDER ? IntegrityCampaignMode.SAMPLE : mode;
    }

    // ------------------------------------------------------------------ execution

    /** How a run ended. {@code status == null} means the campaign was taken over: nothing to close. */
    private record End(IntegrityCampaignStatus status, String reason, Throwable error) {
        static final End ABANDONED = new End(null, null, null);
    }

    /** Position and verdict of one run. Lives only as long as the run. */
    private final class Run {
        final IntegrityCampaign campaign;
        final OffsetDateTime deadline;
        final AtomicLong checked;
        final AtomicInteger consecutiveUnreadable = new AtomicInteger();
        volatile boolean oldestPhase;
        volatile boolean exhausted;
        volatile boolean lostOwnership;
        volatile boolean storageDown;
        volatile Throwable failure;
        volatile UUID afterId;
        volatile OffsetDateTime afterVerifiedAt;
        volatile End end;

        Run(IntegrityCampaign campaign) {
            this.campaign = campaign;
            this.checked = new AtomicLong(campaign.checked());
            // Counted from this run, not from the campaign's start: a campaign resumed after a
            // long stop still gets its window.
            this.deadline = OffsetDateTime.now().plus(properties.getMaxDuration());
        }

        long remaining() {
            Long cap = campaign.maxDocuments();
            return cap == null ? Long.MAX_VALUE : Math.max(0, cap - checked.get());
        }

        /** Sets {@link #end} when the run is over; leaves it null to go on with another batch. */
        void decide() {
            boolean sample = campaign.mode() == IntegrityCampaignMode.SAMPLE;
            if (lostOwnership) {
                end = End.ABANDONED;
            } else if (failure != null) {
                end = new End(IntegrityCampaignStatus.FAILED, describe(failure), failure);
            } else if (storageDown) {
                end = new End(IntegrityCampaignStatus.FAILED, properties.getMaxConsecutiveUnreadable()
                        + " documents in a row could not be read: storage is not answering", null);
            } else if (exhausted) {
                end = new End(IntegrityCampaignStatus.COMPLETED, null, null);
            } else if (remaining() == 0) {
                // The sample is the whole job of a SAMPLE; for the others the cap cut the scope short.
                end = new End(sample ? IntegrityCampaignStatus.COMPLETED : IntegrityCampaignStatus.PARTIAL, null, null);
            } else if (OffsetDateTime.now().isAfter(deadline)) {
                end = new End(IntegrityCampaignStatus.PARTIAL, null, null);
            }
        }
    }

    /**
     * Runs a registered (or taken over) campaign to its end, closes it, writes the audit entry and
     * tells the alert listener. Never errors: whatever happens ends up as the campaign's status.
     */
    Mono<IntegrityCampaign> execute(IntegrityCampaign campaign) {
        Run run = new Run(campaign);
        return Mono.defer(() -> {
            // Sign of life while a long document is being read, so the campaign is not taken for dead.
            Duration beat = properties.getStaleAfter().dividedBy(5);
            Disposable heartbeat = Flux.interval(beat.isZero() || beat.isNegative() ? Duration.ofSeconds(1) : beat)
                    .concatMap(_ -> store.heartbeat(campaign.id(), runnerId)
                            .doOnNext(owned -> {
                                if (!owned) {
                                    run.lostOwnership = true;
                                }
                            })
                            .onErrorResume(_ -> Mono.empty()))
                    .subscribe();
            return Mono.defer(() -> batch(run))
                    .repeat(() -> run.end == null)
                    .then(Mono.fromSupplier(() -> run.end))
                    .onErrorResume(error -> Mono.just(new End(IntegrityCampaignStatus.FAILED, describe(error), error)))
                    .doFinally(_ -> heartbeat.dispose());
        }).flatMap(end -> close(campaign, end));
    }

    /** One batch: select, check, decide, and pause when there is more to do. */
    private Mono<Void> batch(Run run) {
        int limit = (int) Math.min(properties.effectiveBatchSize(), run.remaining());
        if (limit <= 0) {
            run.decide();
            return Mono.empty();
        }
        UUID scope = run.campaign.scopeFolderId();
        Flux<Candidate> candidates = run.oldestPhase
                ? store.nextOldestVerified(scope, run.campaign.startedAt(), run.afterVerifiedAt, run.afterId, limit)
                : store.nextNeverVerified(scope, run.afterId, limit);
        return candidates.collectList()
                .flatMap(documents -> {
                    advance(run, documents, limit);
                    return Flux.fromIterable(documents)
                            .flatMap(candidate -> check(run, candidate), properties.effectiveConcurrency())
                            .then();
                })
                .then(Mono.defer(() -> {
                    run.decide();
                    return run.end == null ? Mono.delay(properties.getBatchPause()).then() : Mono.empty();
                }));
    }

    /** Moves the position past this batch, and from the first phase to the second, then to the end. */
    private void advance(Run run, List<Candidate> documents, int limit) {
        if (!documents.isEmpty()) {
            Candidate last = documents.getLast();
            run.afterId = last.documentId();
            run.afterVerifiedAt = last.lastVerifiedAt();
        }
        if (documents.size() < limit) {
            if (run.oldestPhase) {
                run.exhausted = true;
            } else {
                run.oldestPhase = true;
                run.afterId = null;
                run.afterVerifiedAt = null;
            }
        }
    }

    private Mono<Void> check(Run run, Candidate candidate) {
        if (run.lostOwnership || run.failure != null || run.storageDown) {
            return Mono.empty();
        }
        return verificationService.verify(candidate.documentId(), candidate.storagePath())
                .flatMap(verification -> store.recordCheck(run.campaign.id(), runnerId, verification)
                        .flatMap(owned -> {
                            if (!owned) {
                                run.lostOwnership = true;
                                return Mono.<Void>empty();
                            }
                            run.checked.incrementAndGet();
                            trackStorage(run, verification.outcome());
                            return verification.outcome().isIncident() ? raise(run.campaign, verification) : Mono.<Void>empty();
                        }))
                // The ledger or the campaign tables could not be read or written: going on would
                // produce a report nobody can trust. One unreadable *document* never comes here.
                .onErrorResume(error -> {
                    run.failure = error;
                    return Mono.empty();
                });
    }

    private void trackStorage(Run run, IntegrityOutcome outcome) {
        if (outcome == IntegrityOutcome.UNREADABLE) {
            int limit = properties.getMaxConsecutiveUnreadable();
            if (run.consecutiveUnreadable.incrementAndGet() >= limit && limit > 0) {
                run.storageDown = true;
            }
        } else if (outcome != IntegrityOutcome.NOT_LEDGERED) {
            // Only a document actually read back says storage is answering.
            run.consecutiveUnreadable.set(0);
        }
    }

    /** The finding is already in the database: a listener that fails loses nothing. */
    private Mono<Void> raise(IntegrityCampaign campaign, IntegrityVerification verification) {
        return Mono.defer(() -> alertListener.onIncident(campaign, verification))
                .onErrorResume(error -> {
                    log.error("Integrity alert listener failed on document {}", verification.documentId(), error);
                    return Mono.empty();
                });
    }

    // ------------------------------------------------------------------ closing

    private Mono<IntegrityCampaign> close(IntegrityCampaign campaign, End end) {
        if (end.status() == null) {
            log.warn("Integrity campaign {} was taken over by another instance; this one stops", campaign.id());
            return store.findById(campaign.id()).defaultIfEmpty(campaign);
        }
        return store.finish(campaign.id(), runnerId, end.status(), end.reason())
                .flatMap(finished -> journal(finished)
                        .then(notify(finished, end))
                        .then(housekeeping(finished))
                        .thenReturn(finished))
                // Empty: someone else closed it between the last check and now.
                .switchIfEmpty(Mono.defer(() -> store.findById(campaign.id()).defaultIfEmpty(campaign)))
                .onErrorResume(error -> {
                    log.error("Integrity campaign {} could not be closed; it stays RUNNING until an instance "
                            + "takes it over", campaign.id(), error);
                    return Mono.just(campaign);
                });
    }

    /** The campaign itself goes into the audit trail, with its counts. */
    private Mono<Void> journal(IntegrityCampaign c) {
        IntegrityCampaignAudit details = new IntegrityCampaignAudit(c.trigger().name(), c.mode().name(),
                c.scopeFolderId(), c.status().name(), c.checked(), c.matched(), c.mismatched(), c.unreadable(),
                c.notLedgered(), c.failureReason());
        return Mono.defer(() -> auditService.logAction(AuditAction.INTEGRITY_CAMPAIGN, null, c.id(), details))
                .onErrorResume(error -> {
                    log.error("Integrity campaign {} could not be written to the audit trail", c.id(), error);
                    return Mono.empty();
                });
    }

    private Mono<Void> notify(IntegrityCampaign finished, End end) {
        Mono<Void> call = finished.status() == IntegrityCampaignStatus.FAILED
                ? Mono.defer(() -> alertListener.onCampaignFailed(finished, end.error()))
                : toReport(finished, REPORT_FINDINGS, 0).flatMap(alertListener::onCampaignCompleted);
        return call.onErrorResume(error -> {
            log.error("Integrity alert listener failed at the end of campaign {}", finished.id(), error);
            return Mono.empty();
        });
    }

    /** After a full pass that reached the end, forget the "last verified" rows of deleted documents. */
    private Mono<Void> housekeeping(IntegrityCampaign finished) {
        if (finished.mode() != IntegrityCampaignMode.FULL || finished.status() != IntegrityCampaignStatus.COMPLETED) {
            return Mono.empty();
        }
        return store.deleteOrphanVerifications().then().onErrorResume(error -> {
            log.warn("Integrity campaign {}: housekeeping of the verification index failed", finished.id(), error);
            return Mono.empty();
        });
    }

    private static String describe(Throwable error) {
        String text = error.getClass().getSimpleName() + (error.getMessage() == null ? "" : ": " + error.getMessage());
        return text.length() > MAX_REASON_LENGTH ? text.substring(0, MAX_REASON_LENGTH) : text;
    }
}
