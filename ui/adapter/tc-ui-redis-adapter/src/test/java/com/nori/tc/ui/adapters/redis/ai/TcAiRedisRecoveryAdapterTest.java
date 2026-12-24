package com.nori.tc.ui.adapters.redis.ai;

import com.nori.tc.db.domain.redis.quarantine.RedisQuarantineEntry;
import com.nori.tc.ui.adapters.redis.config.UiRedisAdapterModuleConfiguration;
import com.nori.tc.ui.core.ai.source.TcAiRecoveryPort;
import com.nori.tc.ui.core.ai.source.TcAiRecoveryPort.Quarantine;
import com.nori.tc.ui.core.ai.source.TcAiRecoveryPort.RepairTask;
import com.nori.tc.ui.core.ai.source.TcAiSourceItem;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Status;
import com.nori.tc.ui.core.eqp.EqpRepairAction;
import com.nori.tc.ui.core.eqp.EqpRepairTask;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisHashCommands;
import org.springframework.data.redis.connection.RedisKeyCommands;
import org.springframework.data.redis.connection.RedisStringCommands;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.serializer.GenericJacksonJsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 저장하는 쪽과 같은 직렬화기의 바이트로 범위·순서·깨진 행·원천 장애·기한을 확인합니다. */
class TcAiRedisRecoveryAdapterTest {
    private static final Instant TIME = Instant.parse("2026-12-24T01:02:03.456789Z");
    private static final String QUARANTINE = "tc:gateway:quarantine:";
    private static final String TASKS = "tc:ui:backend:eqp-repair:tasks";
    private final ObjectMapper mapper = JsonMapper.builder().findAndAddModules().build();
    private final RedisSerializer<Object> typeless = new GenericJacksonJsonRedisSerializer(mapper);
    private final RedisSerializer<Object> typed = RedisSerializer.json();
    private final RedisConnectionFactory factory = mock(RedisConnectionFactory.class);
    private final RedisConnection connection = mock(RedisConnection.class);
    private final RedisKeyCommands keys = mock(RedisKeyCommands.class);
    private final RedisStringCommands strings = mock(RedisStringCommands.class);
    private final RedisHashCommands hashes = mock(RedisHashCommands.class);
    private TcAiRedisRecoveryAdapter adapter;

    @BeforeEach
    void setup() {
        when(factory.getConnection()).thenReturn(connection);
        when(connection.keyCommands()).thenReturn(keys);
        when(connection.stringCommands()).thenReturn(strings);
        when(connection.hashCommands()).thenReturn(hashes);
        adapter = new TcAiRedisRecoveryAdapter(template(typeless), template(typed), mapper);
    }

    @Test
    void oneEquipmentReadsOnlyItsOwnQuarantineKey() {
        store("CLN_003", TIME, "POLLING_TIMEOUT", "응답 없음");
        var result = adapter.quarantines("CLN_003", soon());
        assertEquals(Status.SUCCESS, result.status());
        assertEquals(List.of(new Quarantine("quarantine:CLN_003:" + TIME.toEpochMilli(), "CLN_003", "POLLING_TIMEOUT",
                "응답 없음", TIME)), result.items());
        assertEquals(Status.EMPTY, adapter.quarantines("CLN_004", soon()).status());
        verifyNoInteractions(keys);
        verify(connection, times(2)).close();
    }

    @Test
    void allQuarantinesAreNewestFirstWithoutRepeatedOrExpiredKeys() {
        store("ETC_001", TIME.minusSeconds(60), "R1", null);
        store("ETC_002", TIME, null, "본문");
        store("ETC_003", TIME.minusSeconds(60), "R3", null);
        var cursor = scan("ETC_003", "ETC_001", "GONE", "ETC_002", "ETC_001");
        var result = adapter.quarantines("ALL", soon());
        assertEquals(Status.SUCCESS, result.status());
        assertEquals(List.of("ETC_002", "ETC_001", "ETC_003"), result.items().stream().map(Quarantine::eqpId).toList());
        assertNull(result.items().getFirst().reasonCode());
        var options = ArgumentCaptor.forClass(ScanOptions.class);
        verify(keys).scan(options.capture());
        assertEquals("tc:gateway:quarantine:*", options.getValue().getPattern());
        verify(cursor).close();
        verify(connection).close();
    }

    @Test
    void nothingStoredIsEmptyOnlyAfterTheWholeScan() {
        scan();
        tasks(List.of());
        assertEmptyItems(Status.EMPTY, adapter.quarantines("ALL", soon()));
        assertEmptyItems(Status.EMPTY, adapter.repairTasks("ALL", soon()));
        assertEmptyItems(Status.EMPTY, adapter.repairTasks("CLN_003", soon()));
    }

    @Test
    void unreadableQuarantinesAreLeftOutAndReported() {
        store("ETC_001", TIME, "R1", null);
        raw("TEXT", typeless.serialize("글"));
        raw("BROKEN", "{".getBytes(StandardCharsets.UTF_8));
        raw("NO_TIME", typeless.serialize(Map.of("equipmentId", "NO_TIME", "reasonCode", "R")));
        raw("BAD_TIME", typeless.serialize(Map.of("equipmentId", "BAD_TIME", "quarantinedAt", "어제")));
        raw("OTHER", typeless.serialize(Map.of("equipmentId", "ETC_001", "quarantinedAt", TIME.toString())));
        for (String broken : List.of("TEXT", "BROKEN", "NO_TIME", "BAD_TIME", "OTHER")) {
            scan(broken, "ETC_001");
            var result = adapter.quarantines("ALL", soon());
            assertEquals(Status.PARTIAL, result.status(), broken);
            assertEquals(List.of("malformedRows"), result.missingReasons());
            assertEquals(List.of("ETC_001"), result.items().stream().map(Quarantine::eqpId).toList());
            var alone = adapter.quarantines(broken, soon());
            assertEquals(Status.PARTIAL, alone.status(), broken);
            assertEquals(List.of(), alone.items());
        }
    }

    @Test
    void failedCommandsAreNeverEmptyOrComplete() {
        store("ETC_001", TIME, "R1", null);
        var cursor = scan("ETC_001", "ETC_002");
        when(strings.get(bytes(QUARANTINE + "ETC_002"))).thenThrow(new RedisConnectionFailureException("시험 GET 실패"));
        assertEmptyItems(Status.SOURCE_UNAVAILABLE, adapter.quarantines("ALL", soon()));
        verify(cursor).close();
        assertEmptyItems(Status.SOURCE_UNAVAILABLE, adapter.quarantines("ETC_002", soon()));

        var broken = scan("ETC_001");
        when(broken.hasNext()).thenReturn(true).thenThrow(new RedisConnectionFailureException("시험 SCAN 실패"));
        assertEmptyItems(Status.SOURCE_UNAVAILABLE, adapter.quarantines("ALL", soon()));
        verify(broken).close();

        when(hashes.hScan(any(), any())).thenThrow(new RedisConnectionFailureException("시험 HSCAN 실패"));
        assertEmptyItems(Status.SOURCE_UNAVAILABLE, adapter.repairTasks("ALL", soon()));
        verify(connection, times(4)).close();

        when(factory.getConnection()).thenThrow(new RedisConnectionFailureException("시험 연결 실패"));
        assertEmptyItems(Status.SOURCE_UNAVAILABLE, adapter.quarantines("ETC_001", soon()));
        assertEmptyItems(Status.SOURCE_UNAVAILABLE, adapter.repairTasks("ETC_001", soon()));
    }

    @Test
    void deadlineIsATimeoutAndStopsReading() {
        assertEmptyItems(Status.TIMEOUT, adapter.quarantines("ALL", Instant.EPOCH));
        assertEmptyItems(Status.TIMEOUT, adapter.repairTasks("ALL", Instant.EPOCH));
        verify(factory, never()).getConnection();

        var cursor = scan("ETC_001", "ETC_002");
        var deadline = Instant.now().plusMillis(200);
        when(strings.get(bytes(QUARANTINE + "ETC_001"))).thenAnswer(invocation -> {
            while (Instant.now().isBefore(deadline)) Thread.onSpinWait();
            return null;
        });
        assertEmptyItems(Status.TIMEOUT, adapter.quarantines("ALL", deadline));
        verify(strings, never()).get(bytes(QUARANTINE + "ETC_002"));
        verify(cursor).close();
        verify(connection).close();
    }

    @Test
    void repairTasksKeepEveryStoredValueNewestFirst() {
        var old = task("CLN_003", EqpRepairAction.RUNTIME_DELETE, null, null, TIME.minusSeconds(5));
        var recent = task("ETC_001", EqpRepairAction.DB_RESTORE, "COMPENSATION_TIMEOUT", "응답 없음", TIME);
        var cursor = tasks(List.of(row(old), row(recent), row(old)));
        var result = adapter.repairTasks("ALL", soon());
        assertEquals(Status.SUCCESS, result.status());
        assertEquals(List.of(
                new RepairTask("repairTask:ETC_001:EQP_CREATE:DB_RESTORE:" + TIME.toEpochMilli(), "ETC_001:EQP_CREATE:DB_RESTORE",
                        "ETC_001", "EQP_CREATE", "DB_RESTORE", "COMPENSATION_TIMEOUT", "응답 없음", TIME),
                new RepairTask("repairTask:CLN_003:EQP_CREATE:RUNTIME_DELETE:" + TIME.minusSeconds(5).toEpochMilli(),
                        "CLN_003:EQP_CREATE:RUNTIME_DELETE", "CLN_003", "EQP_CREATE", "RUNTIME_DELETE", null, null, TIME.minusSeconds(5))),
                result.items());
        assertEquals("*", pattern());
        verify(cursor).close();
        verify(connection).close();
    }

    @Test
    void oneEquipmentsTasksExcludeOthersThatShareTheFieldPrefix() {
        var mine = task("A B", EqpRepairAction.JAR_RELOAD, null, null, TIME);
        var underscore = task("A_B", EqpRepairAction.DB_DELETE, null, null, TIME);
        var colon = task("A_B:C", EqpRepairAction.DB_DELETE, null, null, TIME);
        tasks(List.of(row(mine), row(underscore), row(colon)));
        var result = adapter.repairTasks("A B", soon());
        assertEquals(Status.SUCCESS, result.status());
        assertEquals(List.of("A_B:EQP_CREATE:JAR_RELOAD"), result.items().stream().map(RepairTask::taskId).toList());
        assertEquals("A_B:*", pattern());
        tasks(List.of(row(underscore)));
        assertEmptyItems(Status.EMPTY, adapter.repairTasks("A B", soon()));
    }

    @Test
    void patternCharactersInTheEquipmentIdAreLiteral() {
        tasks(List.of());
        adapter.repairTasks("A*[1]?\\", soon());
        assertEquals("A\\*\\[1\\]\\?\\\\:*", pattern());
    }

    @Test
    void unreadableRepairTasksAreLeftOutAndReported() {
        var good = task("CLN_003", EqpRepairAction.RUNTIME_UPDATE, null, null, TIME);
        String json = new String(typed.serialize(good), StandardCharsets.UTF_8);
        for (String broken : List.of("{", "\"글\"", json.replace("RUNTIME_UPDATE\"", "REMOVED_ACTION\""),
                json.replace("CLN_003:EQP_CREATE", "CLN_004:EQP_CREATE"))) {
            assertNotEquals(json, broken);
            tasks(List.of(row(good), Map.entry(bytes("CLN_003:X:Y"), bytes(broken))));
            var result = adapter.repairTasks("CLN_003", soon());
            assertEquals(Status.PARTIAL, result.status(), broken);
            assertEquals(List.of("malformedRows"), result.missingReasons());
            assertEquals(List.of(good.taskId()), result.items().stream().map(RepairTask::taskId).toList());
        }
    }

    @Test
    void theModuleRegistersThePortOnlyWithTheAiIntegration() {
        assertThat(UiRedisAdapterModuleConfiguration.class.getAnnotation(Import.class).value()).contains(TcAiRedisRecoveryAdapter.class);
        var runner = new ApplicationContextRunner().withUserConfiguration(TcAiRedisRecoveryAdapter.class).withInitializer(context -> {
            context.getBeanFactory().registerSingleton("dlqRedisTemplate", template(typeless));
            context.getBeanFactory().registerSingleton("businessRedisTemplate", template(typed));
            context.getBeanFactory().registerSingleton("uiRedisObjectMapper", mapper);
        });
        runner.run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(TcAiRecoveryPort.class));
        runner.withPropertyValues("nori.ai.integration.enabled=true")
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(TcAiRecoveryPort.class));
    }

    private static <T extends TcAiSourceItem> void assertEmptyItems(Status status, TcAiSourceResult<T> result) {
        assertEquals(new TcAiSourceResult<T>(status, List.of(), List.of(), List.of()), result);
    }

    private void store(String eqpId, Instant at, String code, String message) {
        raw(eqpId, typeless.serialize(new RedisQuarantineEntry(eqpId, code, message, at, 1_209_600L)));
    }

    private void raw(String eqpId, byte[] value) { when(strings.get(bytes(QUARANTINE + eqpId))).thenReturn(value); }

    private Cursor<byte[]> scan(String... eqpIds) {
        var cursor = cursor(Arrays.stream(eqpIds).map(eqpId -> bytes(QUARANTINE + eqpId)).toList());
        doReturn(cursor).when(keys).scan(any(ScanOptions.class));
        return cursor;
    }

    private Cursor<Map.Entry<byte[], byte[]>> tasks(List<Map.Entry<byte[], byte[]>> rows) {
        var cursor = cursor(new ArrayList<>(rows));
        doReturn(cursor).when(hashes).hScan(any(), any());
        return cursor;
    }

    private String pattern() {
        var key = ArgumentCaptor.forClass(byte[].class);
        var options = ArgumentCaptor.forClass(ScanOptions.class);
        verify(hashes, atLeastOnce()).hScan(key.capture(), options.capture());
        assertEquals(TASKS, new String(key.getValue(), StandardCharsets.UTF_8));
        return options.getValue().getPattern();
    }

    private static EqpRepairTask task(String eqpId, EqpRepairAction action, String code, String message, Instant at) {
        return new EqpRepairTask((eqpId + ":EQP_CREATE:" + action).replace(' ', '_'), eqpId, "EQP_CREATE", action, code, message,
                at.atOffset(ZoneOffset.UTC));
    }

    private Map.Entry<byte[], byte[]> row(EqpRepairTask task) { return Map.entry(bytes(task.taskId()), typed.serialize(task)); }

    private RedisTemplate<String, Object> template(RedisSerializer<Object> values) {
        var template = new RedisTemplate<String, Object>();
        template.setConnectionFactory(factory);
        template.setKeySerializer(new StringRedisSerializer());
        template.setHashKeySerializer(new StringRedisSerializer());
        template.setValueSerializer(values);
        template.setHashValueSerializer(values);
        template.afterPropertiesSet();
        return template;
    }

    private static <T> Cursor<T> cursor(List<T> rows) {
        Cursor<T> cursor = mock();
        var iterator = rows.iterator();
        when(cursor.hasNext()).thenAnswer(invocation -> iterator.hasNext());
        when(cursor.next()).thenAnswer(invocation -> iterator.next());
        return cursor;
    }

    private static Instant soon() { return Instant.now().plusSeconds(30); }

    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
}
