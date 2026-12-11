package org.openfilz.dms.e2e;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.openfilz.dms.config.RestApiVersion;
import org.openfilz.dms.dto.request.CreateFolderRequest;
import org.openfilz.dms.dto.response.DocumentInfo;
import org.openfilz.dms.dto.response.FolderElementInfo;
import org.openfilz.dms.dto.response.FolderResponse;
import org.openfilz.dms.dto.response.UploadResponse;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.http.codec.json.JacksonJsonEncoder;
import org.springframework.test.context.TestConstructor;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.BodyInserters;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.springframework.test.context.TestConstructor.AutowireMode.ALL;

/**
 * Multipart limits of the API.
 * <p>
 * Spring Framework 7.1 (Spring Boot 4.2) bounds the WebFlux multipart reader by default: 1 MB per part and
 * 50 parts per request. openfilz-api carries {@code @EnableWebFlux}, which keeps Boot's codec customizers out,
 * so {@code spring.webflux.multipart.*} only reaches the reader through {@code WebFluxConfig}. These tests
 * pin the deployment default (no limit, {@code OPENFILZ_MULTIPART_MAX_PART_SIZE} / {@code _MAX_PARTS} unset):
 * a part of several MB and a request of more than 50 parts are accepted.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestConstructor(autowireMode = ALL)
public class MultipartLimitsIT extends TestContainersBaseConfig {

    static final int TWO_MB = 2 * 1024 * 1024;

    public MultipartLimitsIT(WebTestClient webTestClient, JacksonJsonEncoder customJacksonJsonEncoder) {
        super(webTestClient, customJacksonJsonEncoder);
    }

    @Test
    void whenUploadFileOfTwoMegabytes_thenStoredWhole() {
        FolderResponse folder = createFolder(getWebTestClient(), "multipart-2mb-");

        UploadResponse response = upload(getWebTestClient(), folder, "two-mb.bin", TWO_MB)
                .expectStatus().isCreated()
                .expectBody(UploadResponse.class)
                .returnResult().getResponseBody();

        Assertions.assertNotNull(response);
        Assertions.assertEquals((long) TWO_MB, response.size());
        Assertions.assertEquals(List.of("two-mb.bin"), fileNames(getWebTestClient(), folder));
    }

    @Test
    void whenReplaceContentWithTwoMegabytes_thenNewSizeStored() {
        FolderResponse folder = createFolder(getWebTestClient(), "multipart-replace-");
        UploadResponse uploaded = upload(getWebTestClient(), folder, "to-replace.bin", 10)
                .expectStatus().isCreated()
                .expectBody(UploadResponse.class)
                .returnResult().getResponseBody();
        Assertions.assertNotNull(uploaded);

        MultipartBodyBuilder builder = new MultipartBodyBuilder();
        builder.part("file", resource("to-replace.bin", TWO_MB));
        getWebTestClient().put()
                .uri(RestApiVersion.API_PREFIX + "/documents/{id}/replace-content", uploaded.id())
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(builder.build()))
                .exchange()
                .expectStatus().is2xxSuccessful();

        DocumentInfo info = getWebTestClient().get()
                .uri(uri -> uri.path(RestApiVersion.API_PREFIX + "/documents/{id}/info")
                        .queryParam("withMetadata", true)
                        .build(uploaded.id()))
                .exchange()
                .expectStatus().isOk()
                .expectBody(DocumentInfo.class)
                .returnResult().getResponseBody();
        Assertions.assertNotNull(info);
        Assertions.assertEquals((long) TWO_MB, info.size());
    }

    @Test
    void whenUploadMultipleWithSixtyFiles_thenAllCreated() {
        FolderResponse folder = createFolder(getWebTestClient(), "multipart-60-");
        int count = 60;

        MultipartBodyBuilder builder = new MultipartBodyBuilder();
        String parameters = IntStream.rangeClosed(1, count)
                .mapToObj(i -> "{\"filename\":\"file-" + i + ".txt\",\"fileAttributes\":{\"parentFolderId\":\""
                        + folder.id() + "\"}}")
                .collect(Collectors.joining(",", "[", "]"));
        builder.part("parametersByFilename", parameters, MediaType.APPLICATION_JSON);
        IntStream.rangeClosed(1, count).forEach(i -> builder.part("file", resource("file-" + i + ".txt", 100)));

        List<UploadResponse> responses = getWebTestClient().post()
                .uri(uri -> uri.path(RestApiVersion.API_PREFIX + "/documents/upload-multiple")
                        .queryParam("allowDuplicateFileNames", true)
                        .build())
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(builder.build()))
                .exchange()
                .expectStatus().is2xxSuccessful()
                .expectBody(new ParameterizedTypeReference<List<UploadResponse>>() {})
                .returnResult().getResponseBody();

        Assertions.assertNotNull(responses);
        Assertions.assertEquals(count, responses.size());
        Assertions.assertTrue(responses.stream().noneMatch(UploadResponse::isError), () -> "Errors: " + responses);
        Assertions.assertEquals(count, fileNames(getWebTestClient(), folder).size());
    }

    static WebTestClient.ResponseSpec upload(WebTestClient client, FolderResponse folder, String name, int size) {
        MultipartBodyBuilder builder = new MultipartBodyBuilder();
        builder.part("file", resource(name, size));
        builder.part("parentFolderId", folder.id().toString());
        return client.post()
                .uri(uri -> uri.path(RestApiVersion.API_PREFIX + "/documents/upload")
                        .queryParam("allowDuplicateFileNames", true)
                        .build())
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(builder.build()))
                .exchange();
    }

    static ByteArrayResource resource(String name, int size) {
        byte[] bytes = new byte[size];
        for (int i = 0; i < size; i++) {
            bytes[i] = (byte) ('a' + (i % 26));
        }
        return new ByteArrayResource(bytes) {
            @Override
            public String getFilename() {
                return name;
            }
        };
    }

    static FolderResponse createFolder(WebTestClient client, String prefix) {
        FolderResponse folder = client.post().uri(RestApiVersion.API_PREFIX + "/folders")
                .body(BodyInserters.fromValue(new CreateFolderRequest(prefix + UUID.randomUUID(), null)))
                .exchange()
                .expectStatus().isCreated()
                .expectBody(FolderResponse.class)
                .returnResult().getResponseBody();
        Assertions.assertNotNull(folder);
        return folder;
    }

    static List<FolderElementInfo> listFiles(WebTestClient client, FolderResponse folder) {
        List<FolderElementInfo> elements = client.get().uri(uri ->
                        uri.path(RestApiVersion.API_PREFIX + "/folders/list")
                                .queryParam("folderId", folder.id())
                                .queryParam("onlyFiles", true)
                                .build())
                .exchange()
                .expectStatus().isOk()
                .expectBodyList(FolderElementInfo.class)
                .returnResult().getResponseBody();
        Assertions.assertNotNull(elements);
        return elements;
    }

    static List<String> fileNames(WebTestClient client, FolderResponse folder) {
        return listFiles(client, folder).stream().map(FolderElementInfo::name).toList();
    }
}
