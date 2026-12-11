package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiToolItem;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 키 순서를 복원한 Gateway 녹화(questions.jsonl)에서 현재 TC 도구 본문과 결과 상태를 다시 계산해 후보 녹화를 씁니다.
 *
 * <p>{@link #renderCandidate()}는 비교 건수를 출력하며, 문항 id는 TC_AI_RECORDING_PRINT_IDS=true일 때만 출력합니다.
 */
class TcAiRecordingRenderTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** TcAiToolValues.item·timedItem·detail로 글을 만드는 도구입니다(TcAiToolConfiguration). */
    private static final Set<String> TOOL_VALUES = Set.of("tc.eqp.getOperationalSnapshot", "tc.eqp.getConnectionState",
            "tc.model.read", "tc.dlq.list", "tc.commLogs.search");
    /** TcAiToolValues.registration으로 4000자 쪽 단위 항목을 만드는 도구입니다. */
    private static final String REGISTRATION = "tc.eqp.readRegistration";
    /** TcAiContextTools.item으로 글을 만들고 4000자를 넘으면 자르는 도구입니다. */
    private static final Set<String> CONTEXT = Set.of("tc.auth.myPermissions", "tc.model.flows", "tc.demo.scenarios");
    private static final String TRUNCATED = "textTruncated";

    @Test
    @EnabledIfEnvironmentVariable(named = "TC_AI_RECORDING_CANDIDATE_IN", matches = ".+")
    void renderCandidate() throws IOException {
        Path in = Path.of(environment("TC_AI_RECORDING_CANDIDATE_IN"));
        Path out = Path.of(environment("TC_AI_RECORDING_CANDIDATE_OUT"));
        var counts = new Counts();
        var lines = new ArrayList<String>();
        for (String line : Files.readAllLines(in.resolve("questions.jsonl"), StandardCharsets.UTF_8)) {
            if (line.isBlank()) continue;
            var question = (ObjectNode) JSON.readTree(line);
            String id = question.path("id").asString();
            for (JsonNode turn : question.path("turns")) for (JsonNode call : turn.path("calls")) {
                String capability = call.path("capabilityId").asString();
                ArrayNode items = tcItems(capability, call);
                if (items == null) continue;
                var rendered = render(capability, conditions(capability, call.path("arguments")), items);
                compare(id, capability, items, rendered, counts);
                if (CONTEXT.contains(capability) && !items.isEmpty()) {
                    var status = status(call, rendered);
                    if (!status.equals(recordedStatus(call))) {
                        counts.add(capability, "status", "different");
                        counts.differentQuestions.add(id);
                        var payload = (ObjectNode) call.path("payload");
                        payload.put("status", status.status());
                        ((ObjectNode) payload.path("result")).put("status", status.status());
                        var missing = ((ObjectNode) payload.path("result")).putArray("missingFields");
                        status.missing().forEach(missing::add);
                    } else counts.add(capability, "status", "same");
                }
                replaceItems(items, rendered);
            }
            lines.add(JSON.writeValueAsString(question));
        }
        write(in, out, lines);
        counts.print("CANDIDATE", ids());
    }

    /** 다시 만든 항목 하나와 녹화 항목의 짝입니다. source는 그 항목을 만든 녹화 항목(등록 정보 쪽이 늘거나 줄면 null)입니다. */
    private record Rendered(AiToolItem item, JsonNode source) {}

    /** TcAiContextTools.result의 상태 규칙(본문 잘림이 있으면 PARTIAL·textTruncated 추가)으로 정한 상태와 누락 필드입니다. */
    private record Status(String status, List<String> missing) {}

    private static String environment(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException("환경 변수가 없습니다: " + name);
        return value;
    }

    private static boolean ids() {
        return "true".equals(System.getenv("TC_AI_RECORDING_PRINT_IDS"));
    }

    /** TC 도구 실행이면 녹화 항목 배열을, 아니면 null을 돌려준다. 알 수 없는 TC 도구는 조용히 건너뛰지 않는다. */
    private static ArrayNode tcItems(String capability, JsonNode call) {
        if (!capability.startsWith("tc.")) return null;
        if (!TOOL_VALUES.contains(capability) && !REGISTRATION.equals(capability) && !CONTEXT.contains(capability)) {
            throw new IllegalStateException("글 생성 경로를 모르는 TC 도구입니다: " + capability);
        }
        var blocks = call.path("payload").path("result").path("blocks");
        if (!blocks.isArray() || blocks.isEmpty()) return null;
        if (blocks.size() != 1) throw new IllegalStateException("TC 도구 결과 블록이 하나가 아닙니다: " + capability);
        var items = blocks.get(0).path("content").path("items");
        if (!items.isArray()) throw new IllegalStateException("TC 도구 결과에 items 배열이 없습니다: " + capability);
        return (ArrayNode) items;
    }

    /** TcAiToolValues 경로는 호출 인자에서 조회 조건을 만들고, TcAiContextTools 경로는 조회 조건 줄을 쓰지 않는다. */
    private static Map<String, Object> conditions(String capability, JsonNode arguments) {
        if (CONTEXT.contains(capability)) return Map.of();
        return TcAiToolValues.conditions(map(arguments));
    }

    private static boolean part(JsonNode item) {
        return item.path("ref").asString().matches(".*:part:[0-9]+");
    }

    private static String title(JsonNode item) {
        String first = item.path("text").asString().split("\n", -1)[0];
        if (!first.startsWith("[") || !first.endsWith("]")) throw new IllegalStateException("녹화 항목 첫 줄이 [제목] 형식이 아닙니다");
        return first.substring(1, first.length() - 1);
    }

    private static String registrationAppliedVersion(ArrayNode items) {
        JsonNode version = null;
        for (JsonNode item : items) {
            if (part(item)) continue;
            JsonNode candidate = item.path("values").get("appliedParamVersion");
            if (candidate == null) continue;
            if (version != null) throw new IllegalStateException("녹화 설비 등록 정보에 appliedParamVersion 항목이 여러 개입니다.");
            version = candidate;
        }
        if (version == null) throw new IllegalStateException("녹화 설비 등록 정보에 appliedParamVersion 항목이 없습니다.");
        if (version.isNull()) return null;
        if (!version.isString()) throw new IllegalStateException("녹화 설비 등록 정보의 appliedParamVersion이 문자열 또는 null이 아닙니다.");
        return version.asString();
    }

    /** 도구별 글 생성 경로로 녹화 항목을 다시 만든다. 등록 정보는 구획마다 쪽을 다시 나누므로 항목 수가 녹화와 다를 수 있다. */
    private static List<Rendered> render(String capability, Map<String, Object> conditions, ArrayNode items) {
        var result = new ArrayList<Rendered>();
        String appliedVersion = REGISTRATION.equals(capability) ? registrationAppliedVersion(items) : null;
        for (JsonNode item : items) {
            String ref = item.path("ref").asString();
            if (TOOL_VALUES.contains(capability)) {
                result.add(new Rendered(TcAiToolValues.item(ref, title(item), conditions, map(item.path("values"))), item));
            } else if (CONTEXT.contains(capability)) {
                var values = map(item.path("values"));
                values.remove(TRUNCATED);
                result.add(new Rendered(TcAiContextTools.item(ref, title(item), values), item));
            } else if (!part(item)) {
                var pages = new ArrayList<AiToolItem>();
                String title = title(item);
                var values = map(item.path("values"));
                if (TcAiToolValues.PARAMETER_TITLE.equals(title) || TcAiToolValues.PARAMETER_VERSION_TITLE.equals(title)) {
                    values = TcAiToolValues.withAppliedState(values, appliedVersion);
                }
                TcAiToolValues.registrationSection(pages, ref, title, conditions, values);
                for (int i = 0; i < pages.size(); i++) result.add(new Rendered(pages.get(i), i == 0 ? item : null));
            }
        }
        return result;
    }

    /** 다시 만든 항목을 녹화 항목과 ref·글·values로 맞춰 본다. 등록 정보 쪽 수가 달라지면 그 구획의 늘거나 준 쪽을 다름으로 센다. */
    private static void compare(String id, String capability, ArrayNode items, List<Rendered> rendered, Counts counts) {
        var recorded = new LinkedHashMap<String, JsonNode>();
        items.forEach(item -> recorded.put(item.path("ref").asString(), item));
        var seen = new java.util.HashSet<String>();
        for (Rendered value : rendered) {
            JsonNode original = recorded.get(value.item().ref());
            seen.add(value.item().ref());
            boolean same = original != null
                    && original.path("text").asString().equals(value.item().text())
                    && map(original.path("values")).equals(value.item().values());
            counts.add(capability, "items", same ? "same" : "different");
            if (!same) counts.differentQuestions.add(id);
        }
        for (String ref : recorded.keySet()) {
            if (!seen.contains(ref)) {
                counts.add(capability, "items", "different");
                counts.differentQuestions.add(id);
            }
        }
    }

    private static Status status(JsonNode call, List<Rendered> rendered) {
        var missing = new ArrayList<String>();
        call.path("payload").path("result").path("missingFields").forEach(field -> {
            if (!field.asString().equals(TRUNCATED)) missing.add(field.asString());
        });
        boolean truncated = rendered.stream().anyMatch(value -> Boolean.TRUE.equals(value.item().values().get(TRUNCATED)));
        if (truncated) {
            missing.add(TRUNCATED);
            return new Status("PARTIAL", List.copyOf(missing));
        }
        // permissions·flows·demo는 항목이 있으면 누락 필드가 없을 때만 SUCCESS이다(TcAiContextTools).
        return new Status(missing.isEmpty() ? "SUCCESS" : "PARTIAL", List.copyOf(missing));
    }

    private static Status recordedStatus(JsonNode call) {
        var payload = call.path("payload");
        if (!payload.path("status").asString().equals(payload.path("result").path("status").asString())) {
            throw new IllegalStateException("녹화 payload 상태와 결과 상태가 다릅니다");
        }
        var missing = new ArrayList<String>();
        payload.path("result").path("missingFields").forEach(field -> missing.add(field.asString()));
        return new Status(payload.path("status").asString(), List.copyOf(missing));
    }

    /** 후보 녹화의 항목 배열을 다시 만든 항목으로 바꾼다. values가 녹화와 같으면 녹화 노드를 그대로 두어 숫자 표기를 보존한다. */
    private static void replaceItems(ArrayNode items, List<Rendered> rendered) {
        var replacement = JSON.createArrayNode();
        for (Rendered value : rendered) {
            var item = replacement.addObject();
            item.put("ref", value.item().ref());
            item.put("text", value.item().text());
            JsonNode source = value.source() == null ? null : value.source().path("values");
            if (source != null && map(source).equals(value.item().values())) item.set("values", source);
            else item.set("values", JSON.valueToTree(value.item().values()));
            if (value.item().time() != null) item.put("time", value.item().time().toString());
        }
        items.removeAll();
        items.addAll(replacement);
    }

    private static Map<String, Object> map(JsonNode node) {
        if (!node.isObject()) throw new IllegalStateException("JSON 객체가 아닙니다");
        @SuppressWarnings("unchecked")
        Map<String, Object> value = JSON.convertValue(node, LinkedHashMap.class);
        return value;
    }

    private static void write(Path in, Path out, List<String> lines) throws IOException {
        Files.createDirectories(out);
        Files.writeString(out.resolve("questions.jsonl"), String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
        if (Files.exists(in.resolve("corpus.json"))) {
            Files.copy(in.resolve("corpus.json"), out.resolve("corpus.json"), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** 도구별 같음·다름 건수입니다. */
    private static final class Counts {
        private final Map<String, Map<String, Integer>> byCapability = new TreeMap<>();
        private final Set<String> differentQuestions = new TreeSet<>();

        void add(String capability, String kind, String outcome) {
            byCapability.computeIfAbsent(capability, key -> new TreeMap<>()).merge(kind + "." + outcome, 1, Integer::sum);
        }

        int different() {
            return byCapability.values().stream().flatMap(value -> value.entrySet().stream())
                    .filter(entry -> entry.getKey().endsWith(".different")).mapToInt(Map.Entry::getValue).sum();
        }

        void print(String mode, boolean ids) {
            byCapability.entrySet().stream().sorted(Map.Entry.comparingByKey(Comparator.naturalOrder()))
                    .forEach(entry -> System.out.println("TC_AI_RECORDING " + mode + " " + entry.getKey() + " " + entry.getValue()));
            System.out.println("TC_AI_RECORDING " + mode + " different=" + different() + " differentQuestions=" + differentQuestions.size());
            if (ids) System.out.println("TC_AI_RECORDING " + mode + " differentIds=" + String.join(",", differentQuestions));
        }
    }
}
