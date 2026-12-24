package com.nori.tc.ui.adapters.loki;

import com.nori.tc.ui.adapters.loki.LokiReadException.Kind;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 한 서비스의 구간을 최신 줄부터 이어 읽습니다. 읽지 못한 구간은 {@link #gaps()}에 남깁니다. */
final class LokiScan {
    /** 읽지 못한 구간입니다. 시작은 포함하고 끝은 포함하지 않습니다. */
    record Gap(String cause, long from, long to) {}

    private static final Logger log = LoggerFactory.getLogger(LokiScan.class);
    /** 긴 기간을 한 번에 훑다가 전부 실패하지 않도록 나누는 단위입니다. */
    private static final long WINDOW = Duration.ofHours(24).toNanos();
    private static final int PAGE = 1_000;
    /** 저장소가 조회 한 번에 허용하는 기본 최대 줄 수입니다. */
    static final int MAX_PAGE = 5_000;
    /** 구간 하나의 실패는 건너뛰고, 이만큼 실패하면 원천이 멈춘 것으로 보고 끝냅니다. */
    private static final int MAX_FAILURES = 2;

    private final LokiClient client;
    private final String service;
    private final String filter;
    private final long from;
    private final Instant deadline;
    private final List<Gap> gaps = new ArrayList<>();
    private long windowFrom;
    /** 이 시각부터 뒤는 읽었거나 gaps에 있습니다. */
    private long end;
    /** end 바로 앞 나노초에서 이미 돌려준 줄입니다. */
    private Set<LokiLine> boundary = Set.of();
    private int limit = PAGE;
    private int failures;
    private boolean anyRead;

    LokiScan(final LokiClient client, final String service, final String filter, final long from, final long to,
             final Instant deadline) {
        this.client = client;
        this.service = service;
        this.filter = filter;
        this.from = from;
        this.deadline = deadline;
        openWindow(to);
    }

    String service() { return service; }

    boolean done() { return end <= from; }

    boolean anyRead() { return anyRead; }

    List<Gap> gaps() { return gaps; }

    /** 앞에서 돌려준 줄보다 오래된 다음 줄들입니다. 최신순이며 겹치지 않고, 남은 줄이 있어도 비어 있을 수 있습니다. */
    List<LokiLine> next() throws InterruptedException {
        try {
            var page = client.read(service, filter, windowFrom, end, limit, deadline);
            anyRead = true;
            if (!page.full()) {
                var lines = fresh(page);
                openWindow(windowFrom);
                return lines;
            }
            long oldest = page.lines().getLast().nanos();
            if (oldest == end - 1) return crowdedInstant(page, oldest);
            var lines = fresh(page);
            // 가장 오래된 시각에는 받지 못한 줄이 더 있을 수 있어 그 시각을 다시 포함해 읽고 겹친 줄만 뺍니다.
            boundary = page.lines().stream().filter(line -> line.nanos() == oldest).collect(Collectors.toSet());
            end = oldest + 1;
            return lines;
        } catch (LokiReadException failure) {
            if (failure.kind() == Kind.TOO_LARGE && limit > 1) {
                limit = Math.max(1, limit / 4);
                return List.of();
            }
            skip(failure);
            return List.of();
        }
    }

    /** 한 쪽이 한 시각의 줄로 가득 차면 시각으로 더 나눌 수 없으므로 그 시각만 최대 상한으로 읽습니다. */
    private List<LokiLine> crowdedInstant(final LokiClient.Page first, final long instant) throws InterruptedException {
        LokiClient.Page page;
        try {
            page = client.read(service, filter, instant, end, MAX_PAGE, deadline);
        } catch (LokiReadException failure) {
            if (failure.kind() != Kind.TOO_LARGE) throw failure;
            page = first;
        }
        var lines = fresh(page);
        if (page.full()) gaps.add(new Gap("sameInstant", instant, end));
        if (instant == windowFrom) {
            openWindow(windowFrom);
        } else {
            end = instant;
            boundary = Set.of();
        }
        return lines;
    }

    private List<LokiLine> fresh(final LokiClient.Page page) {
        var lines = new LinkedHashSet<>(page.lines());
        lines.removeAll(boundary);
        return List.copyOf(lines);
    }

    private void skip(final LokiReadException failure) {
        boolean expired = failure.kind() == Kind.DEADLINE;
        if (!expired) {
            log.warn("AI_LOKI_READ_FAILED. service={}, kind={}, reason={}, cause={}", service, failure.kind(), failure.getMessage(),
                    failure.getCause() == null ? null : failure.getCause().getClass().getName());
        }
        failures++;
        boolean stop = expired || failures >= MAX_FAILURES;
        long unread = stop ? from : windowFrom;
        gaps.add(new Gap(expired ? "deadline" : "source", unread, end));
        openWindow(unread);
    }

    private void openWindow(final long to) {
        end = to;
        windowFrom = Math.max(from, to - WINDOW);
        boundary = Set.of();
        limit = PAGE;
    }
}
