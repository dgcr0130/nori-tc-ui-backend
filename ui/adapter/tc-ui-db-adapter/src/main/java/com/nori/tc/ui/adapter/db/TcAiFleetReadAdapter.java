package com.nori.tc.ui.adapter.db;

import com.nori.tc.ui.core.ai.source.TcAiFleetPort;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Status;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 범위의 설비를 한 문장으로, 운영 상태와 연결 상태를 각각 한 문장으로 읽습니다.
 * 상태는 설비 하나를 조회하는 {@link JpaEqpQueryPort#findRuntimeStateByEqpId}와 같은 표와 규칙에서 읽습니다.
 */
@ConditionalOnProperty(name = "nori.ai.integration.enabled", havingValue = "true")
public class TcAiFleetReadAdapter implements TcAiFleetPort {
    private static final Logger log = LoggerFactory.getLogger(TcAiFleetReadAdapter.class);
    private static final String EQUIPMENT = """
            SELECT e.eqp_key, e.eqp_id, e.comm_interface, e.enabled, l.line_code
              FROM tc_eqp e
              JOIN tc_line l ON l.line_key = e.line_key
             WHERE (? = 'ALL' OR l.line_code = ?)
            """;
    private static final String EQP_STATES = """
            SELECT s.eqp_key, s.eqp_state AS state
              FROM tc_eqp_state s
              JOIN tc_eqp e ON e.eqp_key = s.eqp_key
              JOIN tc_line l ON l.line_key = e.line_key
             WHERE (? = 'ALL' OR l.line_code = ?)
            """;
    /** 가장 늦은 관측이 비어 있어도 그 앞의 관측으로 대신하지 않습니다. */
    private static final String CONNECTIONS = """
            SELECT DISTINCT ON (h.eqp_key) h.eqp_key, h.changed_at, h.state_hist_key, h.to_state AS state
              FROM tc_eqp_state_hist h
              JOIN tc_eqp e ON e.eqp_key = h.eqp_key
              JOIN tc_line l ON l.line_key = e.line_key
             WHERE h.state_type = 'CONN'
               AND (? = 'ALL' OR l.line_code = ?)
             ORDER BY h.eqp_key, h.changed_at DESC, h.state_hist_key DESC
            """;
    private static final Pattern SAFE_REF_PART = Pattern.compile("[A-Za-z0-9_-]+");
    private final JdbcTemplate jdbc;

    public TcAiFleetReadAdapter(final JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private record Equipment(long key, String id, String commInterface, boolean enabled, String lineCode) {}

    @Override
    public TcAiSourceResult<Entry> overview(final String scope, final Instant deadline) {
        if (expired(deadline)) return empty(Status.TIMEOUT);
        List<Equipment> fleet;
        try {
            fleet = limited(deadline).query(EQUIPMENT, (row, index) -> new Equipment(row.getLong("eqp_key"), row.getString("eqp_id"),
                            row.getString("comm_interface"), row.getBoolean("enabled"), row.getString("line_code")), scope, scope)
                    .stream().sorted(Comparator.comparing(Equipment::id)).toList();
        } catch (DataAccessException failure) {
            var status = expired(deadline) ? Status.TIMEOUT : Status.SOURCE_UNAVAILABLE;
            log.warn("AI_FLEET_READ_FAILED. status={}, cause={}", status, failure.getMostSpecificCause().toString());
            return empty(status);
        }
        if (fleet.isEmpty()) return empty(Status.EMPTY);

        var entries = new ArrayList<Entry>();
        entries.add(new Summary("fleet:" + refPart(scope) + ":total", fleet.size(),
                fleet.stream().map(Equipment::lineCode).distinct().sorted().toList()));
        var failed = new ArrayList<String>();
        for (var grouping : Grouping.values()) {
            Function<Equipment, String> state = switch (grouping) {
                case CONNECTION -> runtimeState(CONNECTIONS, grouping, scope, deadline);
                case EQP_STATE -> runtimeState(EQP_STATES, grouping, scope, deadline);
                case INTERFACE -> Equipment::commInterface;
                case USE -> eqp -> eqp.enabled() ? "ENABLED" : "DISABLED";
            };
            if (expired(deadline)) return empty(Status.TIMEOUT);
            if (state == null) failed.add(grouping.field());
            else entries.addAll(groups(scope, grouping, fleet, state));
        }
        return new TcAiSourceResult<>(failed.isEmpty() ? Status.SUCCESS : Status.PARTIAL, entries, failed, List.of());
    }

    /** 상태를 읽지 못했으면 null입니다. 읽었지만 기록이 없는 설비는 {@link #NOT_REPORTED}입니다. */
    private Function<Equipment, String> runtimeState(final String sql, final Grouping grouping, final String scope,
            final Instant deadline) {
        if (expired(deadline)) return null;
        Map<Long, String> states = new HashMap<>();
        try {
            limited(deadline).query(sql, row -> {
                String state = row.getString("state");
                if (state != null && !state.isBlank()) states.put(row.getLong("eqp_key"), state.trim());
            }, scope, scope);
        } catch (DataAccessException failure) {
            log.warn("AI_FLEET_STATE_READ_FAILED. grouping={}, cause={}", grouping, failure.getMostSpecificCause().toString());
            return null;
        }
        return eqp -> states.getOrDefault(eqp.key(), NOT_REPORTED);
    }

    private static List<Entry> groups(final String scope, final Grouping grouping, final List<Equipment> fleet,
            final Function<Equipment, String> state) {
        var idsByState = new TreeMap<String, List<String>>();
        for (var eqp : fleet) idsByState.computeIfAbsent(state.apply(eqp), key -> new ArrayList<>()).add(eqp.id());
        var groups = new ArrayList<Entry>();
        idsByState.forEach((value, ids) -> {
            String prefix = "fleet:" + refPart(scope) + ":" + grouping.field() + ":" + refPart(value) + ":";
            for (int start = 0; start < ids.size(); start += MAX_EQP_IDS) {
                groups.add(new Group(prefix + (start / MAX_EQP_IDS + 1), grouping, value, start == 0 ? (long) ids.size() : null,
                        ids.subList(start, Math.min(start + MAX_EQP_IDS, ids.size()))));
            }
        });
        return groups;
    }

    /** 공용 JdbcTemplate의 설정을 바꾸지 않고 이 조회에만 남은 기한을 겁니다. 제한 시간 0은 무제한이라 1초부터 겁니다. */
    private JdbcTemplate limited(final Instant deadline) {
        long remaining = Math.max(1, Duration.between(Instant.now(), deadline).toMillis());
        var limited = new JdbcTemplate(Objects.requireNonNull(jdbc.getDataSource(), "설비 현황을 읽을 DataSource가 없습니다."));
        limited.setQueryTimeout(Math.toIntExact(Math.min(Math.ceilDiv(remaining, 1_000L), Integer.MAX_VALUE)));
        return limited;
    }

    private static boolean expired(final Instant deadline) {
        return !Instant.now().isBefore(deadline);
    }

    private static String refPart(final String value) {
        if (SAFE_REF_PART.matcher(value).matches()) return value;
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("항목 참조를 만들 수 없습니다.", unavailable);
        }
    }

    private static TcAiSourceResult<Entry> empty(final Status status) {
        return new TcAiSourceResult<>(status, List.of(), List.of(), List.of());
    }
}
