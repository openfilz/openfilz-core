package org.openfilz.dms.controller.rest;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.openfilz.dms.config.RestApiVersion;
import org.openfilz.dms.dto.integrity.IntegrityCampaign;
import org.openfilz.dms.dto.integrity.IntegrityCampaignReport;
import org.openfilz.dms.dto.integrity.IntegrityVerification;
import org.openfilz.dms.dto.integrity.StartIntegrityCampaignRequest;
import org.openfilz.dms.enums.IntegrityCampaignTrigger;
import org.openfilz.dms.service.integrity.IntegrityAlertListener;
import org.openfilz.dms.service.integrity.IntegrityCampaignService;
import org.openfilz.dms.service.integrity.IntegrityVerificationService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.UUID;

import static org.openfilz.dms.config.RestApiVersion.ENDPOINT_AUDIT;
import static org.openfilz.dms.config.RestApiVersion.ENDPOINT_INTEGRITY;

/**
 * Integrity verification campaigns.
 * <p>
 * Mounted under {@code /audit} on purpose: the security service answers that whole prefix with
 * the AUDITOR role, for every HTTP method, so starting a campaign is an auditor's action like
 * reading the audit trail is. Nothing here changes a document, which is also why the POST stays
 * open on a write-once deployment.
 */
@RestController
@RequestMapping(RestApiVersion.API_PREFIX + ENDPOINT_AUDIT + ENDPOINT_INTEGRITY)
@RequiredArgsConstructor
@SecurityRequirement(name = "keycloak_auth")
public class IntegrityCampaignController {

    private static final int MAX_CAMPAIGNS = 100;
    private static final int MAX_FINDINGS = 1000;

    private final IntegrityCampaignService campaignService;
    private final IntegrityVerificationService verificationService;
    private final IntegrityAlertListener alertListener;

    @PostMapping("/campaigns")
    @Operation(summary = "Start an integrity campaign",
            description = "Starts a campaign that recomputes document fingerprints from storage and compares them "
                    + "with the integrity ledger. Returns at once with the campaign, which goes on in the "
                    + "background: poll GET /audit/integrity/campaigns/{id} for its progress and its findings. "
                    + "409 when a campaign is already running or campaigns are not enabled on this server.")
    public Mono<ResponseEntity<IntegrityCampaign>> startCampaign(
            @Valid @RequestBody(required = false) Mono<StartIntegrityCampaignRequest> request) {
        return request.map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty())
                .flatMap(body -> campaignService.start(IntegrityCampaignTrigger.MANUAL, body.orElse(null)))
                .map(campaign -> ResponseEntity.status(HttpStatus.ACCEPTED).body(campaign));
    }

    @GetMapping("/campaigns")
    @Operation(summary = "List recent integrity campaigns",
            description = "The most recent campaigns, newest first, with their counters. `notLedgered` counts "
                    + "documents that have no ledger entry: they were not verified and are not part of `matched`.")
    public Flux<IntegrityCampaign> listCampaigns(
            @Parameter(description = "Number of campaigns to return, 100 at most. Default 20")
            @RequestParam(required = false) Integer limit) {
        return campaignService.recent(clamp(limit, 20, MAX_CAMPAIGNS));
    }

    @GetMapping("/campaigns/{id}")
    @Operation(summary = "Get an integrity campaign and its findings",
            description = "The campaign with a page of its findings (documents whose bytes no longer match the "
                    + "ledger, or that could not be read), oldest first. `findingsTruncated` tells whether more "
                    + "findings follow this page.")
    public Mono<IntegrityCampaignReport> getCampaign(
            @Parameter(description = "ID of the campaign") @PathVariable("id") UUID campaignId,
            @Parameter(description = "Number of findings to return, 1000 at most. Default 200")
            @RequestParam(required = false) Integer findingsLimit,
            @Parameter(description = "Number of findings to skip. Default 0")
            @RequestParam(required = false) Long findingsOffset) {
        return campaignService.report(campaignId, clamp(findingsLimit, 200, MAX_FINDINGS),
                findingsOffset == null || findingsOffset < 0 ? 0 : findingsOffset);
    }

    @GetMapping("/documents/{id}")
    @Operation(summary = "Verify one document now",
            description = "Recomputes the fingerprint of one file from storage and compares it with the newest "
                    + "entry of its integrity ledger. Outcome: MATCH, MISMATCH, UNREADABLE, or NOT_LEDGERED when "
                    + "the document has no ledger entry (nothing to compare with). Reads the whole file; "
                    + "changes nothing. Available whether or not campaigns are enabled.")
    public Mono<IntegrityVerification> verifyDocument(
            @Parameter(description = "ID of the file to verify") @PathVariable("id") UUID documentId) {
        return verificationService.verify(documentId)
                .flatMap(verification -> verification.outcome().isIncident()
                        ? alertListener.onIncident(null, verification)
                        .onErrorResume(_ -> Mono.empty())
                        .thenReturn(verification)
                        : Mono.just(verification));
    }

    private static int clamp(Integer value, int defaultValue, int max) {
        if (value == null || value < 1) {
            return defaultValue;
        }
        return Math.min(value, max);
    }
}
