package com.nori.tc.ui.adapters.gitlab;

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

/** 소스 저장소 API 요청 한 건을 실행하고 응답을 검증합니다. */
final class GitlabClient implements AutoCloseable {
    static final int MAX_JSON_BYTES = 2 * 1024 * 1024;
    static final int MAX_ARCHIVE_BYTES = 20 * 1024 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpClient http;
    private final String baseUrl;
    private final Duration requestTimeout;
    private final Clock clock;

    GitlabClient(final String baseUrl, final Duration requestTimeout, final Clock clock) {
        this.baseUrl = baseUrl.strip().replaceAll("/+$", "");
        String scheme = URI.create(this.baseUrl).getScheme();
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("tc.ui.ai.gitlab.base-url 은 http 또는 https 주소여야 합니다.");
        }
        this.requestTimeout = requestTimeout;
        this.clock = clock;
        // 토큰이 다른 주소로 넘어가지 않도록 리다이렉트를 따라가지 않습니다.
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(requestTimeout).build();
    }

    /** 검색 한 번에 함께 쓰는 토큰과 기한입니다. */
    record Access(String token, Instant deadline) {
        @Override
        public String toString() {
            return "Access[deadline=" + deadline + "]";
        }
    }

    /** 브랜치가 지금 가리키는 커밋입니다. */
    String commit(final GitlabProject project, final Access access) throws InterruptedException {
        final JsonNode body;
        try { body = JSON.readTree(send(project, "/repository/branches/" + encode(project.ref()), access, MAX_JSON_BYTES)); }
        catch (JacksonException broken) { throw malformed("JSON이 아닙니다.", broken); }
        String commit = body.path("commit").path("id").asString("");
        if (!commit.matches("[0-9a-f]{40,64}")) throw malformed("커밋 ID가 없습니다.", null);
        return commit;
    }

    /** 그 커밋의 저장소 전체를 담은 zip입니다. */
    byte[] archive(final GitlabProject project, final String commit, final Access access) throws InterruptedException {
        return send(project, "/repository/archive.zip?sha=" + encode(commit), access, MAX_ARCHIVE_BYTES);
    }

    private byte[] send(final GitlabProject project, final String resource, final Access access,
                        final int maxBytes) throws InterruptedException {
        Duration left = Duration.between(clock.instant(), access.deadline());
        if (!left.isPositive()) throw new GitlabReadException(true, "기한이 지났습니다.", null);
        Duration timeout = left.compareTo(requestTimeout) < 0 ? left : requestTimeout;
        var request = HttpRequest.newBuilder(URI.create(baseUrl + "/projects/" + encode(project.projectId()) + resource))
                .header("PRIVATE-TOKEN", access.token()).GET().build();
        // HttpRequest의 제한 시간은 본문 수신에 적용되지 않으므로 응답 전체를 기다리는 쪽에서 제한합니다.
        var response = http.sendAsync(request, info -> new LimitedBody(maxBytes));
        try {
            var received = response.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            if (received.statusCode() != 200) {
                throw new GitlabReadException(false, "응답 코드 " + received.statusCode(), null);
            }
            return received.body();
        } catch (TimeoutException late) {
            throw new GitlabReadException(!clock.instant().isBefore(access.deadline()), "응답 제한 시간 초과", late);
        } catch (ExecutionException failed) {
            for (Throwable cause = failed.getCause(); cause != null; cause = cause.getCause()) {
                if (cause instanceof GitlabReadException known) throw known;
            }
            throw new GitlabReadException(false, "연결 실패", failed.getCause());
        } finally {
            response.cancel(true);
        }
    }

    private static GitlabReadException malformed(final String message, final Throwable cause) {
        return new GitlabReadException(false, "응답 형식 오류: " + message, cause);
    }

    private static String encode(final String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    @Override
    public void close() {
        http.shutdownNow();
    }

    /** 상한을 넘으면 받기를 멈추고 실패로 끝냅니다. */
    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private final ByteArrayOutputStream received = new ByteArrayOutputStream();
        private final int maxBytes;
        private Flow.Subscription subscription;

        private LimitedBody(final int maxBytes) {
            this.maxBytes = maxBytes;
        }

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
                if (received.size() + buffer.remaining() > maxBytes) {
                    subscription.cancel();
                    body.completeExceptionally(new GitlabReadException(false, "응답 크기 상한 초과", null));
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
