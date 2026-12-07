package org.openfilz.dms.service.integrity;

import lombok.extern.slf4j.Slf4j;
import org.openfilz.dms.config.IntegrityCampaignProperties;
import org.openfilz.dms.dto.integrity.IntegrityVerification;
import org.openfilz.dms.dto.response.DocumentIntegrityRecord;
import org.openfilz.dms.enums.DocumentType;
import org.openfilz.dms.enums.IntegrityOutcome;
import org.openfilz.dms.exception.DocumentNotFoundException;
import org.openfilz.dms.repository.DocumentRepository;
import org.openfilz.dms.service.ChecksumService;
import org.openfilz.dms.service.DocumentIntegrityService;
import org.openfilz.dms.service.StorageService;
import org.springframework.core.io.Resource;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.UUID;

/**
 * Default {@link IntegrityVerificationService}.
 * <p>
 * The bytes are read through {@link StorageService#loadFile}, the same door a download uses, and
 * hashed here. That is deliberate: whatever a deployment wraps around its storage (a decrypting
 * layer, a write-once bucket) is in the path, so the fingerprint is taken of the content a reader
 * would get, which is what the ledger recorded at upload. It is also the reason this class does
 * not depend on the upload-time checksum beans, which exist only when checksums are switched on:
 * a deployment that turned them off still has a ledger worth checking.
 * <p>
 * Nothing is read from storage for a document that has no ledger entry: there is nothing to
 * compare the bytes with.
 */
@Slf4j
@Service
public class IntegrityVerificationServiceImpl implements IntegrityVerificationService {

    private static final int BUFFER_SIZE = 64 * 1024;
    private static final int MAX_DETAIL_LENGTH = 500;

    private final DocumentRepository documentRepository;
    private final DocumentIntegrityService documentIntegrityService;
    private final StorageService storageService;
    private final IntegrityCampaignProperties properties;

    public IntegrityVerificationServiceImpl(DocumentRepository documentRepository,
                                            DocumentIntegrityService documentIntegrityService,
                                            StorageService storageService,
                                            IntegrityCampaignProperties properties) {
        this.documentRepository = documentRepository;
        this.documentIntegrityService = documentIntegrityService;
        this.storageService = storageService;
        this.properties = properties;
    }

    @Override
    public Mono<IntegrityVerification> verify(UUID documentId) {
        return documentRepository.findByIdAndActive(documentId, true)
                .filter(document -> document.getType() == DocumentType.FILE)
                .switchIfEmpty(Mono.error(() -> new DocumentNotFoundException(DocumentType.FILE, documentId)))
                .flatMap(document -> verify(document.getId(), document.getStoragePath()));
    }

    @Override
    public Mono<IntegrityVerification> verify(UUID documentId, String storagePath) {
        return documentIntegrityService.latest(documentId)
                .flatMap(entry -> compare(documentId, storagePath, entry))
                .switchIfEmpty(Mono.fromSupplier(() -> result(documentId, storagePath,
                        IntegrityOutcome.NOT_LEDGERED, null, null, null)));
    }

    private Mono<IntegrityVerification> compare(UUID documentId, String storagePath, DocumentIntegrityRecord entry) {
        if (!ChecksumService.SHA_256.equalsIgnoreCase(entry.algorithm())) {
            // A fingerprint this version cannot recompute was not verified. Saying so is honest;
            // calling it a mismatch would accuse the document of our own limitation.
            return Mono.just(result(documentId, storagePath, IntegrityOutcome.NOT_LEDGERED, null, null,
                    "ledger algorithm " + entry.algorithm() + " is not supported"));
        }
        if (storagePath == null || storagePath.isBlank()) {
            return Mono.just(result(documentId, storagePath, IntegrityOutcome.UNREADABLE, entry.hash(), null,
                    "the document has no storage path"));
        }
        return sha256(storagePath)
                .map(actual -> actual.equalsIgnoreCase(entry.hash())
                        ? result(documentId, storagePath, IntegrityOutcome.MATCH, entry.hash(), actual, null)
                        : result(documentId, storagePath, IntegrityOutcome.MISMATCH, entry.hash(), actual,
                        mismatchDetail(storagePath, entry)))
                .timeout(properties.getDocumentTimeout())
                // Whatever storage answered - object gone, access refused, backend down, read too
                // slow - the record could not be produced. That is the outcome, with the cause kept.
                .onErrorResume(error -> Mono.just(result(documentId, storagePath, IntegrityOutcome.UNREADABLE,
                        entry.hash(), null, describe(error))));
    }

    /** Streams the object once through the digest; nothing is buffered beyond one chunk. */
    private Mono<String> sha256(String storagePath) {
        return storageService.loadFile(storagePath)
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("storage returned no content")))
                .flatMap(this::digest)
                .subscribeOn(Schedulers.boundedElastic());
    }

    private Mono<String> digest(Resource resource) {
        return Mono.fromCallable(() -> MessageDigest.getInstance(ChecksumService.SHA_256))
                .flatMap(digest -> DataBufferUtils.read(resource, DefaultDataBufferFactory.sharedInstance, BUFFER_SIZE)
                        .doOnNext(buffer -> {
                            try {
                                byte[] bytes = new byte[buffer.readableByteCount()];
                                buffer.read(bytes);
                                digest.update(bytes);
                            } finally {
                                DataBufferUtils.release(buffer);
                            }
                        })
                        .then(Mono.fromCallable(() -> HexFormat.of().formatHex(digest.digest()))));
    }

    private static String mismatchDetail(String storagePath, DocumentIntegrityRecord entry) {
        if (entry.storagePath() != null && !entry.storagePath().equals(storagePath)) {
            return "the ledger entry was recorded for another object: " + entry.storagePath();
        }
        return null;
    }

    private static String describe(Throwable error) {
        Throwable root = error;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String text = root.getClass().getSimpleName() + (root.getMessage() == null ? "" : ": " + root.getMessage());
        return text.length() > MAX_DETAIL_LENGTH ? text.substring(0, MAX_DETAIL_LENGTH) : text;
    }

    private static IntegrityVerification result(UUID documentId, String storagePath, IntegrityOutcome outcome,
                                                String expected, String actual, String detail) {
        return new IntegrityVerification(documentId, storagePath, outcome, expected, actual, detail, OffsetDateTime.now());
    }
}
