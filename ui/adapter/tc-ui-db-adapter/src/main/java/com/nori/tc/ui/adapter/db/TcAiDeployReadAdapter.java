package com.nori.tc.ui.adapter.db;

import com.nori.tc.ui.core.ai.source.TcAiDeployPort;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Status;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import tools.jackson.databind.ObjectMapper;

/** 배포 이력을 화면과 같은 표와 규칙으로 읽습니다. 배포와 대상을 한 문장으로 읽어 배포 수만큼 다시 묻지 않습니다. */
@ConditionalOnProperty(name = "nori.ai.integration.enabled", havingValue = "true")
public class TcAiDeployReadAdapter implements TcAiDeployPort {
    private static final Logger log = LoggerFactory.getLogger(TcAiDeployReadAdapter.class);
    /** 시작·종료 시각과 건수는 배포 이력 화면처럼 모든 대상에서 구하고, 그 뒤에 넣을 대상을 고릅니다. */
    private static final String TARGETS = """
            WITH targets AS (
                SELECT p.deploy_key,
                       p.deploy_target_key,
                       p.eqp_id,
                       s.target_status,
                       s.last_error_code,
                       s.last_error_message,
                       MIN(s.started_at) OVER deploy AS started_at,
                       MAX(s.finished_at) OVER deploy AS last_finished_at,
                       COUNT(*) OVER deploy AS total_count,
                       COUNT(*) FILTER (WHERE s.target_status = 'COMPLETED') OVER deploy AS completed_count,
                       COUNT(*) FILTER (WHERE s.target_status = 'FAILED') OVER deploy AS failed_count,
                       ROW_NUMBER() OVER (
                           PARTITION BY p.deploy_key
                           ORDER BY CASE WHEN s.target_status IN ('FAILED', 'COMPENSATION_FAILED', 'ROLLED_BACK', 'ROLLING_BACK')
                                         THEN 0 ELSE 1 END,
                                    p.target_order
                       ) AS target_rank
                  FROM tc_deploy_target_plan p
                  JOIN tc_deploy_target_state s
                    ON s.deploy_target_key = p.deploy_target_key
                WINDOW deploy AS (PARTITION BY p.deploy_key)
            ), deploys AS (
                SELECT d.deploy_key,
                       d.deploy_name,
                       d.deploy_status,
                       d.created_at,
                       t.started_at,
                       CASE WHEN d.deploy_status IN ('COMPLETED', 'PARTIAL_FAILED', 'FAILED', 'CANCELED')
                            THEN t.last_finished_at END AS finished_at,
                       jsonb_extract_path_text(d.desired_common_state_json, 'uiMessage', 'modelInfo', 'modelName') AS model_name,
                       jsonb_extract_path_text(d.desired_common_state_json, 'uiMessage', 'modelInfo', 'modelVersion') AS model_version,
                       jsonb_extract_path_text(d.desired_common_state_json, 'uiMessage', 'businessJar', 'jarFileName') AS business_jar_name,
                       COALESCE(t.total_count, 0) AS total_count,
                       COALESCE(t.completed_count, 0) AS completed_count,
                       COALESCE(t.failed_count, 0) AS failed_count,
                       t.deploy_target_key,
                       t.eqp_id,
                       t.target_status,
                       t.last_error_code,
                       t.last_error_message,
                       t.target_rank
                  FROM tc_deploy d
            """;
    private static final String EVERY_DEPLOY = """
                  LEFT JOIN targets t
                    ON t.deploy_key = d.deploy_key
                   AND t.target_rank <= :targetLimit
            """;
    private static final String DEPLOYS_OF_EQP = """
                  JOIN targets t
                    ON t.deploy_key = d.deploy_key
                   AND t.eqp_id = :eqpId
            """;
    private static final String IN_PERIOD = """
            )
            SELECT *
              FROM deploys
             WHERE (created_at >= :from AND created_at < :to)
                OR (started_at >= :from AND started_at < :to)
                OR (finished_at >= :from AND finished_at < :to)
                OR (started_at < :from AND deploy_status NOT IN ('COMPLETED', 'PARTIAL_FAILED', 'FAILED', 'CANCELED'))
             ORDER BY created_at DESC, deploy_key DESC, target_rank
            """;
    private final JdbcTemplate jdbc;
    private final DeployJdbcStoreSupport support;

    public TcAiDeployReadAdapter(final JdbcTemplate jdbc, final ObjectMapper json) {
        this.jdbc = jdbc;
        this.support = new DeployJdbcStoreSupport(new NamedParameterJdbcTemplate(jdbc), json);
    }

    @Override
    public TcAiSourceResult<Entry> history(final String eqpId, final Instant from, final Instant to, final Instant deadline) {
        long remaining = Duration.between(Instant.now(), deadline).toMillis();
        if (remaining <= 0) return empty(Status.TIMEOUT);
        var parameters = new MapSqlParameterSource()
                .addValue("from", from.atOffset(ZoneOffset.UTC))
                .addValue("to", to.atOffset(ZoneOffset.UTC));
        var sql = new StringBuilder(TARGETS);
        if (eqpId == null) {
            sql.append(EVERY_DEPLOY);
            parameters.addValue("targetLimit", MAX_TARGETS_PER_DEPLOY);
        } else {
            sql.append(DEPLOYS_OF_EQP);
            parameters.addValue("eqpId", eqpId);
        }
        sql.append("                 WHERE 1 = 1");
        support.appendKnownDeployCommandFilters(sql, parameters, "d");
        sql.append(IN_PERIOD);
        // 공용 JdbcTemplate의 설정을 바꾸지 않고 이 조회에만 남은 기한을 겁니다.
        var limited = new JdbcTemplate(Objects.requireNonNull(jdbc.getDataSource(), "배포 이력을 읽을 DataSource가 없습니다."));
        limited.setQueryTimeout(Math.toIntExact(Math.min(Math.ceilDiv(remaining, 1_000L), Integer.MAX_VALUE)));
        try {
            List<Entry> entries = new NamedParameterJdbcTemplate(limited).query(sql.toString(), parameters, this::entries);
            return entries.isEmpty() ? empty(Status.EMPTY)
                    : new TcAiSourceResult<>(Status.SUCCESS, entries, List.of(), List.of());
        } catch (DataAccessException failure) {
            // 조회 제한 시간은 초 단위로 올림하므로 그 때문에 끊겼으면 기한도 지나 있습니다.
            var status = Instant.now().isBefore(deadline) ? Status.SOURCE_UNAVAILABLE : Status.TIMEOUT;
            log.warn("AI_DEPLOY_READ_FAILED. status={}, cause={}", status, failure.getMostSpecificCause().toString());
            return empty(status);
        }
    }

    private List<Entry> entries(final ResultSet row) throws SQLException {
        var entries = new ArrayList<Entry>();
        Long current = null;
        while (row.next()) {
            long deployKey = row.getLong("deploy_key");
            String deployName = row.getString("deploy_name");
            Instant createdAt = instant(row, "created_at");
            if (current == null || current != deployKey) {
                current = deployKey;
                entries.add(new Deploy(deployKey, deployName, row.getString("deploy_status"), createdAt,
                        instant(row, "started_at"), instant(row, "finished_at"),
                        support.normalizeOptionalText(row.getString("model_name")),
                        support.normalizeOptionalText(row.getString("model_version")),
                        support.normalizeOptionalText(row.getString("business_jar_name")),
                        row.getLong("total_count"), row.getLong("completed_count"), row.getLong("failed_count")));
            }
            Long targetKey = row.getObject("deploy_target_key", Long.class);
            if (targetKey != null) {
                entries.add(new Target(deployKey, targetKey, deployName, createdAt, row.getString("eqp_id"),
                        row.getString("target_status"), row.getString("last_error_code"), row.getString("last_error_message")));
            }
        }
        return entries;
    }

    private static Instant instant(final ResultSet row, final String column) throws SQLException {
        var time = row.getObject(column, OffsetDateTime.class);
        return time == null ? null : time.toInstant();
    }

    private static TcAiSourceResult<Entry> empty(final Status status) {
        return new TcAiSourceResult<>(status, List.of(), List.of(), List.of());
    }
}
