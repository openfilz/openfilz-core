package org.openfilz.dms.e2e.signature;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openfilz.dms.config.RestApiVersion;
import org.openfilz.dms.config.SignatureProperties;
import org.openfilz.dms.dto.audit.AuditLog;
import org.openfilz.dms.dto.signature.ApplySignatureRequest;
import org.openfilz.dms.dto.signature.CreateSignatureEnvelopeRequest;
import org.openfilz.dms.dto.signature.PublicSignatureView;
import org.openfilz.dms.dto.signature.SignatureEnvelopeDTO;
import org.openfilz.dms.dto.signature.SignatureEventDTO;
import org.openfilz.dms.dto.signature.SignatureRecipientDTO;
import org.openfilz.dms.dto.signature.SignatureRecipientInput;
import org.openfilz.dms.dto.signature.SigningLinkRenewal;
import org.openfilz.dms.dto.signature.SigningLinkStatus;
import org.openfilz.dms.enums.AuditAction;
import org.openfilz.dms.enums.SignatureAuthMethod;
import org.openfilz.dms.enums.SignatureEnvelopeStatus;
import org.openfilz.dms.enums.SignatureEventType;
import org.openfilz.dms.enums.SignatureLinkReason;
import org.openfilz.dms.enums.SignatureRecipientRole;
import org.openfilz.dms.enums.SignatureRecipientStatus;
import org.openfilz.dms.service.SignatureService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.codec.json.JacksonJsonEncoder;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.test.context.TestConstructor;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.context.TestConstructor.AutowireMode.ALL;

/**
 * A signing link replaced by a newer one (reminder, resend, copy, renewal) says so instead of
 * "invalid or expired", and (with renewal on) can mail a new link to the registered address.
 * See {@code docs/esign.md} §3.3. Everything goes through the
 * REST API; the raw links come from the captured mails. Two commented DB seams (no API travels in
 * time) and three service calls for what has no REST route in core (reminder scheduler, link
 * copy, purge).
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestConstructor(autowireMode = ALL)
class SignatureReplacedLinkIT extends AbstractSignatureIT {

    private static final String SIGNER = "sam.replaced@example.com";
    private static final String TITLE = "Replaced link contract";

    @Autowired
    private SignatureService signatureService;
    @Autowired
    private SignatureProperties props;
    @Autowired
    private DatabaseClient db;

    private String contributor;

    SignatureReplacedLinkIT(WebTestClient webTestClient, JacksonJsonEncoder customJacksonJsonEncoder) {
        super(webTestClient, customJacksonJsonEncoder);
    }

    @BeforeEach
    void setUp() {
        contributor = getAccessToken("admin-user");
        mails().clear();
        // Runtime toggles, read per request: each test sets what it needs, @AfterEach restores the defaults.
        props.getLinkRenewal().setEnabled(true);
        props.getLinkRenewal().setCooldown(Duration.ofMinutes(10));
        props.getLinkRenewal().setMaxPerRecipient(5);
        props.getLinkRenewal().setRetention(Duration.ofDays(90));
    }

    @AfterEach
    void restore() {
        props.getLinkRenewal().setEnabled(false);
        props.getLinkRenewal().setCooldown(Duration.ofMinutes(10));
        props.getLinkRenewal().setMaxPerRecipient(5);
        props.getLinkRenewal().setRetention(Duration.ofDays(90));
    }

    // ── AC1, AC6, security ──────────────────────────────────────────────

    @Test
    void link_replaced_by_a_resend_says_so_on_get_and_on_viewed_and_records_nothing() {
        SignatureEnvelopeDTO env = createEnvelope(contributor, oneSigner(SIGNER));
        String old = mails().tokenFor(env.id(), SIGNER);
        resend(env, SIGNER);

        EntityExchangeResult<String> get = getRaw(old).expectStatus().isEqualTo(410)
                .expectBody(String.class).returnResult();
        SigningLinkStatus body = status(getRaw(old), 410);
        assertThat(body.reason()).isEqualTo(SigningLinkStatus.LINK_REPLACED);
        assertThat(body.replacedBy()).isEqualTo(SignatureLinkReason.RESEND);
        assertThat(body.replacedAt()).isNotNull();
        assertThat(body.maskedEmail()).isEqualTo("s•••@example.com");
        assertThat(body.renewable()).isTrue();
        assertThat(body.retryAfterSeconds()).isZero();
        assertThat(body.senderEmail()).isNull();
        // Nothing about the envelope beyond that: no title, message, document, fields, full address.
        assertThat(get.getResponseBody()).doesNotContain(TITLE, "Please sign", SIGNER, "pdf-example", "fields",
                "envelopeStatus", "senderEmail");

        SigningLinkStatus viewed = status(viewedRaw(old), 410);
        assertThat(viewed.reason()).isEqualTo(SigningLinkStatus.LINK_REPLACED);
        // The replaced link wrote nothing: recipient still PENDING, no VIEWED event.
        assertThat(recipient(env.id(), SIGNER).status()).isEqualTo(SignatureRecipientStatus.PENDING);
        assertThat(events(env.id())).extracting(SignatureEventDTO::type).doesNotContain(SignatureEventType.RECIPIENT_VIEWED);

        // A replaced link never acts.
        getWebTestClient().get().uri(u -> u.path(PUB + "/document").queryParam("token", old).build())
                .exchange().expectStatus().isNotFound();
        getWebTestClient().post().uri(u -> u.path(PUB + "/otp/request").queryParam("token", old).build())
                .exchange().expectStatus().isNotFound();
        signRaw(old, new ApplySignatureRequest(null, "Sam", null)).expectStatus().isNotFound();
        getWebTestClient().post().uri(u -> u.path(PUB + "/decline").queryParam("token", old).build())
                .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("reason", "no"))
                .exchange().expectStatus().isNotFound();

        // The sender's view tells when and why the current link went out.
        SignatureRecipientDTO r = recipient(env.id(), SIGNER);
        assertThat(r.linkIssuedBy()).isEqualTo(SignatureLinkReason.RESEND);
        assertThat(r.linkIssuedAt()).isNotNull();
        assertThat(r.reminderCount()).isEqualTo(1);
    }

    @Test
    void unknown_token_keeps_answering_404() {
        String never = "never-issued-" + UUID.randomUUID();
        getRaw(never).expectStatus().isNotFound();
        viewedRaw(never).expectStatus().isNotFound();
        renewRaw(never).expectStatus().isNotFound();
    }

    // ── AC2, AC3, AC12, security ────────────────────────────────────────

    @Test
    void renewal_mails_a_new_link_to_the_registered_address_then_throttles() {
        SignatureEnvelopeDTO env = createEnvelope(contributor, oneSigner(SIGNER));
        String invitation = mails().tokenFor(env.id(), SIGNER);
        resend(env, SIGNER);
        String resent = mails().tokenFor(env.id(), SIGNER);
        mails().clear();

        SigningLinkRenewal renewal = renewRaw(invitation).expectStatus().isAccepted()
                .expectBody(SigningLinkRenewal.class).returnResult().getResponseBody();
        assertThat(renewal.maskedEmail()).isEqualTo("s•••@example.com");
        assertThat(mails().ofKind("renewal")).singleElement()
                .satisfies(m -> assertThat(m.to()).isEqualTo(SIGNER));

        // The new link opens the document; the resent one is now replaced in turn.
        String renewed = mails().tokenFor(env.id(), SIGNER);
        assertThat(view(renewed).envelopeTitle()).isEqualTo(TITLE);
        SigningLinkStatus replaced = status(getRaw(resent), 410);
        assertThat(replaced.replacedBy()).isEqualTo(SignatureLinkReason.RENEWAL);
        assertThat(replaced.retryAfterSeconds()).isPositive();

        // Within the cooldown: 429 RENEW_COOLDOWN with Retry-After, and no mail.
        mails().clear();
        WebTestClient.ResponseSpec again = renewRaw(resent);
        again.expectStatus().isEqualTo(429).expectHeader().exists(HttpHeaders.RETRY_AFTER);
        SigningLinkStatus cooldown = status(renewRaw(resent), 429);
        assertThat(cooldown.reason()).isEqualTo(SigningLinkStatus.RENEW_COOLDOWN);
        assertThat(cooldown.retryAfterSeconds()).isPositive();
        assertThat(mails().sent).isEmpty();

        // The current link already works: nothing to renew.
        renewRaw(renewed).expectStatus().isEqualTo(409);

        // The sender's tracking shows who asked; the audit row is the signer's.
        SignatureEventDTO renewedEvent = events(env.id()).stream()
                .filter(e -> e.type() == SignatureEventType.RECIPIENT_LINK_RENEWED).findFirst().orElseThrow();
        assertThat(renewedEvent.actor()).isEqualTo(SIGNER);
        assertThat(renewedEvent.createdAt()).isNotNull();
        SignatureRecipientDTO r = recipient(env.id(), SIGNER);
        assertThat(r.linkIssuedBy()).isEqualTo(SignatureLinkReason.RENEWAL);
        assertThat(r.reminderCount()).as("a renewal is not a reminder").isEqualTo(1);
        List<AuditLog> audit = getWebTestClient().get().uri(RestApiVersion.API_PREFIX + "/audit/" + env.sourceDocId())
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + contributor)
                .exchange().expectStatus().isOk().expectBodyList(AuditLog.class).returnResult().getResponseBody();
        assertThat(audit).filteredOn(a -> a.action() == AuditAction.SIGNATURE_REMINDER_SENT)
                .extracting(AuditLog::username).contains(SIGNER);
    }

    @Test
    void renewal_cap_points_to_the_sender() {
        props.getLinkRenewal().setCooldown(Duration.ZERO);
        props.getLinkRenewal().setMaxPerRecipient(2);
        SignatureEnvelopeDTO env = createEnvelope(contributor, oneSigner(SIGNER));
        String old = mails().tokenFor(env.id(), SIGNER);
        resend(env, SIGNER);

        renewRaw(old).expectStatus().isAccepted();
        renewRaw(old).expectStatus().isAccepted();
        SigningLinkStatus exhausted = status(renewRaw(old), 429);
        assertThat(exhausted.reason()).isEqualTo(SigningLinkStatus.RENEW_EXHAUSTED);
        assertThat(exhausted.senderEmail()).isEqualTo(CONTRIBUTOR_EMAIL);

        SigningLinkStatus view = status(getRaw(old), 410);
        assertThat(view.renewable()).isFalse();
        assertThat(view.senderEmail()).isEqualTo(CONTRIBUTOR_EMAIL);

        // A sender resend does not reopen the cap.
        resend(env, SIGNER);
        assertThat(status(renewRaw(old), 429).reason()).isEqualTo(SigningLinkStatus.RENEW_EXHAUSTED);
    }

    /**
     * Without a cooldown the cap is the only limit, so it has to hold under parallel requests: each
     * renewal saves the whole recipient row it read, and that save must not put back an older count.
     */
    @Test
    void parallel_renewals_without_cooldown_never_exceed_the_cap() throws Exception {
        props.getLinkRenewal().setCooldown(Duration.ZERO);
        props.getLinkRenewal().setMaxPerRecipient(2);
        SignatureEnvelopeDTO env = createEnvelope(contributor, oneSigner(SIGNER));
        String old = mails().tokenFor(env.id(), SIGNER);
        resend(env, SIGNER);
        mails().clear();

        List<Integer> statuses = new ArrayList<>();
        for (int round = 0; round < 3; round++) {
            CountDownLatch start = new CountDownLatch(1);
            List<CompletableFuture<Integer>> burst = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                burst.add(CompletableFuture.supplyAsync(() -> renewStatusAfter(start, old)));
            }
            start.countDown();
            for (CompletableFuture<Integer> f : burst) {
                statuses.add(f.get());
            }
        }

        assertThat(statuses).containsOnly(202, 429);
        assertThat(statuses.stream().filter(s -> s == 202).count()).isEqualTo(2);
        assertThat(mails().ofKind("renewal")).hasSize(2);
        // A sender resend rewrites the row too: the cap stays reached.
        resend(env, SIGNER);
        assertThat(status(renewRaw(old), 429).reason()).isEqualTo(SigningLinkStatus.RENEW_EXHAUSTED);
    }

    @Test
    void two_parallel_renewals_send_one_mail() throws Exception {
        props.getLinkRenewal().setCooldown(Duration.ofMinutes(10));
        SignatureEnvelopeDTO env = createEnvelope(contributor, oneSigner(SIGNER));
        String old = mails().tokenFor(env.id(), SIGNER);
        resend(env, SIGNER);
        mails().clear();

        CountDownLatch start = new CountDownLatch(1);
        CompletableFuture<Integer> a = CompletableFuture.supplyAsync(() -> renewStatusAfter(start, old));
        CompletableFuture<Integer> b = CompletableFuture.supplyAsync(() -> renewStatusAfter(start, old));
        start.countDown();
        assertThat(List.of(a.get(), b.get())).containsExactlyInAnyOrder(202, 429);
        assertThat(mails().ofKind("renewal")).hasSize(1);
    }

    // ── AC7 ─────────────────────────────────────────────────────────────

    @Test
    void renewal_off_shows_replaced_without_button_and_404s_the_renewal() {
        props.getLinkRenewal().setEnabled(false);
        SignatureEnvelopeDTO env = createEnvelope(contributor, oneSigner(SIGNER));
        String old = mails().tokenFor(env.id(), SIGNER);
        resend(env, SIGNER);

        SigningLinkStatus body = status(getRaw(old), 410);
        assertThat(body.reason()).isEqualTo(SigningLinkStatus.LINK_REPLACED);
        assertThat(body.renewable()).isFalse();
        assertThat(body.senderEmail()).isEqualTo(CONTRIBUTOR_EMAIL);
        renewRaw(old).expectStatus().isNotFound();
    }

    // ── AC8 + OTP restarts on every new link ────────────────────────────

    @Test
    void copied_link_says_replaced_and_every_new_link_restarts_the_otp_step() {
        SignatureEnvelopeDTO env = createEnvelope(contributor, new CreateSignatureEnvelopeRequest(uploadPdf(contributor), TITLE,
                "Please sign", List.of(new SignatureRecipientInput(null, "Sam", SIGNER, 0, SignatureRecipientRole.SIGNER,
                        SignatureAuthMethod.EMAIL_OTP, null, "en", List.of(signatureField(0, 0.1, 0.1)), null)),
                30, false, null, "en", true, null));
        UUID recipientId = recipient(env.id(), SIGNER).id();
        String invitation = mails().tokenFor(env.id(), SIGNER);
        passOtp(invitation, env.id());
        assertThat(view(invitation).otpVerified()).isTrue();

        // Link copy by the sender (no REST route for it here: the service is called directly).
        String copied = signatureService.rotateToken(env.id(), recipientId, CONTRIBUTOR_EMAIL).block().rawToken();
        SigningLinkStatus body = status(getRaw(invitation), 410);
        assertThat(body.replacedBy()).isEqualTo(SignatureLinkReason.COPY);
        assertThat(view(copied).otpVerified()).as("a copied link passes the OTP step again").isFalse();

        // A renewal also restarts it on the link it mints.
        passOtp(copied, env.id());
        renewRaw(invitation).expectStatus().isAccepted();
        String renewed = mails().tokenFor(env.id(), SIGNER);
        assertThat(view(renewed).otpVerified()).isFalse();
        status(getRaw(copied), 410);
    }

    // ── AC4, AC5 ────────────────────────────────────────────────────────

    @Test
    void replaced_link_of_a_cancelled_envelope_shows_the_statuses_only() {
        SignatureEnvelopeDTO env = createEnvelope(contributor, oneSigner(SIGNER));
        String old = mails().tokenFor(env.id(), SIGNER);
        resend(env, SIGNER);
        getWebTestClient().post().uri(SIG + "/" + env.id() + "/cancel")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + contributor)
                .exchange().expectStatus().isOk();

        String raw = getRaw(old).expectStatus().isEqualTo(410).expectBody(String.class).returnResult().getResponseBody();
        SigningLinkStatus body = status(getRaw(old), 410);
        assertThat(body.reason()).isEqualTo(SigningLinkStatus.ENVELOPE_CLOSED);
        assertThat(body.envelopeStatus()).isEqualTo(SignatureEnvelopeStatus.CANCELLED);
        assertThat(body.recipientStatus()).isEqualTo(SignatureRecipientStatus.PENDING);
        assertThat(raw).doesNotContain(TITLE, SIGNER, CONTRIBUTOR_EMAIL, "maskedEmail", "renewable");
        assertThat(status(viewedRaw(old), 410).reason()).isEqualTo(SigningLinkStatus.ENVELOPE_CLOSED);
        assertThat(status(renewRaw(old), 410).reason()).isEqualTo(SigningLinkStatus.ENVELOPE_CLOSED);
    }

    @Test
    void replaced_link_of_an_expired_envelope_says_expired_before_the_sweeper_runs() {
        SignatureEnvelopeDTO env = createEnvelope(contributor, oneSigner(SIGNER));
        String old = mails().tokenFor(env.id(), SIGNER);
        resend(env, SIGNER);
        // Last-resort DB seam: no API moves a deadline into the past.
        db.sql("UPDATE signature_envelope SET expires_at = :t WHERE id = :id")
                .bind("t", OffsetDateTime.now().minusMinutes(1)).bind("id", env.id())
                .fetch().rowsUpdated().block();

        SigningLinkStatus body = status(getRaw(old), 410);
        assertThat(body.reason()).isEqualTo(SigningLinkStatus.ENVELOPE_CLOSED);
        assertThat(body.envelopeStatus()).isEqualTo(SignatureEnvelopeStatus.EXPIRED);
        renewRaw(old).expectStatus().isEqualTo(410);
    }

    @Test
    void replaced_link_of_a_signer_who_signed_shows_signed_only() {
        SignatureEnvelopeDTO env = createEnvelope(contributor, new CreateSignatureEnvelopeRequest(uploadPdf(contributor), TITLE,
                "Please sign", List.of(
                        signer("Sam", SIGNER, List.of(signatureField(0, 0.1, 0.1))),
                        signer("Tom", "tom.replaced@example.com", List.of(signatureField(0, 0.1, 0.5)))),
                30, false, null, "en", true, null));
        String old = mails().tokenFor(env.id(), SIGNER);
        resend(env, SIGNER);
        signAllFields(mails().tokenFor(env.id(), SIGNER));

        SigningLinkStatus body = status(getRaw(old), 410);
        assertThat(body.reason()).isEqualTo(SigningLinkStatus.ENVELOPE_CLOSED);
        assertThat(body.envelopeStatus()).isEqualTo(SignatureEnvelopeStatus.SENT);
        assertThat(body.recipientStatus()).isEqualTo(SignatureRecipientStatus.SIGNED);
    }

    // ── H5: not the recipient's turn yet ────────────────────────────────

    @Test
    void replaced_link_before_the_recipients_turn_cannot_renew() {
        SignatureEnvelopeDTO env = createEnvelope(contributor, new CreateSignatureEnvelopeRequest(uploadPdf(contributor), TITLE,
                "Please sign", List.of(
                        signer("Sam", SIGNER, 0, List.of(signatureField(0, 0.1, 0.1))),
                        signer("Tom", "tom.later@example.com", 1, List.of(signatureField(0, 0.1, 0.5)))),
                30, true, null, "en", true, null));
        UUID tom = recipient(env.id(), "tom.later@example.com").id();
        String first = signatureService.rotateToken(env.id(), tom, CONTRIBUTOR_EMAIL).block().rawToken();
        signatureService.rotateToken(env.id(), tom, CONTRIBUTOR_EMAIL).block();

        SigningLinkStatus body = status(getRaw(first), 410);
        assertThat(body.reason()).isEqualTo(SigningLinkStatus.LINK_REPLACED);
        assertThat(body.renewable()).isFalse();
        assertThat(body.senderEmail()).isEqualTo(CONTRIBUTOR_EMAIL);
        renewRaw(first).expectStatus().isEqualTo(409);
    }

    // ── Automatic reminder (no scheduler here: the service entry point is called directly) ──

    @Test
    void link_replaced_by_a_reminder_says_reminder() {
        SignatureEnvelopeDTO env = createEnvelope(contributor, new CreateSignatureEnvelopeRequest(uploadPdf(contributor), TITLE,
                null, List.of(signer("Sam", SIGNER, List.of(signatureField(0, 0.1, 0.1)))),
                30, false, 2, "en", true, null));
        String old = mails().tokenFor(env.id(), SIGNER);
        // Last-resort DB seam: no API ages an envelope so that its reminder falls due.
        db.sql("UPDATE signature_envelope SET sent_at = :t, created_at = :t WHERE id = :id")
                .bind("t", OffsetDateTime.now().minusDays(3)).bind("id", env.id())
                .fetch().rowsUpdated().block();
        assertThat(signatureService.sendDueReminders().block()).isPositive();

        SigningLinkStatus body = status(getRaw(old), 410);
        assertThat(body.replacedBy()).isEqualTo(SignatureLinkReason.REMINDER);
        assertThat(recipient(env.id(), SIGNER).linkIssuedBy()).isEqualTo(SignatureLinkReason.REMINDER);
    }

    // ── Purge ───────────────────────────────────────────────────────────

    @Test
    void purge_forgets_replaced_links_of_long_closed_envelopes_only() {
        SignatureEnvelopeDTO closed = createEnvelope(contributor, oneSigner(SIGNER));
        String closedOld = mails().tokenFor(closed.id(), SIGNER);
        resend(closed, SIGNER);
        getWebTestClient().post().uri(SIG + "/" + closed.id() + "/cancel")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + contributor)
                .exchange().expectStatus().isOk();
        SignatureEnvelopeDTO open = createEnvelope(contributor, oneSigner("open.replaced@example.com"));
        String openOld = mails().tokenFor(open.id(), "open.replaced@example.com");
        resend(open, "open.replaced@example.com");

        props.getLinkRenewal().setRetention(Duration.ofDays(1));
        // Last-resort DB seam: no API ages a closed envelope past the retention.
        db.sql("UPDATE signature_envelope SET updated_at = :t WHERE id = :id")
                .bind("t", OffsetDateTime.now().minusDays(2)).bind("id", closed.id())
                .fetch().rowsUpdated().block();
        assertThat(signatureService.purgeRetiredLinks().block()).isPositive();

        getRaw(closedOld).expectStatus().isNotFound();
        assertThat(status(getRaw(openOld), 410).reason()).isEqualTo(SigningLinkStatus.LINK_REPLACED);
    }

    // ── helpers ─────────────────────────────────────────────────────────

    private CreateSignatureEnvelopeRequest oneSigner(String email) {
        return request(uploadPdf(contributor), TITLE, List.of(signer("Sam", email, List.of(signatureField(0, 0.1, 0.1)))));
    }

    private void resend(SignatureEnvelopeDTO env, String email) {
        UUID rid = recipient(env.id(), email).id();
        getWebTestClient().post().uri(SIG + "/" + env.id() + "/recipients/" + rid + "/resend")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + contributor)
                .exchange().expectStatus().isOk();
    }

    private SignatureRecipientDTO recipient(UUID envelopeId, String email) {
        return getEnvelope(contributor, envelopeId).recipients().stream()
                .filter(r -> r.email().equalsIgnoreCase(email)).findFirst().orElseThrow();
    }

    private List<SignatureEventDTO> events(UUID envelopeId) {
        return getWebTestClient().get().uri(SIG + "/" + envelopeId + "/events")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + contributor)
                .exchange().expectStatus().isOk()
                .expectBodyList(SignatureEventDTO.class).returnResult().getResponseBody();
    }

    private void passOtp(String token, UUID envelopeId) {
        getWebTestClient().post().uri(u -> u.path(PUB + "/otp/request").queryParam("token", token).build())
                .exchange().expectStatus().isAccepted();
        PublicSignatureView v = getWebTestClient().post().uri(u -> u.path(PUB + "/otp/verify").queryParam("token", token).build())
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("code", mails().otpFor(envelopeId, SIGNER)))
                .exchange().expectStatus().isOk()
                .expectBody(PublicSignatureView.class).returnResult().getResponseBody();
        assertThat(v.otpVerified()).isTrue();
    }

    private WebTestClient.ResponseSpec getRaw(String token) {
        return getWebTestClient().get().uri(u -> u.path(PUB).queryParam("token", token).build()).exchange();
    }

    private WebTestClient.ResponseSpec viewedRaw(String token) {
        return getWebTestClient().post().uri(u -> u.path(PUB + "/viewed").queryParam("token", token).build()).exchange();
    }

    private WebTestClient.ResponseSpec renewRaw(String token) {
        return getWebTestClient().post().uri(u -> u.path(PUB + "/renew").queryParam("token", token).build()).exchange();
    }

    private int renewStatusAfter(CountDownLatch start, String token) {
        try {
            start.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        return renewRaw(token).returnResult(String.class).getStatus().value();
    }

    private static SigningLinkStatus status(WebTestClient.ResponseSpec spec, int expected) {
        return spec.expectStatus().isEqualTo(expected)
                .expectBody(SigningLinkStatus.class).returnResult().getResponseBody();
    }
}
