package org.openfilz.dms.service.impl;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.openfilz.dms.config.CommonProperties;
import org.openfilz.dms.config.SignatureProperties;
import org.openfilz.dms.dto.signature.SigningLinkStatus;
import org.openfilz.dms.entity.Document;
import org.openfilz.dms.entity.SignatureEnvelope;
import org.openfilz.dms.entity.SignatureEvent;
import org.openfilz.dms.entity.SignatureRecipient;
import org.openfilz.dms.enums.SignatureAuthMethod;
import org.openfilz.dms.enums.SignatureEnvelopeStatus;
import org.openfilz.dms.enums.SignatureLinkReason;
import org.openfilz.dms.enums.SignatureRecipientRole;
import org.openfilz.dms.enums.SignatureRecipientStatus;
import org.openfilz.dms.repository.DocumentRepository;
import org.openfilz.dms.repository.SignatureEnvelopeRepository;
import org.openfilz.dms.repository.SignatureEventRepository;
import org.openfilz.dms.repository.SignatureFieldRepository;
import org.openfilz.dms.repository.SignatureRecipientRepository;
import org.openfilz.dms.service.AuditService;
import org.openfilz.dms.service.MetadataPostProcessor;
import org.openfilz.dms.service.SignaturePdfService;
import org.openfilz.dms.service.StorageService;
import org.openfilz.dms.service.signature.SignatureAccessPolicy;
import org.openfilz.dms.service.signature.SignatureActorResolver;
import org.openfilz.dms.service.signature.SignatureCompletionListener;
import org.openfilz.dms.service.signature.SignatureMailer;
import org.openfilz.dms.service.signature.SignatureNotifier;
import org.openfilz.dms.service.signature.SignatureOtpSender;
import org.openfilz.dms.service.signature.SignatureSealer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.reactive.TransactionalOperator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Link (re-)issuing and what a replaced link may learn. See
 * {@code openfilz-enterprise/docs/plan-esign-liens-remplaces.md} §4.2 and §5.1; the REST
 * behaviour is covered by {@code SignatureReplacedLinkIT}.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SignatureServiceImplLinkTest {

    @Mock SignatureEnvelopeRepository envelopeRepo;
    @Mock SignatureRecipientRepository recipientRepo;
    @Mock SignatureFieldRepository fieldRepo;
    @Mock SignatureEventRepository eventRepo;
    @Mock DocumentRepository documentRepository;
    @Mock StorageService storageService;
    @Mock SignaturePdfService pdfService;
    @Mock AuditService auditService;
    @Mock TransactionalOperator tx;
    @Mock SignatureAccessPolicy accessPolicy;
    @Mock SignatureActorResolver actorResolver;
    @Mock SignatureNotifier notifier;
    @Mock SignatureMailer mailer;
    @Mock SignatureSealer sealer;
    @Mock SignatureCompletionListener completionListener;
    @Mock SignatureOtpSender otpSender;
    @Mock ObjectProvider<MetadataPostProcessor> metadataPostProcessorProvider;

    private final SignatureProperties props = new SignatureProperties();
    private SignatureServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new SignatureServiceImpl(envelopeRepo, recipientRepo, fieldRepo, eventRepo, documentRepository,
                storageService, pdfService, auditService, tx, props, new CommonProperties(), accessPolicy, actorResolver,
                notifier, mailer, sealer, sealer, completionListener, List.of(otpSender), metadataPostProcessorProvider);
        when(pdfService.sha256Hex(any(byte[].class))).thenAnswer(inv -> sha((byte[]) inv.getArgument(0)));
        when(tx.transactional(any(Mono.class))).thenAnswer(inv -> inv.getArgument(0));
        when(recipientRepo.save(any(SignatureRecipient.class))).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(recipientRepo.retireToken(anyString(), any(), any(), anyString())).thenReturn(Mono.just(1));
        when(envelopeRepo.save(any(SignatureEnvelope.class))).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(eventRepo.save(any(SignatureEvent.class))).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(auditService.logAction(any(), any(), any(), any())).thenReturn(Mono.empty());
        when(accessPolicy.canManage(any(), any())).thenReturn(Mono.just(true));
        when(notifier.requested(any(), any())).thenReturn(Mono.empty());
        when(documentRepository.findByIdAndActive(any(), eq(true))).thenReturn(Mono.just(Document.builder().name("doc.pdf").build()));
    }

    // ── issueToken ────────────────────────────────────────────────────────

    @Test
    void issueToken_retiresThePreviousHash_resetsOtp_andRecordsWhy() {
        SignatureRecipient r = recipient();
        r.setTokenHash("old-hash");
        r.setOtpVerifiedAt(OffsetDateTime.now());
        r.setOtpRequestCount(3);
        r.setLinkRenewCount(2);
        OffsetDateTime renewedAt = OffsetDateTime.now().minusMinutes(5);
        r.setLinkRenewAt(renewedAt);

        SignatureServiceImpl.RecipientWithToken rt = service.issueToken(r, SignatureLinkReason.COPY, true);

        assertThat(rt.retiredHash()).isEqualTo("old-hash");
        assertThat(r.getTokenHash()).isEqualTo(sha(rt.rawToken().getBytes(StandardCharsets.UTF_8))).isNotEqualTo("old-hash");
        assertThat(r.getTokenIssuedBy()).isEqualTo(SignatureLinkReason.COPY);
        assertThat(r.getTokenIssuedAt()).isNotNull();
        assertThat(r.getOtpVerifiedAt()).as("every new link passes the OTP step again").isNull();
        assertThat(r.getOtpRequestCount()).isZero();
        // The renewal throttle spans the recipient's life: a new link must not reopen it.
        assertThat(r.getLinkRenewCount()).isEqualTo(2);
        assertThat(r.getLinkRenewAt()).isEqualTo(renewedAt);
    }

    @Test
    void issueToken_withoutRetire_keepsNothing() {
        SignatureRecipient r = recipient();
        r.setTokenHash("draft-hash");
        assertThat(service.issueToken(r, SignatureLinkReason.INVITATION, false).retiredHash()).isNull();
    }

    @Test
    void send_ofADraft_retiresNothing() {
        SignatureEnvelope env = envelope(SignatureEnvelopeStatus.DRAFT);
        SignatureRecipient r = recipient();
        r.setTokenHash("draft-hash");
        when(envelopeRepo.findById(env.getId())).thenReturn(Mono.just(env));
        when(recipientRepo.findByEnvelopeIdOrderByOrderIndexAscSortOrderAscIdAsc(env.getId())).thenReturn(Flux.just(r));
        when(fieldRepo.findByEnvelopeIdOrderBySortOrderAscIdAsc(env.getId())).thenReturn(Flux.empty());

        service.send(env.getId(), "sender@example.com").block();

        assertThat(r.getTokenIssuedBy()).isEqualTo(SignatureLinkReason.INVITATION);
        verify(recipientRepo, never()).retireToken(anyString(), any(), any(), anyString());
    }

    @Test
    void resend_retiresThePreviousLinkAsResend() {
        SignatureEnvelope env = envelope(SignatureEnvelopeStatus.SENT);
        SignatureRecipient r = recipient();
        r.setEnvelopeId(env.getId());
        r.setTokenHash("invitation-hash");
        when(envelopeRepo.findById(env.getId())).thenReturn(Mono.just(env));
        when(recipientRepo.findById(r.getId())).thenReturn(Mono.just(r));
        when(recipientRepo.findByEnvelopeIdOrderByOrderIndexAscSortOrderAscIdAsc(env.getId())).thenReturn(Flux.just(r));
        when(fieldRepo.findByEnvelopeIdOrderBySortOrderAscIdAsc(env.getId())).thenReturn(Flux.empty());

        service.resend(env.getId(), r.getId(), "sender@example.com").block();

        verify(recipientRepo).retireToken(eq("invitation-hash"), eq(r.getId()), any(), eq("RESEND"));
        assertThat(r.getTokenIssuedBy()).isEqualTo(SignatureLinkReason.RESEND);
        assertThat(r.getReminderCount()).isEqualTo(1);
    }

    @Test
    void rotateToken_retiresAsCopy_andResetsTheOtpStep() {
        SignatureEnvelope env = envelope(SignatureEnvelopeStatus.SENT);
        SignatureRecipient r = recipient();
        r.setEnvelopeId(env.getId());
        r.setTokenHash("invitation-hash");
        r.setAuthMethod(SignatureAuthMethod.EMAIL_OTP);
        r.setOtpVerifiedAt(OffsetDateTime.now());
        when(envelopeRepo.findById(env.getId())).thenReturn(Mono.just(env));
        when(recipientRepo.findById(r.getId())).thenReturn(Mono.just(r));

        service.rotateToken(env.getId(), r.getId(), "sender@example.com").block();

        verify(recipientRepo).retireToken(eq("invitation-hash"), eq(r.getId()), any(), eq("COPY"));
        assertThat(r.getOtpVerifiedAt()).isNull();
    }

    // ── replacedLinkStatus ────────────────────────────────────────────────

    @Test
    void replacedLink_openEnvelope_tellsWhenWhyAndWhere_renewableWhenOn() {
        props.getLinkRenewal().setEnabled(true);
        SignatureEnvelope env = envelope(SignatureEnvelopeStatus.SENT);
        SignatureRecipient r = recipient();
        OffsetDateTime issued = OffsetDateTime.now().minusDays(1);
        r.setTokenIssuedAt(issued);
        r.setTokenIssuedBy(SignatureLinkReason.REMINDER);

        SigningLinkStatus s = service.replacedLinkStatus(env, r);

        assertThat(s.reason()).isEqualTo(SigningLinkStatus.LINK_REPLACED);
        assertThat(s.replacedAt()).isEqualTo(issued);
        assertThat(s.replacedBy()).isEqualTo(SignatureLinkReason.REMINDER);
        assertThat(s.maskedEmail()).isEqualTo("s•••@hyperchange.fr");
        assertThat(s.renewable()).isTrue();
        assertThat(s.retryAfterSeconds()).isZero();
        assertThat(s.senderEmail()).isNull();
        assertThat(s.envelopeStatus()).isNull();
    }

    @Test
    void replacedLink_renewalOff_namesTheSender() {
        SignatureEnvelope env = envelope(SignatureEnvelopeStatus.SENT);
        SigningLinkStatus s = service.replacedLinkStatus(env, recipient());
        assertThat(s.renewable()).isFalse();
        assertThat(s.senderEmail()).isEqualTo("sender@example.com");
    }

    @Test
    void replacedLink_inCooldown_staysRenewable_withRetryAfter() {
        props.getLinkRenewal().setEnabled(true);
        SignatureRecipient r = recipient();
        r.setLinkRenewCount(1);
        r.setLinkRenewAt(OffsetDateTime.now().minusMinutes(4));
        SigningLinkStatus s = service.replacedLinkStatus(envelope(SignatureEnvelopeStatus.SENT), r);
        assertThat(s.renewable()).isTrue();
        assertThat(s.retryAfterSeconds()).isBetween(5 * 60L, 6 * 60L);
    }

    @Test
    void replacedLink_capReached_orNotTheirTurn_namesTheSender() {
        props.getLinkRenewal().setEnabled(true);
        SignatureRecipient capped = recipient();
        capped.setLinkRenewCount(5);
        assertThat(service.replacedLinkStatus(envelope(SignatureEnvelopeStatus.SENT), capped).senderEmail())
                .isEqualTo("sender@example.com");

        SignatureEnvelope sequential = envelope(SignatureEnvelopeStatus.SENT);
        sequential.setSequential(true);
        sequential.setCurrentOrder(0);
        SignatureRecipient later = recipient();
        later.setOrderIndex(1);
        SigningLinkStatus s = service.replacedLinkStatus(sequential, later);
        assertThat(s.renewable()).isFalse();
        assertThat(s.senderEmail()).isEqualTo("sender@example.com");
    }

    @Test
    void replacedLink_closedEnvelope_orDoneRecipient_givesTheStatusesOnly() {
        SignatureEnvelope cancelled = envelope(SignatureEnvelopeStatus.CANCELLED);
        SigningLinkStatus s = service.replacedLinkStatus(cancelled, recipient());
        assertThat(s).isEqualTo(SigningLinkStatus.closed(SignatureEnvelopeStatus.CANCELLED, SignatureRecipientStatus.PENDING));

        SignatureEnvelope late = envelope(SignatureEnvelopeStatus.SENT);
        late.setExpiresAt(OffsetDateTime.now().minusMinutes(1));
        assertThat(service.replacedLinkStatus(late, recipient()).envelopeStatus()).isEqualTo(SignatureEnvelopeStatus.EXPIRED);

        SignatureRecipient signed = recipient();
        signed.setStatus(SignatureRecipientStatus.SIGNED);
        SigningLinkStatus done = service.replacedLinkStatus(envelope(SignatureEnvelopeStatus.SENT), signed);
        assertThat(done.reason()).isEqualTo(SigningLinkStatus.ENVELOPE_CLOSED);
        assertThat(done.recipientStatus()).isEqualTo(SignatureRecipientStatus.SIGNED);
        assertThat(done.maskedEmail()).isNull();
        assertThat(done.senderEmail()).isNull();
    }

    @Test
    void maskEmail_keepsFirstLetterAndDomain() {
        assertThat(SignatureServiceImpl.maskEmail("sam@hyperchange.fr")).isEqualTo("s•••@hyperchange.fr");
        assertThat(SignatureServiceImpl.maskEmail("x@y.io")).isEqualTo("x•••@y.io");
        assertThat(SignatureServiceImpl.maskEmail("no-domain")).isEqualTo("•••");
        assertThat(SignatureServiceImpl.maskEmail(null)).isEqualTo("•••");
    }

    // ── helpers ───────────────────────────────────────────────────────────

    private static SignatureEnvelope envelope(SignatureEnvelopeStatus status) {
        return SignatureEnvelope.builder()
                .id(UUID.randomUUID())
                .initiatorEmail("sender@example.com")
                .title("Contract")
                .sourceDocId(UUID.randomUUID())
                .status(status)
                .currentOrder(0)
                .sentAt(OffsetDateTime.now().minusDays(7))
                .expiresAt(OffsetDateTime.now().plusDays(20))
                .build();
    }

    private static SignatureRecipient recipient() {
        return SignatureRecipient.builder()
                .id(UUID.randomUUID())
                .recipientEmail("sam@hyperchange.fr")
                .role(SignatureRecipientRole.SIGNER)
                .authMethod(SignatureAuthMethod.NONE)
                .status(SignatureRecipientStatus.PENDING)
                .tokenHash("current-hash")
                .build();
    }

    private static String sha(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
