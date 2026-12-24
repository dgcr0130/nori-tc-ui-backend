package com.nori.tc.ui.core.ai;

import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Range;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Total;
import java.time.Instant;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/** Redis 원천 자료를 TC 소유 타입으로 보존하며 공통 HTTP 자료형과 분리합니다. */
public final class TcAiRedisFacts {
    /** 공통 외피가 한 응답에 담는 최대 항목 수입니다. */
    public static final int MAX_ITEMS = 100;
    /** 상한을 넘는 기록이 있는지 알 수 있게 한 건 더 읽습니다. */
    public static final int COMM_LOG_READ_LIMIT = MAX_ITEMS + 1;
    /** 원천의 보관 정책을 몰라 빠짐없이 남아 있는지 확인하지 못했다는 사유입니다. */
    public static final String COMPLETENESS = "completeness";

    private TcAiRedisFacts() {}

    public enum Source {
        GATEWAY("gateway"), BUSINESS("business");
        private final String value;
        Source(String value) { this.value = value; }
        public String value() { return value; }
    }

    public sealed interface DlqEntry permits GatewayEntry, BusinessEntry {
        String equipment();
        long occurredAt();
    }

    public record GatewayEntry(String dlqId, String equipmentId, String traceId, String commInterfaceType,
            String socketType, String stage, String reasonCode, String reasonMessage, long occurredAt,
            String payloadRefKey, long rawLen, long b64Len, Map<String, String> tags, Long ttlSeconds)
            implements DlqEntry {
        public GatewayEntry { tags = copyTags(tags); }
        @Override public String equipment() { return equipmentId; }
    }

    public record BusinessEntry(String dlqId, String source, String stage, String reasonCode,
            String reasonMessage, long occurredAt, String topic, Integer partition, Long offset,
            String eqpId, String messageType, String messageName, String traceId, String payloadRef,
            Map<String, String> tags, Long ttlSeconds) implements DlqEntry {
        public BusinessEntry { tags = copyTags(tags); }
        @Override public String equipment() { return eqpId; }
    }

    public record DlqFact(Source source, String key, int readOrder, DlqEntry entry) {
        public Instant time() { return entry.occurredAt() > 0 ? Instant.ofEpochMilli(entry.occurredAt()) : null; }
        public String ref() { return source.value() + ":" + key + ":" + readOrder; }
        public String publicRef() {
            String id = switch (entry) {
                case GatewayEntry gateway -> gateway.dlqId();
                case BusinessEntry business -> business.dlqId();
            };
            return id == null || id.isBlank() ? null : "dlq:" + source.value() + ":"
                    + stableDigest(key, id, entry.equipment(), Long.toString(entry.occurredAt()));
        }
    }

    public record CommLogFact(Source source, String key, int readOrder, long timestampMs,
            String direction, String messageName, String payload, String publicRef) {
        public CommLogFact(Source source, String key, int readOrder, long timestampMs, String direction, String messageName) {
            this(source, key, readOrder, timestampMs, direction, messageName, null, null);
        }

        public static String publicIdentity(Source source, String key, String equipment, long timestampMs,
                                            String direction, String sourceType, String messageName, String payload) {
            return "comm:" + source.value() + ":" + stableDigest(key, equipment, Long.toString(timestampMs),
                    direction, sourceType, messageName, payload);
        }

        public Instant time() { return Instant.ofEpochMilli(timestampMs); }
        public String ref() { return source.value() + ":" + key + ":" + readOrder; }
    }

    /** 구간 안의 전체 건수와 첫 기록 시각입니다. 0건이면 시각이 null입니다. */
    public record CommLogSpan(long count, Instant first) {}

    /**
     * 쓰는 쪽이 Redis에 알린 보관 정책입니다. 시행 시각은 지금 정책으로 지우기 시작한 때이며,
     * 그 전에는 다른 정책으로 지웠을 수 있습니다.
     *
     * @param dlqTtlSeconds 0이면 만료하지 않습니다.
     */
    public record RetentionPolicy(long commLogRetentionHours, long commLogMaxSizePerEqp, Instant commLogEffectiveFrom,
            long dlqTtlSeconds, Instant dlqEffectiveFrom) {
        public RetentionPolicy {
            if (commLogRetentionHours < 1 || commLogMaxSizePerEqp < 1 || dlqTtlSeconds < 0) {
                throw new IllegalArgumentException("보관 정책 값이 범위를 벗어났습니다.");
            }
            Objects.requireNonNull(commLogEffectiveFrom);
            Objects.requireNonNull(dlqEffectiveFrom);
        }

        /**
         * 이 시각부터 발생한 실패 메시지는 만료되지 않았습니다. 화면에서 사람이 지운 것은 알 수 없으므로
         * 완전하다는 것은 "지금 남아 있는 실패 메시지"에 대해서입니다.
         */
        public Instant dlqCompleteFrom(Instant now) {
            return dlqTtlSeconds == 0 ? dlqEffectiveFrom : keptFrom(dlqEffectiveFrom, dlqTtlSeconds, now);
        }

        private static Instant keptFrom(Instant effectiveFrom, long keepSeconds, Instant now) {
            // 보관 시간이 1970년 이전까지 닿으면 시행 시각만 한계가 됩니다.
            return keepSeconds >= now.getEpochSecond() ? effectiveFrom : later(effectiveFrom, now.minusSeconds(keepSeconds));
        }
    }

    /**
     * 설비 한 대의 통신 로그 보관 상태입니다.
     *
     * @param oldestWithinLimit 최신순으로 최대 건수 번째 기록의 시각이며, 건수가 최대보다 적으면 null입니다.
     */
    public record CommLogRetention(RetentionPolicy policy, Instant oldestWithinLimit) {
        /**
         * 이 시각부터는 TC가 저장한 기록이 빠짐없이 남아 있습니다.
         *
         * <p>쓰는 쪽은 추가 → 보관 시간 초과 삭제 → 최대 건수 초과 삭제 순서로 지우고, 두 삭제 모두 오래된 것부터
         * 지웁니다. 건수 때문에 지운 뒤 건수가 최대보다 줄었다면 그보다 새로운 기록까지 보관 시간으로 지워진
         * 것이므로, 건수가 최대보다 적을 때는 보관 시간만 따지면 됩니다. 최대 이상이면 최대 건수 번째 기록과 같은
         * 밀리초의 기록이 지워졌을 수 있어 그 다음 밀리초부터 셉니다.</p>
         *
         * <p>Redis 저장에 실패해 애플리케이션 로그에만 남은 통신은 여기서 알 수 없습니다.</p>
         */
        public Instant completeFrom(Instant now) {
            Instant kept = RetentionPolicy.keptFrom(policy.commLogEffectiveFrom(),
                    TimeUnit.HOURS.toSeconds(policy.commLogRetentionHours()), now);
            return oldestWithinLimit == null ? kept : later(kept, oldestWithinLimit.plusMillis(1));
        }
    }

    private static Instant later(Instant left, Instant right) { return left.isAfter(right) ? left : right; }

    private static String stableDigest(String... fields) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            // 순번이 바뀌어도 동일 원천 행을 가리키며 null과 공백도 서로 다른 식별자입니다.
            for (String field : fields) {
                byte[] bytes = field == null ? null : field.getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes == null ? -1 : bytes.length).array());
                if (bytes != null) digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("원천 행 식별자를 생성할 수 없습니다.", unavailable);
        }
    }

    /** Redis 명령 전후에 검사하여 취소된 처리가 다음 읽기로 진행하지 않게 합니다. */
    public record ReadBudget(Instant deadline) {
        public ReadBudget { Objects.requireNonNull(deadline); }
        public void check() {
            if (Thread.currentThread().isInterrupted() || !Instant.now().isBefore(deadline)) {
                throw new ReadTimeoutException();
            }
        }
    }

    /** 기한 경과는 source 장애와 합치지 않습니다. */
    public static final class ReadTimeoutException extends RuntimeException {}

    /** 원천 전체를 폐기해야 하는 읽기·변환 실패입니다. */
    public static final class SourceReadException extends RuntimeException {
        public SourceReadException(RuntimeException cause) { super(cause); }
    }

    public enum ReadStatus { SUCCESS, EMPTY, PARTIAL, OUT_OF_RETENTION, SOURCE_UNAVAILABLE, TIMEOUT }

    /** @param total 요청 구간 전체를 빠짐없이 센 총계이며, 세지 못했거나 0건이면 null입니다. */
    public record ReadResult<T>(ReadStatus status, List<T> items, List<String> missingFields,
            List<Range> missingRanges, Total total) {
        public ReadResult {
            items = List.copyOf(items);
            missingFields = List.copyOf(missingFields);
            missingRanges = List.copyOf(missingRanges);
        }
        /** 읽은 자료가 없는 결과입니다. */
        public ReadResult(ReadStatus status, List<String> missingFields) {
            this(status, List.of(), missingFields, List.of(), null);
        }
    }

    private static Map<String, String> copyTags(Map<String, String> tags) {
        return tags == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(tags));
    }
}
