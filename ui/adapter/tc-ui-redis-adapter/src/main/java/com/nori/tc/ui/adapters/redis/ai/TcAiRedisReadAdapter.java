package com.nori.tc.ui.adapters.redis.ai;

import com.nori.tc.db.domain.redis.commlog.RedisCommLogEntry;
import com.nori.tc.db.domain.redis.dlq.RedisBusinessDlqEntry;
import com.nori.tc.db.domain.redis.dlq.RedisDlqEntry;
import com.nori.tc.ui.core.ai.TcAiReadPort;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.BusinessEntry;
import com.nori.tc.ui.core.ai.TcAiRedisFacts;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.CommLogFact;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.CommLogRetention;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.CommLogSpan;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.DlqEntry;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.DlqFact;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.GatewayEntry;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.ReadBudget;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.ReadTimeoutException;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.RetentionPolicy;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.Source;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.SourceReadException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.ZSetOperations;
import tools.jackson.databind.ObjectMapper;

/** AI 읽기는 source 전체의 실패를 보존하고 SCAN·연결 수명을 요청 안에 한정합니다. */
@ConditionalOnProperty(name = "nori.ai.integration.enabled", havingValue = "true")
public class TcAiRedisReadAdapter implements TcAiReadPort.RedisReads {
    private static final Logger log = LoggerFactory.getLogger(TcAiRedisReadAdapter.class);
    /** Gateway와 Business의 보관 정책 해시가 쓰는 필드 이름과 같습니다. */
    private static final byte[][] POLICY_FIELDS = Stream.of("commLogRetentionHours", "commLogMaxSizePerEqp",
            "commLogEffectiveFrom", "dlqTtlSeconds", "dlqEffectiveFrom")
            .map(field -> field.getBytes(StandardCharsets.UTF_8)).toArray(byte[][]::new);
    private final RedisTemplate<String, Object> dlq;
    private final RedisTemplate<String, Object> comm;
    private final ObjectMapper mapper;

    public TcAiRedisReadAdapter(@Qualifier("dlqRedisTemplate") RedisTemplate<String, Object> dlq,
            @Qualifier("commLogRedisTemplate") RedisTemplate<String, Object> comm,
            @Qualifier("uiRedisObjectMapper") ObjectMapper mapper) {
        this.dlq = Objects.requireNonNull(dlq);
        this.comm = Objects.requireNonNull(comm);
        this.mapper = Objects.requireNonNull(mapper);
    }

    @Override
    public List<DlqFact> readDlq(Source source, ReadBudget budget) {
        String pattern = source == Source.GATEWAY ? "tc:gateway:dlq:*" : "tc:business:core:dlq:*";
        budget.check();
        try {
            List<DlqFact> result = dlq.execute((RedisCallback<List<DlqFact>>) connection -> {
                List<DlqFact> facts = new ArrayList<>();
                // SCAN은 같은 키를 두 번 돌려줄 수 있어 건수가 부풀지 않게 한 번만 읽습니다.
                var seen = new HashSet<String>();
                budget.check();
                try (var cursor = connection.keyCommands().scan(
                        ScanOptions.scanOptions().match(pattern).count(100).build())) {
                    while (true) {
                        budget.check();
                        if (!cursor.hasNext()) break;
                        budget.check();
                        byte[] keyBytes = cursor.next();
                        String key = new String(keyBytes, StandardCharsets.UTF_8);
                        if (!seen.add(key)) continue;
                        try {
                            // 키별 GET은 한 연결 안에서 읽어 순서와 취소 검사 지점을 보존합니다.
                            budget.check();
                            byte[] bytes = connection.stringCommands().get(keyBytes);
                            budget.check();
                            if (bytes == null) continue;
                            Object raw = dlq.getValueSerializer().deserialize(bytes);
                            DlqEntry entry = source == Source.GATEWAY ? gateway(raw) : business(raw);
                            facts.add(new DlqFact(source, key, facts.size(), entry));
                        } catch (ReadTimeoutException timeout) { throw timeout; }
                        catch (RuntimeException failure) { throw sourceFailure(key, failure); }
                    }
                }
                budget.check();
                return facts;
            });
            budget.check();
            return Objects.requireNonNull(result);
        } catch (ReadTimeoutException | SourceReadException failure) { throw failure; }
        catch (RuntimeException failure) { throw sourceFailure(pattern, failure); }
    }

    @Override
    public List<CommLogFact> readCommLogs(Source source, String eqp, Instant from, Instant to, ReadBudget budget) {
        String key = commLogKey(source, eqp);
        budget.check();
        try {
            var values = comm.opsForZSet().reverseRangeByScore(key, minScore(from), maxScore(to),
                    0, TcAiRedisFacts.COMM_LOG_READ_LIMIT);
            budget.check();
            if (values == null) throw new IllegalStateException("Redis 읽기 결과 없음");
            List<CommLogFact> facts = new ArrayList<>();
            for (Object raw : values) {
                budget.check();
                RedisCommLogEntry entry = convert(raw, RedisCommLogEntry.class);
                String publicRef = eqp.equals(entry.getEqpId()) ? CommLogFact.publicIdentity(
                        source, key, entry.getEqpId(), entry.getTimestampMs(), entry.getDirection(),
                        entry.getSource(), entry.getMessageName(), entry.getPayload()) : null;
                facts.add(new CommLogFact(source, key, facts.size(), entry.getTimestampMs(),
                        entry.getDirection(), entry.getMessageName(), entry.getPayload(), publicRef));
            }
            budget.check();
            return facts;
        } catch (ReadTimeoutException timeout) { throw timeout; }
        catch (RuntimeException failure) { throw sourceFailure(key, failure); }
    }

    @Override
    public CommLogSpan readCommLogSpan(Source source, String eqp, Instant from, Instant to, ReadBudget budget) {
        String key = commLogKey(source, eqp);
        budget.check();
        try {
            Long count = comm.opsForZSet().count(key, minScore(from), maxScore(to));
            budget.check();
            var oldest = comm.opsForZSet().rangeByScoreWithScores(key, minScore(from), maxScore(to), 0, 1);
            budget.check();
            if (count == null || oldest == null || oldest.isEmpty()) throw new IllegalStateException("Redis 읽기 결과 없음");
            return new CommLogSpan(count, time(oldest.iterator().next()));
        } catch (ReadTimeoutException timeout) { throw timeout; }
        catch (RuntimeException failure) { throw sourceFailure(key, failure); }
    }

    @Override
    public Optional<CommLogRetention> readCommLogRetention(Source source, String eqp, ReadBudget budget) {
        var policy = readRetentionPolicy(source, budget);
        if (policy.isEmpty()) return Optional.empty();
        String key = commLogKey(source, eqp);
        try {
            // 최대 건수 번째 기록은 건수가 최대 이상일 때만 있습니다.
            long last = policy.get().commLogMaxSizePerEqp() - 1;
            var oldest = comm.opsForZSet().reverseRangeWithScores(key, last, last);
            budget.check();
            if (oldest == null) throw new IllegalStateException("Redis 읽기 결과 없음");
            // 읽는 사이에 정책이 바뀌었으면 어느 최대 건수로 지웠는지 알 수 없습니다.
            if (!policy.equals(readRetentionPolicy(source, budget))) return Optional.empty();
            return Optional.of(new CommLogRetention(policy.get(), oldest.isEmpty() ? null : time(oldest.iterator().next())));
        } catch (ReadTimeoutException | SourceReadException failure) { throw failure; }
        catch (RuntimeException failure) { throw sourceFailure(key, failure); }
    }

    @Override
    public Optional<RetentionPolicy> readRetentionPolicy(Source source, ReadBudget budget) {
        String key = "tc:" + source.value() + ":retention-policy";
        budget.check();
        try {
            // 정책은 일반 문자열이므로 템플릿의 JSON 직렬화기를 거치지 않습니다.
            List<byte[]> raw = comm.execute((RedisCallback<List<byte[]>>) connection ->
                    connection.hashCommands().hMGet(key.getBytes(StandardCharsets.UTF_8), POLICY_FIELDS));
            budget.check();
            if (raw == null) throw new IllegalStateException("Redis 읽기 결과 없음");
            if (raw.stream().allMatch(Objects::isNull)) return Optional.empty();
            return policy(key, raw);
        } catch (ReadTimeoutException timeout) { throw timeout; }
        catch (RuntimeException failure) { throw sourceFailure(key, failure); }
    }

    private static Optional<RetentionPolicy> policy(String key, List<byte[]> raw) {
        try {
            long[] values = raw.stream().mapToLong(value -> Long.parseLong(new String(value, StandardCharsets.UTF_8))).toArray();
            return Optional.of(new RetentionPolicy(values[0], values[1], Instant.ofEpochMilli(values[2]),
                    values[3], Instant.ofEpochMilli(values[4])));
        } catch (IllegalArgumentException | NullPointerException invalid) {
            log.warn("보관 정책 값이 잘못되어 기록이 빠짐없는지 확인하지 못합니다. key={}", key);
            return Optional.empty();
        }
    }

    private static String commLogKey(Source source, String eqp) { return "tc:" + source.value() + ":comm-log:" + eqp; }

    private static Instant time(ZSetOperations.TypedTuple<Object> row) {
        return Instant.ofEpochMilli(Objects.requireNonNull(row.getScore()).longValue());
    }

    // score는 정수 epoch 밀리초입니다. 소수 밀리초 경계도 [from,to)로 닫습니다.
    private static double minScore(Instant from) { return ceilMillis(from); }

    private static double maxScore(Instant to) { return ceilMillis(to) - 1; }

    private static long ceilMillis(Instant instant) {
        return instant.toEpochMilli() + (instant.getNano() % 1_000_000 == 0 ? 0 : 1);
    }

    private GatewayEntry gateway(Object raw) {
        RedisDlqEntry e = convert(raw, RedisDlqEntry.class);
        return new GatewayEntry(e.getDlqId(), e.getEquipmentId(), e.getTraceId(), e.getCommInterfaceType(),
                e.getSocketType(), e.getStage(), e.getReasonCode(), e.getReasonMessage(), e.getOccurredAt(),
                e.getPayloadRefKey(), e.getRawLen(), e.getB64Len(), e.getTags(), e.getTtlSeconds());
    }

    private BusinessEntry business(Object raw) {
        RedisBusinessDlqEntry e = convert(raw, RedisBusinessDlqEntry.class);
        return new BusinessEntry(e.getDlqId(), e.getSource(), e.getStage(), e.getReasonCode(),
                e.getReasonMessage(), e.getOccurredAt(), e.getTopic(), e.getPartition(), e.getOffset(),
                e.getEqpId(), e.getMessageType(), e.getMessageName(), e.getTraceId(), e.getPayloadRef(),
                e.getTags(), e.getTtlSeconds());
    }

    private <T> T convert(Object raw, Class<T> type) {
        if (type.isInstance(raw)) return type.cast(raw);
        if (raw instanceof Map<?, ?>) return Objects.requireNonNull(mapper.convertValue(raw, type));
        throw new IllegalArgumentException("Redis 자료형 불일치");
    }

    private static SourceReadException sourceFailure(String key, RuntimeException failure) {
        // 예외 메시지와 stack에는 원천 본문이 섞일 수 있으므로 종류만 기록합니다.
        log.warn("TC AI Redis 읽기 실패. key={}, exceptionType={}", key, failure.getClass().getName());
        return new SourceReadException(failure);
    }
}
