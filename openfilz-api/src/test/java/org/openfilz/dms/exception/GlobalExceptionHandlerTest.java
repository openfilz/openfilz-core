package org.openfilz.dms.exception;

import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.springframework.core.ResolvableType;
import org.springframework.core.codec.DecodingException;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.multipart.DefaultPartHttpMessageReader;
import org.springframework.http.codec.multipart.Part;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.validation.BindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.support.WebExchangeBindException;
import reactor.test.StepVerifier;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void handleDocumentNotFound_returns404() {
        DocumentNotFoundException ex = new DocumentNotFoundException(UUID.randomUUID());

        StepVerifier.create(handler.handleDocumentNotFound(ex))
                .expectNextMatches(response -> {
                    assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
                    assertEquals(404, response.getBody().status());
                    assertTrue(response.getBody().message().contains("Document not found"));
                    return true;
                })
                .verifyComplete();
    }

    @Test
    void handleAiNoModel_returns409WithTheCodeAndWhetherUserKeysAreAllowed() {
        StepVerifier.create(handler.handleAiNoModel(new AiNoModelException("no model", true)))
                .expectNextMatches(response -> {
                    assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
                    assertEquals(Map.of("code", "AI_NO_MODEL", "userKeysAllowed", true), response.getBody());
                    return true;
                })
                .verifyComplete();
        StepVerifier.create(handler.handleAiNoModel(new AiNoModelException("no model", false)))
                .expectNextMatches(response -> Boolean.FALSE.equals(response.getBody().get("userKeysAllowed")))
                .verifyComplete();
    }

    @Test
    void handleAiKeyUnreadable_returns409WithTheCode() {
        StepVerifier.create(handler.handleAiKeyUnreadable(new AiKeyUnreadableException("no key opens it")))
                .expectNextMatches(response -> {
                    assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
                    assertEquals("AI_KEY_UNREADABLE", response.getBody().get("code"));
                    assertEquals(AiKeyUnreadableException.USER_MESSAGE, response.getBody().get("message"));
                    assertEquals(org.springframework.http.MediaType.APPLICATION_JSON, response.getHeaders().getContentType());
                    return true;
                })
                .verifyComplete();
    }

    @Test
    void handleDuplicateName_returns409() {
        DuplicateNameException ex = new DuplicateNameException("duplicate");

        StepVerifier.create(handler.handleDuplicateName(ex))
                .expectNextMatches(response -> {
                    assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
                    assertEquals(409, response.getBody().status());
                    return true;
                })
                .verifyComplete();
    }

    @Test
    void handleFileSizeExceeded_returns413() {
        FileSizeExceededException ex = new FileSizeExceededException("big.zip", 200L * 1024 * 1024, 100L * 1024 * 1024);

        StepVerifier.create(handler.handleFileSizeExceeded(ex))
                .expectNextMatches(response -> {
                    assertEquals(HttpStatus.CONTENT_TOO_LARGE, response.getStatusCode());
                    assertEquals(413, response.getBody().status());
                    return true;
                })
                .verifyComplete();
    }

    @Test
    void handleUserQuotaExceeded_returns507() {
        UserQuotaExceededException ex = new UserQuotaExceededException("user@test.com", 900L * 1024 * 1024, 200L * 1024 * 1024, 1024L * 1024 * 1024);

        StepVerifier.create(handler.handleUserQuotaExceeded(ex))
                .expectNextMatches(response -> {
                    assertEquals(HttpStatus.INSUFFICIENT_STORAGE, response.getStatusCode());
                    assertEquals(507, response.getBody().status());
                    return true;
                })
                .verifyComplete();
    }

    @Test
    void handleOperationForbidden_returns403() {
        OperationForbiddenException ex = new OperationForbiddenException("forbidden");

        StepVerifier.create(handler.handleOperationForbidden(ex))
                .expectNextMatches(response -> {
                    assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
                    assertEquals(403, response.getBody().status());
                    return true;
                })
                .verifyComplete();
    }

    @Test
    void handleStorageException_returns500() {
        StorageException ex = new StorageException("disk full");

        StepVerifier.create(handler.handleStorageException(ex))
                .expectNextMatches(response -> {
                    assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
                    assertEquals(500, response.getBody().status());
                    assertTrue(response.getBody().message().contains("Storage operation failed"));
                    return true;
                })
                .verifyComplete();
    }

    @Test
    void handleValidationExceptions_returns400WithFieldErrors() {
        BindingResult bindingResult = mock(BindingResult.class);
        FieldError fieldError1 = new FieldError("object", "name", "must not be blank");
        FieldError fieldError2 = new FieldError("object", "email", "must be a valid email");
        when(bindingResult.getFieldErrors()).thenReturn(List.of(fieldError1, fieldError2));

        WebExchangeBindException ex = mock(WebExchangeBindException.class);
        when(ex.getBindingResult()).thenReturn(bindingResult);
        when(ex.getMessage()).thenReturn("Validation failed");

        StepVerifier.create(handler.handleValidationExceptions(ex))
                .expectNextMatches(response -> {
                    assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
                    assertEquals(400, response.getBody().status());
                    assertTrue(response.getBody().message().contains("name: must not be blank"));
                    assertTrue(response.getBody().message().contains("email: must be a valid email"));
                    return true;
                })
                .verifyComplete();
    }

    @Test
    void handleAuditException_returns400() {
        AuditException ex = new AuditException("audit trail error", new RuntimeException("cause"));

        StepVerifier.create(handler.handleAuditException(ex))
                .expectNextMatches(response -> {
                    assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
                    assertEquals(400, response.getBody().status());
                    assertTrue(response.getBody().message().contains("Audit trail"));
                    return true;
                })
                .verifyComplete();
    }

    @Test
    void handleIllegalArgumentException_returns400() {
        IllegalArgumentException ex = new IllegalArgumentException("bad input");

        StepVerifier.create(handler.handleIllegalArgumentException(ex))
                .expectNextMatches(response -> {
                    assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
                    assertEquals(400, response.getBody().status());
                    assertEquals("bad input", response.getBody().message());
                    return true;
                })
                .verifyComplete();
    }

    @Test
    void handleAccessDeniedException_returns403() {
        AccessDeniedException ex = new AccessDeniedException("denied");

        StepVerifier.create(handler.handleAccessDeniedException(ex))
                .expectNextMatches(response -> {
                    assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
                    assertEquals(403, response.getBody().status());
                    assertEquals("denied", response.getBody().message());
                    return true;
                })
                .verifyComplete();
    }

    @Test
    void handleGenericException_returns500() {
        StepVerifier.create(handler.handleGenericException(new Exception("unknown")))
                .expectNextMatches(response -> {
                    assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
                    assertEquals(500, response.getBody().status());
                    assertEquals("An unexpected error occurred. Please try again later.", response.getBody().message());
                    return true;
                })
                .verifyComplete();
    }

    @Test
    void handleVirusFoundException_returns500WithBadRequestStatus() {
        VirusFoundException ex = new VirusFoundException(List.of("EICAR-Test"));

        StepVerifier.create(handler.handleVirusFoundException(ex))
                .expectNextMatches(response -> {
                    assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
                    assertEquals(400, response.getBody().status());
                    assertTrue(response.getBody().message().contains("Virus detected"));
                    return true;
                })
                .verifyComplete();
    }

    @Test
    void handleMcpError_unknownMethod_returnsJsonRpcError() {
        McpError ex = McpError.builder(McpSchema.ErrorCodes.METHOD_NOT_FOUND)
                .message("Missing handler for request type: server/discover").build();

        StepVerifier.create(handler.handleMcpError(ex))
                .expectNextMatches(response -> {
                    assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
                    Map<String, Object> body = response.getBody();
                    assertEquals("2.0", body.get("jsonrpc"));
                    assertTrue(body.containsKey("id"));
                    assertEquals(Map.of("code", McpSchema.ErrorCodes.METHOD_NOT_FOUND,
                                    "message", "Missing handler for request type: server/discover"),
                            body.get("error"));
                    return true;
                })
                .verifyComplete();
    }

    // ---- multipart reader refusals: 413 / 400 only when the reader itself raised them ----

    private static final String TWO_PARTS = """
            --b\r
            Content-Disposition: form-data; name="file"; filename="a.txt"\r
            Content-Type: text/plain\r
            \r
            %s\r
            --b\r
            Content-Disposition: form-data; name="file"; filename="b.txt"\r
            Content-Type: text/plain\r
            \r
            second\r
            --b--\r
            """;

    /** The error the real multipart reader raises for this body, so the test follows the framework's own stack. */
    private static Throwable readerError(DefaultPartHttpMessageReader reader, String body) {
        MockServerHttpRequest request = MockServerHttpRequest.post("/")
                .contentType(MediaType.parseMediaType("multipart/form-data; boundary=b"))
                .body(body);
        Throwable[] error = new Throwable[1];
        StepVerifier.create(reader.read(ResolvableType.forClass(Part.class), request, Collections.emptyMap())
                        .flatMap(part -> part.content().then()))
                .consumeErrorWith(e -> error[0] = e)
                .verify();
        return error[0];
    }

    @Test
    void handleDecoding_tooManyParts_returns413() {
        DefaultPartHttpMessageReader reader = new DefaultPartHttpMessageReader();
        reader.setMaxParts(1);
        DecodingException ex = (DecodingException) readerError(reader, TWO_PARTS.formatted("first"));

        StepVerifier.create(handler.handleDecoding(ex))
                .expectNextMatches(response -> {
                    assertEquals(HttpStatus.CONTENT_TOO_LARGE, response.getStatusCode());
                    assertTrue(response.getBody().message().startsWith("Too many parts"));
                    return true;
                })
                .verifyComplete();
    }

    @Test
    void handleDecoding_partTooLarge_returns413FileSizeExceeded() {
        DefaultPartHttpMessageReader reader = new DefaultPartHttpMessageReader();
        reader.setMaxInMemorySize(16);
        reader.setMaxDiskUsagePerPart(64);
        DataBufferLimitException ex = (DataBufferLimitException) readerError(reader, TWO_PARTS.formatted("x".repeat(4096)));

        StepVerifier.create(handler.handleDataBufferLimit(ex))
                .expectNextMatches(response -> {
                    assertEquals(HttpStatus.CONTENT_TOO_LARGE, response.getStatusCode());
                    assertEquals(OpenFilzException.FILE_SIZE_EXCEEDED, response.getBody().error());
                    return true;
                })
                .verifyComplete();
    }

    @Test
    void handleDecoding_malformedMultipart_returns400() {
        DecodingException ex = (DecodingException) readerError(new DefaultPartHttpMessageReader(), "no boundary here");

        StepVerifier.create(handler.handleDecoding(ex))
                .expectNextMatches(response -> response.getStatusCode() == HttpStatus.BAD_REQUEST)
                .verifyComplete();
    }

    @Test
    void handleDecoding_notFromTheMultipartReader_returns500WithoutTheMessage() {
        // What a WebClient call raises while serving a request: an upstream answer that cannot be decoded, or is too large
        List<reactor.core.publisher.Mono<org.springframework.http.ResponseEntity<GlobalExceptionHandler.ErrorResponse>>> answers = List.of(
                handler.handleDecoding(new DecodingException("JSON decoding error: Unexpected token 'upstream-secret'")),
                handler.handleDataBufferLimit(new DataBufferLimitException("Exceeded limit on max bytes to buffer : 262144")));
        for (var answer : answers) {
            StepVerifier.create(answer)
                    .expectNextMatches(response -> {
                        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
                        assertEquals("An unexpected error occurred. Please try again later.", response.getBody().message());
                        return true;
                    })
                    .verifyComplete();
        }
    }
}
