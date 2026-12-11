package org.openfilz.dms.config;

import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.HttpHandler;
import org.springframework.http.server.reactive.HttpHandlerDecoratorFactory;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;

/**
 * Works around a Spring Framework 7.1.0 multipart parser defect: when a network buffer starts with the last byte
 * of a boundary line ({@code \n} of its CR LF, or the second {@code -} of the close delimiter),
 * {@code MultipartParser} calls {@code buffer.split(endIdx - 1)} with {@code endIdx} 0 and the request fails with
 * an {@code IndexOutOfBoundsException} (a 500, and the buffer is never released). Whether it happens depends only
 * on how the socket cut the body, so any upload may hit it.
 * <p>
 * This decorator re-cuts the body of {@code multipart/*} requests: the {@code \n} and {@code -} bytes a buffer
 * starts with move to the end of the buffer before, so no boundary line ends on the first byte of a buffer. The
 * bytes and their order are unchanged; one buffer is held back at a time.
 * <p>
 * At most {@code boundary length + 6} bytes move onto one buffer, so a body made of long runs of {@code -} or
 * {@code \n} (a file can hold megabytes of them) is never gathered in memory. That many is enough: a boundary line
 * ({@code CR LF -- boundary} then {@code CR LF} or {@code --}) is that long and starts with a {@code CR}, and the
 * first one ({@code -- boundary ...}) holds the boundary, so neither can end right after that many {@code \n} and
 * {@code -} bytes. The one exception, a boundary made of hyphens only, is refused with a 400: no client sends one.
 * <p>
 * It sits ahead of the {@code ServerWebExchange}, so {@code @RequestPart}, {@code getMultipartData()} and
 * {@code PartEvent} readers all see the re-cut body. Remove it once the framework splits safely
 * ({@code MultipartBoundaryChunkingTest} shows when).
 */
public class MultipartBoundaryChunking implements HttpHandlerDecoratorFactory {

    /** Bytes of a boundary line around the boundary itself: CR LF, two hyphens, then CR LF or two hyphens. */
    private static final int BOUNDARY_LINE_OVERHEAD = 6;

    @Override
    public HttpHandler apply(HttpHandler handler) {
        return (request, response) -> {
            if (!isMultipart(request)) {
                return handler.handle(request, response);
            }
            String boundary = boundary(request);
            if (boundary != null && boundary.chars().allMatch(c -> c == '-')) {
                response.setStatusCode(HttpStatus.BAD_REQUEST);
                return response.setComplete();
            }
            int boundaryLength = boundary != null ? boundary.length() : 0;
            return handler.handle(new ServerHttpRequestDecorator(request) {
                @Override
                public Flux<DataBuffer> getBody() {
                    return rechunk(super.getBody(), boundaryLength);
                }
            }, response);
        };
    }

    static boolean isMultipart(ServerHttpRequest request) {
        MediaType contentType = request.getHeaders().getContentType();
        return contentType != null && "multipart".equalsIgnoreCase(contentType.getType());
    }

    private static String boundary(ServerHttpRequest request) {
        MediaType contentType = request.getHeaders().getContentType();
        String boundary = contentType != null ? contentType.getParameter("boundary") : null;
        if (boundary != null && boundary.length() >= 2 && boundary.startsWith("\"") && boundary.endsWith("\"")) {
            return boundary.substring(1, boundary.length() - 1);
        }
        return boundary;
    }

    static Flux<DataBuffer> rechunk(Flux<DataBuffer> body, int boundaryLength) {
        return Flux.defer(() -> {
            Held held = new Held(boundaryLength + BOUNDARY_LINE_OVERHEAD);
            return body.<DataBuffer>handle((next, sink) -> {
                        DataBuffer out = held.accept(next);
                        if (out != null) {
                            sink.next(out);
                        }
                    })
                    .concatWith(Mono.fromSupplier(held::drain))
                    .doFinally(signal -> held.release());
        });
    }

    private static boolean endsABoundaryLine(byte b) {
        return b == '\n' || b == '-';
    }

    /** The one buffer held back until the next shows how it starts, with the leading bytes moved onto it. */
    private static final class Held {

        private final int maxMoved;
        private final List<DataBuffer> parts = new ArrayList<>(2);
        private int moved;
        private boolean released;

        Held(int maxMoved) {
            this.maxMoved = maxMoved;
        }

        /** Takes the next buffer of the body; returns the buffer that is now safe to pass on, or null. */
        synchronized DataBuffer accept(DataBuffer next) {
            int readable = next.readableByteCount();
            if (released || readable == 0) {
                DataBufferUtils.release(next);
                return null;
            }
            if (parts.isEmpty()) {
                parts.add(next);
                return null;
            }
            int start = next.readPosition();
            int max = Math.min(readable, maxMoved - moved);
            int leading = 0;
            while (leading < max && endsABoundaryLine(next.getByte(start + leading))) {
                leading++;
            }
            if (leading == readable) {
                parts.add(next);
                moved += leading;
                return null;
            }
            if (leading > 0) {
                parts.add(next.split(start + leading));
            }
            DataBuffer out = joined();
            parts.add(next);
            return out;
        }

        synchronized DataBuffer drain() {
            return parts.isEmpty() ? null : joined();
        }

        /** Releases what is still held (error or cancellation) and whatever arrives afterwards. */
        synchronized void release() {
            released = true;
            parts.forEach(DataBufferUtils::release);
            parts.clear();
        }

        private DataBuffer joined() {
            DataBuffer out = parts.size() == 1 ? parts.get(0) : parts.get(0).factory().join(List.copyOf(parts));
            parts.clear();
            moved = 0;
            return out;
        }
    }
}
