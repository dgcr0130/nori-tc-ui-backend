package com.nori.tc.ui.core.port.db;

import com.nori.tc.ui.core.port.db.TcAiPublicTool.FieldType;
import com.nori.tc.ui.core.port.db.TcAiPublicTool.FileTarget;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class TcAiPublicToolTest {
    private static final String PERIOD_FROM = "2026-12-24T00:00:00Z";
    private static final String PERIOD_TO = "2026-12-24T01:00:00Z";

    @ParameterizedTest
    @EnumSource(TcAiPublicTool.class)
    void contractIsSortedAndTextAndTimeFieldsBelongToIt(TcAiPublicTool tool) {
        var fields = List.copyOf(tool.fields());
        assertEquals(fields.stream().sorted().toList(), fields);
        assertEquals(tool.output(), String.join(",", fields.stream()
                .map(field -> field + ":" + tool.fieldType(field).name().toLowerCase(java.util.Locale.ROOT)).toList()));
        tool.textFields().forEach(field -> assertEquals(FieldType.STRING, tool.fieldType(field)));
        if (tool.timeField() != null) assertEquals(FieldType.INSTANT, tool.fieldType(tool.timeField()));
        assertSame(tool, TcAiPublicTool.find(tool.id()));
    }

    @Test
    void thereAreTwentyEightDistinctTools() {
        assertEquals(28, Arrays.stream(TcAiPublicTool.values()).map(TcAiPublicTool::id).distinct().count());
    }

    @Test
    void argumentNamesFollowTheContractInput() {
        assertEquals("actor:7", TcAiPublicTool.SELF.resource("7", Map.of()));
        assertNull(TcAiPublicTool.SELF.resource("7", Map.of("eqp", "ETC_001")));
        assertEquals("ETC_001", TcAiPublicTool.PORTS.resource("7", Map.of("eqp", "ETC_001")));
        assertNull(TcAiPublicTool.PORTS.resource("7", Map.of("scope", "ETC_001")));
        assertEquals("ALL", TcAiPublicTool.OVERVIEW.resource("7", Map.of("scope", "ALL")));
        assertEquals("ETC_001", TcAiPublicTool.DEPLOYS.resource("7", period("scope", "ETC_001")));
        assertNull(TcAiPublicTool.DEPLOYS.resource("7", Map.of("scope", "ETC_001")));
        assertNull(TcAiPublicTool.OVERVIEW.resource("7", period("scope", "ALL")));
        assertNull(TcAiPublicTool.PORTS.resource("7", Map.of("eqp", 1)));
        var missing = new HashMap<String, Object>();
        missing.put("eqp", null);
        assertNull(TcAiPublicTool.PORTS.resource("7", missing));
    }

    @ParameterizedTest
    @ValueSource(strings = {"tc-gateway", "tc-business", "tc-ui-backend", "tc-ui-front", "tc-simulator", "ALL"})
    void listedServicesAreAccepted(String service) {
        assertEquals(service, TcAiPublicTool.LOG_ERRORS.resource("7", period("service", service)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"mes-backend", "TC-GATEWAY", "all", "tc-gateway ", ""})
    void otherServicesAreRejected(String service) {
        assertNull(TcAiPublicTool.TRACE_SEARCH.resource("7", period("service", service)));
        assertThrows(IllegalArgumentException.class, () -> TcAiPublicTool.services(service));
    }

    @Test
    void allServicesExpandInAFixedOrder() {
        assertEquals(List.of("tc-gateway", "tc-business", "tc-ui-backend", "tc-ui-front", "tc-simulator"),
                List.copyOf(TcAiPublicTool.services("ALL")));
        assertEquals(List.of("tc-business"), List.copyOf(TcAiPublicTool.services("tc-business")));
    }

    @Test
    void traceAndSymbolFormatsAreChecked() {
        for (String trace : List.of("0123456789abcdef", "4bf92f3577b34da6a3ce929d0e0e4736")) {
            assertEquals(trace, TcAiPublicTool.TRACE_READ.resource("7", Map.of("trace", trace)));
        }
        for (String trace : List.of("0123456789abcde", "4BF92F3577B34DA6A3CE929D0E0E4736", "0123456789abcdefg", "0".repeat(33))) {
            assertNull(TcAiPublicTool.TRACE_READ.resource("7", Map.of("trace", trace)));
        }
        for (String symbol : List.of("GatewayRuntime.start", "GW_COORDINATION_FAILED", "Outer$Inner", "tc.comm-log.retention", "a".repeat(128))) {
            assertEquals(symbol, TcAiPublicTool.CODE_SEARCH.resource("7", Map.of("symbol", symbol)));
        }
        for (String symbol : List.of("ab", "1abc", "a b c", "a/b/c", "이름찾기", "abc\n", "a".repeat(129))) {
            assertNull(TcAiPublicTool.CODE_SEARCH.resource("7", Map.of("symbol", symbol)));
        }
    }

    @Test
    void fileFormatIsCheckedAndSplit() {
        assertEquals(new FileTarget(null, "GitlabCodeAdapter.java", null, null), TcAiPublicTool.file("GitlabCodeAdapter.java"));
        assertEquals(new FileTarget("nori-tc-gateway", "a/$B-c_d.java", 7, 7), TcAiPublicTool.file("nori-tc-gateway:a/$B-c_d.java#L7"));
        assertEquals(new FileTarget(null, "a/B.java", 100, 150), TcAiPublicTool.file("a/B.java#L100-L150"));
        assertEquals(new FileTarget(null, "B.java", 1, Integer.MAX_VALUE), TcAiPublicTool.file("B.java#L1-L99999999999999999999"));
        for (String file : List.of("a.java", "x:a.java#L1", "a".repeat(256))) {
            assertEquals(file, TcAiPublicTool.CODE_READ.resource("7", Map.of("file", file)));
        }
        for (String file : List.of("", "/a.java", "a//b.java", "a/", "../a.java", "a/../b.java", "a/..", "a b.java", "가.java", "a.java\n",
                "a.java#L0", "a.java#L01", "a.java#L", "a.java#5", "a.java#L5-", "a.java#L5-6", "a.java#L5-L4", "a.java#L99999999999-L88888888888",
                ":a.java", "a:b:c.java", "a/b:c.java", "a\\b.java", "a".repeat(257))) {
            assertNull(TcAiPublicTool.CODE_READ.resource("7", Map.of("file", file)), file);
            assertThrows(IllegalArgumentException.class, () -> TcAiPublicTool.file(file));
        }
    }

    @Test
    void modelNamesMayHoldAnyLetterUpToTwoHundredFiftySixCodePoints() {
        for (String model : List.of("DEMO_MAKER_MODEL_T02_admin", "한글 모델-1 (가)", "a/b#c", "😀".repeat(256))) {
            assertEquals(model, TcAiPublicTool.MODEL_CHANGE_CONTEXT.resource("7", Map.of("model", model, "focus", "")));
            assertEquals(model, TcAiPublicTool.MODEL_PROPOSE_CHANGE.resource("7", Map.of("model", model, "changes", "[]")));
            assertEquals(model, TcAiPublicTool.MODEL_PROPOSE_NEW.resource("7", Map.of("model", model, "spec", "{}")));
        }
        for (String model : List.of("", " ", " A", "A ", "A\nB", "😀".repeat(257))) {
            assertNull(TcAiPublicTool.MODEL_CHANGE_CONTEXT.resource("7", Map.of("model", model, "focus", "")), model);
            assertNull(TcAiPublicTool.MODEL_PROPOSE_NEW.resource("7", Map.of("model", model, "spec", "{}")), model);
        }
        assertNull(TcAiPublicTool.MODEL_CHANGE_CONTEXT.resource("7", Map.of("model", "A")));
    }

    @Test
    void searchToolsNeedTheText() {
        var input = new HashMap<>(period("service", "ALL"));
        assertNull(TcAiPublicTool.LOG_SEARCH_ERRORS.resource("7", input));
        input.put("text", "REDIS");
        assertEquals("ALL", TcAiPublicTool.LOG_SEARCH_ERRORS.resource("7", input));
        assertNull(TcAiPublicTool.LOG_ERRORS.resource("7", input));
    }

    @Test
    void namesAreLimitedBySixtyFourCodePoints() {
        assertNotNull(TcAiPublicTool.PORTS.resource("7", Map.of("eqp", "😀".repeat(64))));
        assertNull(TcAiPublicTool.PORTS.resource("7", Map.of("eqp", "😀".repeat(65))));
        assertNull(TcAiPublicTool.OVERVIEW.resource("7", Map.of("scope", " ")));
    }

    @Test
    void modelReadToolsAlsoTakeModelNames() {
        for (var tool : List.of(TcAiPublicTool.MODEL, TcAiPublicTool.FLOWS)) {
            for (String name : List.of("ETC_001", "한글 모델-1 (가)", "😀".repeat(256))) {
                assertEquals(name, tool.resource("7", Map.of("eqp", name)));
            }
            for (String name : List.of("", " ", "😀".repeat(257))) assertNull(tool.resource("7", Map.of("eqp", name)), name);
        }
    }

    private static Map<String, Object> period(String name, String value) {
        return Map.of(name, value, "from", PERIOD_FROM, "to", PERIOD_TO);
    }
}
