package org.openfilz.dms.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.webflux.autoconfigure.ReactiveMultipartProperties;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.http.codec.multipart.DefaultPartHttpMessageReader;
import org.springframework.http.codec.multipart.MultipartHttpMessageReader;
import org.springframework.http.codec.multipart.PartEventHttpMessageReader;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.unit.DataSize;

import static org.assertj.core.api.Assertions.assertThat;

class MultipartReaderLimitsTest {

    @Test
    void theConfiguredLimitsReachBothMultipartReaders() {
        ReactiveMultipartProperties properties = new ReactiveMultipartProperties();
        properties.setMaxDiskUsagePerPart(DataSize.ofBytes(-1));
        properties.setMaxParts(50);
        ServerCodecConfigurer configurer = ServerCodecConfigurer.create();

        MultipartReaderLimits.apply(configurer, properties);

        DefaultPartHttpMessageReader partReader = configurer.getReaders().stream()
                .filter(MultipartHttpMessageReader.class::isInstance)
                .map(r -> (DefaultPartHttpMessageReader) ((MultipartHttpMessageReader) r).getPartReader())
                .findFirst().orElseThrow();
        PartEventHttpMessageReader eventReader = configurer.getReaders().stream()
                .filter(PartEventHttpMessageReader.class::isInstance)
                .map(PartEventHttpMessageReader.class::cast)
                .findFirst().orElseThrow();

        assertThat(ReflectionTestUtils.getField(partReader, "maxDiskUsagePerPart")).isEqualTo(-1L);
        assertThat(ReflectionTestUtils.getField(partReader, "maxParts")).isEqualTo(50);
        assertThat(ReflectionTestUtils.getField(eventReader, "maxPartSize")).isEqualTo(-1L);
        assertThat(ReflectionTestUtils.getField(eventReader, "maxParts")).isEqualTo(50);
    }
}
