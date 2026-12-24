package com.nori.tc.ui.adapters.tempo;

import com.nori.tc.ui.adapters.tempo.TempoReadException.Kind;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 추적 저장소의 조회 한 번을 실행하고 JSON 본문을 돌려줍니다. */
final class TempoClient implements AutoCloseable {
    static final int MAX_BODY_BYTES = 8 * 1024 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpClient http;
    private final String baseUrl;
    private final Duration requestTimeout;
    private final Clock clock;

    TempoClient(final String baseUrl, final Duration requestTimeout, final Clock clock) {
        this.baseUrl = baseUrl.strip().replaceAll("/+$", "");
        String scheme = URI.create(this.baseUrl).getScheme();
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("tc.ui.ai.tempo.base-url 은 http 또는 https 주소여야 합니다.");
        }
        this.requestTimeout = requestTimeout;
        this.clock = clock;
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(requestTimeout).build();
    }

    JsonNode trace(final String traceId, final Instant deadline) throws InterruptedException {
        return get("/api/traces/" + traceId, deadline);
    }

    /**
     * 조건에 맞는 추적을 최대 limit개 찾습니다. 저장소는 먼저 찾은 것부터 주므로 상한에 걸리면 어느 것이 빠졌는지 알 수 없습니다.
     *
     * @param spans 추적마다 함께 받을 구간의 최대 수
     */
    JsonNode search(final String query, final long startSecond, final long endSecond, final int limit, final int spans,
                    final Instant deadline) throws InterruptedException {
        return get("/api/search?limit=" + limit + "&spss=" + spans + "&start=" + startSecond + "&end=" + endSecond
                + "&q=" + URLEncoder.encode(query, StandardCharsets.UTF_8), deadline);
    }

    private JsonNode get(final String path, final Instant deadline) throws InterruptedException {
        byte[] body = send(URI.create(baseUrl + path), deadline);
        try { return JSON.readTree(body); }
        catch (JacksonException broken) { throw TempoReadException.malformed("JSON이 아닙니다.", broken); }
    }

    private byte[] send(final URI uri, final Instant deadline) throws InterruptedException {
        Duration left = Duration.between(clock.instant(), deadline);
        if (!left.isPositive()) throw new TempoReadException(Kind.DEADLINE, "기한이 지났습니다.", null);
        Duration timeout = left.compareTo(requestTimeout) < 0 ? left : requestTimeout;
        // HttpRequest의 제한 시간은 본문 수신에 적용되지 않으므로 응답 전체를 기다리는 쪽에서 제한합니다.
        var request = HttpRequest.newBuilder(uri).header("Accept", "application/json").GET().build();
        var response = http.sendAsync(request, info -> new LimitedBody());
        try {
            var received = response.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            if (received.statusCode() != 200) {
                throw new TempoReadException(received.statusCode() == 404 ? Kind.NOT_FOUND : Kind.SOURCE,
                        "응답 코드 " + received.statusCode(), null);
            }
            return received.body();
        } catch (TimeoutException late) {
            boolean expired = !clock.instant().isBefore(deadline);
            throw new TempoReadException(expired ? Kind.DEADLINE : Kind.SOURCE, "응답 제한 시간 초과", late);
        } catch (ExecutionException failed) {
            for (Throwable cause = failed.getCause(); cause != null; cause = cause.getCause()) {
                if (cause instanceof TempoReadException known) throw known;
            }
            throw new TempoReadException(Kind.SOURCE, "연결 실패", failed.getCause());
        } finally {
            response.cancel(true);
        }
    }

    @Override
    public void close() {
        http.shutdownNow();
    }

    /** 상한을 넘으면 받기를 멈추고 실패로 끝냅니다. */
    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private final ByteArrayOutputStream received = new ByteArrayOutputStream();
        private Flow.Subscription subscription;

        @Override public CompletionStage<byte[]> getBody() { return body; }

        @Override
        public void onSubscribe(final Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(final List<ByteBuffer> buffers) {
            if (body.isDone()) return;
            for (var buffer : buffers) {
                if (received.size() + buffer.remaining() > MAX_BODY_BYTES) {
                    subscription.cancel();
                    body.completeExceptionally(new TempoReadException(Kind.SOURCE, "응답 크기 상한 초과", null));
                    return;
                }
                byte[] part = new byte[buffer.remaining()];
                buffer.get(part);
                received.writeBytes(part);
            }
        }

        @Override public void onError(final Throwable failure) { body.completeExceptionally(failure); }

        @Override public void onComplete() { body.complete(received.toByteArray()); }
    }
}
