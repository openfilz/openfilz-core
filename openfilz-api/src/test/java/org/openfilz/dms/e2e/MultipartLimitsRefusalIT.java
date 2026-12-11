package org.openfilz.dms.e2e;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.openfilz.dms.dto.response.FolderResponse;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.codec.json.JacksonJsonEncoder;
import org.springframework.test.context.TestConstructor;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.springframework.test.context.TestConstructor.AutowireMode.ALL;

/**
 * An operator's multipart limit reaches openfilz-api despite {@code @EnableWebFlux}: with
 * {@code spring.webflux.multipart.max-disk-usage-per-part=1MB} (what {@code OPENFILZ_MULTIPART_MAX_PART_SIZE=1MB}
 * sets), a part of 2 MB is refused and nothing is stored, while a smaller one still goes through.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.webflux.multipart.max-disk-usage-per-part=1MB")
@TestConstructor(autowireMode = ALL)
public class MultipartLimitsRefusalIT extends TestContainersBaseConfig {

    public MultipartLimitsRefusalIT(WebTestClient webTestClient, JacksonJsonEncoder customJacksonJsonEncoder) {
        super(webTestClient, customJacksonJsonEncoder);
    }

    @Test
    void whenPartAboveOperatorLimit_thenRefusedAndNothingStored() {
        FolderResponse folder = MultipartLimitsIT.createFolder(getWebTestClient(), "multipart-refused-");

        MultipartLimitsIT.upload(getWebTestClient(), folder, "too-big.bin", MultipartLimitsIT.TWO_MB)
                .expectStatus().isEqualTo(413);

        Assertions.assertTrue(MultipartLimitsIT.fileNames(getWebTestClient(), folder).isEmpty());
    }

    @Test
    void whenPartBelowOperatorLimit_thenAccepted() {
        FolderResponse folder = MultipartLimitsIT.createFolder(getWebTestClient(), "multipart-small-");

        MultipartLimitsIT.upload(getWebTestClient(), folder, "small.bin", 512 * 1024)
                .expectStatus().isCreated();

        Assertions.assertEquals(1, MultipartLimitsIT.fileNames(getWebTestClient(), folder).size());
    }
}
