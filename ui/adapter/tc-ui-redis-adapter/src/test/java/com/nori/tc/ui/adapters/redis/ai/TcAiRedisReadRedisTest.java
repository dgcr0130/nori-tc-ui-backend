package com.nori.tc.ui.adapters.redis.ai;

import com.nori.tc.db.domain.redis.commlog.RedisCommLogEntry;
import com.nori.tc.ui.adapters.redis.support.AbstractRedisContainerTest;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.CommLogSpan;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.ReadBudget;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.RetentionPolicy;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.Source;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.serializer.GenericJacksonJsonRedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

/** 최신순 상한 읽기, 건수, 최대 건수 번째 기록, 문자열 정책을 실제 Redis 명령으로 확인합니다. */
class TcAiRedisReadRedisTest extends AbstractRedisContainerTest {
    private static final String LOG_KEY = "tc:gateway:comm-log:AI_EQP";
    private static final String POLICY_KEY = "tc:gateway:retention-policy";
    private final ObjectMapper mapper = JsonMapper.builder().build();
    private LettuceConnectionFactory factory;
    private StringRedisTemplate plain;
    private TcAiRedisReadAdapter adapter;

    @BeforeEach
    void connect() {
        factory = newConnectionFactory();
        plain = new StringRedisTemplate(factory);
        var template = new RedisTemplate<String, Object>();
        template.setConnectionFactory(factory);
        template.setKeySerializer(new StringRedisSerializer());
        template.setValueSerializer(new GenericJacksonJsonRedisSerializer(mapper));
        template.afterPropertiesSet();
        adapter = new TcAiRedisReadAdapter(template, template, mapper);
        clear();
        for (long time = 1; time <= 150; time++) {
            template.opsForZSet().add(LOG_KEY, new RedisCommLogEntry("AI_EQP", time, "RECV", "EQP", "S6F11", "본문 " + time), time);
        }
    }

    @AfterEach
    void disconnect() {
        clear();
        factory.destroy();
    }

    @Test
    void newestRowsSpanAndCountLimitComeFromTheSameSortedSet() {
        var rows = adapter.readCommLogs(Source.GATEWAY, "AI_EQP", at(10), at(141), budget());
        assertEquals(101, rows.size());
        assertEquals(at(140), rows.getFirst().time());
        assertEquals("본문 140", rows.getFirst().payload());
        assertEquals(at(40), rows.getLast().time());
        assertEquals(new CommLogSpan(131, at(10)), adapter.readCommLogSpan(Source.GATEWAY, "AI_EQP", at(10), at(141), budget()));
        assertTrue(adapter.readCommLogs(Source.BUSINESS, "AI_EQP", at(10), at(141), budget()).isEmpty());

        assertTrue(adapter.readCommLogRetention(Source.GATEWAY, "AI_EQP", budget()).isEmpty());
        policy(150);
        assertEquals(at(1), adapter.readCommLogRetention(Source.GATEWAY, "AI_EQP", budget()).orElseThrow().oldestWithinLimit());
        policy(100);
        assertEquals(at(51), adapter.readCommLogRetention(Source.GATEWAY, "AI_EQP", budget()).orElseThrow().oldestWithinLimit());
        policy(151);
        var below = adapter.readCommLogRetention(Source.GATEWAY, "AI_EQP", budget()).orElseThrow();
        assertNull(below.oldestWithinLimit());
        assertEquals(new RetentionPolicy(1, 151, at(5), 604800, at(6)), below.policy());
    }

    private void policy(long maxSize) {
        plain.opsForHash().putAll(POLICY_KEY, Map.of("commLogRetentionHours", "1", "commLogMaxSizePerEqp", "" + maxSize,
                "commLogEffectiveFrom", "5", "dlqTtlSeconds", "604800", "dlqEffectiveFrom", "6"));
    }

    private void clear() {
        plain.delete(LOG_KEY);
        plain.delete(POLICY_KEY);
    }

    private static Instant at(long millis) { return Instant.ofEpochMilli(millis); }
    private static ReadBudget budget() { return new ReadBudget(Instant.now().plusSeconds(30)); }
}
