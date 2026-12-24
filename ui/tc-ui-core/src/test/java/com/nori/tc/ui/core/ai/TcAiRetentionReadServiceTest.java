package com.nori.tc.ui.core.ai;

import com.nori.tc.ui.core.ai.TcAiRedisFacts.*;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Range;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Total;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 원천이 알린 보관 정책으로 완전 구간·상태·누락 구간·총계를 정하는 규칙을 확인합니다. */
class TcAiRetentionReadServiceTest {
    private static final Instant NOW = Instant.parse("2026-11-23T12:00:00Z");
    private static final Instant FROM = Instant.parse("2026-11-23T00:00:00Z");
    private static final Instant TO = FROM.plusSeconds(1000);
    /** 시행 시각만 한계가 되도록 시험 기간보다 훨씬 긴 보관 시간입니다. */
    private static final long LONG_HOURS = 24 * 365 * 20;
    private final TcAiReadPort.RedisReads redis = mock(TcAiReadPort.RedisReads.class);
    private final TcAiReadService service = new TcAiReadService(mock(TcAiReadPort.class), redis);

    @BeforeEach
    void completeEmptySources() {
        for (Source source : Source.values()) {
            when(redis.readDlq(eq(source), any())).thenReturn(List.of());
            when(redis.readCommLogs(eq(source), anyString(), any(), any(), any())).thenReturn(List.of());
            effective(source, FROM);
        }
    }

    @Test
    void communicationIsCompleteFromTheLatestOfPolicyStartRetentionAndCountLimit() {
        var policy = policy(2, NOW.minusSeconds(10), 0, NOW);
        assertEquals(NOW.minusSeconds(10), new CommLogRetention(policy, null).completeFrom(NOW));
        var old = policy(2, Instant.EPOCH, 0, NOW);
        assertEquals(NOW.minus(Duration.ofHours(2)), new CommLogRetention(old, null).completeFrom(NOW));
        // 최대 건수 번째 기록과 같은 밀리초의 기록은 지워졌을 수 있습니다.
        assertEquals(NOW.minusSeconds(5).plusMillis(1), new CommLogRetention(old, NOW.minusSeconds(5)).completeFrom(NOW));
        assertEquals(NOW.minus(Duration.ofHours(2)), new CommLogRetention(old, NOW.minus(Duration.ofHours(3))).completeFrom(NOW));
    }

    @Test
    void deadLettersAreCompleteFromTheLaterOfPolicyStartAndTtl() {
        assertEquals(NOW.minusSeconds(60), policy(1, NOW, 60, Instant.EPOCH).dlqCompleteFrom(NOW));
        assertEquals(NOW.minusSeconds(5), policy(1, NOW, 60, NOW.minusSeconds(5)).dlqCompleteFrom(NOW));
        assertEquals(FROM, policy(1, NOW, 0, FROM).dlqCompleteFrom(NOW));
        assertEquals(FROM, policy(1, NOW, Long.MAX_VALUE, FROM).dlqCompleteFrom(NOW));
    }

    @Test
    void invalidPolicyValuesAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> new RetentionPolicy(0, 1, NOW, 0, NOW));
        assertThrows(IllegalArgumentException.class, () -> new RetentionPolicy(1, 0, NOW, 0, NOW));
        assertThrows(IllegalArgumentException.class, () -> new RetentionPolicy(1, 1, NOW, -1, NOW));
    }

    @Test
    void fullyRetainedPeriodConfirmsZeroOrCountsBothSources() {
        assertResult(service.readCommLogs("EQP", FROM, TO, deadline()), ReadStatus.EMPTY, List.of(), List.of(), null);
        assertResult(service.readDlq("EQP", FROM, TO, deadline()), ReadStatus.EMPTY, List.of(), List.of(), null);

        logs(Source.GATEWAY, FROM.plusSeconds(9), FROM);
        logs(Source.BUSINESS, FROM.plusSeconds(20));
        var logs = service.readCommLogs("EQP", FROM, TO, deadline());
        assertResult(logs, ReadStatus.SUCCESS, List.of(), List.of(), new Total(3, FROM, FROM.plusSeconds(20)));
        assertEquals(FROM.plusSeconds(20), logs.items().getFirst().time());

        when(redis.readDlq(eq(Source.GATEWAY), any())).thenReturn(List.of(dlq("a", FROM), dlq("b", FROM.plusSeconds(3)), dlq("c", TO)));
        assertResult(service.readDlq("EQP", FROM, TO, deadline()), ReadStatus.SUCCESS, List.of(), List.of(),
                new Total(2, FROM, FROM.plusSeconds(3)));
    }

    @ParameterizedTest
    @EnumSource(Source.class)
    void oneMillisecondBeforeEitherSourcesRetentionMakesThePeriodPartial(Source later) {
        effective(later, FROM.plusMillis(1));
        logs(Source.GATEWAY, FROM.plusSeconds(1));
        var gap = List.of(new Range(FROM, FROM.plusMillis(1)));
        assertResult(service.readCommLogs("EQP", FROM, TO, deadline()), ReadStatus.PARTIAL, List.of("retention"), gap, null);
        assertResult(service.readDlq("EQP", FROM, TO, deadline()), ReadStatus.PARTIAL, List.of("retention"), gap, null);
        assertEquals(ReadStatus.SUCCESS, service.readCommLogs("EQP", FROM.plusMillis(1), TO, deadline()).status());
        assertEquals(ReadStatus.EMPTY, service.readDlq("EQP", FROM.plusMillis(1), TO, deadline()).status());
    }

    @Test
    void differentPoliciesReportOneGapUpToTheLaterStart() {
        effective(Source.GATEWAY, FROM.plusSeconds(10));
        effective(Source.BUSINESS, FROM.plusSeconds(30));
        assertResult(service.readCommLogs("EQP", FROM, TO, deadline()), ReadStatus.PARTIAL, List.of("retention"),
                List.of(new Range(FROM, FROM.plusSeconds(30))), null);
    }

    @Test
    void countLimitShortensOnlyTheCommunicationPeriod() {
        when(redis.readCommLogRetention(eq(Source.GATEWAY), anyString(), any())).thenReturn(Optional.of(
                new CommLogRetention(policy(LONG_HOURS, FROM, 0, FROM), FROM.plusSeconds(4))));
        logs(Source.GATEWAY, FROM.plusSeconds(5), FROM.plusSeconds(4));
        assertResult(service.readCommLogs("EQP", FROM, TO, deadline()), ReadStatus.PARTIAL, List.of("retention"),
                List.of(new Range(FROM, FROM.plusSeconds(4).plusMillis(1))), null);
        assertEquals(ReadStatus.EMPTY, service.readDlq("EQP", FROM, TO, deadline()).status());
    }

    @Test
    void periodEntirelyOutsideIsOutOfRetentionUnlessRowsRemainOrOneSourceStillCoversIt() {
        for (Source source : Source.values()) effective(source, TO);
        var gap = List.of(new Range(FROM, TO));
        assertResult(service.readCommLogs("EQP", FROM, TO, deadline()), ReadStatus.OUT_OF_RETENTION, List.of("retention"), gap, null);
        assertResult(service.readDlq("EQP", FROM, TO, deadline()), ReadStatus.OUT_OF_RETENTION, List.of("retention"), gap, null);
        effective(Source.BUSINESS, TO.minusMillis(1));
        assertEquals(ReadStatus.PARTIAL, service.readCommLogs("EQP", FROM, TO, deadline()).status());
        effective(Source.BUSINESS, TO);
        logs(Source.GATEWAY, FROM.plusSeconds(1));
        assertResult(service.readCommLogs("EQP", FROM, TO, deadline()), ReadStatus.PARTIAL, List.of("retention"), gap, null);
    }

    @ParameterizedTest
    @EnumSource(Source.class)
    void oneUnreadableSourceLeavesTheWholePeriodUnconfirmed(Source failed) {
        Source other = Source.values()[1 - failed.ordinal()];
        logs(other, FROM.plusSeconds(1));
        when(redis.readCommLogs(eq(failed), anyString(), any(), any(), any())).thenThrow(new SourceReadException(new IllegalStateException()));
        when(redis.readDlq(eq(failed), any())).thenThrow(new SourceReadException(new IllegalStateException()));
        var gap = List.of(new Range(FROM, TO));
        var logs = service.readCommLogs("EQP", FROM, TO, deadline());
        assertResult(logs, ReadStatus.PARTIAL, List.of(failed.value()), gap, null);
        assertEquals(1, logs.items().size());
        assertResult(service.readDlq("EQP", FROM, TO, deadline()), ReadStatus.PARTIAL, List.of(failed.value()), gap, null);
    }

    @ParameterizedTest
    @EnumSource(Source.class)
    void oneSourceWithoutPolicyKeepsCompletenessUnverified(Source silent) {
        when(redis.readRetentionPolicy(eq(silent), any())).thenReturn(Optional.empty());
        when(redis.readCommLogRetention(eq(silent), anyString(), any())).thenReturn(Optional.empty());
        assertResult(service.readCommLogs("EQP", FROM, TO, deadline()), ReadStatus.PARTIAL, List.of("completeness"), List.of(), null);
        assertResult(service.readDlq("EQP", FROM, TO, deadline()), ReadStatus.PARTIAL, List.of("completeness"), List.of(), null);
    }

    @Test
    void futureEndIsReadOnlyUpToTheStartOfReading() {
        Instant before = Instant.now();
        var result = service.readCommLogs("EQP", FROM, before.plusSeconds(3600), deadline());
        assertEquals(ReadStatus.EMPTY, result.status());
        var end = org.mockito.ArgumentCaptor.forClass(Instant.class);
        verify(redis, times(2)).readCommLogs(any(), anyString(), eq(FROM), end.capture(), any());
        for (Instant value : end.getAllValues()) {
            assertFalse(value.isAfter(Instant.now()));
            assertFalse(value.isBefore(before.minusMillis(1)));
        }
        assertEquals(end.getAllValues().getFirst(), end.getAllValues().getLast());
        assertEquals(ReadStatus.EMPTY, service.readDlq("EQP", before.plusSeconds(60), before.plusSeconds(120), deadline()).status());
    }

    @Test
    void ninetyNineRowsFitWithTheSummaryAndTheHundredthIsReportedAsCut() {
        logs(Source.GATEWAY, descending(99));
        assertResult(service.readCommLogs("EQP", FROM, TO, deadline()), ReadStatus.SUCCESS, List.of(), List.of(),
                new Total(99, FROM, FROM.plusSeconds(98)));
        logs(Source.GATEWAY, descending(100));
        var cut = service.readCommLogs("EQP", FROM, TO, deadline());
        assertResult(cut, ReadStatus.PARTIAL, List.of("itemLimit"), List.of(new Range(FROM, FROM.plusMillis(1))),
                new Total(100, FROM, FROM.plusSeconds(99)));
        assertEquals(99, cut.items().size());
        verify(redis, never()).readCommLogSpan(any(), anyString(), any(), any(), any());
    }

    @Test
    void moreRowsThanReadAreCountedBySpanAndCombinedWithTheOtherSource() {
        logs(Source.GATEWAY, descending(101));
        when(redis.readCommLogSpan(eq(Source.GATEWAY), eq("EQP"), eq(FROM), eq(TO), any()))
                .thenReturn(new CommLogSpan(4_000, FROM));
        logs(Source.BUSINESS, FROM.plusSeconds(500));
        var result = service.readCommLogs("EQP", FROM, TO, deadline());
        // 최신 99건은 Business 1건과 Gateway의 100초~3초이며, 2초까지는 내보내지 못했습니다.
        assertResult(result, ReadStatus.PARTIAL, List.of("itemLimit"), List.of(new Range(FROM, FROM.plusSeconds(2).plusMillis(1))),
                new Total(4_001, FROM, FROM.plusSeconds(500)));
        assertEquals(99, result.items().size());
        assertEquals(FROM.plusSeconds(3), result.items().getLast().time());
    }

    @Test
    void cutRowsInAnIncompletePeriodHaveNoTotalAndOneCombinedGap() {
        effective(Source.GATEWAY, FROM.plusSeconds(50));
        logs(Source.GATEWAY, descending(101));
        when(redis.readCommLogSpan(any(), anyString(), any(), any(), any())).thenReturn(new CommLogSpan(101, FROM));
        var result = service.readCommLogs("EQP", FROM, TO, deadline());
        assertResult(result, ReadStatus.PARTIAL, List.of("retention", "itemLimit"), List.of(new Range(FROM, FROM.plusSeconds(50))), null);
        assertEquals(100, result.items().size());
    }

    @Test
    void rowsWithoutAnIdentityAreReportedInsteadOfSilentlyDropped() {
        var unknown = new CommLogFact(Source.GATEWAY, "key", 0, FROM.plusSeconds(7).toEpochMilli(), "RECV", "S1F1");
        when(redis.readCommLogs(eq(Source.GATEWAY), anyString(), any(), any(), any())).thenReturn(List.of(unknown, log(1, FROM)));
        var gap = List.of(new Range(FROM.plusSeconds(7), FROM.plusSeconds(7).plusMillis(1)));
        var logs = service.readCommLogs("EQP", FROM, TO, deadline());
        assertResult(logs, ReadStatus.PARTIAL, List.of("unidentifiedRows"), gap, null);
        assertEquals(1, logs.items().size());

        when(redis.readDlq(eq(Source.GATEWAY), any())).thenReturn(List.of(dlq(" ", FROM.plusSeconds(7))));
        var dlq = service.readDlq("EQP", FROM, TO, deadline());
        assertResult(dlq, ReadStatus.PARTIAL, List.of("unidentifiedRows"), gap, null);
        assertTrue(dlq.items().isEmpty());
    }

    @Test
    void unknownTimeOrEquipmentPreventsConfirmationEvenWithPolicies() {
        when(redis.readDlq(eq(Source.GATEWAY), any())).thenReturn(List.of(dlq("a", Instant.EPOCH), dlq("b", FROM)));
        assertResult(service.readDlq("EQP", FROM, TO, deadline()), ReadStatus.PARTIAL, List.of("unknownOccurredAt"), List.of(), null);
        when(redis.readDlq(eq(Source.GATEWAY), any())).thenReturn(List.of(new DlqFact(Source.GATEWAY, "k", 0,
                new GatewayEntry("id", null, null, null, null, null, null, null, FROM.toEpochMilli(), null, 0, 0, null, null))));
        assertResult(service.readDlq("EQP", FROM, TO, deadline()), ReadStatus.PARTIAL, List.of("eqpId"), List.of(), null);
    }

    @Test
    void unboundedDeadLetterReadCannotBeConfirmedBeyondRetention() {
        when(redis.readDlq(eq(Source.GATEWAY), any())).thenReturn(List.of(dlq("a", FROM)));
        var result = service.readDlq("EQP", null, null, deadline());
        assertResult(result, ReadStatus.PARTIAL, List.of("retention"), List.of(), null);
        assertEquals(1, result.items().size());
    }

    @Test
    void policyIsReadAfterRowsSoExpiryDuringTheReadIsNotHidden() {
        service.readDlq("EQP", FROM, TO, deadline());
        service.readCommLogs("EQP", FROM, TO, deadline());
        var order = inOrder(redis);
        for (Source source : Source.values()) {
            order.verify(redis).readDlq(eq(source), any());
            order.verify(redis).readRetentionPolicy(eq(source), any());
        }
        for (Source source : Source.values()) {
            order.verify(redis).readCommLogs(eq(source), anyString(), any(), any(), any());
            order.verify(redis).readCommLogRetention(eq(source), anyString(), any());
        }
    }

    private void effective(Source source, Instant from) {
        var policy = policy(LONG_HOURS, from, 0, from);
        when(redis.readRetentionPolicy(eq(source), any())).thenReturn(Optional.of(policy));
        when(redis.readCommLogRetention(eq(source), anyString(), any())).thenReturn(Optional.of(new CommLogRetention(policy, null)));
    }

    private void logs(Source source, Instant... newestFirst) {
        var rows = new ArrayList<CommLogFact>();
        for (Instant time : newestFirst) {
            rows.add(new CommLogFact(source, "key", rows.size(), time.toEpochMilli(), "RECV", "S1F1", "본문",
                    "comm:" + source.value() + ":" + rows.size()));
        }
        when(redis.readCommLogs(eq(source), anyString(), any(), any(), any())).thenReturn(rows);
    }

    /** FROM부터 1초 간격의 기록을 최신순으로 만듭니다. */
    private static Instant[] descending(int count) {
        var times = new Instant[count];
        for (int i = 0; i < count; i++) times[i] = FROM.plusSeconds(count - 1L - i);
        return times;
    }

    private static void assertResult(ReadResult<?> result, ReadStatus status, List<String> missing, List<Range> ranges, Total total) {
        assertEquals(status, result.status());
        assertEquals(missing, result.missingFields());
        assertEquals(ranges, result.missingRanges());
        assertEquals(total, result.total());
    }

    private static RetentionPolicy policy(long hours, Instant commLogFrom, long ttl, Instant dlqFrom) {
        return new RetentionPolicy(hours, 5000, commLogFrom, ttl, dlqFrom);
    }
    private static CommLogFact log(int order, Instant time) {
        return new CommLogFact(Source.GATEWAY, "key", order, time.toEpochMilli(), "RECV", "S1F1", null, "comm:gateway:" + order);
    }
    private static DlqFact dlq(String id, Instant time) {
        return new DlqFact(Source.GATEWAY, "key-" + id, 0, new GatewayEntry(id, "EQP", null, null, null, null, null, null,
                time.toEpochMilli(), null, 0, 0, null, null));
    }
    private static Instant deadline() { return Instant.now().plusSeconds(30); }
}
