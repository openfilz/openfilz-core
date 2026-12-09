package org.openfilz.dms.service.integrity;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.openfilz.dms.config.IntegrityCampaignProperties;
import org.openfilz.dms.dto.audit.IntegrityCampaignAudit;
import org.openfilz.dms.dto.integrity.IntegrityCampaign;
import org.openfilz.dms.dto.integrity.IntegrityCampaignReport;
import org.openfilz.dms.dto.integrity.IntegrityFinding;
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
import org.openfilz.dms.service.AuditService;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The campaign runner against an in-memory stand-in for its tables: what stops a run, what does
 * not, and what a finished campaign leaves behind.
 */
class IntegrityCampaignServiceImplTest {

    /** The store, reduced to what a run needs: a set of documents and who was already verified. */
    private static class FakeStore extends IntegrityCampaignStore {
        final List<UUID> documents = new ArrayList<>();
        final Map<UUID, OffsetDateTime> verifiedAt = new ConcurrentHashMap<>();
        final List<IntegrityVerification> recorded = new CopyOnWriteArrayList<>();
        final List<IntegrityFinding> findings = new CopyOnWriteArrayList<>();
        final List<UUID> checkOrder = new CopyOnWriteArrayList<>();
        volatile IntegrityCampaign row;
        volatile IntegrityCampaign stale;
        volatile boolean running;
        volatile boolean owned = true;
        volatile RuntimeException recordFailure;
        volatile boolean orphansDeleted;
        volatile int selects;

        FakeStore() {
            super(null, null);
        }

        @Override
        public Mono<IntegrityCampaign> create(UUID id, IntegrityCampaignTrigger trigger, IntegrityCampaignMode mode,
                                              UUID scopeFolderId, Long maxDocuments, String requestedBy, UUID runnerId) {
            if (running) {
                return Mono.error(new IntegrityCampaignConflictException("An integrity campaign is already running"));
            }
            running = true;
            row = new IntegrityCampaign(id, OffsetDateTime.now(), null, trigger, mode, scopeFolderId,
                    IntegrityCampaignStatus.RUNNING, maxDocuments, 0, 0, 0, 0, 0, null, requestedBy);
            return Mono.just(row);
        }

        @Override
        public Mono<IntegrityCampaign> claimStale(Duration staleAfter, UUID runnerId) {
            return Mono.justOrEmpty(stale);
        }

        @Override
        public Mono<Boolean> heartbeat(UUID campaignId, UUID runnerId) {
            return Mono.just(owned);
        }

        @Override
        public Mono<Boolean> recordCheck(UUID campaignId, UUID runnerId, IntegrityVerification v) {
            if (recordFailure != null) {
                return Mono.error(recordFailure);
            }
            if (!owned) {
                return Mono.just(false);
            }
            recorded.add(v);
            checkOrder.add(v.documentId());
            verifiedAt.put(v.documentId(), OffsetDateTime.now());
            if (v.outcome().isIncident()) {
                findings.add(new IntegrityFinding(UUID.randomUUID(), campaignId, v.documentId(), v.storagePath(),
                        v.outcome(), v.expectedHash(), v.actualHash(), v.detail(), OffsetDateTime.now()));
            }
            IntegrityCampaign c = row;
            row = new IntegrityCampaign(c.id(), c.startedAt(), null, c.trigger(), c.mode(), c.scopeFolderId(),
                    c.status(), c.maxDocuments(), c.checked() + 1,
                    c.matched() + (v.outcome() == IntegrityOutcome.MATCH ? 1 : 0),
                    c.mismatched() + (v.outcome() == IntegrityOutcome.MISMATCH ? 1 : 0),
                    c.unreadable() + (v.outcome() == IntegrityOutcome.UNREADABLE ? 1 : 0),
                    c.notLedgered() + (v.outcome() == IntegrityOutcome.NOT_LEDGERED ? 1 : 0),
                    null, c.requestedBy());
            return Mono.just(true);
        }

        @Override
        public Mono<IntegrityCampaign> finish(UUID campaignId, UUID runnerId, IntegrityCampaignStatus status, String reason) {
            if (!owned) {
                return Mono.empty();
            }
            IntegrityCampaign c = row;
            row = new IntegrityCampaign(c.id(), c.startedAt(), OffsetDateTime.now(), c.trigger(), c.mode(),
                    c.scopeFolderId(), status, c.maxDocuments(), c.checked(), c.matched(), c.mismatched(),
                    c.unreadable(), c.notLedgered(), reason, c.requestedBy());
            running = false;
            return Mono.just(row);
        }

        @Override
        public Mono<IntegrityCampaign> findById(UUID campaignId) {
            return Mono.justOrEmpty(row);
        }

        @Override
        public Flux<IntegrityFinding> findFindings(UUID campaignId, int limit, long offset) {
            return Flux.fromIterable(findings).skip(offset).take(limit);
        }

        @Override
        public Flux<Candidate> nextNeverVerified(UUID scopeFolderId, UUID afterId, int limit) {
            selects++;
            return Flux.fromStream(() -> documents.stream()
                    .filter(id -> !verifiedAt.containsKey(id))
                    .sorted()
                    .filter(id -> afterId == null || id.compareTo(afterId) > 0)
                    .limit(limit)
                    .map(id -> new Candidate(id, "path-" + id, null)));
        }

        @Override
        public Flux<Candidate> nextOldestVerified(UUID scopeFolderId, OffsetDateTime before,
                                                  OffsetDateTime afterVerifiedAt, UUID afterId, int limit) {
            selects++;
            return Flux.fromStream(() -> documents.stream()
                    .filter(id -> verifiedAt.containsKey(id) && verifiedAt.get(id).isBefore(before))
                    .sorted((a, b) -> {
                        int byDate = verifiedAt.get(a).compareTo(verifiedAt.get(b));
                        return byDate != 0 ? byDate : a.compareTo(b);
                    })
                    .filter(id -> afterVerifiedAt == null
                            || verifiedAt.get(id).isAfter(afterVerifiedAt)
                            || (verifiedAt.get(id).isEqual(afterVerifiedAt) && id.compareTo(afterId) > 0))
                    .limit(limit)
                    .map(id -> new Candidate(id, "path-" + id, verifiedAt.get(id))));
        }

        @Override
        public Mono<Long> deleteOrphanVerifications() {
            orphansDeleted = true;
            return Mono.just(0L);
        }
    }

    /** Listener that remembers what it was told, and can be made to fail. */
    private static class RecordingListener implements IntegrityAlertListener {
        final List<IntegrityVerification> incidents = new CopyOnWriteArrayList<>();
        volatile IntegrityCampaignReport completed;
        volatile IntegrityCampaign failed;
        volatile boolean broken;

        @Override
        public Mono<Void> onIncident(IntegrityCampaign campaign, IntegrityVerification verification) {
            incidents.add(verification);
            if (broken) {
                throw new IllegalStateException("alert channel down");
            }
            return Mono.empty();
        }

        @Override
        public Mono<Void> onCampaignCompleted(IntegrityCampaignReport report) {
            completed = report;
            return broken ? Mono.error(new IllegalStateException("alert channel down")) : Mono.empty();
        }

        @Override
        public Mono<Void> onCampaignFailed(IntegrityCampaign campaign, Throwable error) {
            failed = campaign;
            return Mono.empty();
        }
    }

    private FakeStore store;
    private RecordingListener listener;
    private IntegrityVerificationService verificationService;
    private AuditService auditService;
    private DocumentRepository documentRepository;
    private IntegrityCampaignProperties properties;
    private final AtomicBoolean worm = new AtomicBoolean(false);
    private final Map<UUID, IntegrityOutcome> outcomes = new ConcurrentHashMap<>();
    private IntegrityCampaignServiceImpl service;

    @BeforeEach
    void setUp() {
        store = new FakeStore();
        listener = new RecordingListener();
        auditService = mock(AuditService.class);
        when(auditService.logAction(any(), any(), any(), any())).thenReturn(Mono.empty());
        documentRepository = mock(DocumentRepository.class);
        properties = new IntegrityCampaignProperties();
        properties.setActive("true");
        properties.setBatchPause(Duration.ZERO);
        properties.setBatchSize(3);
        properties.setConcurrency(1);
        verificationService = new IntegrityVerificationService() {
            @Override
            public Mono<IntegrityVerification> verify(UUID documentId) {
                return verify(documentId, "path-" + documentId);
            }

            @Override
            public Mono<IntegrityVerification> verify(UUID documentId, String storagePath) {
                IntegrityOutcome outcome = outcomes.getOrDefault(documentId, IntegrityOutcome.MATCH);
                return Mono.just(new IntegrityVerification(documentId, storagePath, outcome,
                        outcome == IntegrityOutcome.NOT_LEDGERED ? null : "expected",
                        outcome == IntegrityOutcome.MISMATCH ? "actual" : null, null, OffsetDateTime.now()));
            }
        };
        service = new IntegrityCampaignServiceImpl(store, verificationService, listener, auditService,
                documentRepository, worm::get, properties);
    }

    private List<UUID> documents(int count) {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            ids.add(UUID.randomUUID());
        }
        store.documents.addAll(ids);
        return ids;
    }

    private IntegrityCampaign run(IntegrityCampaignMode mode, Long maxDocuments) {
        return service.run(IntegrityCampaignTrigger.MANUAL, new StartIntegrityCampaignRequest(mode, null, maxDocuments))
                .block(Duration.ofSeconds(10));
    }

    // ------------------------------------------------------------------ switch

    @Test
    void campaignsAreOffByDefault_andOnByDefaultUnderWorm() {
        IntegrityCampaignProperties defaults = new IntegrityCampaignProperties();
        assertThat(defaults.isActive(false)).isFalse();
        assertThat(defaults.isActive(true)).isTrue();

        defaults.setActive("false");
        assertThat(defaults.isActive(true)).as("an explicit false wins over WORM").isFalse();
        defaults.setActive("true");
        assertThat(defaults.isActive(false)).isTrue();

        properties.setActive("");
        assertThat(service.isActive()).isFalse();
        worm.set(true);
        assertThat(service.isActive()).isTrue();
    }

    @Test
    void whenOffNothingStartsAndNothingIsQueried() {
        properties.setActive("");
        documents(2);
        store.stale = new IntegrityCampaign(UUID.randomUUID(), OffsetDateTime.now(), null,
                IntegrityCampaignTrigger.SCHEDULED, IntegrityCampaignMode.FULL, null, IntegrityCampaignStatus.RUNNING,
                null, 0, 0, 0, 0, 0, null, "scheduler");

        StepVerifier.create(service.run(IntegrityCampaignTrigger.MANUAL, null))
                .expectError(IntegrityCampaignConflictException.class).verify();
        StepVerifier.create(service.resumeInterrupted()).verifyComplete();

        assertThat(store.row).isNull();
        assertThat(store.selects).isZero();
    }

    // ------------------------------------------------------------------ full pass

    @Test
    void aFullCampaignChecksEveryDocumentOnceAndCompletes() {
        List<UUID> ids = documents(8);

        IntegrityCampaign result = run(IntegrityCampaignMode.FULL, null);

        assertThat(result.status()).isEqualTo(IntegrityCampaignStatus.COMPLETED);
        assertThat(result.checked()).isEqualTo(8);
        assertThat(result.matched()).isEqualTo(8);
        assertThat(result.maxDocuments()).as("a full pass has no document cap").isNull();
        assertThat(store.checkOrder).containsExactlyInAnyOrderElementsOf(ids);
        assertThat(store.orphansDeleted).isTrue();
        assertThat(listener.completed.campaign().status()).isEqualTo(IntegrityCampaignStatus.COMPLETED);
    }

    @Test
    void theFourOutcomesAreCountedApart_andOnlyIncidentsBecomeFindings() {
        List<UUID> ids = documents(4);
        outcomes.put(ids.get(0), IntegrityOutcome.MISMATCH);
        outcomes.put(ids.get(1), IntegrityOutcome.UNREADABLE);
        outcomes.put(ids.get(2), IntegrityOutcome.NOT_LEDGERED);

        IntegrityCampaign result = run(IntegrityCampaignMode.FULL, null);

        assertThat(result.status()).isEqualTo(IntegrityCampaignStatus.COMPLETED);
        assertThat(result.checked()).isEqualTo(4);
        assertThat(result.matched()).as("a document with no ledger entry is not a match").isEqualTo(1);
        assertThat(result.mismatched()).isEqualTo(1);
        assertThat(result.unreadable()).isEqualTo(1);
        assertThat(result.notLedgered()).isEqualTo(1);
        assertThat(store.findings).extracting(IntegrityFinding::documentId)
                .containsExactlyInAnyOrder(ids.get(0), ids.get(1));
        assertThat(listener.incidents).extracting(IntegrityVerification::documentId)
                .containsExactlyInAnyOrder(ids.get(0), ids.get(1));
        assertThat(listener.completed.findings()).hasSize(2);
    }

    @Test
    void oneUnreadableDocumentDoesNotAbortTheCampaign() {
        List<UUID> ids = documents(5);
        outcomes.put(ids.get(2), IntegrityOutcome.UNREADABLE);

        IntegrityCampaign result = run(IntegrityCampaignMode.FULL, null);

        assertThat(result.status()).isEqualTo(IntegrityCampaignStatus.COMPLETED);
        assertThat(result.checked()).isEqualTo(5);
        assertThat(result.unreadable()).isEqualTo(1);
        assertThat(result.matched()).isEqualTo(4);
    }

    // ------------------------------------------------------------------ limits

    @Test
    void aDocumentCapStopsAFullCampaignAsPartial() {
        documents(8);

        IntegrityCampaign result = run(IntegrityCampaignMode.FULL, 5L);

        assertThat(result.status()).isEqualTo(IntegrityCampaignStatus.PARTIAL);
        assertThat(result.checked()).isEqualTo(5);
        assertThat(store.orphansDeleted).isFalse();
        assertThat(listener.completed.campaign().status()).isEqualTo(IntegrityCampaignStatus.PARTIAL);
    }

    @Test
    void theDurationLimitStopsACampaignAsPartial() {
        documents(8);
        properties.setMaxDuration(Duration.ofMillis(-1));

        IntegrityCampaign result = run(IntegrityCampaignMode.FULL, null);

        assertThat(result.status()).isEqualTo(IntegrityCampaignStatus.PARTIAL);
        assertThat(result.checked()).as("the batch in hand is finished, no other is started").isEqualTo(3);
    }

    @Test
    void aSampleOfTheConfiguredSizeIsACompletedCampaign() {
        documents(8);
        properties.setMaxDocuments(4);

        IntegrityCampaign result = run(IntegrityCampaignMode.SAMPLE, null);

        assertThat(result.status()).isEqualTo(IntegrityCampaignStatus.COMPLETED);
        assertThat(result.maxDocuments()).isEqualTo(4);
        assertThat(result.checked()).isEqualTo(4);
    }

    @Test
    void samplesTakeNeverVerifiedDocumentsFirstThenTheOnesVerifiedLongestAgo() throws Exception {
        List<UUID> ids = documents(6);
        properties.setMaxDocuments(2);

        run(IntegrityCampaignMode.SAMPLE, null);
        List<UUID> first = List.copyOf(store.checkOrder);
        Thread.sleep(20);
        run(IntegrityCampaignMode.SAMPLE, null);
        Thread.sleep(20);
        run(IntegrityCampaignMode.SAMPLE, null);

        assertThat(store.checkOrder).as("three samples of two cover the six documents, none twice")
                .hasSize(6).containsExactlyInAnyOrderElementsOf(ids);

        Thread.sleep(20);
        store.checkOrder.clear();
        run(IntegrityCampaignMode.SAMPLE, null);
        assertThat(store.checkOrder).as("everything was verified once: the oldest verifications are revisited")
                .containsExactlyInAnyOrderElementsOf(first);
    }

    @Test
    void aPartialFullCampaignIsContinuedByTheNextOne() throws Exception {
        List<UUID> ids = documents(7);

        assertThat(run(IntegrityCampaignMode.FULL, 4L).status()).isEqualTo(IntegrityCampaignStatus.PARTIAL);
        List<UUID> first = List.copyOf(store.checkOrder);
        Thread.sleep(20);
        store.checkOrder.clear();
        run(IntegrityCampaignMode.FULL, 3L);

        assertThat(store.checkOrder).doesNotContainAnyElementsOf(first);
        List<UUID> all = new ArrayList<>(first);
        all.addAll(store.checkOrder);
        assertThat(all).containsExactlyInAnyOrderElementsOf(ids);
    }

    // ------------------------------------------------------------------ one at a time, resume

    @Test
    void aSecondCampaignIsRefusedWhileOneIsRunning() {
        documents(2);
        store.running = true;

        StepVerifier.create(service.run(IntegrityCampaignTrigger.MANUAL, null))
                .expectError(IntegrityCampaignConflictException.class).verify();
        assertThat(store.recorded).isEmpty();
    }

    @Test
    void aCampaignTakenOverByAnotherInstanceStopsWithoutClosingIt() {
        documents(5);
        store.owned = false;

        IntegrityCampaign result = run(IntegrityCampaignMode.FULL, null);

        assertThat(result.status()).as("left RUNNING for its new owner").isEqualTo(IntegrityCampaignStatus.RUNNING);
        assertThat(store.recorded).isEmpty();
        assertThat(listener.completed).isNull();
        assertThat(listener.failed).isNull();
        verify(auditService, never()).logAction(any(), any(), any(), any());
    }

    @Test
    void anInterruptedCampaignIsResumedWhereItStopped() {
        List<UUID> ids = documents(6);
        // Three documents were checked by an instance that then stopped, leaving the row RUNNING.
        OffsetDateTime startedAt = OffsetDateTime.now().minusMinutes(30);
        ids.subList(0, 3).forEach(id -> store.verifiedAt.put(id, startedAt.plusMinutes(1)));
        IntegrityCampaign interrupted = new IntegrityCampaign(UUID.randomUUID(), startedAt, null,
                IntegrityCampaignTrigger.SCHEDULED, IntegrityCampaignMode.FULL, null, IntegrityCampaignStatus.RUNNING,
                null, 3, 3, 0, 0, 0, null, "scheduler");
        store.row = interrupted;
        store.stale = interrupted;
        store.running = true;

        IntegrityCampaign result = service.resumeInterrupted().block(Duration.ofSeconds(10));

        assertThat(result.status()).isEqualTo(IntegrityCampaignStatus.COMPLETED);
        assertThat(store.checkOrder).as("only the documents the stopped instance had not reached")
                .containsExactlyInAnyOrderElementsOf(ids.subList(3, 6));
        assertThat(result.checked()).isEqualTo(6);
    }

    // ------------------------------------------------------------------ failures

    @Test
    void storageThatStopsAnsweringFailsTheCampaignInsteadOfFloodingTheReport() {
        List<UUID> ids = documents(30);
        ids.forEach(id -> outcomes.put(id, IntegrityOutcome.UNREADABLE));
        properties.setMaxConsecutiveUnreadable(4);

        IntegrityCampaign result = run(IntegrityCampaignMode.FULL, null);

        assertThat(result.status()).isEqualTo(IntegrityCampaignStatus.FAILED);
        assertThat(result.failureReason()).contains("storage is not answering");
        assertThat(result.checked()).isEqualTo(4);
        assertThat(listener.failed).isNotNull();
        assertThat(listener.completed).isNull();
    }

    @Test
    void aDatabaseErrorFailsTheCampaignWithItsReason() {
        documents(4);
        store.recordFailure = new IllegalStateException("connection lost");

        IntegrityCampaign result = run(IntegrityCampaignMode.FULL, null);

        assertThat(result.status()).isEqualTo(IntegrityCampaignStatus.FAILED);
        assertThat(result.failureReason()).contains("connection lost");
        assertThat(listener.failed.id()).isEqualTo(result.id());
    }

    /** A listener that throws loses neither the finding nor the campaign. */
    @Test
    void aThrowingListenerLosesNeitherTheFindingNorTheCampaign() {
        List<UUID> ids = documents(3);
        outcomes.put(ids.get(1), IntegrityOutcome.MISMATCH);
        listener.broken = true;

        IntegrityCampaign result = run(IntegrityCampaignMode.FULL, null);

        assertThat(result.status()).isEqualTo(IntegrityCampaignStatus.COMPLETED);
        assertThat(result.checked()).isEqualTo(3);
        assertThat(result.mismatched()).isEqualTo(1);
        assertThat(listener.incidents).hasSize(1);
        assertThat(store.findings).singleElement()
                .satisfies(finding -> assertThat(finding.documentId()).isEqualTo(ids.get(1)));
    }

    // ------------------------------------------------------------------ journal, scope, report

    @Test
    void aFinishedCampaignIsWrittenToTheAuditTrailWithItsCounts() {
        List<UUID> ids = documents(3);
        outcomes.put(ids.get(0), IntegrityOutcome.MISMATCH);

        IntegrityCampaign result = run(IntegrityCampaignMode.FULL, null);

        ArgumentCaptor<IntegrityCampaignAudit> details = ArgumentCaptor.forClass(IntegrityCampaignAudit.class);
        verify(auditService).logAction(eq(AuditAction.INTEGRITY_CAMPAIGN), isNull(), eq(result.id()), details.capture());
        assertThat(details.getValue().getStatus()).isEqualTo("COMPLETED");
        assertThat(details.getValue().getChecked()).isEqualTo(3);
        assertThat(details.getValue().getMismatched()).isEqualTo(1);
        assertThat(details.getValue().getMatched()).isEqualTo(2);
    }

    @Test
    void anAuditTrailThatFailsDoesNotFailTheCampaign() {
        documents(2);
        when(auditService.logAction(any(), any(), any(), any())).thenReturn(Mono.error(new IllegalStateException("x")));

        assertThat(run(IntegrityCampaignMode.FULL, null).status()).isEqualTo(IntegrityCampaignStatus.COMPLETED);
        assertThat(listener.completed).isNotNull();
    }

    @Test
    void aFolderCampaignNeedsAnExistingFolder_andOtherModesRefuseOne() {
        UUID folder = UUID.randomUUID();
        when(documentRepository.existsByIdAndTypeAndActive(folder, DocumentType.FOLDER, true)).thenReturn(Mono.just(false));

        StepVerifier.create(service.run(IntegrityCampaignTrigger.MANUAL,
                        new StartIntegrityCampaignRequest(IntegrityCampaignMode.FOLDER, null, null)))
                .expectError(IllegalArgumentException.class).verify();
        StepVerifier.create(service.run(IntegrityCampaignTrigger.MANUAL,
                        new StartIntegrityCampaignRequest(IntegrityCampaignMode.FULL, folder, null)))
                .expectError(IllegalArgumentException.class).verify();
        StepVerifier.create(service.run(IntegrityCampaignTrigger.MANUAL,
                        new StartIntegrityCampaignRequest(null, folder, null)))
                .expectError(DocumentNotFoundException.class).verify();
        assertThat(store.row).isNull();
    }

    @Test
    void aFolderIdAloneMeansAFolderCampaign() {
        UUID folder = UUID.randomUUID();
        when(documentRepository.existsByIdAndTypeAndActive(folder, DocumentType.FOLDER, true)).thenReturn(Mono.just(true));
        documents(2);

        IntegrityCampaign result = service.run(IntegrityCampaignTrigger.MANUAL,
                new StartIntegrityCampaignRequest(null, folder, null)).block(Duration.ofSeconds(10));

        assertThat(result.mode()).isEqualTo(IntegrityCampaignMode.FOLDER);
        assertThat(result.scopeFolderId()).isEqualTo(folder);
        assertThat(result.maxDocuments()).isNull();
    }

    @Test
    void theReportSaysWhenThereAreMoreFindingsThanThePageHolds() {
        List<UUID> ids = documents(5);
        ids.forEach(id -> outcomes.put(id, IntegrityOutcome.MISMATCH));
        IntegrityCampaign result = run(IntegrityCampaignMode.FULL, null);

        IntegrityCampaignReport page = service.report(result.id(), 2, 0).block();
        assertThat(page.findings()).hasSize(2);
        assertThat(page.findingsTruncated()).isTrue();

        IntegrityCampaignReport last = service.report(result.id(), 2, 4).block();
        assertThat(last.findings()).hasSize(1);
        assertThat(last.findingsTruncated()).isFalse();
    }
}
