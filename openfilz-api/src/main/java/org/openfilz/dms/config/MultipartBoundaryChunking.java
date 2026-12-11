package org.openfilz.dms.config;

import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferFactory;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.HttpHandler;
import org.springframework.http.server.reactive.HttpHandlerDecoratorFactory;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * Works around a Spring Framework 7.1.0 multipart parser defect: when a network buffer starts with the last byte
 * of a boundary line ({@code \n} of its CR LF, or the second {@code -} of the close delimiter),
 * {@code MultipartParser} calls {@code buffer.split(endIdx - 1)} with {@code endIdx} 0 and the request fails with
 * an {@code IndexOutOfBoundsException} (a 500). Whether it happens depends only on how the socket cut the body,
 * so any upload may hit it.
 * <p>
 * This decorator re-cuts the body of {@code multipart/*} requests so that no buffer but the first starts with
 * {@code \n} or {@code -}: those leading bytes move to the end of the buffer before. The bytes and their order are
 * unchanged; one buffer is held back at a time. It sits ahead of the {@code ServerWebExchange}, so
 * {@code @RequestPart}, {@code getMultipartData()} and {@code PartEvent} readers all see the re-cut body.
 * Remove it once the framework splits safely ({@code MultipartBoundaryChunkingTest} shows when).
 */
public class MultipartBoundaryChunking implements HttpHandlerDecoratorFactory {

    @Override
    public HttpHandler apply(HttpHandler handler) {
        return (request, response) -> isMultipart(request)
                ? handler.handle(new ServerHttpRequestDecorator(request) {
                    @Override
                    public Flux<DataBuffer> getBody() {
                        return rechunk(super.getBody(), response.bufferFactory());
                    }
                }, response)
                : handler.handle(request, response);
    }

    static boolean isMultipart(ServerHttpRequest request) {
        MediaType contentType = request.getHeaders().getContentType();
        return contentType != null && "multipart".equalsIgnoreCase(contentType.getType());
    }

    static Flux<DataBuffer> rechunk(Flux<DataBuffer> body, DataBufferFactory factory) {
        return Flux.defer(() -> {
            Held held = new Held(factory);
            return body.concatMapIterable(held::accept)
                    .concatWith(Mono.fromSupplier(held::drain))
                    .doFinally(signal -> held.release());
        });
    }

    private static boolean endsABoundaryLine(byte b) {
        return b == '\n' || b == '-';
    }

    /** The one buffer held back until the next shows how it starts. */
    private static final class Held {

        private final DataBufferFactory factory;
        private DataBuffer buffer;

        Held(DataBufferFactory factory) {
            this.factory = factory;
        }

        synchronized List<DataBuffer> accept(DataBuffer next) {
            if (buffer == null) {
                buffer = next;
                return List.of();
            }
            int readable = next.readableByteCount();
            int start = next.readPosition();
            int leading = 0;
            while (leading < readable && endsABoundaryLine(next.getByte(start + leading))) {
                leading++;
            }
            if (leading == readable) {
                buffer = factory.join(List.of(buffer, next));
                return List.of();
            }
            if (leading > 0) {
                DataBuffer head = next.split(start + leading);
                buffer = factory.join(List.of(buffer, head));
            }
            DataBuffer out = buffer;
            buffer = next;
            return List.of(out);
        }

        synchronized DataBuffer drain() {
            DataBuffer out = buffer;
            buffer = null;
            return out;
        }

        synchronized void release() {
            if (buffer != null) {
                DataBufferUtils.release(buffer);
                buffer = null;
            }
        }
    }
}
