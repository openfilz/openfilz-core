package org.openfilz.dms.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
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
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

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
        return search(policy, List.of(first, hidden, last), List.of(first, hidden, last));
    }

    /** The search returns {@code matches}; the repository holds {@code stored} and answers in reverse order. */
    private String search(AiAccessPolicy policy, List<Document> matches, List<Document> stored) {
        when(documentService.searchDocumentIdsByMetadata(any()))
                .thenReturn(Flux.fromIterable(matches).map(Document::getId).publishOn(Schedulers.parallel()));
        when(repository.findAllById(ArgumentMatchers.<Iterable<UUID>>any())).thenAnswer(call -> {
            Collection<UUID> ids = call.getArgument(0);
            return Flux.fromIterable(stored.reversed()).filter(document -> ids.contains(document.getId()));
        });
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
        verify(repository).findAllById(List.of(first.getId(), last.getId()));
    }

    @Test
    @DisplayName("the names of the first 50 matches are loaded in one query, listed in the order of the search")
    void loadsTheNamesInOneQuery() {
        List<Document> matches = IntStream.range(0, 60).mapToObj(i -> file("file-%02d.png".formatted(i))).toList();

        String result = search(asyncPolicy(hidden.getId()), matches, matches);

        assertThat(result).contains("Found 60 matching document(s)").doesNotContain("file-50.png")
                .containsSubsequence(matches.stream().limit(50).map(Document::getName).toList());
        verify(repository).findAllById(matches.stream().limit(50).map(Document::getId).toList());
        verify(repository, never()).findById(any(UUID.class));
    }

    @Test
    @DisplayName("a match deleted since the search is left out of the list")
    void skipsADocumentDeletedSinceTheSearch() {
        assertThat(search(asyncPolicy(hidden.getId()), List.of(first, last), List.of(last)))
                .contains("last.png").doesNotContain("first.png").doesNotContain("null");
    }

    @Test
    @DisplayName("matches the caller cannot read are reported as no match")
    void nothingReadableIsNoMatch() {
        assertThat(search(asyncPolicy(null))).contains("No documents match that metadata.").doesNotContain(".png");
    }
}
