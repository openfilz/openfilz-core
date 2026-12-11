package org.openfilz.dms.config;

import org.junit.jupiter.api.Test;
import org.springframework.core.ResolvableType;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferFactory;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.MediaType;
import org.springframework.http.codec.multipart.DefaultPartHttpMessageReader;
import org.springframework.http.codec.multipart.Part;
import org.springframework.http.codec.multipart.PartEvent;
import org.springframework.http.codec.multipart.PartEventHttpMessageReader;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import reactor.core.publisher.Flux;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Spring Framework 7.1.0's multipart parser fails ({@code IndexOutOfBoundsException} from
 * {@code buffer.split(endIdx - 1)}) when a network buffer starts with the last byte of a boundary line
 * ({@code \n} of its CR LF, or the second {@code -} of the close delimiter). These tests cut a request at every
 * offset, so every buffer layout a socket can produce is tried, with and without {@link MultipartBoundaryChunking}.
 */
class MultipartBoundaryChunkingTest {

    private static final String BOUNDARY = "Xb0undaryX";
    private static final DataBufferFactory FACTORY = DefaultDataBufferFactory.sharedInstance;

    private static final byte[] BODY = ("--" + BOUNDARY + "\r\n"
            + "Content-Disposition: form-data; name=\"file\"; filename=\"a.txt\"\r\n"
            + "Content-Type: text/plain\r\n\r\n"
            + "Invoice F-2026-110 from Hooli, amount due.\r\n"
            + "--" + BOUNDARY + "\r\n"
            + "Content-Disposition: form-data; name=\"parentFolderId\"\r\n\r\n"
            + "4f1c2d3e-0000-0000-0000-000000000000\r\n"
            + "--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.UTF_8);

    @Test
    void framework71FailsWhenABufferStartsWithTheEndOfABoundaryLine() {
        int cut = indexAfter("\r\n--" + BOUNDARY + "\r");
        Flux<DataBuffer> body = Flux.just(slice(0, cut), slice(cut, BODY.length));

        assertThatThrownBy(() -> readParts(body)).isInstanceOf(IndexOutOfBoundsException.class);
    }

    @Test
    void everyCutReadsTwoPartsOnceRechunked() {
        for (int cut = 1; cut < BODY.length; cut++) {
            Flux<DataBuffer> body = MultipartBoundaryChunking.rechunk(
                    Flux.just(slice(0, cut), slice(cut, BODY.length)), FACTORY);
            assertThat(readParts(body)).as("cut at %d", cut).containsExactly("file", "parentFolderId");
        }
    }

    @Test
    void everyTwoCutsReadTheSameContentOnceRechunked() {
        for (int first = 1; first < BODY.length - 1; first++) {
            for (int second = first + 1; second < BODY.length; second++) {
                Flux<DataBuffer> body = MultipartBoundaryChunking.rechunk(
                        Flux.just(slice(0, first), slice(first, second), slice(second, BODY.length)), FACTORY);
                assertThat(readContents(body)).as("cuts at %d and %d", first, second)
                        .containsEntry("file", "Invoice F-2026-110 from Hooli, amount due.")
                        .containsEntry("parentFolderId", "4f1c2d3e-0000-0000-0000-000000000000");
            }
        }
    }

    @Test
    void partEventsSurviveEveryCutOnceRechunked() {
        for (int cut = 1; cut < BODY.length; cut++) {
            Flux<DataBuffer> body = MultipartBoundaryChunking.rechunk(
                    Flux.just(slice(0, cut), slice(cut, BODY.length)), FACTORY);
            List<PartEvent> events = new PartEventHttpMessageReader()
                    .read(ResolvableType.forClass(PartEvent.class), request(body), Map.of())
                    .collectList().block();
            assertThat(events).as("cut at %d", cut).isNotEmpty();
            events.forEach(event -> DataBufferUtils.release(event.content()));
        }
    }

    @Test
    void oneByteBuffersAndBuffersOfDashesAreJoined() {
        List<DataBuffer> bytes = new ArrayList<>();
        for (int i = 0; i < BODY.length; i++) {
            bytes.add(slice(i, i + 1));
        }
        List<DataBuffer> out = MultipartBoundaryChunking.rechunk(Flux.fromIterable(bytes), FACTORY).collectList().block();

        assertThat(out).hasSizeGreaterThan(1);
        // The first buffer of a body starts with "--" and stays as it is; no later one may start a boundary line's end
        assertThat(out.subList(1, out.size()))
                .allSatisfy(buffer -> assertThat(buffer.getByte(buffer.readPosition())).isNotIn((byte) '\n', (byte) '-'));
        assertThat(String.join("", out.stream().map(b -> b.toString(StandardCharsets.UTF_8)).toList()))
                .isEqualTo(new String(BODY, StandardCharsets.UTF_8));
    }

    @Test
    void theDecoratorRecutsMultipartRequestsOnly() {
        int cut = indexAfter("\r\n--" + BOUNDARY + "\r");
        List<String> seen = new ArrayList<>();
        org.springframework.http.server.reactive.HttpHandler reader = (req, res) -> new DefaultPartHttpMessageReader()
                .read(ResolvableType.forClass(Part.class), req, Map.of())
                .doOnNext(part -> {
                    part.content().subscribe(DataBufferUtils::release);
                    seen.add(part.name());
                })
                .then();
        org.springframework.http.server.reactive.HttpHandler decorated = new MultipartBoundaryChunking().apply(reader);

        decorated.handle(request(Flux.just(slice(0, cut), slice(cut, BODY.length))),
                new org.springframework.mock.http.server.reactive.MockServerHttpResponse()).block();
        assertThat(seen).containsExactly("file", "parentFolderId");

        MockServerHttpRequest json = MockServerHttpRequest.post("/x").contentType(MediaType.APPLICATION_JSON).body("{}");
        org.springframework.http.server.reactive.HttpHandler same = (req, res) -> {
            assertThat(req).isSameAs(json);
            return reactor.core.publisher.Mono.empty();
        };
        new MultipartBoundaryChunking().apply(same)
                .handle(json, new org.springframework.mock.http.server.reactive.MockServerHttpResponse()).block();
    }

    private static int indexAfter(String needle) {
        String text = new String(BODY, StandardCharsets.UTF_8);
        return text.indexOf(needle, text.indexOf("amount due.")) + needle.length();
    }

    private static DataBuffer slice(int from, int to) {
        byte[] copy = new byte[to - from];
        System.arraycopy(BODY, from, copy, 0, copy.length);
        return FACTORY.wrap(copy);
    }

    private static MockServerHttpRequest request(Flux<DataBuffer> body) {
        return MockServerHttpRequest.post("/upload")
                .contentType(MediaType.parseMediaType("multipart/form-data;boundary=" + BOUNDARY))
                .body(body);
    }

    private static List<String> readParts(Flux<DataBuffer> body) {
        return new DefaultPartHttpMessageReader()
                .read(ResolvableType.forClass(Part.class), request(body), Map.of())
                .map(part -> {
                    part.content().subscribe(DataBufferUtils::release);
                    return part.name();
                })
                .collectList().block();
    }

    private static Map<String, String> readContents(Flux<DataBuffer> body) {
        return new DefaultPartHttpMessageReader()
                .read(ResolvableType.forClass(Part.class), request(body), Map.of())
                .concatMap(part -> DataBufferUtils.join(part.content())
                        .map(buffer -> {
                            String text = buffer.toString(StandardCharsets.UTF_8);
                            DataBufferUtils.release(buffer);
                            return Map.entry(part.name(), text);
                        }))
                .collectMap(Map.Entry::getKey, Map.Entry::getValue).block();
    }
}
