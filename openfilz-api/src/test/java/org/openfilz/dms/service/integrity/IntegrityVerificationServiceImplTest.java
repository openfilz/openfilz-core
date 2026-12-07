package org.openfilz.dms.service.integrity;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.openfilz.dms.config.IntegrityCampaignProperties;
import org.openfilz.dms.dto.integrity.IntegrityVerification;
import org.openfilz.dms.dto.response.DocumentIntegrityRecord;
import org.openfilz.dms.entity.Document;
import org.openfilz.dms.enums.DocumentType;
import org.openfilz.dms.enums.IntegrityOutcome;
import org.openfilz.dms.exception.DocumentNotFoundException;
import org.openfilz.dms.repository.DocumentRepository;
import org.openfilz.dms.service.DocumentIntegrityService;
import org.openfilz.dms.service.StorageService;
import org.springframework.core.io.ByteArrayResource;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The four outcomes of checking one document, and above all that a document with no ledger entry
 * is neither a match nor a mismatch.
 */
@ExtendWith(MockitoExtension.class)
class IntegrityVerificationServiceImplTest {

    private static final String PATH = "object#file.txt";
    private static final byte[] CONTENT = "the bytes that were fingerprinted".getBytes(StandardCharsets.UTF_8);

    @Mock
    private DocumentRepository documentRepository;
    @Mock
    private DocumentIntegrityService ledger;
    @Mock
    private StorageService storageService;

    private IntegrityCampaignProperties properties;
    private IntegrityVerificationServiceImpl service;
    private final UUID documentId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        properties = new IntegrityCampaignProperties();
        service = new IntegrityVerificationServiceImpl(documentRepository, ledger, storageService, properties);
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private DocumentIntegrityRecord entry(String hash, String algorithm, String path) {
        return new DocumentIntegrityRecord(documentId, path, null, algorithm, hash, OffsetDateTime.now(), "someone");
    }

    private void stored(byte[] bytes) {
        doReturn(Mono.just(new ByteArrayResource(bytes))).when(storageService).loadFile(PATH);
    }

    @Test
    void bytesEqualToTheLedgerAreAMatch() throws Exception {
        when(ledger.latest(documentId)).thenReturn(Mono.just(entry(sha256(CONTENT), "SHA-256", PATH)));
        stored(CONTENT);

        IntegrityVerification result = service.verify(documentId, PATH).block();

        assertThat(result.outcome()).isEqualTo(IntegrityOutcome.MATCH);
        assertThat(result.expectedHash()).isEqualTo(sha256(CONTENT));
        assertThat(result.actualHash()).isEqualTo(sha256(CONTENT));
        assertThat(result.storagePath()).isEqualTo(PATH);
    }

    @Test
    void theLedgerHashIsComparedWhateverItsCase() throws Exception {
        when(ledger.latest(documentId)).thenReturn(Mono.just(entry(sha256(CONTENT).toUpperCase(), "sha-256", PATH)));
        stored(CONTENT);

        assertThat(service.verify(documentId, PATH).block().outcome()).isEqualTo(IntegrityOutcome.MATCH);
    }

    @Test
    void changedBytesAreAMismatchCarryingBothFingerprints() throws Exception {
        byte[] altered = "the bytes that were fingerprinteD".getBytes(StandardCharsets.UTF_8);
        when(ledger.latest(documentId)).thenReturn(Mono.just(entry(sha256(CONTENT), "SHA-256", PATH)));
        stored(altered);

        IntegrityVerification result = service.verify(documentId, PATH).block();

        assertThat(result.outcome()).isEqualTo(IntegrityOutcome.MISMATCH);
        assertThat(result.expectedHash()).isEqualTo(sha256(CONTENT));
        assertThat(result.actualHash()).isEqualTo(sha256(altered));
        assertThat(result.detail()).isNull();
    }

    @Test
    void aMismatchSaysWhenTheLedgerEntryWasRecordedForAnotherObject() throws Exception {
        when(ledger.latest(documentId)).thenReturn(Mono.just(entry(sha256(CONTENT), "SHA-256", "another#object")));
        stored("other content".getBytes(StandardCharsets.UTF_8));

        IntegrityVerification result = service.verify(documentId, PATH).block();

        assertThat(result.outcome()).isEqualTo(IntegrityOutcome.MISMATCH);
        assertThat(result.detail()).contains("another#object");
    }

    @Test
    void anObjectStorageCannotProduceIsUnreadableNotAnError() throws Exception {
        when(ledger.latest(documentId)).thenReturn(Mono.just(entry(sha256(CONTENT), "SHA-256", PATH)));
        doReturn(Mono.error(new RuntimeException("Error loading file", new java.io.FileNotFoundException("gone"))))
                .when(storageService).loadFile(PATH);

        IntegrityVerification result = service.verify(documentId, PATH).block();

        assertThat(result.outcome()).isEqualTo(IntegrityOutcome.UNREADABLE);
        assertThat(result.expectedHash()).isEqualTo(sha256(CONTENT));
        assertThat(result.actualHash()).isNull();
        assertThat(result.detail()).contains("FileNotFoundException").contains("gone");
    }

    @Test
    void aReadThatNeverEndsIsUnreadable() throws Exception {
        properties.setDocumentTimeout(Duration.ofMillis(50));
        when(ledger.latest(documentId)).thenReturn(Mono.just(entry(sha256(CONTENT), "SHA-256", PATH)));
        doReturn(Mono.never()).when(storageService).loadFile(PATH);

        assertThat(service.verify(documentId, PATH).block(Duration.ofSeconds(5)).outcome())
                .isEqualTo(IntegrityOutcome.UNREADABLE);
    }

    @Test
    void aLedgeredDocumentWithoutStoragePathIsUnreadable() throws Exception {
        when(ledger.latest(documentId)).thenReturn(Mono.just(entry(sha256(CONTENT), "SHA-256", PATH)));

        assertThat(service.verify(documentId, null).block().outcome()).isEqualTo(IntegrityOutcome.UNREADABLE);
        verify(storageService, never()).loadFile(any());
    }

    /** The decision the report's credibility rests on. */
    @Test
    void aDocumentWithNoLedgerEntryIsNotLedgered_neitherMatchNorMismatch_andIsNotEvenRead() {
        when(ledger.latest(documentId)).thenReturn(Mono.empty());

        IntegrityVerification result = service.verify(documentId, PATH).block();

        assertThat(result.outcome())
                .isEqualTo(IntegrityOutcome.NOT_LEDGERED)
                .isNotEqualTo(IntegrityOutcome.MATCH)
                .isNotEqualTo(IntegrityOutcome.MISMATCH);
        assertThat(result.outcome().isIncident()).isFalse();
        assertThat(result.expectedHash()).isNull();
        assertThat(result.actualHash()).isNull();
        verify(storageService, never()).loadFile(any());
    }

    @Test
    void aFingerprintInAnAlgorithmThatCannotBeRecomputedIsNotLedgered() {
        when(ledger.latest(documentId)).thenReturn(Mono.just(entry("abc", "SHA-512", PATH)));

        IntegrityVerification result = service.verify(documentId, PATH).block();

        assertThat(result.outcome()).isEqualTo(IntegrityOutcome.NOT_LEDGERED);
        assertThat(result.detail()).contains("SHA-512");
        verify(storageService, never()).loadFile(any());
    }

    @Test
    void aLedgerThatCannotBeReadIsAnErrorNotAnOutcome() {
        when(ledger.latest(documentId)).thenReturn(Mono.error(new IllegalStateException("database down")));

        StepVerifier.create(service.verify(documentId, PATH))
                .expectErrorMessage("database down")
                .verify();
    }

    @Test
    void verifyingByIdReadsTheDocumentsStoragePath() throws Exception {
        Document file = Document.builder().id(documentId).type(DocumentType.FILE).storagePath(PATH).build();
        when(documentRepository.findByIdAndActive(documentId, true)).thenReturn(Mono.just(file));
        when(ledger.latest(documentId)).thenReturn(Mono.just(entry(sha256(CONTENT), "SHA-256", PATH)));
        stored(CONTENT);

        assertThat(service.verify(documentId).block().outcome()).isEqualTo(IntegrityOutcome.MATCH);
    }

    @Test
    void verifyingAFolderOrAnUnknownIdIsNotFound() {
        Document folder = Document.builder().id(documentId).type(DocumentType.FOLDER).build();
        when(documentRepository.findByIdAndActive(documentId, true)).thenReturn(Mono.just(folder));
        StepVerifier.create(service.verify(documentId)).expectError(DocumentNotFoundException.class).verify();

        UUID unknown = UUID.randomUUID();
        when(documentRepository.findByIdAndActive(unknown, true)).thenReturn(Mono.empty());
        StepVerifier.create(service.verify(unknown)).expectError(DocumentNotFoundException.class).verify();
    }

    @Test
    void onlyMismatchAndUnreadableAreIncidents() {
        assertThat(IntegrityOutcome.MISMATCH.isIncident()).isTrue();
        assertThat(IntegrityOutcome.UNREADABLE.isIncident()).isTrue();
        assertThat(IntegrityOutcome.MATCH.isIncident()).isFalse();
        assertThat(IntegrityOutcome.NOT_LEDGERED.isIncident()).isFalse();
    }
}
