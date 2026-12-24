package com.nori.tc.ui.adapters.loki;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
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

/** 구간 조회 API를 흉내 냅니다. 보낸 LogQL을 실제로 풀어 저장한 줄에 적용합니다. */
final class FakeLoki implements AutoCloseable {
    /** 저장소의 조회 한 번 상한 기본값입니다. */
    private static final int MAX_LIMIT = 5_000;
    private static final Pattern QUERY = Pattern.compile("\\{namespace=\"([^\"]*)\", app=\"([^\"]*)\"} ?(.*)");
    private static final Pattern FILTER = Pattern.compile("(\\|=|\\|~|!=) (\"(?:\\\\.|[^\"\\\\])*\") ?");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    record Query(String service, long from, long to, String filter) {}

    @FunctionalInterface
    interface Answer {
        void send(HttpExchange exchange) throws IOException, InterruptedException;
    }

    private record Stored(String service, String pod, long nanos, String text) {}

    private record Fault(Predicate<Query> when, Answer answer) {}

    final List<Query> queries = new CopyOnWriteArrayList<>();
    private final List<Stored> lines = new ArrayList<>();
    private final List<Fault> faults = new CopyOnWriteArrayList<>();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpServer server;

    FakeLoki() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(executor);
        server.createContext("/loki/api/v1/query_range", this::handle);
        server.start();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** 운영처럼 줄 끝에 개행이 붙은 채로 저장합니다. */
    void add(String service, String pod, long nanos, String text) {
        lines.add(new Stored(service, pod, nanos, text + "\n"));
    }

    void fail(Predicate<Query> when, Answer answer) {
        faults.add(new Fault(when, answer));
    }

    static Answer body(int status, String body) {
        return exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        };
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            Map<String, String> input = Arrays.stream(exchange.getRequestURI().getRawQuery().split("&")).map(part -> part.split("=", 2))
                    .collect(Collectors.toMap(part -> part[0], part -> URLDecoder.decode(part[1], StandardCharsets.UTF_8)));
            var parsed = QUERY.matcher(input.get("query"));
            int limit = Integer.parseInt(input.get("limit"));
            if (!parsed.matches() || !"tc".equals(parsed.group(1)) || !"backward".equals(input.get("direction")) || limit > MAX_LIMIT) {
                body(400, "잘못된 질의").send(exchange);
                return;
            }
            var query = new Query(parsed.group(2), Long.parseLong(input.get("start")), Long.parseLong(input.get("end")), parsed.group(3));
            queries.add(query);
            for (var fault : faults) {
                if (fault.when().test(query)) {
                    fault.answer().send(exchange);
                    return;
                }
            }
            body(200, result(query, limit)).send(exchange);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    private String result(Query query, int limit) {
        Predicate<String> filter = filter(query.filter());
        var found = new ArrayList<>(lines.stream().filter(line -> line.service().equals(query.service())
                && line.nanos() >= query.from() && line.nanos() < query.to() && filter.test(line.text())).toList().reversed());
        found.sort((left, right) -> Long.compare(right.nanos(), left.nanos()));
        // 레벨 라벨이 다르면 같은 pod의 줄도 다른 묶음으로 나옵니다.
        var streams = new LinkedHashMap<Map<String, String>, List<List<String>>>();
        for (var line : found.subList(0, Math.min(limit, found.size()))) {
            String level = line.text().contains("[ERROR]") ? "error" : line.text().contains("[WARN ]") ? "warn" : "unknown";
            streams.computeIfAbsent(Map.of("namespace", "tc", "app", line.service(), "pod", line.pod(), "detected_level", level),
                    labels -> new ArrayList<>()).add(List.of(Long.toString(line.nanos()), line.text()));
        }
        var result = streams.entrySet().stream().map(stream -> Map.of("stream", stream.getKey(), "values", stream.getValue())).toList();
        return JSON.writeValueAsString(Map.of("status", "success", "data", Map.of("resultType", "streams", "result", result)));
    }

    private static Predicate<String> filter(String expression) {
        Predicate<String> all = text -> true;
        var parts = FILTER.matcher(expression);
        int end = 0;
        while (parts.find() && parts.start() == end) {
            end = parts.end();
            // LogQL 문자열의 이스케이프는 JSON 문자열과 같습니다.
            String operand = JSON.readValue(parts.group(2), String.class);
            all = all.and(switch (parts.group(1)) {
                case "|=" -> text -> text.contains(operand);
                case "|~" -> Pattern.compile(operand).asPredicate();
                default -> text -> !text.contains(operand);
            });
        }
        if (end != expression.length()) throw new IllegalArgumentException("풀 수 없는 조건: " + expression);
        return all;
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
