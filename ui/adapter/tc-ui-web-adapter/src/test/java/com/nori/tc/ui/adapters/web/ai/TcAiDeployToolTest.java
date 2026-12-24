package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiToolCall;
import com.nori.ai.integration.api.AiToolItem;
import com.nori.ai.integration.api.AiToolResult;
import com.nori.ai.integration.tool.AiToolEnvelopeAssembler;
import com.nori.tc.ui.core.ai.source.TcAiDeployPort;
import com.nori.tc.ui.core.ai.source.TcAiDeployPort.Deploy;
import com.nori.tc.ui.core.ai.source.TcAiDeployPort.Entry;
import com.nori.tc.ui.core.ai.source.TcAiDeployPort.Target;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Status;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

/** 배포 이력 원천의 결과가 계약 필드·상태·순서로 나가는지 확인합니다. */
class TcAiDeployToolTest {
    private static final Instant FROM = Instant.parse("2026-12-01T00:00:00Z");
    private static final Instant TO = Instant.parse("2026-12-24T00:00:00Z");
    private static final Instant CREATED = Instant.parse("2026-12-20T01:00:00.123Z");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final TcAiDeployPort deploys = mock(TcAiDeployPort.class);

    @Test
    void deployAndTargetMoveEveryContractFieldAndMaskTheError() {
        answer(new Deploy(7, "12월 배포", "PARTIAL_FAILED", CREATED, CREATED.plusSeconds(5), CREATED.plusSeconds(60), "ETCHER", "1.2.0",
                        "business-etcher.jar", 30, 28, 2),
                new Target(7, 70, "12월 배포", CREATED, "ETC_001", "FAILED", "DEPLOY_TIMEOUT", "password=fake 응답이 없습니다."));
        var result = call("ALL", Set.of());
        assertEquals(AiToolResult.Status.SUCCESS, result.status());
        assertEquals(List.of(), result.missingFields());
        var deploy = result.items().getFirst();
        assertEquals("deploy:7", deploy.ref());
        assertEquals(CREATED, deploy.time());
        assertEquals(Map.of("deployKey", 7L, "deployName", "12월 배포", "deployStatus", "PARTIAL_FAILED", "createdAt", CREATED.toString(),
                "startedAt", CREATED.plusSeconds(5).toString(), "finishedAt", CREATED.plusSeconds(60).toString(), "modelName", "ETCHER",
                "modelVersion", "1.2.0", "businessJarName", "business-etcher.jar", "targets", Map.of("total", 30L, "completed", 28L, "failed", 2L)),
                deploy.values());
        var target = result.items().getLast();
        assertEquals("deploy:7:70", target.ref());
        assertEquals(Map.of("deployKey", 7L, "deployName", "12월 배포", "createdAt", CREATED.toString(), "target", Map.of("eqpId", "ETC_001",
                "status", "FAILED", "errorCode", "DEPLOY_TIMEOUT", "errorMessage", "[마스킹] 응답이 없습니다.")), target.values());
        assertEquals(TcAiPublicTool.DEPLOYS.fields(), fields(result));
    }

    @Test
    void valuesTheSourceDoesNotHaveAreLeftOut() {
        answer(new Deploy(7, "배포", "READY", CREATED, null, null, null, null, null, 1, 0, 0),
                new Target(7, 70, "배포", CREATED, "ETC_001", "PENDING", null, null));
        var result = call("ALL", Set.of());
        assertEquals(AiToolResult.Status.SUCCESS, result.status());
        assertEquals(Set.of("deployKey", "deployName", "deployStatus", "createdAt", "targets"), result.items().getFirst().values().keySet());
        assertEquals(Map.of("eqpId", "ETC_001", "status", "PENDING"), result.items().getLast().values().get("target"));
    }

    @Test
    void scopeAndPeriodReachTheSource() {
        when(deploys.history(any(), any(), any(), any())).thenReturn(new TcAiSourceResult<>(Status.EMPTY, List.of(), List.of(), List.of()));
        assertEquals(AiToolResult.Status.EMPTY, call("ALL", Set.of()).status());
        verify(deploys).history(isNull(), eq(FROM), eq(TO), any());
        assertEquals(AiToolResult.Status.EMPTY, call("ETC_001", Set.of()).status());
        verify(deploys).history(eq("ETC_001"), eq(FROM), eq(TO), any());
    }

    @Test
    void failuresStayDistinctAndBadInputOrMissingPermissionReadsNothing() {
        when(deploys.history(any(), any(), any(), any())).thenReturn(
                new TcAiSourceResult<>(Status.SOURCE_UNAVAILABLE, List.of(), List.of(), List.of()),
                new TcAiSourceResult<>(Status.TIMEOUT, List.of(), List.of(), List.of()));
        assertEquals(503, envelope(call("ALL", Set.of())).http());
        assertEquals(504, envelope(call("ALL", Set.of())).http());
        clearInvocations(deploys);
        assertEquals(AiToolResult.Status.FAILED, call(Map.of("scope", "ALL", "from", TO.toString(), "to", FROM.toString()),
                Set.of("DEPLOY_READ"), Set.of()).status());
        assertEquals(AiToolResult.Status.FAILED, call(Map.of("scope", "ALL"), Set.of("DEPLOY_READ"), Set.of()).status());
        assertEquals(AiToolResult.Status.DENIED, call(arguments("ALL"), Set.of("EQP_READ"), Set.of()).status());
        verifyNoInteractions(deploys);
    }

    @Test
    void overAHundredItemsKeepTheNewestDeploysAndTellTheOlderRange() {
        answer(IntStream.range(0, 120).mapToObj(i -> (Entry) new Deploy(200 - i, "배포", "COMPLETED", TO.minusSeconds(3600L * (i + 1)),
                null, null, null, null, null, 0, 0, 0)).toArray(Entry[]::new));
        var root = JSON.readTree(envelope(call("ALL", Set.of())).body());
        assertEquals("PARTIAL", root.get("status").asString());
        assertEquals(List.of("truncatedItems"), JSON.convertValue(root.get("missingFields"), List.class));
        assertEquals(100, root.at("/data/items").size());
        assertEquals("deploy:200", root.at("/data/items/0/ref").asString());
        assertEquals("deploy:101", root.at("/data/items/99/ref").asString());
        assertEquals(TO.minusSeconds(3600L * 120).toString(), root.at("/retentionMeta/missingRanges/0/from").asString());
    }

    @Test
    void blockedErrorMessageIsReportedAsWithheld() {
        answer(new Deploy(7, "배포", "FAILED", CREATED, null, null, null, null, null, 1, 0, 1),
                new Target(7, 70, "배포", CREATED, "ETC_001", "FAILED", "E", "사유"));
        var result = call("ALL", Set.of("target.errorMessage"));
        assertEquals(AiToolResult.Status.PARTIAL, result.status());
        assertEquals(List.of("publicProjection"), result.missingFields());
        assertEquals(Map.of("eqpId", "ETC_001", "status", "FAILED", "errorCode", "E"), result.items().getLast().values().get("target"));
    }

    private void answer(Entry... entries) {
        when(deploys.history(any(), any(), any(), any())).thenReturn(new TcAiSourceResult<>(Status.SUCCESS, List.of(entries), List.of(), List.of()));
    }

    private static Set<String> fields(AiToolResult result) {
        var fields = new HashSet<String>();
        for (AiToolItem item : result.items()) {
            item.values().forEach((name, value) -> {
                if (value instanceof Map<?, ?> nested) nested.keySet().forEach(child -> fields.add(name + "." + child));
                else fields.add(name);
            });
        }
        return fields;
    }

    private static Map<String, Object> arguments(String scope) {
        return Map.of("scope", scope, "from", FROM.toString(), "to", TO.toString());
    }

    private AiToolResult call(String scope, Set<String> blocked) {
        return call(arguments(scope), Set.of("DEPLOY_READ"), blocked);
    }

    private AiToolResult call(Map<String, Object> arguments, Set<String> permissions, Set<String> blocked) {
        var tool = new TcAiDeployToolConfiguration(new TcAiVisibleApprovals(blocked, null),
                new StaticListableBeanFactory(Map.of("port", deploys)).getBeanProvider(TcAiDeployPort.class)).tcAiDeployHistory();
        return tool.handler().handle(new AiToolCall("TC", "job", tool.toolId(), "7", permissions, arguments, List.of(),
                Instant.now().plusSeconds(30), FROM));
    }

    private static AiToolEnvelopeAssembler.Response envelope(AiToolResult result) {
        return new AiToolEnvelopeAssembler().assemble(new AiToolEnvelopeAssembler.Identity("1", "TC", "job", "tc.deploys.history"), FROM, result);
    }
}
