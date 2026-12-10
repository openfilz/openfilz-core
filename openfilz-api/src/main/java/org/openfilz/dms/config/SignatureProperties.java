package org.openfilz.dms.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Tunables for the e-Sign feature ({@code openfilz.signature.*}). {@link #active} is a
 * <b>runtime</b> toggle (read per request / per tick, never a bean condition) so a single
 * native image serves both enabled and disabled deployments.
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "openfilz.signature")
public class SignatureProperties {

    /** Master switch. Off: controllers answer 404, the public chain is inert, the sweeper idles. */
    private boolean active = false;

    /** Default envelope TTL in days when the create request omits it. */
    private int defaultExpiryDays = 30;

    /**
     * Public web base URL used to build the signer link sent by email ({base}sign?token=...).
     * Falls back to {@code openfilz.common.web-public-base-url}.
     */
    private String webBaseUrl = "";

    /** Max size in bytes of a base64 field image (signature / initials / image / stamp). */
    private int maxImageBytes = 512 * 1024;

    /**
     * When {@code true}, initiating e-Sign requests (envelope / template writes) additionally
     * requires the {@link org.openfilz.dms.enums.Role#SIGN_REQUESTER} role, so a deployment can
     * grant or withhold the feature per user. Off by default: every CONTRIBUTOR may initiate,
     * which keeps existing realms (whose users don't have the role yet) working unchanged.
     * Runtime toggle — read per request, never a bean condition.
     */
    private boolean requireRequesterRole = false;

    private final Otp otp = new Otp();
    private final Seal seal = new Seal();
    private final Mail mail = new Mail();
    private final Quota quota = new Quota();
    private final LinkRenewal linkRenewal = new LinkRenewal();

    /**
     * A signer holding a replaced link (a reminder, resend or copy minted a newer one) may ask for
     * a new link, sent only to the recipient's registered address. Off by default: the replaced
     * link then only says it was replaced and names the sender. Runtime toggle, read per request.
     */
    @Getter
    @Setter
    public static class LinkRenewal {
        /** Offer "send me a new link" on a replaced link. Off: {@code POST /renew} answers 404. */
        private boolean enabled = false;
        /** Minimum delay between two renewals of the same recipient ({@code 0} = none). */
        private Duration cooldown = Duration.ofMinutes(10);
        /** Renewals one recipient may request in its life; never reset by a new link ({@code 0} = unlimited). */
        private int maxPerRecipient = 5;
        /** How long replaced links are remembered once the envelope is closed or past its deadline. */
        private Duration retention = Duration.ofDays(90);
        /** When the purge of old replaced links runs (once a day by default). */
        private String purgeCron = "0 30 3 * * ?";
    }

    /**
     * Fair-use limits. Meant for deployments that expose e-Sign to people who do not pay for it
     * yet — a public demo, a trial tenant — where an unbounded feature is an invitation to abuse
     * and removes any reason to buy. Off by default: a self-hosted instance is nobody's demo.
     */
    @Getter
    @Setter
    public static class Quota {
        /**
         * Envelopes one initiator may create per calendar month. {@code 0} (default) = unlimited.
         * Reaching the limit answers {@code 429}; drafts count, since they can be sent later.
         */
        private int envelopesPerMonth = 0;
    }

    @Getter
    @Setter
    public static class Otp {
        /** Code length (digits). */
        private int length = 6;
        /** Validity window in minutes. */
        private int validMinutes = 10;
        /** Failed attempts before a new code must be requested. */
        private int maxAttempts = 5;
        /** Minimum delay between two code requests on the same link ({@code 0} = none). */
        private Duration requestCooldown = Duration.ofSeconds(60);
        /** Codes one link may request in its lifetime; reset when the token is re-issued ({@code 0} = unlimited). */
        private int maxRequests = 10;
        /**
         * How long a passed OTP step keeps unlocking the document and the signing action on
         * that link. Past it the signer must verify a code again ({@code 0} = for as long as
         * the link lives).
         */
        private Duration verifiedFor = Duration.ofHours(24);
    }

    @Getter
    @Setter
    public static class Seal {
        /**
         * {@code self-signed-dev} (default) | {@code pkcs12} | {@code openfilz-cloud}. Enterprise
         * registers its archiving-api sealer as primary regardless of this value and only uses it
         * as the fallback provider.
         */
        private String provider = "self-signed-dev";

        /** PKCS#12 keystore holding the seal key + cert ({@code pkcs12} provider). */
        private String keystorePath = "";
        private String keystorePassword = "";
        private String keystoreAlias = "openfilz-seal";

        /** Visible signature name / reason written into the PDF signature dictionary. */
        private String name = "OpenFilz e-Sign Seal";

        private final Cloud cloud = new Cloud();

        @Getter
        @Setter
        public static class Cloud {
            /** sign.openfilz.com base URL. */
            private String url = "https://sign.openfilz.com";
            /** Tenant API key (provisioned with a sign.openfilz.com account). */
            private String apiKey = "";
            private Duration timeout = Duration.ofSeconds(15);
        }
    }

    @Getter
    @Setter
    public static class Mail {
        /** From address of every e-Sign email. */
        private String from = "no-reply@openfilz.com";
        /** Display name in the From header; blank = "{product name} e-Sign". */
        private String fromName = "";
        /** Product name, older form of {@code openfilz.branding.product-name}, which wins when set. */
        private String productName = "OpenFilz";
        /** Logo URL, older form of {@code openfilz.branding.logo-url}, which wins when set; blank = the hosted OpenFilz logo. */
        private String logoUrl = "";
    }
}
