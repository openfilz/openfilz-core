package org.openfilz.dms.dto.signature;

/** Answer to an accepted link renewal: where the new link went, masked. */
public record SigningLinkRenewal(String maskedEmail) {}
