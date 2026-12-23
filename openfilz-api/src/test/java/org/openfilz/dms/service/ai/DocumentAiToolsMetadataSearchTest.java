package org.openfilz.dms.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.openfilz.dms.config.AiProperties.Tools.DestructiveMode;
import org.openfilz.dms.config.CommonProperties;
import org.openfilz.dms.config.DownloadTokenProperties;
import org.openfilz.dms.entity.Document;
import org.openfilz.dms.enums.DocumentType;
import org.openfilz.dms.repository.DocumentRepository;
import org.openfilz.dms.security.DownloadTokenService;
import org.openfilz.dms.service.DocumentService;
import org.openfilz.dms.service.DocumentVersionService;
import org.openfilz.dms.service.IndexService;
import org.openfilz.dms.service.StorageService;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code searchByMetadata} with an access policy that really is asynchronous (a database query), as in
 * an extension layer with per-document permissions. The ids arrive on a non-blocking thread, like those
 * of the R2DBC driver, where a blocking permission check is refused by Reactor. The permit-all core
 * policy answers at once and hides that, so the integration tests cannot catch it.
 */
class DocumentAiToolsMetadataSearchTest {

    private static final String USER = "user@example.com";

    private final Document first = file("first.png");
    private final Document hidden = file("hidden.png");
    private final Document last = file("last.png");

    private final DocumentRepository repository = mock(DocumentRepository.class);
    private final DocumentService documentService = mock(DocumentService.class);

    private static Document file(String name) {
        return Document.builder().id(UUID.randomUUID()).name(name).type(DocumentType.FILE).active(true).build();
    }

    /** Answers later, on a non-blocking thread; a null {@code unreadable} means nothing is readable. */
    private static AiAccessPolicy asyncPolicy(UUID unreadable) {
        return new AiAccessPolicy() {
            @Override
            public boolean permitAll() {
                return false;
            }

            @Override
            public Mono<Boolean> canRead(UUID documentId, String userEmail) {
                return Mono.delay(Duration.ofMillis(5), Schedulers.parallel())
                        .map(tick -> USER.equals(userEmail) && unreadable != null && !unreadable.equals(documentId));
            }

            @Override
            public Mono<Boolean> canModify(UUID documentId, String userEmail) {
                return Mono.just(false);
            }
        };
    }

    private String search(AiAccessPolicy policy) {
        when(documentService.searchDocumentIdsByMetadata(any()))
                .thenReturn(Flux.just(first.getId(), hidden.getId(), last.getId()).publishOn(Schedulers.parallel()));
        for (Document document : new Document[]{first, hidden, last}) {
            when(repository.findById(document.getId())).thenReturn(Mono.just(document));
        }
        return new DocumentAiTools(
                documentService, repository, mock(StorageService.class), mock(AiDocumentQueryService.class),
                null, policy, (authentication, capability) -> true,
                mock(DocumentVersionService.class), new CommonProperties(),
                new DownloadTokenService(new DownloadTokenProperties()),
                null, mock(IndexService.class), null, null, AiToolGuardrails.fixed(DestructiveMode.CONFIRM_ONLY, true))
                .forUser(USER, null)
                .searchByMetadata("{\"stage\":\"72 hpf\"}", null, null);
    }

    @Test
    @DisplayName("an asynchronous access policy filters the matches, in the order of the search")
    void filtersWithAnAsynchronousPolicy() {
        String result = search(asyncPolicy(hidden.getId()));

        assertThat(result).contains("Found 2 matching document(s)").doesNotContain("hidden.png")
                .containsSubsequence("first.png", "last.png");
        verify(repository, never()).findById(hidden.getId());
    }

    @Test
    @DisplayName("matches the caller cannot read are reported as no match")
    void nothingReadableIsNoMatch() {
        assertThat(search(asyncPolicy(null))).contains("No documents match that metadata.").doesNotContain(".png");
    }
}
