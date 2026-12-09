package org.openfilz.dms.config;

import lombok.Data;
import org.openfilz.dms.enums.IntegrityCampaignMode;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * Settings of the integrity campaigns ({@code openfilz.integrity.campaign.*}).
 * <p>
 * Everything here is read when a campaign starts, never when the application context is built:
 * there is no bean condition on any of it, so the feature can be switched per deployment in a
 * native image, where a bean condition is settled once and for all at build time.
 */
@Data
@Configuration
@ConfigurationProperties(prefix = "openfilz.integrity.campaign")
public class IntegrityCampaignProperties {

    /**
     * {@code true} / {@code false}, or empty for the default: off, except on a write-once (WORM)
     * deployment, where campaigns are on. A text and not a boolean so that "not set" stays
     * distinguishable from "set to false".
     */
    private String active = "";

    /** When the scheduled campaign starts. {@code -} disables the schedule and keeps manual campaigns. */
    private String cron = "0 30 2 * * *";

    /** Mode of the scheduled campaign, and default mode of a manual one: FULL or SAMPLE. */
    private IntegrityCampaignMode mode = IntegrityCampaignMode.SAMPLE;

    /** Size of a SAMPLE campaign. FULL and FOLDER campaigns have no document cap unless one is requested. */
    private long maxDocuments = 500;

    /** A campaign still running after this long stops and is marked PARTIAL. */
    private Duration maxDuration = Duration.ofHours(1);

    /** Documents read from storage at the same time. */
    private int concurrency = 2;

    /** Documents selected per database query; also the unit after which the campaign pauses. */
    private int batchSize = 50;

    /** Pause between two batches, so a campaign never monopolises storage or the database. */
    private Duration batchPause = Duration.ofMillis(200);

    /** A single document whose read takes longer than this is recorded UNREADABLE. */
    private Duration documentTimeout = Duration.ofMinutes(30);

    /**
     * This many unreadable documents in a row stop the campaign as FAILED: storage is down, and
     * recording every remaining document as an incident would bury the report. 0 = never stop.
     */
    private int maxConsecutiveUnreadable = 20;

    /**
     * A RUNNING campaign whose runner gave no sign of life for this long is taken over by the next
     * recovery pass (the instance that ran it was stopped). The runner signals five times per period.
     */
    private Duration staleAfter = Duration.ofMinutes(5);

    /** How often an instance looks for an interrupted campaign to resume. */
    private Duration recoveryInterval = Duration.ofMinutes(5);

    /** Resolves {@link #active}: an explicit value wins, otherwise on only under WORM. */
    public boolean isActive(boolean wormEnforced) {
        if (active == null || active.isBlank()) {
            return wormEnforced;
        }
        return Boolean.parseBoolean(active.trim());
    }

    public int effectiveBatchSize() {
        return Math.max(1, batchSize);
    }

    public int effectiveConcurrency() {
        return Math.max(1, concurrency);
    }
}
