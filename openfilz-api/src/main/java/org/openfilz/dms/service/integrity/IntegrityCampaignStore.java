package org.openfilz.dms.service.integrity;

import lombok.RequiredArgsConstructor;
import org.openfilz.dms.dto.integrity.IntegrityCampaign;
import org.openfilz.dms.dto.integrity.IntegrityFinding;
import org.openfilz.dms.dto.integrity.IntegrityVerification;
import org.openfilz.dms.enums.IntegrityCampaignMode;
import org.openfilz.dms.enums.IntegrityCampaignStatus;
import org.openfilz.dms.enums.IntegrityCampaignTrigger;
import org.openfilz.dms.enums.IntegrityOutcome;
import org.openfilz.dms.exception.IntegrityCampaignConflictException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.reactive.TransactionalOperator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import io.r2dbc.spi.Readable;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Database side of the integrity campaigns: the campaign rows, their findings, the per-document
 * "last verified" index, and the queries that pick the next documents to check.
 * <p>
 * Every statement here is small and bounded. Documents are selected a batch at a time by keyset
 * (never an OFFSET, never the whole table), and each check is recorded in its own short
 * transaction.
 */
@Repository
@RequiredArgsConstructor
public class IntegrityCampaignStore {

    /** A document a campaign is about to check. */
    public record Candidate(UUID documentId, String storagePath, OffsetDateTime lastVerifiedAt) {
    }

    private static final String CAMPAIGN_COLUMNS = """
            id, started_at, finished_at, trigger, mode, scope_folder_id, status, max_documents, checked, matched, \
            mismatched, unreadable, not_ledgered, failure_reason, requested_by""";

    private static final String RUNNING = IntegrityCampaignStatus.RUNNING.name();

    /** Files of the scope: every active file, or the active files under one folder. */
    private static final String ACTIVE_FILE = " d.type = 'FILE' AND d.active = true ";

    private static final String IN_FOLDER_SUBTREE = """
             AND d.parent_id IN (
                WITH RECURSIVE subtree(id) AS (
                    SELECT CAST(:folderId AS uuid)
                    UNION ALL
                    SELECT c.id FROM documents c JOIN subtree s ON c.parent_id = s.id WHERE c.type = 'FOLDER'
                )
                SELECT id FROM subtree)
            """;

    private final DatabaseClient databaseClient;
    private final TransactionalOperator tx;

    // ------------------------------------------------------------------ campaigns

    /**
     * Creates the campaign row, RUNNING and owned by {@code runnerId}. The partial unique index on
     * RUNNING rows is what refuses a second campaign, on this instance or any other.
     */
    public Mono<IntegrityCampaign> create(UUID id, IntegrityCampaignTrigger trigger, IntegrityCampaignMode mode,
                                          UUID scopeFolderId, Long maxDocuments, String requestedBy, UUID runnerId) {
        DatabaseClient.GenericExecuteSpec spec = databaseClient.sql("""
                        INSERT INTO integrity_campaign (id, trigger, mode, scope_folder_id, status, max_documents, requested_by, runner_id)
                        VALUES (:id, :trigger, :mode, :scopeFolderId, :status, :maxDocuments, :requestedBy, :runnerId)
                        RETURNING\s""" + CAMPAIGN_COLUMNS)
                .bind("id", id)
                .bind("trigger", trigger.name())
                .bind("mode", mode.name())
                .bind("status", RUNNING)
                .bind("runnerId", runnerId);
        spec = bindNullable(spec, "scopeFolderId", scopeFolderId, UUID.class);
        spec = bindNullable(spec, "maxDocuments", maxDocuments, Long.class);
        spec = bindNullable(spec, "requestedBy", requestedBy, String.class);
        return spec.map(IntegrityCampaignStore::toCampaign).one()
                .onErrorMap(DuplicateKeyException.class, _ ->
                        new IntegrityCampaignConflictException("An integrity campaign is already running"));
    }

    /**
     * Takes over one RUNNING campaign whose runner has been silent for longer than
     * {@code staleAfter}. Atomic: two instances looking at the same time cannot both get it.
     */
    public Mono<IntegrityCampaign> claimStale(Duration staleAfter, UUID runnerId) {
        return databaseClient.sql("""
                        UPDATE integrity_campaign SET runner_id = :runnerId, heartbeat_at = CURRENT_TIMESTAMP
                        WHERE status = :status AND heartbeat_at < CURRENT_TIMESTAMP - (:staleSeconds * INTERVAL '1 second')
                        RETURNING\s""" + CAMPAIGN_COLUMNS)
                .bind("runnerId", runnerId)
                .bind("status", RUNNING)
                .bind("staleSeconds", (double) staleAfter.toSeconds())
                .map(IntegrityCampaignStore::toCampaign).one();
    }

    /** Sign of life of the runner. Returns {@code false} when the campaign is no longer its own. */
    public Mono<Boolean> heartbeat(UUID campaignId, UUID runnerId) {
        return databaseClient.sql("""
                        UPDATE integrity_campaign SET heartbeat_at = CURRENT_TIMESTAMP
                        WHERE id = :id AND runner_id = :runnerId AND status = :status
                        """)
                .bind("id", campaignId).bind("runnerId", runnerId).bind("status", RUNNING)
                .fetch().rowsUpdated().map(rows -> rows > 0);
    }

    /**
     * Records one check: the campaign counters, the document's "last verified" row and, for an
     * incident, the finding. One short transaction, so a campaign interrupted at any point has
     * counted exactly the documents it recorded.
     *
     * @return {@code false}, with nothing written, when the campaign is no longer RUNNING under
     * this runner (another instance took it over): the caller must stop
     */
    public Mono<Boolean> recordCheck(UUID campaignId, UUID runnerId, IntegrityVerification verification) {
        IntegrityOutcome outcome = verification.outcome();
        Mono<Boolean> counted = databaseClient.sql("""
                        UPDATE integrity_campaign SET
                            checked = checked + 1,
                            matched = matched + :matched,
                            mismatched = mismatched + :mismatched,
                            unreadable = unreadable + :unreadable,
                            not_ledgered = not_ledgered + :notLedgered,
                            heartbeat_at = CURRENT_TIMESTAMP
                        WHERE id = :id AND runner_id = :runnerId AND status = :status
                        """)
                .bind("matched", outcome == IntegrityOutcome.MATCH ? 1 : 0)
                .bind("mismatched", outcome == IntegrityOutcome.MISMATCH ? 1 : 0)
                .bind("unreadable", outcome == IntegrityOutcome.UNREADABLE ? 1 : 0)
                .bind("notLedgered", outcome == IntegrityOutcome.NOT_LEDGERED ? 1 : 0)
                .bind("id", campaignId).bind("runnerId", runnerId).bind("status", RUNNING)
                .fetch().rowsUpdated().map(rows -> rows > 0);

        return counted.flatMap(owned -> {
            if (!owned) {
                return Mono.just(false);
            }
            Mono<Void> finding = outcome.isIncident() ? insertFinding(campaignId, verification) : Mono.empty();
            return markVerified(verification.documentId(), outcome, campaignId).then(finding).thenReturn(true);
        }).as(tx::transactional);
    }

    private Mono<Void> markVerified(UUID documentId, IntegrityOutcome outcome, UUID campaignId) {
        return databaseClient.sql("""
                        INSERT INTO integrity_verification (document_id, last_verified_at, last_outcome, last_campaign_id)
                        VALUES (:documentId, CURRENT_TIMESTAMP, :outcome, :campaignId)
                        ON CONFLICT (document_id) DO UPDATE SET
                            last_verified_at = EXCLUDED.last_verified_at,
                            last_outcome = EXCLUDED.last_outcome,
                            last_campaign_id = EXCLUDED.last_campaign_id
                        """)
                .bind("documentId", documentId).bind("outcome", outcome.name()).bind("campaignId", campaignId)
                .then();
    }

    private Mono<Void> insertFinding(UUID campaignId, IntegrityVerification v) {
        DatabaseClient.GenericExecuteSpec spec = databaseClient.sql("""
                        INSERT INTO integrity_finding (id, campaign_id, document_id, storage_path, outcome, expected_hash, actual_hash, detail)
                        VALUES (:id, :campaignId, :documentId, :storagePath, :outcome, :expectedHash, :actualHash, :detail)
                        """)
                .bind("id", UUID.randomUUID())
                .bind("campaignId", campaignId)
                .bind("documentId", v.documentId())
                .bind("outcome", v.outcome().name());
        spec = bindNullable(spec, "storagePath", v.storagePath(), String.class);
        spec = bindNullable(spec, "expectedHash", v.expectedHash(), String.class);
        spec = bindNullable(spec, "actualHash", v.actualHash(), String.class);
        spec = bindNullable(spec, "detail", v.detail(), String.class);
        return spec.then();
    }

    /**
     * Ends a campaign. Returns the final row, or empty when it was no longer RUNNING under this
     * runner.
     */
    public Mono<IntegrityCampaign> finish(UUID campaignId, UUID runnerId, IntegrityCampaignStatus status, String failureReason) {
        DatabaseClient.GenericExecuteSpec spec = databaseClient.sql("""
                        UPDATE integrity_campaign SET status = :newStatus, finished_at = CURRENT_TIMESTAMP, failure_reason = :failureReason
                        WHERE id = :id AND runner_id = :runnerId AND status = :status
                        RETURNING\s""" + CAMPAIGN_COLUMNS)
                .bind("newStatus", status.name())
                .bind("id", campaignId).bind("runnerId", runnerId).bind("status", RUNNING);
        spec = bindNullable(spec, "failureReason", failureReason, String.class);
        return spec.map(IntegrityCampaignStore::toCampaign).one();
    }

    public Mono<IntegrityCampaign> findById(UUID campaignId) {
        return databaseClient.sql("SELECT " + CAMPAIGN_COLUMNS + " FROM integrity_campaign WHERE id = :id")
                .bind("id", campaignId)
                .map(IntegrityCampaignStore::toCampaign).one();
    }

    /** The most recent campaigns, newest first. */
    public Flux<IntegrityCampaign> findRecent(int limit) {
        return databaseClient.sql("SELECT " + CAMPAIGN_COLUMNS + " FROM integrity_campaign ORDER BY started_at DESC, id LIMIT :limit")
                .bind("limit", limit)
                .map(IntegrityCampaignStore::toCampaign).all();
    }

    /** A page of a campaign's findings, oldest first. */
    public Flux<IntegrityFinding> findFindings(UUID campaignId, int limit, long offset) {
        return databaseClient.sql("""
                        SELECT id, campaign_id, document_id, storage_path, outcome, expected_hash, actual_hash, detail, detected_at
                        FROM integrity_finding WHERE campaign_id = :campaignId
                        ORDER BY detected_at, id LIMIT :limit OFFSET :offset
                        """)
                .bind("campaignId", campaignId).bind("limit", limit).bind("offset", offset)
                .map(row -> new IntegrityFinding(
                        row.get("id", UUID.class),
                        row.get("campaign_id", UUID.class),
                        row.get("document_id", UUID.class),
                        row.get("storage_path", String.class),
                        IntegrityOutcome.valueOf(row.get("outcome", String.class)),
                        row.get("expected_hash", String.class),
                        row.get("actual_hash", String.class),
                        row.get("detail", String.class),
                        row.get("detected_at", OffsetDateTime.class)))
                .all();
    }

    // ------------------------------------------------------------------ candidates

    /**
     * Files of the scope that no campaign ever checked, by id, after {@code afterId}. They come
     * first in every mode: a document never verified has waited longest of all.
     */
    public Flux<Candidate> nextNeverVerified(UUID scopeFolderId, UUID afterId, int limit) {
        StringBuilder sql = new StringBuilder("SELECT d.id, d.storage_path FROM documents d WHERE")
                .append(ACTIVE_FILE)
                .append(" AND NOT EXISTS (SELECT 1 FROM integrity_verification v WHERE v.document_id = d.id)");
        if (afterId != null) {
            sql.append(" AND d.id > :afterId");
        }
        if (scopeFolderId != null) {
            sql.append(IN_FOLDER_SUBTREE);
        }
        sql.append(" ORDER BY d.id LIMIT :limit");
        DatabaseClient.GenericExecuteSpec spec = databaseClient.sql(sql.toString()).bind("limit", limit);
        if (afterId != null) {
            spec = spec.bind("afterId", afterId);
        }
        if (scopeFolderId != null) {
            spec = spec.bind("folderId", scopeFolderId);
        }
        return spec.map(row -> new Candidate(row.get("id", UUID.class), row.get("storage_path", String.class), null)).all();
    }

    /**
     * Files of the scope last checked before {@code before} (the start of the running campaign, so
     * a document is never taken twice by the same campaign), the one verified longest ago first,
     * after the {@code (afterVerifiedAt, afterId)} position.
     */
    public Flux<Candidate> nextOldestVerified(UUID scopeFolderId, OffsetDateTime before,
                                              OffsetDateTime afterVerifiedAt, UUID afterId, int limit) {
        StringBuilder sql = new StringBuilder("""
                SELECT d.id, d.storage_path, v.last_verified_at
                FROM integrity_verification v JOIN documents d ON d.id = v.document_id
                WHERE v.last_verified_at < :before AND""").append(ACTIVE_FILE);
        if (afterVerifiedAt != null) {
            sql.append(" AND (v.last_verified_at, v.document_id) > (:afterVerifiedAt, :afterId)");
        }
        if (scopeFolderId != null) {
            sql.append(IN_FOLDER_SUBTREE);
        }
        sql.append(" ORDER BY v.last_verified_at, v.document_id LIMIT :limit");
        DatabaseClient.GenericExecuteSpec spec = databaseClient.sql(sql.toString())
                .bind("before", before).bind("limit", limit);
        if (afterVerifiedAt != null) {
            spec = spec.bind("afterVerifiedAt", afterVerifiedAt).bind("afterId", afterId);
        }
        if (scopeFolderId != null) {
            spec = spec.bind("folderId", scopeFolderId);
        }
        return spec.map(row -> new Candidate(row.get("id", UUID.class), row.get("storage_path", String.class),
                row.get("last_verified_at", OffsetDateTime.class))).all();
    }

    /**
     * Drops the "last verified" rows of documents that no longer exist. Housekeeping of scheduling
     * state only: findings and ledger entries are never touched.
     */
    public Mono<Long> deleteOrphanVerifications() {
        return databaseClient.sql("""
                        DELETE FROM integrity_verification v
                        WHERE NOT EXISTS (SELECT 1 FROM documents d WHERE d.id = v.document_id)
                        """)
                .fetch().rowsUpdated();
    }

    // ------------------------------------------------------------------ mapping

    private static IntegrityCampaign toCampaign(Readable row) {
        return new IntegrityCampaign(
                row.get("id", UUID.class),
                row.get("started_at", OffsetDateTime.class),
                row.get("finished_at", OffsetDateTime.class),
                IntegrityCampaignTrigger.valueOf(row.get("trigger", String.class)),
                IntegrityCampaignMode.valueOf(row.get("mode", String.class)),
                row.get("scope_folder_id", UUID.class),
                IntegrityCampaignStatus.valueOf(row.get("status", String.class)),
                row.get("max_documents", Long.class),
                number(row, "checked"),
                number(row, "matched"),
                number(row, "mismatched"),
                number(row, "unreadable"),
                number(row, "not_ledgered"),
                row.get("failure_reason", String.class),
                row.get("requested_by", String.class));
    }

    private static long number(Readable row, String column) {
        Long value = row.get(column, Long.class);
        return value == null ? 0 : value;
    }

    private static <T> DatabaseClient.GenericExecuteSpec bindNullable(DatabaseClient.GenericExecuteSpec spec,
                                                                      String name, T value, Class<T> type) {
        return value == null ? spec.bindNull(name, type) : spec.bind(name, value);
    }
}
