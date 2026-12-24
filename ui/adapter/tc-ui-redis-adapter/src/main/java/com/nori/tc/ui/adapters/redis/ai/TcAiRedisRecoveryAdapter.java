package com.nori.tc.ui.adapters.redis.ai;

import com.nori.tc.db.domain.redis.quarantine.RedisQuarantineEntry;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.ReadBudget;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.ReadTimeoutException;
import com.nori.tc.ui.core.ai.source.TcAiRecoveryPort;
import com.nori.tc.ui.core.ai.source.TcAiSourceItem;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Status;
import com.nori.tc.ui.core.eqp.EqpRepairTask;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import tools.jackson.databind.ObjectMapper;

/**
 * 설비 격리와 복구 작업을 읽습니다. 화면용 조회와 달리 Redis 실패를 0건으로 바꾸지 않고,
 * 읽지 못한 행이 있으면 일부만 읽은 결과로 돌려줍니다.
 */
@ConditionalOnProperty(name = "nori.ai.integration.enabled", havingValue = "true")
public class TcAiRedisRecoveryAdapter implements TcAiRecoveryPort {
    private static final Logger log = LoggerFactory.getLogger(TcAiRedisRecoveryAdapter.class);
    /** Gateway의 {@code RedisQuarantineStore}가 쓰는 키입니다. */
    private static final String QUARANTINE_PREFIX = "tc:gateway:quarantine:";
    /** {@code RedisEqpRepairTaskStore}가 쓰는 해시이며, 필드는 {@code 설비:명령:복구동작}입니다. */
    private static final String REPAIR_TASKS_KEY = "tc:ui:backend:eqp-repair:tasks";
    private final RedisTemplate<String, Object> quarantine;
    private final RedisTemplate<String, Object> repair;
    private final ObjectMapper mapper;

    public TcAiRedisRecoveryAdapter(@Qualifier("dlqRedisTemplate") RedisTemplate<String, Object> quarantine,
            @Qualifier("businessRedisTemplate") RedisTemplate<String, Object> repair,
            @Qualifier("uiRedisObjectMapper") ObjectMapper mapper) {
        this.quarantine = Objects.requireNonNull(quarantine);
        this.repair = Objects.requireNonNull(repair);
        this.mapper = Objects.requireNonNull(mapper);
    }

    @Override
    public TcAiSourceResult<Quarantine> quarantines(String scope, Instant deadline) {
        return read(quarantine, QUARANTINE_PREFIX, deadline,
                Comparator.comparing(Quarantine::quarantinedAt).reversed().thenComparing(Quarantine::ref),
                (connection, budget, rows) -> {
                    if (!scope.equals(TcAiPublicTool.ALL)) {
                        readQuarantine(connection, bytes(QUARANTINE_PREFIX + scope), rows);
                        return;
                    }
                    // SCAN은 같은 키를 두 번 돌려줄 수 있습니다.
                    var seen = new HashSet<String>();
                    try (var cursor = connection.keyCommands().scan(options(QUARANTINE_PREFIX + "*"))) {
                        while (cursor.hasNext()) {
                            budget.check();
                            byte[] key = cursor.next();
                            if (seen.add(text(key))) readQuarantine(connection, key, rows);
                            budget.check();
                        }
                    }
                });
    }

    @Override
    public TcAiSourceResult<RepairTask> repairTasks(String scope, Instant deadline) {
        boolean all = scope.equals(TcAiPublicTool.ALL);
        // 저장하는 쪽은 작업 ID의 공백을 밑줄로 바꿉니다.
        String pattern = all ? "*" : literal((scope + ":").replace(' ', '_')) + "*";
        return read(repair, REPAIR_TASKS_KEY, deadline,
                Comparator.comparing(RepairTask::createdAt).reversed().thenComparing(RepairTask::ref),
                (connection, budget, rows) -> {
                    var seen = new HashSet<String>();
                    try (var cursor = connection.hashCommands().hScan(bytes(REPAIR_TASKS_KEY), options(pattern))) {
                        while (cursor.hasNext()) {
                            budget.check();
                            var row = cursor.next();
                            String field = text(row.getKey());
                            if (!seen.add(field)) continue;
                            // 밑줄로 바뀐 ID나 콜론이 든 ID는 앞부분이 같은 다른 설비일 수 있습니다.
                            rows.add(field, () -> repairTask(field, repair.getHashValueSerializer().deserialize(row.getValue())),
                                    task -> all || task.eqpId().equals(scope));
                        }
                    }
                });
    }

    private void readQuarantine(RedisConnection connection, byte[] key, Rows<Quarantine> rows) {
        byte[] value = connection.stringCommands().get(key);
        // 찾은 뒤 읽기 전에 만료된 격리는 지금 격리가 아닙니다.
        if (value == null) return;
        String name = text(key);
        rows.add(name, () -> quarantine(name, quarantine.getValueSerializer().deserialize(value)), row -> true);
    }

    private Quarantine quarantine(String key, Object raw) {
        var entry = convert(raw, RedisQuarantineEntry.class);
        String eqpId = key.substring(QUARANTINE_PREFIX.length());
        requireSame(eqpId, entry.getEquipmentId());
        return new Quarantine("quarantine:" + eqpId + ":" + entry.getQuarantinedAt().toEpochMilli(), eqpId,
                entry.getReasonCode(), entry.getReasonMessage(), entry.getQuarantinedAt());
    }

    private RepairTask repairTask(String field, Object raw) {
        var task = convert(raw, EqpRepairTask.class);
        requireSame(field, task.taskId());
        Instant createdAt = task.createdAt().toInstant();
        return new RepairTask("repairTask:" + field + ":" + createdAt.toEpochMilli(), field, task.eqpId(),
                task.commandType(), task.repairAction().name(), task.errorCode(), task.errorMessage(), createdAt);
    }

    /** 키와 본문이 다른 대상을 가리키면 어느 쪽이 맞는지 알 수 없습니다. */
    private static void requireSame(String key, String body) {
        if (key.isBlank() || !key.equals(body)) throw new IllegalArgumentException("Redis 키와 본문의 식별자 불일치");
    }

    private <T> T convert(Object raw, Class<T> type) {
        if (type.isInstance(raw)) return type.cast(raw);
        if (raw instanceof Map<?, ?>) return Objects.requireNonNull(mapper.convertValue(raw, type));
        throw new IllegalArgumentException("Redis 자료형 불일치");
    }

    /** 명령이 하나라도 실패하면 읽은 행이 있어도 버립니다. 남은 행을 내보내면 빠진 설비가 정상으로 읽힙니다. */
    private static <T extends TcAiSourceItem> TcAiSourceResult<T> read(RedisTemplate<String, Object> template, String source,
            Instant deadline, Comparator<T> order, Reader<T> reader) {
        var budget = new ReadBudget(deadline);
        var rows = new Rows<T>();
        try {
            budget.check();
            template.execute((RedisCallback<Void>) connection -> {
                budget.check();
                reader.read(connection, budget, rows);
                return null;
            });
            budget.check();
        } catch (ReadTimeoutException timeout) {
            return new TcAiSourceResult<>(Status.TIMEOUT, List.of(), List.of(), List.of());
        } catch (RuntimeException failure) {
            // 예외 메시지와 stack에는 원천 본문이 섞일 수 있으므로 종류만 기록합니다.
            log.warn("TC AI 복구 자료 읽기 실패. source={}, exceptionType={}", source, failure.getClass().getName());
            return new TcAiSourceResult<>(Status.SOURCE_UNAVAILABLE, List.of(), List.of(), List.of());
        }
        rows.items.sort(order);
        if (rows.malformed) return new TcAiSourceResult<>(Status.PARTIAL, rows.items, List.of(MALFORMED_ROWS), List.of());
        return new TcAiSourceResult<>(rows.items.isEmpty() ? Status.EMPTY : Status.SUCCESS, rows.items, List.of(), List.of());
    }

    private static ScanOptions options(String pattern) {
        return ScanOptions.scanOptions().match(pattern).count(100).build();
    }

    /** 설비 ID에 든 패턴 문자를 글자 그대로 찾게 합니다. */
    private static String literal(String text) { return text.replaceAll("[\\\\*?\\[\\]]", "\\\\$0"); }

    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }

    private static String text(byte[] bytes) { return new String(bytes, StandardCharsets.UTF_8); }

    @FunctionalInterface
    private interface Reader<T> {
        void read(RedisConnection connection, ReadBudget budget, Rows<T> rows);
    }

    private static final class Rows<T> {
        private final List<T> items = new ArrayList<>();
        private boolean malformed;

        /** 명령이 아니라 값의 해석만 감쌉니다. 해석하지 못한 행은 빼고 일부만 읽었다고 알립니다. */
        void add(String key, Supplier<T> parse, Predicate<T> inScope) {
            T row;
            try {
                row = parse.get();
            } catch (RuntimeException invalid) {
                log.warn("TC AI 복구 자료의 형식이 잘못되어 뺍니다. key={}, exceptionType={}", key, invalid.getClass().getName());
                malformed = true;
                return;
            }
            if (inScope.test(row)) items.add(row);
        }
    }
}
