package com.nori.tc.ui.adapters.gitlab;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import tools.jackson.databind.json.JsonMapper;

/** 브랜치와 압축본 API를 흉내 냅니다. 압축본은 운영처럼 저장소 전체를 폴더 하나에 담은 zip입니다. */
final class FakeGitlab implements AutoCloseable {
    static final String TOKEN = "fake-token-for-test";
    private static final Pattern RESOURCE = Pattern.compile("/api/v4/projects/([^/]+)/repository/(?:branches/([^/]+)|archive\\.zip)");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @FunctionalInterface
    interface Answer {
        void send(HttpExchange exchange) throws IOException, InterruptedException;
    }

    private record Fault(Predicate<String> when, Answer answer) {}

    /** 받은 요청의 경로와 질의이며 인코딩을 풀지 않은 그대로입니다. */
    final List<String> requests = new CopyOnWriteArrayList<>();
    final AtomicInteger mostAtOnce = new AtomicInteger();
    volatile String acceptedToken = TOKEN;
    private final AtomicInteger running = new AtomicInteger();
    private final Map<String, Map<String, String>> projects = new ConcurrentHashMap<>();
    private final Map<String, String> links = new ConcurrentHashMap<>();
    private final Map<String, byte[]> archives = new ConcurrentHashMap<>();
    private final Map<String, String> commits = new ConcurrentHashMap<>();
    private final Map<String, Long> delays = new ConcurrentHashMap<>();
    private final List<Fault> faults = new CopyOnWriteArrayList<>();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpServer server;

    FakeGitlab() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v4";
    }

    void add(String projectId, String path, String text) {
        projects.computeIfAbsent(projectId, id -> new TreeMap<>()).put(path, text);
    }

    /** 내용이 가리키는 경로 글자뿐인 심볼릭 링크입니다. */
    void link(String projectId, String path, String target) {
        add(projectId, path, target);
        links.put(path, target);
    }

    /** 만들어 둔 압축본을 그대로 돌려줍니다. */
    void archive(String projectId, byte[] zip) {
        projects.computeIfAbsent(projectId, id -> new TreeMap<>());
        archives.put(projectId, zip);
    }

    /** 브랜치가 새 커밋을 가리키게 합니다. */
    void push(String projectId, String commit) {
        commits.put(projectId, commit);
    }

    /** 처음에 가리키는, 프로젝트마다 다른 가짜 커밋입니다. */
    static String commit(String projectId) {
        return (projectId + "abcdef0123456789abcdef0123456789abcdef0123").substring(0, 40);
    }

    long count(String part) {
        return requests.stream().filter(request -> request.contains(part)).count();
    }

    /** 그 요청에 늦게 답합니다. */
    void delay(String part, long millis) {
        delays.put(part, millis);
    }

    void recover() {
        faults.clear();
        delays.clear();
    }

    void fail(String part, Answer answer) {
        faults.add(new Fault(request -> request.contains(part), answer));
    }

    static Answer body(int status, String body) {
        return exchange -> send(exchange, status, body);
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        send(exchange, status, body.getBytes(StandardCharsets.UTF_8));
    }

    static void send(HttpExchange exchange, int status, byte[] bytes) throws IOException {
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private void handle(HttpExchange exchange) throws IOException {
        mostAtOnce.accumulateAndGet(running.incrementAndGet(), Math::max);
        try (exchange) {
            String request = exchange.getRequestURI().toString();
            requests.add(request);
            if (!acceptedToken.equals(exchange.getRequestHeaders().getFirst("PRIVATE-TOKEN"))) {
                send(exchange, 401, "{\"message\":\"401 Unauthorized\"}");
                return;
            }
            for (var delay : delays.entrySet()) {
                if (request.contains(delay.getKey())) Thread.sleep(delay.getValue());
            }
            for (var fault : faults) {
                if (fault.when().test(request)) {
                    fault.answer().send(exchange);
                    return;
                }
            }
            var resource = RESOURCE.matcher(exchange.getRequestURI().getRawPath());
            if (!resource.matches() || !projects.containsKey(resource.group(1))) {
                send(exchange, 404, "{}");
                return;
            }
            String project = resource.group(1);
            String commit = commits.getOrDefault(project, commit(project));
            if (resource.group(2) != null) {
                send(exchange, resource.group(2).equals("main") ? 200 : 404,
                        JSON.writeValueAsString(Map.of("name", "main", "commit", Map.of("id", commit))));
                return;
            }
            boolean known = ("sha=" + commit).equals(exchange.getRequestURI().getRawQuery());
            send(exchange, known ? 200 : 404, known ? zip(project, commit) : new byte[0]);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } finally {
            running.decrementAndGet();
        }
    }

    private byte[] zip(String project, String commit) throws IOException {
        byte[] ready = archives.get(project);
        if (ready != null) return ready;
        var bytes = new ByteArrayOutputStream();
        String folder = "repo-" + commit + "-" + commit + "/";
        try (var zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry(folder));
            for (var file : projects.get(project).entrySet()) {
                zip.putNextEntry(new ZipEntry(folder + file.getKey()));
                zip.write(file.getValue().getBytes(StandardCharsets.UTF_8));
            }
        }
        byte[] zip = bytes.toByteArray();
        for (String link : links.keySet()) markLink(zip, folder + link);
        return zip;
    }

    /** 항목의 종류는 zip 끝의 목차에만 있으므로 그 자리를 심볼릭 링크로 바꿉니다. */
    private static void markLink(byte[] zip, String name) {
        // 이름이 마지막으로 나오는 곳이 목차입니다.
        int at = new String(zip, StandardCharsets.ISO_8859_1).lastIndexOf(name) - 46;
        if (at < 0) return;
        zip[at + 5] = 3;
        zip[at + 40] = (byte) 0xFF;
        zip[at + 41] = (byte) 0xA1;
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
