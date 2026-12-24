package com.nori.tc.ui.adapters.loki;

import com.nori.tc.ui.adapters.loki.LokiReadException.Kind;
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
import java.util.ArrayList;
import java.util.Comparator;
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

/** 로그 저장소의 구간 조회 한 번을 실행하고 응답을 검증합니다. */
final class LokiClient implements AutoCloseable {
    static final int MAX_BODY_BYTES = 8 * 1024 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpClient http;
    private final String endpoint;
    private final String namespace;
    private final Duration requestTimeout;
    private final Clock clock;

    LokiClient(final String baseUrl, final String namespace, final Duration requestTimeout, final Clock clock) {
        this.endpoint = baseUrl.strip().replaceAll("/+$", "") + "/loki/api/v1/query_range";
        String scheme = URI.create(endpoint).getScheme();
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("tc.ui.ai.loki.base-url 은 http 또는 https 주소여야 합니다.");
        }
        this.namespace = namespace;
        this.requestTimeout = requestTimeout;
        this.clock = clock;
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(requestTimeout).build();
    }

    /**
     * 시작을 포함하고 끝을 포함하지 않는 구간에서 가장 최근 줄부터 읽습니다.
     *
     * @param full 상한만큼 받아서 더 오래된 줄이 남았을 수 있습니다.
     */
    record Page(List<LokiLine> lines, boolean full) {}

    Page read(final String service, final String filter, final long from, final long to, final int limit,
              final Instant deadline) throws InterruptedException {
        String query = ("{namespace=" + LokiLogFormat.quote(namespace) + ", app=" + LokiLogFormat.quote(service) + "} " + filter).strip();
        var uri = URI.create(endpoint + "?direction=backward&limit=" + limit + "&start=" + from + "&end=" + to
                + "&query=" + URLEncoder.encode(query, StandardCharsets.UTF_8));
        return page(send(uri, deadline), service, from, to, limit);
    }

    private byte[] send(final URI uri, final Instant deadline) throws InterruptedException {
        Duration left = Duration.between(clock.instant(), deadline);
        if (!left.isPositive()) throw new LokiReadException(Kind.DEADLINE, "기한이 지났습니다.", null);
        Duration timeout = left.compareTo(requestTimeout) < 0 ? left : requestTimeout;
        // HttpRequest의 제한 시간은 본문 수신에 적용되지 않으므로 응답 전체를 기다리는 쪽에서 제한합니다.
        var response = http.sendAsync(HttpRequest.newBuilder(uri).GET().build(), info -> new LimitedBody());
        try {
            var received = response.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            if (received.statusCode() != 200) {
                throw new LokiReadException(Kind.SOURCE, "응답 코드 " + received.statusCode(), null);
            }
            return received.body();
        } catch (TimeoutException late) {
            boolean expired = !clock.instant().isBefore(deadline);
            throw new LokiReadException(expired ? Kind.DEADLINE : Kind.SOURCE, "응답 제한 시간 초과", late);
        } catch (ExecutionException failed) {
            for (Throwable cause = failed.getCause(); cause != null; cause = cause.getCause()) {
                if (cause instanceof LokiReadException known) throw known;
            }
            throw new LokiReadException(Kind.SOURCE, "연결 실패", failed.getCause());
        } finally {
            response.cancel(true);
        }
    }

    private Page page(final byte[] body, final String service, final long from, final long to, final int limit) {
        final JsonNode root;
        try { root = JSON.readTree(body); }
        catch (JacksonException broken) { throw malformed("JSON이 아닙니다.", broken); }
        var data = root.path("data");
        if (!"success".equals(root.path("status").asString("")) || !"streams".equals(data.path("resultType").asString(""))
                || !data.path("result").isArray()) {
            throw malformed("줄 목록이 아닙니다.", null);
        }
        var lines = new ArrayList<LokiLine>();
        for (var stream : data.path("result")) {
            var labels = stream.path("stream");
            if (!namespace.equals(labels.path("namespace").asString("")) || !service.equals(labels.path("app").asString(""))) {
                throw malformed("요청하지 않은 라벨입니다.", null);
            }
            if (!stream.path("values").isArray()) throw malformed("줄 목록이 아닙니다.", null);
            for (var value : stream.path("values")) lines.add(line(value, labels.path("pod").asString(""), from, to));
        }
        // 같은 pod의 줄도 레벨 라벨마다 다른 묶음으로 오므로 시각으로 다시 섞습니다.
        lines.sort(Comparator.comparingLong((LokiLine line) -> line.nanos()).reversed());
        return new Page(lines, lines.size() >= limit);
    }

    private static LokiLine line(final JsonNode value, final String pod, final long from, final long to) {
        if (!value.path(0).isString() || !value.path(1).isString()) throw malformed("줄 형식이 다릅니다.", null);
        final long nanos;
        try { nanos = Long.parseLong(value.path(0).asString()); }
        catch (NumberFormatException broken) { throw malformed("시각 형식이 다릅니다.", broken); }
        if (nanos < from || nanos >= to) throw malformed("요청 구간 밖의 줄입니다.", null);
        return new LokiLine(nanos, pod, value.path(1).asString().replaceFirst("[\\r\\n]+\\z", ""));
    }

    private static LokiReadException malformed(final String message, final Throwable cause) {
        return new LokiReadException(Kind.SOURCE, "응답 형식 오류: " + message, cause);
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
                    body.completeExceptionally(new LokiReadException(Kind.TOO_LARGE, "응답 크기 상한 초과", null));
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
