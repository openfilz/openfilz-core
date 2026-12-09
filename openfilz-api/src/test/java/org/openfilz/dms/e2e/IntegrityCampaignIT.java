package org.openfilz.dms.e2e;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openfilz.dms.config.IntegrityCampaignProperties;
import org.openfilz.dms.config.RestApiVersion;
import org.openfilz.dms.dto.audit.AuditLog;
import org.openfilz.dms.dto.audit.IntegrityCampaignAudit;
import org.openfilz.dms.dto.integrity.IntegrityCampaign;
import org.openfilz.dms.dto.integrity.IntegrityCampaignReport;
import org.openfilz.dms.dto.integrity.IntegrityFinding;
import org.openfilz.dms.dto.integrity.IntegrityVerification;
import org.openfilz.dms.dto.integrity.StartIntegrityCampaignRequest;
import org.openfilz.dms.dto.request.CopyRequest;
import org.openfilz.dms.dto.request.CreateFolderRequest;
import org.openfilz.dms.dto.response.CopyResponse;
import org.openfilz.dms.dto.response.DocumentIntegrityRecord;
import org.openfilz.dms.dto.response.FolderResponse;
import org.openfilz.dms.dto.response.UploadResponse;
import org.openfilz.dms.enums.AuditAction;
import org.openfilz.dms.enums.IntegrityCampaignMode;
import org.openfilz.dms.enums.IntegrityCampaignStatus;
import org.openfilz.dms.enums.IntegrityCampaignTrigger;
import org.openfilz.dms.enums.IntegrityOutcome;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.codec.json.JacksonJsonEncoder;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestConstructor;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.BodyInserters;
import org.testcontainers.junit.jupiter.Testcontainers;
import reactor.test.StepVerifier;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.context.TestConstructor.AutowireMode.ALL;

/**
 * C3 - integrity campaigns, through the REST API.
 * <p>
 * The test the feature exists for is {@link #aStoredObjectChangedBehindTheApiIsTheOneAndOnlyFinding()}:
 * documents are uploaded, a campaign finds them intact, then one stored object is altered
 * <em>directly in storage</em> and the next campaign reports exactly that document, with both
 * fingerprints. The alteration cannot go through the API: a replacement through the API writes a
 * new ledger entry, and the campaign would rightly find nothing wrong.
 * <p>
 * Every campaign here is a FOLDER campaign on a folder the test created. The test database is
 * shared with the other suites, so a FULL campaign would walk their documents too.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestConstructor(autowireMode = ALL)
public class IntegrityCampaignIT extends TestContainersBaseConfig {

    private static final String CAMPAIGNS = RestApiVersion.API_PREFIX + "/audit/integrity/campaigns";

    @Autowired
    private DatabaseClient databaseClient;

    /** Runtime settings: changed by two tests to slow a campaign down or to switch the feature off. */
    @Autowired
    private IntegrityCampaignProperties properties;

    @Value("${storage.local.base-path:/tmp/dms-storage}")
    private String storageBasePath;

    public IntegrityCampaignIT(WebTestClient webTestClient, JacksonJsonEncoder customJacksonJsonEncoder) {
        super(webTestClient, customJacksonJsonEncoder);
    }

    @DynamicPropertySource
    static void enableCampaigns(DynamicPropertyRegistry registry) {
        registry.add("openfilz.calculate-checksum", () -> Boolean.TRUE);
        registry.add("openfilz.integrity.campaign.active", () -> "true");
        // No schedule and no recovery pass during the test: campaigns start only when a test asks.
        registry.add("openfilz.integrity.campaign.cron", () -> "-");
        registry.add("openfilz.integrity.campaign.recovery-interval", () -> "PT1H");
        registry.add("openfilz.integrity.campaign.batch-pause", () -> "PT0S");
    }

    @BeforeEach
    void noCampaignLeftRunning() {
        // Database seam, housekeeping only: the Postgres container is reused between runs, and a
        // run killed in the middle of a campaign leaves its row RUNNING, which would make every
        // later start answer 409. There is no API to abandon a campaign, on purpose.
        databaseClient.sql("UPDATE integrity_campaign SET status = 'FAILED', finished_at = CURRENT_TIMESTAMP, "
                        + "failure_reason = 'left running by an interrupted test run' WHERE status = 'RUNNING'")
                .fetch().rowsUpdated().block();
    }

    @AfterEach
    void restoreSettings() {
        properties.setActive("true");
        properties.setBatchSize(50);
        properties.setBatchPause(Duration.ZERO);
    }

    // ------------------------------------------------------------------ helpers

    private FolderResponse newFolder() {
        return webTestClient.post().uri(RestApiVersion.API_PREFIX + "/folders")
                .body(BodyInserters.fromValue(new CreateFolderRequest("integrity-" + UUID.randomUUID(), null)))
                .exchange().expectStatus().isCreated()
                .expectBody(FolderResponse.class).returnResult().getResponseBody();
    }

    private UploadResponse upload(FolderResponse folder) {
        return uploadNewFile(folder.id(), null);
    }

    private DocumentIntegrityRecord ledgerEntry(UploadResponse doc) {
        List<DocumentIntegrityRecord> entries = webTestClient.get()
                .uri(RestApiVersion.API_PREFIX + "/documents/{id}/integrity", doc.id())
                .exchange().expectStatus().isOk()
                .expectBody(new ParameterizedTypeReference<List<DocumentIntegrityRecord>>() {})
                .returnResult().getResponseBody();
        assertThat(entries).isNotEmpty();
        return entries.getFirst();
    }

    /**
     * THE seam of this suite: the stored object, reached on disk, behind the API. This is what
     * someone with access to the storage volume (or a failing disk) does, and what no API call
     * can do without the ledger knowing.
     */
    private Path storedObject(UploadResponse doc) {
        return Paths.get(storageBasePath).resolve(ledgerEntry(doc).storagePath());
    }

    private String alterStoredObject(UploadResponse doc) throws Exception {
        byte[] altered = ("altered behind the API " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        Files.write(storedObject(doc), altered);
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(altered));
    }

    private IntegrityCampaign start(StartIntegrityCampaignRequest request) {
        IntegrityCampaign campaign = webTestClient.post().uri(CAMPAIGNS)
                .body(BodyInserters.fromValue(request))
                .exchange().expectStatus().isAccepted()
                .expectBody(IntegrityCampaign.class).returnResult().getResponseBody();
        assertThat(campaign).isNotNull();
        assertThat(campaign.trigger()).isEqualTo(IntegrityCampaignTrigger.MANUAL);
        return campaign;
    }

    private IntegrityCampaignReport report(UUID campaignId) {
        return webTestClient.get().uri(CAMPAIGNS + "/{id}", campaignId)
                .exchange().expectStatus().isOk()
                .expectBody(IntegrityCampaignReport.class).returnResult().getResponseBody();
    }

    private IntegrityCampaignReport awaitEnd(UUID campaignId) {
        AtomicReference<IntegrityCampaignReport> last = new AtomicReference<>();
        await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(100)).until(() -> {
            last.set(report(campaignId));
            return last.get().campaign().status() != IntegrityCampaignStatus.RUNNING;
        });
        return last.get();
    }

    private IntegrityCampaignReport runOn(FolderResponse folder, Long maxDocuments) {
        return awaitEnd(start(new StartIntegrityCampaignRequest(null, folder.id(), maxDocuments)).id());
    }

    private IntegrityVerification verifyOne(UUID documentId) {
        return webTestClient.get().uri(RestApiVersion.API_PREFIX + "/audit/integrity/documents/{id}", documentId)
                .exchange().expectStatus().isOk()
                .expectBody(IntegrityVerification.class).returnResult().getResponseBody();
    }

    // ------------------------------------------------------------------ the tests

    @Test
    void aStoredObjectChangedBehindTheApiIsTheOneAndOnlyFinding() throws Exception {
        FolderResponse folder = newFolder();
        UploadResponse first = upload(folder);
        UploadResponse second = upload(folder);
        UploadResponse third = upload(folder);

        // 1. Nothing was touched: a clean campaign.
        IntegrityCampaignReport clean = runOn(folder, null);
        assertThat(clean.campaign().mode()).isEqualTo(IntegrityCampaignMode.FOLDER);
        assertThat(clean.campaign().status()).isEqualTo(IntegrityCampaignStatus.COMPLETED);
        assertThat(clean.campaign().checked()).isEqualTo(3);
        assertThat(clean.campaign().matched()).isEqualTo(3);
        assertThat(clean.campaign().mismatched()).isZero();
        assertThat(clean.campaign().unreadable()).isZero();
        assertThat(clean.campaign().finishedAt()).isNotNull();
        assertThat(clean.findings()).isEmpty();

        // 2. One object is altered in storage. Its ledger entry still holds the original fingerprint.
        String expected = ledgerEntry(second).hash();
        String actual = alterStoredObject(second);

        // 3. The next campaign reports that document, and only that one, with both fingerprints.
        IntegrityCampaignReport after = runOn(folder, null);
        assertThat(after.campaign().status()).isEqualTo(IntegrityCampaignStatus.COMPLETED);
        assertThat(after.campaign().checked()).isEqualTo(3);
        assertThat(after.campaign().matched()).isEqualTo(2);
        assertThat(after.campaign().mismatched()).isEqualTo(1);
        assertThat(after.campaign().unreadable()).isZero();
        assertThat(after.findingsTruncated()).isFalse();
        assertThat(after.findings()).singleElement().satisfies(finding -> {
            assertThat(finding.documentId()).isEqualTo(second.id());
            assertThat(finding.campaignId()).isEqualTo(after.campaign().id());
            assertThat(finding.outcome()).isEqualTo(IntegrityOutcome.MISMATCH);
            assertThat(finding.expectedHash()).isEqualTo(expected);
            assertThat(finding.actualHash()).isEqualTo(actual).isNotEqualTo(expected);
            assertThat(finding.storagePath()).isEqualTo(ledgerEntry(second).storagePath());
            assertThat(finding.detectedAt()).isNotNull();
        });

        // The single-document check agrees, document by document.
        assertThat(verifyOne(first.id()).outcome()).isEqualTo(IntegrityOutcome.MATCH);
        assertThat(verifyOne(third.id()).outcome()).isEqualTo(IntegrityOutcome.MATCH);
        IntegrityVerification disputed = verifyOne(second.id());
        assertThat(disputed.outcome()).isEqualTo(IntegrityOutcome.MISMATCH);
        assertThat(disputed.expectedHash()).isEqualTo(expected);
        assertThat(disputed.actualHash()).isEqualTo(actual);

        // The campaign never touched the document or its ledger: still one entry, the original one.
        assertThat(ledgerEntry(second).hash()).isEqualTo(expected);

        // Both campaigns are listed, newest first.
        List<IntegrityCampaign> recent = webTestClient.get().uri(CAMPAIGNS + "?limit=2")
                .exchange().expectStatus().isOk()
                .expectBody(new ParameterizedTypeReference<List<IntegrityCampaign>>() {})
                .returnResult().getResponseBody();
        assertThat(recent).extracting(IntegrityCampaign::id)
                .containsExactly(after.campaign().id(), clean.campaign().id());
    }

    @Test
    void anObjectRemovedFromStorageIsUnreadable_andACopyWithNoLedgerEntryIsCountedApart() throws Exception {
        FolderResponse folder = newFolder();
        UploadResponse kept = upload(folder);
        UploadResponse lost = upload(folder);
        // A copy is a new document that no upload fingerprinted: it has no ledger entry. Should
        // copies be ledgered one day, this test needs another way to get an unledgered document.
        List<CopyResponse> copies = webTestClient.post().uri(RestApiVersion.API_PREFIX + "/files/copy")
                .body(BodyInserters.fromValue(new CopyRequest(List.of(kept.id()), folder.id(), true)))
                .exchange().expectStatus().isOk()
                .expectBody(new ParameterizedTypeReference<List<CopyResponse>>() {})
                .returnResult().getResponseBody();
        UUID copyId = copies.getFirst().copyId();

        String expected = ledgerEntry(lost).hash();
        Files.delete(storedObject(lost));

        IntegrityCampaignReport result = runOn(folder, null);

        assertThat(result.campaign().status()).as("one unreadable document does not fail the campaign")
                .isEqualTo(IntegrityCampaignStatus.COMPLETED);
        assertThat(result.campaign().checked()).isEqualTo(3);
        assertThat(result.campaign().matched()).as("the unledgered copy is not a match").isEqualTo(1);
        assertThat(result.campaign().notLedgered()).isEqualTo(1);
        assertThat(result.campaign().unreadable()).isEqualTo(1);
        assertThat(result.campaign().mismatched()).isZero();
        assertThat(result.findings()).singleElement().satisfies(finding -> {
            assertThat(finding.documentId()).isEqualTo(lost.id());
            assertThat(finding.outcome()).isEqualTo(IntegrityOutcome.UNREADABLE);
            assertThat(finding.expectedHash()).isEqualTo(expected);
            assertThat(finding.actualHash()).isNull();
            assertThat(finding.detail()).isNotBlank();
        });
        assertThat(verifyOne(copyId).outcome()).isEqualTo(IntegrityOutcome.NOT_LEDGERED);
    }

    /**
     * Oldest verified first, seen from outside. All three objects are altered so that every check
     * leaves a finding naming the document: the findings say which documents each campaign took.
     */
    @Test
    void campaignsTakeNeverVerifiedDocumentsFirstThenTheOnesVerifiedLongestAgo() throws Exception {
        FolderResponse folder = newFolder();
        List<UUID> all = List.of(upload(folder), upload(folder), upload(folder)).stream().map(doc -> {
            try {
                alterStoredObject(doc);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            return doc.id();
        }).toList();

        IntegrityCampaignReport firstTwo = runOn(folder, 2L);
        assertThat(firstTwo.campaign().status()).as("stopped by its cap before the end of the folder")
                .isEqualTo(IntegrityCampaignStatus.PARTIAL);
        assertThat(firstTwo.campaign().checked()).isEqualTo(2);
        List<UUID> taken = firstTwo.findings().stream().map(IntegrityFinding::documentId).toList();
        assertThat(taken).hasSize(2).isSubsetOf(all);

        IntegrityCampaignReport next = runOn(folder, 1L);
        UUID remaining = all.stream().filter(id -> !taken.contains(id)).findFirst().orElseThrow();
        assertThat(next.findings()).as("the document never verified comes before the two already verified")
                .extracting(IntegrityFinding::documentId).containsExactly(remaining);

        IntegrityCampaignReport oldest = runOn(folder, 2L);
        assertThat(oldest.findings()).as("then the two whose verification is the oldest")
                .extracting(IntegrityFinding::documentId).containsExactlyInAnyOrderElementsOf(taken);
    }

    @Test
    void aFinishedCampaignIsInTheAuditTrailWithItsCounts() throws Exception {
        FolderResponse folder = newFolder();
        upload(folder);
        alterStoredObject(upload(folder));

        IntegrityCampaignReport result = runOn(folder, null);

        // The audit entry is written right after the campaign is closed.
        AtomicReference<List<AuditLog>> trail = new AtomicReference<>();
        await().atMost(Duration.ofSeconds(15)).until(() -> {
            trail.set(webTestClient.get().uri(RestApiVersion.API_PREFIX + "/audit/{id}", result.campaign().id())
                    .exchange().expectStatus().isOk()
                    .expectBody(new ParameterizedTypeReference<List<AuditLog>>() {})
                    .returnResult().getResponseBody());
            return trail.get() != null && !trail.get().isEmpty();
        });
        assertThat(trail.get()).singleElement().satisfies(entry -> {
            assertThat(entry.action()).isEqualTo(AuditAction.INTEGRITY_CAMPAIGN);
            assertThat(entry.details()).isInstanceOf(IntegrityCampaignAudit.class);
            IntegrityCampaignAudit details = (IntegrityCampaignAudit) entry.details();
            assertThat(details.getMode()).isEqualTo("FOLDER");
            assertThat(details.getTrigger()).isEqualTo("MANUAL");
            assertThat(details.getStatus()).isEqualTo("COMPLETED");
            assertThat(details.getScopeFolderId()).isEqualTo(folder.id());
            assertThat(details.getChecked()).isEqualTo(2);
            assertThat(details.getMatched()).isEqualTo(1);
            assertThat(details.getMismatched()).isEqualTo(1);
        });

        // The chain of the audit trail still verifies with the new kind of entry in it.
        webTestClient.get().uri(RestApiVersion.API_PREFIX + "/audit/verify")
                .exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.status").value(status -> assertThat(status).isNotEqualTo("BROKEN"));
    }

    @Test
    void aSecondCampaignIsRefusedWhileOneIsRunning() {
        FolderResponse folder = newFolder();
        upload(folder);
        upload(folder);
        upload(folder);
        // One document per batch and a pause after each: the campaign lasts about a second.
        properties.setBatchSize(1);
        properties.setBatchPause(Duration.ofMillis(500));

        IntegrityCampaign running = start(new StartIntegrityCampaignRequest(null, folder.id(), null));
        assertThat(running.status()).isEqualTo(IntegrityCampaignStatus.RUNNING);

        webTestClient.post().uri(CAMPAIGNS)
                .body(BodyInserters.fromValue(new StartIntegrityCampaignRequest(null, folder.id(), null)))
                .exchange().expectStatus().isEqualTo(409);

        IntegrityCampaignReport ended = awaitEnd(running.id());
        assertThat(ended.campaign().status()).isEqualTo(IntegrityCampaignStatus.COMPLETED);
        assertThat(ended.campaign().checked()).isEqualTo(3);

        // Once it has ended, the next one is accepted.
        assertThat(runOn(folder, null).campaign().status()).isEqualTo(IntegrityCampaignStatus.COMPLETED);
    }

    @Test
    void whenCampaignsAreOffStartingOneIsRefused_butOneDocumentCanStillBeVerified() {
        FolderResponse folder = newFolder();
        UploadResponse doc = upload(folder);
        properties.setActive("false");

        webTestClient.post().uri(CAMPAIGNS)
                .body(BodyInserters.fromValue(new StartIntegrityCampaignRequest(null, folder.id(), null)))
                .exchange().expectStatus().isEqualTo(409);

        assertThat(verifyOne(doc.id()).outcome()).isEqualTo(IntegrityOutcome.MATCH);
    }

    @Test
    void badRequestsAreRefused() {
        webTestClient.post().uri(CAMPAIGNS)
                .body(BodyInserters.fromValue(new StartIntegrityCampaignRequest(IntegrityCampaignMode.FOLDER, null, null)))
                .exchange().expectStatus().isBadRequest();
        webTestClient.post().uri(CAMPAIGNS)
                .body(BodyInserters.fromValue(new StartIntegrityCampaignRequest(null, UUID.randomUUID(), null)))
                .exchange().expectStatus().isNotFound();
        webTestClient.post().uri(CAMPAIGNS)
                .body(BodyInserters.fromValue(new StartIntegrityCampaignRequest(null, newFolder().id(), 0L)))
                .exchange().expectStatus().isBadRequest();
        webTestClient.get().uri(CAMPAIGNS + "/{id}", UUID.randomUUID())
                .exchange().expectStatus().isNotFound();
        webTestClient.get().uri(RestApiVersion.API_PREFIX + "/audit/integrity/documents/{id}", UUID.randomUUID())
                .exchange().expectStatus().isNotFound();
    }

    /** Findings are evidence: the database refuses to change or remove one, whoever asks. */
    @Test
    void findingsCannotBeChangedOrDeleted() throws Exception {
        FolderResponse folder = newFolder();
        alterStoredObject(upload(folder));
        IntegrityCampaignReport result = runOn(folder, null);
        assertThat(result.findings()).hasSize(1);

        StepVerifier.create(databaseClient.sql("UPDATE integrity_finding SET outcome = 'MATCH' WHERE campaign_id = $1")
                        .bind("$1", result.campaign().id()).fetch().rowsUpdated())
                .expectErrorMatches(e -> e.getMessage() != null && e.getMessage().contains("immutable"))
                .verify();
        StepVerifier.create(databaseClient.sql("DELETE FROM integrity_finding WHERE campaign_id = $1")
                        .bind("$1", result.campaign().id()).fetch().rowsUpdated())
                .expectErrorMatches(e -> e.getMessage() != null && e.getMessage().contains("immutable"))
                .verify();

        assertThat(report(result.campaign().id()).findings()).hasSize(1);
    }
}
