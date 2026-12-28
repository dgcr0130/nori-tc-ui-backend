package com.nori.tc.ui.core.ai;

import com.nori.tc.ui.core.ai.TcAiReadPort.EquipmentFacts;
import com.nori.tc.ui.core.ai.TcAiReadPort.Lot;
import com.nori.tc.ui.core.ai.TcAiReadPort.ModelFacts;
import com.nori.tc.ui.core.ai.TcAiReadPort.Work;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.CommLogFact;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.CommLogRetention;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.CommLogSpan;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.DlqFact;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.ReadBudget;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.ReadResult;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.ReadStatus;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.ReadTimeoutException;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.RetentionPolicy;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.Source;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.SourceReadException;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Range;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Total;
import com.nori.tc.ui.core.port.db.EqpQueryPort.EqpRuntimeStateView;
import com.nori.tc.ui.domain.eqp.UiEqp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import static com.nori.tc.ui.core.ai.TcAiRedisFacts.COMM_LOG_READ_LIMIT;
import static com.nori.tc.ui.core.ai.TcAiRedisFacts.COMPLETENESS;
import static com.nori.tc.ui.core.ai.TcAiRedisFacts.MAX_ITEMS;

/** 전체 작업에서 현재 LOT를 판정하며 저장소 장애를 정상 부재로 바꾸지 않습니다. */
@ConditionalOnProperty(name = "nori.ai.integration.enabled", havingValue = "true")
public class TcAiReadService {
    private static final Set<String> ENDED_STATES = Set.of("end", "completed", "closed");
    private final TcAiReadPort readPort;
    private final TcAiReadPort.RedisReads redisReads;

    public TcAiReadService(final TcAiReadPort readPort, final TcAiReadPort.RedisReads redisReads) {
        this.readPort = Objects.requireNonNull(readPort);
        this.redisReads = Objects.requireNonNull(redisReads);
    }

    /** 실패 메시지는 만료되거나 화면에서 지워질 수 있으므로 "지금 남아 있는 것"을 읽습니다. 기간이 없으면 전부 읽습니다. */
    public ReadResult<DlqFact> readDlq(final String eqp, final Instant from, final Instant to,
                                      final Instant deadline) {
        ReadBudget budget = new ReadBudget(deadline);
        Coverage coverage = new Coverage(from, to);
        List<DlqFact> items = new ArrayList<>();
        try {
            for (Source source : Source.values()) {
                budget.check();
                List<DlqFact> facts;
                Optional<RetentionPolicy> policy;
                try {
                    facts = redisReads.readDlq(source, budget);
                    // 행을 읽은 뒤의 정책과 시각으로 따져야 읽는 동안 만료된 구간을 빠짐없다고 하지 않습니다.
                    policy = redisReads.readRetentionPolicy(source, budget);
                } catch (SourceReadException failure) { coverage.failed(source); continue; }
                coverage.read(policy.map(value -> value.dlqCompleteFrom(Instant.now())));
                for (DlqFact fact : facts) {
                    budget.check();
                    String equipment = fact.entry().equipment();
                    boolean unknownEqp = eqp != null && (equipment == null || equipment.isBlank());
                    // 귀속이 확인된 다른 설비는 이 조회의 시각 누락 근거가 아닙니다.
                    if (eqp != null && !unknownEqp && !eqp.equals(equipment)) continue;
                    boolean unknownTime = from != null && fact.time() == null;
                    coverage.unknownEqp |= unknownEqp;
                    coverage.unknownTime |= unknownTime;
                    if (unknownEqp || unknownTime || !coverage.contains(fact.time())) continue;
                    // 식별자가 없는 행은 참조를 만들 수 없어 내보내지 못합니다.
                    if (fact.publicRef() == null) coverage.unidentified(fact.time());
                    else items.add(fact);
                }
            }
            budget.check();
            items.sort(Comparator.comparing(DlqFact::time, Comparator.nullsLast(Comparator.reverseOrder()))
                    .thenComparing(DlqFact::source).thenComparingInt(DlqFact::readOrder));
            budget.check();
            Total total = items.isEmpty() || !coverage.complete() ? null
                    : new Total(items.size(), items.getLast().time(), items.getFirst().time());
            return coverage.result(items, total);
        } catch (ReadTimeoutException timeout) {
            return new ReadResult<>(ReadStatus.TIMEOUT, List.of());
        }
    }

    public ReadResult<CommLogFact> readCommLogs(final String eqp, final Instant from, final Instant to,
                                               final Instant deadline) {
        ReadBudget budget = new ReadBudget(deadline);
        Coverage coverage = new Coverage(from, to);
        List<CommLogFact> items = new ArrayList<>();
        long count = 0;
        Instant first = null;
        Instant unreadUntil = null;
        try {
            for (Source source : Source.values()) {
                budget.check();
                List<CommLogFact> facts;
                CommLogSpan span;
                Optional<CommLogRetention> retention;
                try {
                    facts = redisReads.readCommLogs(source, eqp, from, coverage.end, budget);
                    // 상한보다 적게 읽혔으면 구간을 다 읽은 것이므로 행에서 바로 셉니다.
                    span = facts.size() < COMM_LOG_READ_LIMIT
                            ? new CommLogSpan(facts.size(), facts.isEmpty() ? null : facts.getLast().time())
                            : redisReads.readCommLogSpan(source, eqp, from, coverage.end, budget);
                    // 보관 상태를 마지막에 읽어야 앞의 읽기 사이에 지워진 구간을 빠짐없다고 하지 않습니다.
                    retention = redisReads.readCommLogRetention(source, eqp, budget);
                } catch (SourceReadException failure) { coverage.failed(source); continue; }
                coverage.read(retention.map(value -> value.completeFrom(Instant.now())));
                count += span.count();
                if (span.first() != null && (first == null || span.first().isBefore(first))) first = span.first();
                if (facts.size() == COMM_LOG_READ_LIMIT) {
                    Instant until = facts.getLast().time().plusMillis(1);
                    if (unreadUntil == null || until.isAfter(unreadUntil)) unreadUntil = until;
                }
                for (CommLogFact fact : facts) {
                    budget.check();
                    // 저장 위치와 본문의 설비나 시각이 다른 행은 이 설비의 기록이라고 말할 수 없습니다.
                    if (!coverage.contains(fact.time())) coverage.unidentified(null);
                    else if (fact.publicRef() == null) coverage.unidentified(fact.time());
                    else items.add(fact);
                }
            }
            budget.check();
            items.sort(Comparator.comparing(CommLogFact::time).reversed()
                    .thenComparing(CommLogFact::source).thenComparingInt(CommLogFact::readOrder));
            budget.check();
            Total total = items.isEmpty() || !coverage.complete() ? null
                    : new Total(count, first, items.getFirst().time());
            // 총계가 있으면 요약 항목이 응답의 한 자리를 씁니다.
            int limit = total == null ? MAX_ITEMS : MAX_ITEMS - 1;
            if (items.size() > limit) {
                unreadUntil = items.get(limit).time().plusMillis(1);
                items = items.subList(0, limit);
            }
            if (unreadUntil != null) coverage.limited(total == null ? from : first, unreadUntil);
            return coverage.result(items, total);
        } catch (ReadTimeoutException timeout) {
            return new ReadResult<>(ReadStatus.TIMEOUT, List.of());
        }
    }

    /** 요청 구간에서 확인하지 못한 것을 원천별로 모아 결과 상태와 누락 구간을 정합니다. */
    private static final class Coverage {
        private final Instant from;
        /** 읽는 동안 새로 쌓인 기록이 건수에 섞이지 않도록 읽기 시작 시각에서 끊습니다. */
        private final Instant end;
        private final List<String> failed = new ArrayList<>();
        private final List<Range> ranges = new ArrayList<>();
        private boolean unknownEqp;
        private boolean unknownTime;
        private boolean unidentified;
        private boolean beyondRetention;
        private boolean unverified;
        private boolean limited;
        /** 요청 구간의 일부라도 보관 구간에 들었거나, 들었는지 모르는 원천이 있습니다. */
        private boolean retained;

        private Coverage(final Instant from, final Instant to) {
            this.from = from;
            this.end = to == null ? null : earlier(to, Instant.now().truncatedTo(ChronoUnit.MILLIS));
        }

        private boolean contains(final Instant time) {
            return from == null || !time.isBefore(from) && time.isBefore(end);
        }

        private void failed(final Source source) {
            failed.add(source.value());
            if (from != null) missing(from, end);
        }

        /** @param completeFrom 원천의 기록이 빠짐없이 남아 있는 구간의 시작이며, 정책을 모르면 비어 있습니다. */
        private void read(final Optional<Instant> completeFrom) {
            if (completeFrom.isEmpty()) {
                unverified = true;
                retained = true;
            } else if (from == null) {
                beyondRetention = true;
                retained = true;
            } else {
                Instant start = completeFrom.get();
                beyondRetention |= missing(from, earlier(start, end));
                retained |= start.isBefore(end);
            }
        }

        private void unidentified(final Instant time) {
            unidentified = true;
            if (time != null && from != null) missing(time, earlier(time.plusMillis(1), end));
        }

        private void limited(final Instant start, final Instant until) {
            limited = true;
            missing(start, earlier(until, end));
        }

        private boolean missing(final Instant start, final Instant until) {
            if (!start.isBefore(until)) return false;
            ranges.add(new Range(start, until));
            return true;
        }

        private boolean complete() {
            return failed.isEmpty() && !unknownEqp && !unknownTime && !unidentified && !beyondRetention && !unverified;
        }

        private <T> ReadResult<T> result(final List<T> items, final Total total) {
            if (failed.size() == Source.values().length) return new ReadResult<>(ReadStatus.SOURCE_UNAVAILABLE, failed);
            List<String> missing = new ArrayList<>(failed);
            if (unknownEqp) missing.add("eqpId");
            // 브로커는 계약 필드의 마지막 이름과 같은 사유를 보면 그 필드 값을 버리므로 occurredAt을 쓰지 않습니다.
            if (unknownTime) missing.add("unknownOccurredAt");
            if (unidentified) missing.add("unidentifiedRows");
            if (beyondRetention) missing.add("retention");
            if (unverified) missing.add(COMPLETENESS);
            if (limited) missing.add(TcAiSourceResult.ITEM_LIMIT);
            ReadStatus status;
            if (missing.isEmpty()) status = items.isEmpty() ? ReadStatus.EMPTY : ReadStatus.SUCCESS;
            else if (items.isEmpty() && !retained && missing.equals(List.of("retention"))) status = ReadStatus.OUT_OF_RETENTION;
            else status = ReadStatus.PARTIAL;
            return new ReadResult<>(status, items, missing, merged(), total);
        }

        /** 원천마다 겹치는 구간을 합쳐 같은 구간을 두 번 알리지 않습니다. */
        private List<Range> merged() {
            List<Range> result = new ArrayList<>();
            for (Range range : ranges.stream().sorted(Comparator.comparing(Range::from)).toList()) {
                if (result.isEmpty() || range.from().isAfter(result.getLast().to())) result.add(range);
                else if (range.to().isAfter(result.getLast().to())) {
                    result.set(result.size() - 1, new Range(result.getLast().from(), range.to()));
                }
            }
            return result;
        }

        private static Instant earlier(final Instant left, final Instant right) { return left.isBefore(right) ? left : right; }
    }

    public SnapshotResult readOperationalSnapshot(final String eqpId) {
        var facts = readPort.readEquipment(eqpId);
        if (facts.isEmpty()) return new SnapshotResult(Status.EMPTY, null, List.of());
        return snapshot(facts.get());
    }

    /** @param resource 설비 ID 또는 모델 이름 */
    public List<ModelFacts> readModels(final String resource) {
        return readPort.readModels(resource);
    }

    public ConnectionResult readConnectionState(final String eqpId) {
        var runtime = readPort.readConnection(eqpId);
        if (runtime.isEmpty()) return new ConnectionResult(Status.EMPTY, null, List.of());
        String state = runtime.get().connectionState();
        boolean known = state != null && !state.isBlank() && !"UNKNOWN".equalsIgnoreCase(state.trim());
        return new ConnectionResult(known ? Status.SUCCESS : Status.PARTIAL, runtime.get(),
                known ? List.of() : List.of("connectionState"));
    }

    /** 외부 인자로 라인 키를 받지 않고 이번 지정 설비의 실제 관계만 조회합니다. */
    public RegistrationLine readRegistrationLine(final UiEqp eqp) {
        if (eqp.lineKey() <= 0) return new RegistrationLine(LineStatus.UNASSIGNED, null);
        return readPort.readLine(eqp.lineKey())
                .map(line -> new RegistrationLine(LineStatus.RESOLVED, line))
                .orElseGet(() -> new RegistrationLine(LineStatus.NOT_FOUND, null));
    }

    public enum LineStatus { RESOLVED, UNASSIGNED, NOT_FOUND }
    public record RegistrationLine(LineStatus status, TcAiReadPort.LineFacts line) {}
    public record ConnectionResult(Status status, EqpRuntimeStateView runtimeState, List<String> missingFields) {
        public ConnectionResult { missingFields = List.copyOf(missingFields); }
    }

    private SnapshotResult snapshot(final EquipmentFacts facts) {
        List<Work> activeWorks = facts.works().stream()
                .filter(work -> "start".equals(work.workState()) && work.endTime() == null)
                .sorted(Comparator.comparingLong(Work::workKey))
                .map(work -> new Work(work.workKey(), work.eqpKey(), work.workId(), work.operatorId(),
                        work.stepSeq(), work.workState(), work.startTime(), work.endTime(), work.mesMessage(),
                        work.createdAt(), work.updatedAt(), work.lots().stream()
                                .sorted(Comparator.comparingLong(Lot::workLotKey)).toList()))
                .toList();
        List<Lot> candidates = activeWorks.stream().flatMap(work -> work.lots().stream()).toList();
        LotStatus lotStatus;
        if (candidates.size() > 1) lotStatus = LotStatus.MULTI;
        else if (candidates.size() == 1) lotStatus = LotStatus.ACTIVE;
        else if (!facts.works().isEmpty() && facts.works().stream()
                .allMatch(work -> ENDED_STATES.contains(work.workState() == null ? "" : work.workState()))) {
            lotStatus = LotStatus.ENDED;
        } else lotStatus = LotStatus.UNKNOWN;
        Status status = switch (lotStatus) {
            case MULTI -> Status.CONFLICT;
            case UNKNOWN -> Status.PARTIAL;
            case ACTIVE, ENDED -> Status.SUCCESS;
        };
        EqpRuntimeStateView runtime = facts.runtimeState() == null
                ? new EqpRuntimeStateView(null, null, null, null) : facts.runtimeState();
        var value = new OperationalSnapshot(facts.eqp(), runtime, activeWorks, lotStatus,
                lotStatus == LotStatus.ACTIVE ? candidates.getFirst() : null);
        return new SnapshotResult(status, value, lotStatus == LotStatus.UNKNOWN ? List.of("currentLot") : List.of());
    }

    public enum Status { SUCCESS, EMPTY, PARTIAL, CONFLICT }
    public enum LotStatus { ACTIVE, MULTI, ENDED, UNKNOWN }
    public record OperationalSnapshot(UiEqp eqp, EqpRuntimeStateView runtimeState, List<Work> activeWorks,
                                      LotStatus lotStatus, Lot currentLot) {
        public OperationalSnapshot { activeWorks = List.copyOf(activeWorks); }
    }
    public record SnapshotResult(Status status, OperationalSnapshot snapshot, List<String> missingFields) {
        public SnapshotResult { missingFields = List.copyOf(missingFields); }
    }
}
