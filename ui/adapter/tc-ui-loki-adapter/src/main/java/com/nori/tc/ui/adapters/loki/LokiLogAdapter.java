package com.nori.tc.ui.adapters.loki;

import com.nori.tc.ui.adapters.loki.LokiLogFormat.Trace;
import com.nori.tc.ui.core.ai.source.TcAiLogPort;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Range;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Status;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Total;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.SequencedSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.function.Predicate;

/** 서비스 로그를 로그 저장소(Loki)에서 읽습니다. */
public final class LokiLogAdapter implements TcAiLogPort, AutoCloseable {
    private static final int ERROR_LIMIT = 500;
    private static final int LINE_LIMIT = 100;
    private static final int PARALLEL_READS = 8;
    /** 읽은 것을 돌려줄 시간입니다. 기한을 넘겨 돌려준 결과는 호출자가 버립니다. */
    private static final Duration RETURN_MARGIN = Duration.ofMillis(500);
    /** 예외 줄은 머리 줄과 한 번에 출력되므로 머리 줄 뒤 이만큼만 읽습니다. */
    private static final long TRACE_SPAN = Duration.ofSeconds(1).toNanos();
    /** 이보다 가까운 머리 줄들은 예외 줄을 한 번의 조회로 읽습니다. */
    private static final long TRACE_JOIN = Duration.ofMinutes(5).toNanos();
    /** 원천 결과가 받는 누락 구간의 최대 수입니다. */
    private static final int MAX_RANGES = 90;

    private final LokiClient client;
    private final Duration retention;
    private final Clock clock;

    public LokiLogAdapter(final String baseUrl, final String namespace, final Duration retention,
                          final Duration requestTimeout, final Clock clock) {
        this.client = new LokiClient(baseUrl, namespace, requestTimeout, clock);
        this.retention = retention;
        this.clock = clock;
    }

    @Override
    public TcAiSourceResult<Entry> errors(final SequencedSet<String> services, final Instant from, final Instant to,
                                          final Instant deadline) {
        return within(services, from, to, deadline, LokiLogFormat::errorFilter, (request, reads, pool) -> {
            all(pool, reads, read -> read.collect(ERROR_LIMIT + 1, line -> true));
            var rows = newestFirst(reads);
            var kept = keep(rows, ERROR_LIMIT, request);
            var traces = readTraces(kept, request, pool);
            if (!request.complete(reads)) return request.result(reads, kept, traces, null);
            // 상한을 넘으면 나머지는 본문 없이 끝까지 세어 정확한 총계를 냅니다.
            all(pool, reads, read -> read.countRest(line -> true));
            Total total = rows.isEmpty() || !request.complete(reads) ? null
                    : new Total(reads.stream().mapToLong(read -> read.count).sum(),
                            LokiLine.instant(reads.stream().mapToLong(read -> read.first).min().orElseThrow()),
                            rows.getFirst().line().time());
            return request.result(reads, kept, traces, total);
        });
    }

    @Override
    public TcAiSourceResult<Entry> service(final SequencedSet<String> services, final Instant from, final Instant to,
                                           final Instant deadline) {
        return within(services, from, to, deadline, LokiLogFormat::serviceFilter, (request, reads, pool) -> {
            all(pool, reads, read -> read.collect(LINE_LIMIT + 1, line -> !line.text().isBlank()
                    && (read.scan.service().equals(LokiLogFormat.FRONT) || !LokiLogFormat.isTrace(line))));
            var kept = keep(newestFirst(reads), LINE_LIMIT, request);
            var traces = new HashMap<Row, Trace>();
            for (var read : reads) {
                LokiLogFormat.traces(read.lines, read.scan.gaps()).forEach((line, trace) -> traces.put(new Row(read.scan.service(), line), trace));
            }
            return request.result(reads, kept, traces, null);
        });
    }

    @Override
    public TcAiSourceResult<Entry> equipment(final String eqpId, final Instant from, final Instant to, final Instant deadline) {
        return within(servers(), from, to, deadline, service -> LokiLogFormat.equipmentFilter(eqpId), (request, reads, pool) -> {
            all(pool, reads, read -> read.collect(LINE_LIMIT + 1, line -> true));
            var kept = keep(newestFirst(reads), LINE_LIMIT, request);
            var traces = readTraces(kept, request, pool);
            // 설비 ID가 예외 줄에도 있으면 그 줄은 이미 머리 줄에 붙어 있습니다.
            var attached = new HashSet<Row>();
            for (var row : kept) {
                var trace = traces.get(row);
                if (trace != null) trace.lines().forEach(line -> attached.add(new Row(row.service(), line)));
            }
            return request.result(reads, kept.stream().filter(row -> !attached.contains(row)).toList(), traces, null);
        });
    }

    @Override
    public TcAiSourceResult<Entry> searchErrors(final SequencedSet<String> services, final List<String> words, final Instant from,
                                                final Instant to, final Instant deadline) {
        return search(services, LogSearch.errors(words), ERROR_LIMIT, from, to, deadline);
    }

    @Override
    public TcAiSourceResult<Entry> searchService(final SequencedSet<String> services, final List<String> words, final Instant from,
                                                 final Instant to, final Instant deadline) {
        return search(services, LogSearch.service(words), LINE_LIMIT, from, to, deadline);
    }

    @Override
    public TcAiSourceResult<Entry> searchEquipment(final String eqpId, final List<String> words, final Instant from, final Instant to,
                                                   final Instant deadline) {
        return search(servers(), LogSearch.equipment(eqpId, words), LINE_LIMIT, from, to, deadline);
    }

    /**
     * 예외 줄 없이도 맞는 줄과, 예외 줄이 있어야 맞는 줄을 따로 찾아 합칩니다. 둘은 겹치지 않으므로 더하면 전체 건수입니다.
     */
    private TcAiSourceResult<Entry> search(final Collection<String> services, final LogSearch search, final int limit,
                                           final Instant from, final Instant to, final Instant deadline) {
        return within(services, from, to, deadline, search::lineFilter, (request, reads, pool) -> {
            all(pool, reads, read -> read.find(limit + 1, line -> alone(search, read.scan.service(), line)));
            var rows = new ArrayList<>(newestFirst(reads));
            // 오래 걸리는 나머지를 읽다 기한이 지나도 보여 줄 줄의 예외는 붙어 있도록 먼저 읽습니다.
            var traces = readTraces(rows.subList(0, Math.min(limit, rows.size())), request, pool);
            all(pool, reads, read -> read.countRest(line -> alone(search, read.scan.service(), line)));
            var joined = readJoined(search, reads, request, pool);
            joined.forEach(found -> {
                rows.add(found.row());
                if (found.trace() != null) traces.put(found.row(), found.trace());
            });
            rows.sort(NEWEST_FIRST);
            var kept = keep(rows, limit, request);
            Total total = rows.isEmpty() || !request.complete(reads) ? null
                    : new Total(reads.stream().mapToLong(read -> read.count).sum() + joined.size(),
                            LokiLine.instant(Math.min(reads.stream().mapToLong(read -> read.first).min().orElseThrow(),
                                    rows.getLast().line().nanos())),
                            rows.getFirst().line().time());
            return request.result(reads, kept, traces, total);
        });
    }

    /** 예외 줄 없이도 맞는 줄입니다. 딸린 예외 줄은 혼자서 항목이 되지 않습니다. */
    private static boolean alone(final LogSearch search, final String service, final LokiLine line) {
        return (service.equals(LokiLogFormat.FRONT) || !LokiLogFormat.isTrace(line)) && search.matches(service, line, null);
    }

    /** 예외 줄이 있어야 맞는 머리 줄입니다. 머리 줄을 찾지 못한 예외 줄이면 trace가 null입니다. */
    private record Joined(Row row, Trace trace) {}

    /** 찾는 말이 하나라도 든 예외 줄을 모두 찾아, 그 머리 줄과 예외 줄을 다시 읽어 함께 맞춰 봅니다. */
    private List<Joined> readJoined(final LogSearch search, final List<ServiceRead> reads, final Request request,
                                    final ExecutorService pool) throws InterruptedException {
        var hits = reads.stream().map(read -> read.scan.service()).filter(service -> !service.equals(LokiLogFormat.FRONT))
                .map(service -> new ServiceRead(new LokiScan(client, service, search.traceFilter(), request.from, request.to, request.stop)))
                .toList();
        all(pool, hits, read -> read.find(Integer.MAX_VALUE, line -> true));
        var around = new ArrayList<ServiceRead>();
        for (var hit : hits) {
            request.missExceptionLines(hit);
            around.addAll(traceReads(hit.scan.service(), hit.rows.reversed().stream().map(line -> line.nanos()).toList(), TRACE_SPAN - 1, request));
        }
        var found = new HashMap<ServiceRead, List<Joined>>();
        around.forEach(read -> found.put(read, new ArrayList<>()));
        all(pool, around, read -> {
            read.collect(Integer.MAX_VALUE, line -> false);
            joined(search, read, request, found.get(read));
            read.lines.clear();
        });
        around.forEach(request::missExceptionLines);
        return around.stream().flatMap(read -> found.get(read).stream()).toList();
    }

    private static void joined(final LogSearch search, final ServiceRead read, final Request request, final List<Joined> found) {
        String service = read.scan.service();
        var traces = LokiLogFormat.traces(read.lines, read.scan.gaps());
        var headed = new HashSet<String>();
        for (var line : read.lines.reversed()) {
            var trace = traces.get(line);
            if (trace != null) {
                headed.add(line.pod());
                if (!search.matches(service, line, null) && search.matches(service, line, trace)) {
                    found.add(new Joined(new Row(service, line), trace));
                }
            } else if (!headed.contains(line.pod()) && read.scan.gaps().isEmpty() && line.nanos() - request.from >= TRACE_SPAN
                    && search.matches(service, line, null)) {
                // 구간 맨 앞의 예외 줄은 구간 밖에서 난 사건의 것이므로 넣지 않습니다.
                found.add(new Joined(new Row(service, line), null));
            }
        }
    }

    @Override
    public void close() {
        client.close();
    }

    private static SequencedSet<String> servers() {
        var servers = new LinkedHashSet<>(TcAiPublicTool.SERVICES);
        servers.remove(LokiLogFormat.FRONT);
        return servers;
    }

    private record Row(String service, LokiLine line) {}

    private static final Comparator<Row> NEWEST_FIRST = Comparator.comparingLong((Row row) -> row.line().nanos()).reversed();

    @FunctionalInterface
    private interface Reading {
        TcAiSourceResult<Entry> read(Request request, List<ServiceRead> reads, ExecutorService pool) throws InterruptedException;
    }

    @FunctionalInterface
    private interface Step<T> {
        void run(T target) throws InterruptedException;
    }

    /** 보관 기간과 현재 시각으로 읽을 구간을 정하고, 서비스마다 따로 읽을 준비를 합니다. */
    private TcAiSourceResult<Entry> within(final Collection<String> services, final Instant from, final Instant to,
            final Instant deadline, final Function<String, String> filter, final Reading reading) {
        Instant now = clock.instant();
        Instant end = to.isAfter(now) ? now : to;
        if (!from.isBefore(end)) return empty(Status.EMPTY);
        Instant oldest = now.minus(retention);
        if (!end.isAfter(oldest)) {
            return new TcAiSourceResult<>(Status.OUT_OF_RETENTION, List.of(), List.of(), List.of(new Range(from, end)));
        }
        if (!now.isBefore(deadline)) return empty(Status.TIMEOUT);
        Duration tenth = Duration.between(now, deadline).dividedBy(10);
        Instant stop = deadline.minus(tenth.compareTo(RETURN_MARGIN) < 0 ? tenth : RETURN_MARGIN);
        var request = new Request(LokiLine.nanos(from.isBefore(oldest) ? oldest : from), LokiLine.nanos(end), stop);
        if (from.isBefore(oldest)) request.miss("retention", from, oldest);
        var reads = services.stream().map(service -> new ServiceRead(
                new LokiScan(client, service, filter.apply(service), request.from, request.to, stop))).toList();
        try (var pool = Executors.newFixedThreadPool(PARALLEL_READS, Thread.ofVirtual().factory())) {
            return reading.read(request, reads, pool);
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            return empty(Status.TIMEOUT);
        }
    }

    private static <T> void all(final ExecutorService pool, final List<T> targets, final Step<T> step) throws InterruptedException {
        var tasks = targets.stream().map(target -> (Callable<Void>) () -> {
            step.run(target);
            return null;
        }).toList();
        for (var task : pool.invokeAll(tasks)) {
            try { task.get(); }
            catch (ExecutionException failed) { throw new IllegalStateException("로그를 읽는 중 오류가 발생했습니다.", failed.getCause()); }
        }
    }

    /** 여러 서비스를 합친 최신순입니다. 같은 시각이면 서비스 순서를 따릅니다. */
    private static List<Row> newestFirst(final List<ServiceRead> reads) {
        return reads.stream().flatMap(read -> read.rows.stream().map(line -> new Row(read.scan.service(), line)))
                .sorted(NEWEST_FIRST).toList();
    }

    /** 상한까지만 남깁니다. 서비스마다 상한보다 하나 더 읽었으므로 뺀 줄보다 최신인 줄은 모두 읽은 것입니다. */
    private static List<Row> keep(final List<Row> rows, final int limit, final Request request) {
        if (rows.size() <= limit) return rows;
        request.missLines(TcAiSourceResult.ITEM_LIMIT, request.from, rows.get(limit).line().nanos() + 1);
        return rows.subList(0, limit);
    }

    /** 머리 줄마다 바로 뒤의 예외 줄을 읽습니다. 읽지 못하면 예외가 없다고 보이지 않도록 누락으로 남깁니다. */
    private Map<Row, Trace> readTraces(final List<Row> rows, final Request request, final ExecutorService pool)
            throws InterruptedException {
        var headsByService = new HashMap<String, List<Long>>();
        for (var row : rows.reversed()) {
            if (!row.service().equals(LokiLogFormat.FRONT) && LokiLogFormat.isHead(row.line())) {
                headsByService.computeIfAbsent(row.service(), service -> new ArrayList<>()).add(row.line().nanos());
            }
        }
        var reads = new ArrayList<ServiceRead>();
        headsByService.forEach((service, heads) -> reads.addAll(traceReads(service, heads, 0, request)));
        all(pool, reads, read -> read.collect(Integer.MAX_VALUE, line -> false));
        var traces = new HashMap<Row, Trace>();
        for (var read : reads) {
            request.missExceptionLines(read);
            LokiLogFormat.traces(read.lines, read.scan.gaps()).forEach((line, trace) -> traces.put(new Row(read.scan.service(), line), trace));
        }
        return traces;
    }

    /**
     * 시각마다 그 뒤의 머리 줄과 예외 줄을 읽을 준비를 합니다. 가까운 시각들은 한 번에 읽습니다.
     *
     * @param before 시각보다 이만큼 앞에서부터 읽습니다.
     */
    private List<ServiceRead> traceReads(final String service, final List<Long> oldestFirst, final long before, final Request request) {
        var reads = new ArrayList<ServiceRead>();
        for (int i = 0, first = 0; i < oldestFirst.size(); i++) {
            if (i + 1 < oldestFirst.size() && oldestFirst.get(i + 1) - oldestFirst.get(i) <= TRACE_JOIN) continue;
            reads.add(new ServiceRead(new LokiScan(client, service, LokiLogFormat.traceFilter(),
                    Math.max(oldestFirst.get(first) - before, request.from), Math.min(oldestFirst.get(i) + TRACE_SPAN, request.to), request.stop)));
            first = i + 1;
        }
        return reads;
    }

    private static TcAiSourceResult<Entry> empty(final Status status) {
        return new TcAiSourceResult<>(status, List.of(), List.of(), List.of());
    }

    /** 한 서비스에서 읽은 줄입니다. */
    private static final class ServiceRead {
        private final LokiScan scan;
        /** 읽은 모든 줄과, 그 가운데 항목이 되는 줄입니다. 둘 다 최신순입니다. */
        private final List<LokiLine> lines = new ArrayList<>();
        private final List<LokiLine> rows = new ArrayList<>();
        private long count;
        private long first = Long.MAX_VALUE;

        private ServiceRead(final LokiScan scan) {
            this.scan = scan;
        }

        private void collect(final int enough, final Predicate<LokiLine> row) throws InterruptedException {
            while (!scan.done() && rows.size() < enough) {
                var next = scan.next();
                lines.addAll(next);
                next.stream().filter(row).forEach(rows::add);
            }
            rows.forEach(this::count);
        }

        /** {@link #collect}와 같지만 항목이 되지 않는 줄은 들고 있지 않습니다. */
        private void find(final int enough, final Predicate<LokiLine> row) throws InterruptedException {
            while (!scan.done() && rows.size() < enough) scan.next().stream().filter(row).forEach(rows::add);
            rows.forEach(this::count);
        }

        private void countRest(final Predicate<LokiLine> row) throws InterruptedException {
            while (!scan.done()) scan.next().stream().filter(row).forEach(this::count);
        }

        private void count(final LokiLine line) {
            count++;
            first = Math.min(first, line.nanos());
        }
    }

    /** 실제로 읽을 구간과 그 안에서 읽지 못한 것입니다. */
    private static final class Request {
        private final long from;
        private final long to;
        private final Instant stop;
        private final SequencedSet<String> reasons = new LinkedHashSet<>();
        private final List<Range> missing = new ArrayList<>();

        private Request(final long from, final long to, final Instant stop) {
            this.from = from;
            this.to = to;
            this.stop = stop;
        }

        private void miss(final String reason, final Instant start, final Instant end) {
            reasons.add(reason);
            missing.add(new Range(start, end));
        }

        private void missLines(final String reason, final long start, final long end) {
            miss(reason, LokiLine.instant(start), LokiLine.instant(end));
        }

        private void missExceptionLines(final ServiceRead read) {
            for (var gap : read.scan.gaps()) missLines(read.scan.service() + ":exceptionLines", gap.from(), gap.to());
        }

        /** 지금까지 상한 말고는 빠진 것이 없는지입니다. */
        private boolean complete(final List<ServiceRead> reads) {
            return reads.stream().allMatch(read -> read.scan.gaps().isEmpty())
                    && reasons.stream().allMatch(TcAiSourceResult.ITEM_LIMIT::equals);
        }

        private TcAiSourceResult<Entry> result(final List<ServiceRead> reads, final List<Row> rows, final Map<Row, Trace> traces,
                                               final Total total) {
            var gaps = reads.stream().flatMap(read -> read.scan.gaps().stream()).toList();
            if (reads.stream().noneMatch(read -> read.scan.anyRead())) {
                return empty(gaps.stream().allMatch(gap -> gap.cause().equals("deadline")) ? Status.TIMEOUT : Status.SOURCE_UNAVAILABLE);
            }
            for (var read : reads) {
                for (var gap : read.scan.gaps()) missLines(read.scan.service() + ":" + gap.cause(), gap.from(), gap.to());
            }
            var entries = rows.stream().map(row -> LokiLogFormat.entry(row.service(), row.line(), traces.get(row))).toList();
            var status = !reasons.isEmpty() ? Status.PARTIAL : entries.isEmpty() ? Status.EMPTY : Status.SUCCESS;
            return new TcAiSourceResult<>(status, entries, List.copyOf(reasons), merged(), total);
        }

        /** 겹치거나 맞닿은 구간을 합칩니다. 너무 많으면 오래된 쪽을 한 구간으로 묶어 모두 누락으로 둡니다. */
        private List<Range> merged() {
            var ranges = new ArrayList<Range>();
            for (var next : missing.stream().sorted(Comparator.comparing(Range::from)).toList()) {
                if (ranges.isEmpty() || ranges.getLast().to().isBefore(next.from())) {
                    ranges.add(next);
                } else if (next.to().isAfter(ranges.getLast().to())) {
                    ranges.add(new Range(ranges.removeLast().from(), next.to()));
                }
            }
            if (ranges.size() <= MAX_RANGES) return ranges;
            int joined = ranges.size() - MAX_RANGES + 1;
            var limited = new ArrayList<>(List.of(new Range(ranges.getFirst().from(), ranges.get(joined - 1).to())));
            limited.addAll(ranges.subList(joined, ranges.size()));
            return limited;
        }
    }
}
