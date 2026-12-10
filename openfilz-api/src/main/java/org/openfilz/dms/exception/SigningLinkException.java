package org.openfilz.dms.exception;

import lombok.Getter;
import org.openfilz.dms.dto.signature.SigningLinkStatus;
import org.springframework.http.HttpStatus;

/**
 * A signing link that cannot act, with the body that tells the page why: {@code 410} replaced or
 * closed, {@code 429} renewal refused. Translated by {@link GlobalExceptionHandler} so the body is
 * ours (a {@code ResponseStatusException} body is not) while the controllers keep their
 * {@code Mono<PublicSignatureView>} signatures, and with them the OpenAPI schema and the SDKs.
 */
@Getter
public class SigningLinkException extends RuntimeException {

    private final HttpStatus status;
    private final SigningLinkStatus body;

    public SigningLinkException(HttpStatus status, SigningLinkStatus body) {
        super(body.reason());
        this.status = status;
        this.body = body;
    }
}
