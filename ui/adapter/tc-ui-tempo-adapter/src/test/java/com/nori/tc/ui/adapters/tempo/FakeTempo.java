package com.nori.tc.ui.adapters.tempo;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import tools.jackson.databind.json.JsonMapper;

/** 검색과 단건 조회 API를 흉내 냅니다. 보낸 TraceQL을 실제로 풀어 저장한 추적에 적용합니다. */
final class FakeTempo implements AutoCloseable {
    private static final Pattern QUERY = Pattern.compile("\\{ rootServiceName =~ \"([^\"]*)\" && "
            + "(?:(status = error)|\\((kind = \\w+(?: \\|\\| kind = \\w+)*)\\) && rootName !~ \"([^\"]*)\") }( \\| select\\(status\\))?");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /**
     * @param kind server, client, consumer, producer, internal
     * @param status error, ok, unset
     */
    record StoredSpan(String kind, String status) {}

    record Stored(String id, String service, String name, long startNanos, long durationMs, List<StoredSpan> spans) {}

    @FunctionalInterface
    interface Answer {
        void send(HttpExchange exchange) throws IOException, InterruptedException;
    }

    private record Fault(Predicate<String> when, Answer answer) {}

    final List<Stored> traces = new ArrayList<>();
    /** 경로의 추적 ID별 단건 응답 본문입니다. */
    final Map<String, String> bodies = new HashMap<>();
    /** 경로와 풀어 쓴 질의입니다. */
    final List<String> requests = new CopyOnWriteArrayList<>();
    private final List<Fault> faults = new CopyOnWriteArrayList<>();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpServer server;

    FakeTempo() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    void fail(Predicate<String> when, Answer answer) {
        faults.add(new Fault(when, answer));
    }

    static Answer body(int status, String body) {
        return exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            exchange.getResponseBody().write(bytes);
        };
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            String query = exchange.getRequestURI().getRawQuery();
            Map<String, String> input = query == null ? Map.of() : Arrays.stream(query.split("&")).map(part -> part.split("=", 2))
                    .collect(Collectors.toMap(part -> part[0], part -> URLDecoder.decode(part[1], StandardCharsets.UTF_8)));
            String request = path + " " + input.getOrDefault("q", "");
            requests.add(request);
            for (var fault : faults) {
                if (fault.when().test(request)) {
                    fault.answer().send(exchange);
                    return;
                }
            }
            if (path.equals("/api/search")) {
                body(200, search(input)).send(exchange);
            } else {
                boolean json = "application/json".equals(exchange.getRequestHeaders().getFirst("Accept"));
                String found = bodies.get(path.replaceFirst("^/api/traces/", ""));
                body(!json ? 406 : found == null ? 404 : 200, found == null ? "" : found).send(exchange);
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    private String search(Map<String, String> input) {
        var parsed = QUERY.matcher(input.get("q"));
        if (!parsed.matches()) throw new IllegalArgumentException("풀 수 없는 질의: " + input.get("q"));
        long start = Long.parseLong(input.get("start")) * 1_000_000_000L;
        long end = Long.parseLong(input.get("end")) * 1_000_000_000L;
        var result = new ArrayList<Map<String, Object>>();
        for (var trace : traces) {
            // 기간에 걸치기만 해도 나옵니다.
            if (trace.startNanos() >= end || trace.startNanos() + trace.durationMs() * 1_000_000 < start) continue;
            if (!trace.service().matches(parsed.group(1))) continue;
            if (parsed.group(4) != null && trace.name().matches(parsed.group(4))) continue;
            var matched = trace.spans().stream().filter(span -> parsed.group(2) != null ? span.status().equals("error")
                    : List.of(parsed.group(3).split(" \\|\\| ")).contains("kind = " + span.kind())).toList();
            if (matched.isEmpty() || result.size() == Integer.parseInt(input.get("limit"))) continue;
            var found = new LinkedHashMap<String, Object>(Map.of("traceID", trace.id().replaceFirst("^0+", ""),
                    "rootServiceName", trace.service(), "rootTraceName", trace.name(), "startTimeUnixNano", Long.toString(trace.startNanos())));
            if (trace.durationMs() > 0) found.put("durationMs", trace.durationMs());
            var spans = matched.stream().limit(Integer.parseInt(input.get("spss"))).map(span -> Map.of("spanID", "00f067aa0ba902b7",
                    "attributes", parsed.group(5) == null ? List.of()
                            : List.of(Map.of("key", "status", "value", Map.of("stringValue", span.status()))))).toList();
            found.put("spanSet", Map.of("spans", spans, "matched", matched.size()));
            result.add(found);
        }
        return JSON.writeValueAsString(Map.of("traces", result, "metrics", Map.of("inspectedTraces", traces.size())));
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
