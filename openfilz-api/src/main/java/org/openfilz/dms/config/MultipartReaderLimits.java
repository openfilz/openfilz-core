package org.openfilz.dms.config;

import org.springframework.boot.webflux.autoconfigure.ReactiveMultipartProperties;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.http.codec.multipart.DefaultPartHttpMessageReader;
import org.springframework.http.codec.multipart.PartEventHttpMessageReader;

/**
 * Applies {@code spring.webflux.multipart.max-disk-usage-per-part} and {@code max-parts} to the server's
 * multipart readers.
 * <p>
 * Spring Framework 7.1 bounds both readers by default (1 MB per part, 50 parts). Spring Boot copies its
 * {@code spring.webflux.multipart.*} properties onto them through a {@code CodecCustomizer}, but only when its
 * own WebFlux configuration runs, and {@code @EnableWebFlux} keeps that configuration out. An application that
 * carries {@code @EnableWebFlux} therefore calls this from its {@code WebFluxConfigurer}, so the same two
 * properties work there too (-1 = no limit). The other multipart properties (in-memory size, headers size)
 * are left at the reader's defaults, as they were before.
 */
public final class MultipartReaderLimits {

    private MultipartReaderLimits() {
    }

    public static void apply(ServerCodecConfigurer configurer, ReactiveMultipartProperties properties) {
        long maxPartSize = properties.getMaxDiskUsagePerPart().toBytes();
        int maxParts = properties.getMaxParts();
        configurer.defaultCodecs().configureDefaultCodec(codec -> {
            if (codec instanceof DefaultPartHttpMessageReader reader) {
                reader.setMaxDiskUsagePerPart(maxPartSize);
                reader.setMaxParts(maxParts);
            } else if (codec instanceof PartEventHttpMessageReader reader) {
                reader.setMaxPartSize(maxPartSize);
                reader.setMaxParts(maxParts);
            }
        });
    }
}
