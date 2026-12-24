package com.nori.tc.ui.adapters.redis.ai;

import com.nori.tc.db.domain.redis.quarantine.RedisQuarantineEntry;
import com.nori.tc.ui.adapters.redis.repair.RedisEqpRepairTaskStore;
import com.nori.tc.ui.adapters.redis.support.AbstractRedisContainerTest;
import com.nori.tc.ui.core.ai.source.TcAiRecoveryPort.Quarantine;
import com.nori.tc.ui.core.ai.source.TcAiRecoveryPort.RepairTask;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Status;
import com.nori.tc.ui.core.eqp.EqpRepairAction;
import com.nori.tc.ui.core.service.EqpRepairTaskService;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.GenericJacksonJsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

/** 실제 SCAN·HSCAN 패턴과 실제 저장 코드가 쓴 값으로 범위를 확인합니다. */
class TcAiRedisRecoveryRedisTest extends AbstractRedisContainerTest {
    private static final String QUARANTINE = "tc:gateway:quarantine:";
    private static final String TASKS = "tc:ui:backend:eqp-repair:tasks";
    private static final List<String> EQUIPMENTS = List.of("AI_1", "AI_*", "AI_[1]");
    private LettuceConnectionFactory factory;
    private RedisTemplate<String, Object> typeless;
    private TcAiRedisRecoveryAdapter adapter;

    @BeforeEach
    void connect() {
        factory = newConnectionFactory();
        var mapper = JsonMapper.builder().findAndAddModules().build();
        typeless = template(new GenericJacksonJsonRedisSerializer(mapper));
        var typed = template(RedisSerializer.json());
        adapter = new TcAiRedisRecoveryAdapter(typeless, typed, mapper);
        clear();
        var service = new EqpRepairTaskService(new RedisEqpRepairTaskStore(typed));
        for (int i = 0; i < EQUIPMENTS.size(); i++) {
            String eqpId = EQUIPMENTS.get(i);
            typeless.opsForValue().set(QUARANTINE + eqpId, new RedisQuarantineEntry(eqpId, "R", null, Instant.ofEpochSecond(i), null));
            service.record(eqpId, "EQP_CREATE", EqpRepairAction.DB_DELETE, null, null);
        }
    }

    @AfterEach
    void disconnect() {
        clear();
        factory.destroy();
    }

    @Test
    void scopesReadExactlyTheirOwnRows() {
        assertEquals(EQUIPMENTS.reversed(), adapter.quarantines("ALL", soon()).items().stream().map(Quarantine::eqpId).toList());
        assertEquals(3, adapter.repairTasks("ALL", soon()).items().size());
        for (String eqpId : EQUIPMENTS) {
            assertEquals(List.of(eqpId), adapter.quarantines(eqpId, soon()).items().stream().map(Quarantine::eqpId).toList());
            assertEquals(List.of(eqpId), adapter.repairTasks(eqpId, soon()).items().stream().map(RepairTask::eqpId).toList());
        }
        assertEquals(Status.EMPTY, adapter.repairTasks("AI_2", soon()).status());
    }

    @Test
    void anotherRedisTypeUnderTheKeyIsASourceFailure() {
        clear();
        typeless.opsForValue().set(TASKS, "글");
        assertEquals(Status.SOURCE_UNAVAILABLE, adapter.repairTasks("ALL", soon()).status());
    }

    private void clear() {
        EQUIPMENTS.forEach(eqpId -> typeless.delete(QUARANTINE + eqpId));
        typeless.delete(TASKS);
    }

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

    private static Instant soon() { return Instant.now().plusSeconds(30); }
}
