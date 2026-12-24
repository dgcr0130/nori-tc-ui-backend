package com.nori.tc.ui.adapter.db;

import com.nori.tc.ui.core.ai.source.TcAiDeployPort.Deploy;
import com.nori.tc.ui.core.ai.source.TcAiDeployPort.Entry;
import com.nori.tc.ui.core.ai.source.TcAiDeployPort.Target;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Status;
import com.nori.tc.ui.core.deploy.DeployTargetSnapshot;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

/** 배포 이력 조회의 실제 SQL을 확인하는 사례입니다. DB 종류별 시험이 같은 사례를 돌립니다. */
abstract class TcAiDeployReadCases {
    static final Instant FROM = Instant.parse("2026-12-01T00:00:00Z");
    static final Instant TO = Instant.parse("2026-12-02T00:00:00Z");
    private static final String STATE = """
            {"interfaceType":"SECS","uiMessage":{"modelInfo":{"modelName":" ETCHER ","modelVersion":"1.2.0"},
             "businessJar":{"jarFileName":"business-etcher.jar"}}}""";
    /** V1 기준 스키마에서 이 조회와 화면 조회가 읽는 칸입니다. */
    private static final List<String> TABLES = List.of("""
            CREATE TABLE tc_deploy (
                deploy_key BIGINT PRIMARY KEY, deploy_name VARCHAR(200) NOT NULL, event_type VARCHAR(64) NOT NULL,
                deploy_status VARCHAR(30) NOT NULL, execution_policy VARCHAR(30) NOT NULL, pause_requested BOOLEAN NOT NULL,
                desired_common_state_json %s NOT NULL, created_at TIMESTAMP(3) WITH TIME ZONE NOT NULL, created_by VARCHAR(50) NOT NULL)
            """, """
            CREATE TABLE tc_deploy_target_plan (
                deploy_target_key BIGINT PRIMARY KEY, deploy_key BIGINT NOT NULL, target_order INT NOT NULL, eqp_id VARCHAR(100) NOT NULL,
                UNIQUE (deploy_key, eqp_id))
            """, """
            CREATE TABLE tc_deploy_target_state (
                deploy_target_key BIGINT PRIMARY KEY, target_status VARCHAR(30) NOT NULL, current_step_order INT,
                current_step_code VARCHAR(100), current_step_status VARCHAR(30), rollback_required BOOLEAN NOT NULL,
                last_error_code VARCHAR(100), last_error_message VARCHAR(2000), started_at TIMESTAMP(3) WITH TIME ZONE,
                finished_at TIMESTAMP(3) WITH TIME ZONE, updated_at TIMESTAMP(3) WITH TIME ZONE NOT NULL)
            """);
    JdbcTemplate jdbc;
    TcAiDeployReadAdapter adapter;
    DeployJdbcStorePort screen;

    /** 시험마다 비어 있는 새 저장 공간입니다. */
    abstract DataSource emptyDatabase();

    abstract String jsonType();

    @BeforeEach
    void createTables() {
        jdbc = new JdbcTemplate(emptyDatabase());
        TABLES.forEach(table -> jdbc.execute(table.formatted(jsonType())));
        adapter = new TcAiDeployReadAdapter(jdbc, JsonMapper.builder().build());
        screen = new DeployJdbcStorePort(new NamedParameterJdbcTemplate(jdbc), JsonMapper.builder().build());
    }

    @Test
    void deployComesFirstAndItsTargetsFollow() {
        deploy(7, "PARTIAL_FAILED", "2026-12-01T01:00:00Z");
        target(70, 7, 1, "ETC_001", "COMPLETED", null, null, "2026-12-01T01:01:00Z", "2026-12-01T01:05:00Z");
        target(71, 7, 2, "ETC_002", "FAILED", "DEPLOY_TIMEOUT", "응답이 없습니다.", "2026-12-01T01:00:30Z", "2026-12-01T01:06:00Z");
        target(72, 7, 3, "ETC_003", "NO_CHANGE", null, null, null, "2026-12-01T01:00:00Z");
        var created = Instant.parse("2026-12-01T01:00:00Z");
        var result = read(null);
        assertEquals(Status.SUCCESS, result.status());
        assertEquals(List.of(
                new Deploy(7, "배포 7", "PARTIAL_FAILED", created, Instant.parse("2026-12-01T01:00:30Z"),
                        Instant.parse("2026-12-01T01:06:00Z"), "ETCHER", "1.2.0", "business-etcher.jar", 3, 1, 1),
                new Target(7, 71, "배포 7", created, "ETC_002", "FAILED", "DEPLOY_TIMEOUT", "응답이 없습니다."),
                new Target(7, 70, "배포 7", created, "ETC_001", "COMPLETED", null, null),
                new Target(7, 72, "배포 7", created, "ETC_003", "NO_CHANGE", null, null)), result.items());
        assertEquals(List.of("deploy:7", "deploy:7:71", "deploy:7:70", "deploy:7:72"), refs(result));
    }

    @Test
    void periodIncludesItsStartAndExcludesItsEndForEachTime() {
        // 만든 시각만 기간에 닿는 배포입니다.
        deploy(1, "READY", "2026-12-01T00:00:00Z");
        deploy(2, "READY", "2026-12-02T00:00:00Z");
        deploy(3, "READY", "2026-11-30T23:59:59.999Z");
        // 시작 시각만 닿는 배포입니다.
        deploy(4, "COMPLETED", "2026-11-20T00:00:00Z");
        target(40, 4, 1, "ETC_001", "COMPLETED", null, null, "2026-12-01T00:00:00Z", "2026-12-05T00:00:00Z");
        deploy(5, "COMPLETED", "2026-11-20T00:00:00Z");
        target(50, 5, 1, "ETC_001", "COMPLETED", null, null, "2026-12-02T00:00:00Z", "2026-12-05T00:00:00Z");
        // 끝난 시각만 닿는 배포입니다.
        deploy(6, "FAILED", "2026-11-10T00:00:00Z");
        target(60, 6, 1, "ETC_001", "FAILED", null, null, "2026-11-10T01:00:00Z", "2026-12-01T00:00:00Z");
        deploy(7, "FAILED", "2026-11-10T00:00:00Z");
        target(70, 7, 1, "ETC_001", "FAILED", null, null, "2026-11-10T01:00:00Z", "2026-12-02T00:00:00Z");
        assertEquals(List.of(1L, 4L, 6L), deployKeys(read(null)));
    }

    @Test
    void deployStartedBeforeThePeriodStaysUntilItEnds() {
        for (int key = 1; key <= 3; key++) {
            deploy(key, List.of("RUNNING", "READY", "CANCELED").get(key - 1), "2026-11-2" + key + "T00:00:00Z");
            target(key * 10L, key, 1, "ETC_001", "COMPLETED", null, null, "2026-11-25T00:00:00Z", "2026-11-25T01:00:00Z");
            target(key * 10L + 1, key, 2, "ETC_002", "PENDING", null, null, null, null);
        }
        // 시작하지 않은 배포와 기간 뒤에 시작한 배포는 진행 중이던 배포가 아닙니다.
        deploy(4, "READY", "2026-11-24T00:00:00Z");
        target(40, 4, 1, "ETC_001", "PENDING", null, null, null, null);
        deploy(5, "RUNNING", "2026-11-24T00:00:00Z");
        target(50, 5, 1, "ETC_001", "RUNNING", null, null, "2026-12-03T00:00:00Z", null);
        var result = read(null);
        assertEquals(List.of(2L, 1L), deployKeys(result));
        // 끝나지 않은 배포는 먼저 끝난 대상이 있어도 끝난 시각이 없습니다.
        assertTrue(deploys(result).stream().allMatch(deploy -> deploy.finishedAt() == null && deploy.startedAt() != null));
    }

    @Test
    void equipmentScopeKeepsWholeCountsAndOnlyItsOwnTarget() {
        deploy(1, "FAILED", "2026-12-01T01:00:00Z");
        for (int index = 1; index <= 12; index++) {
            target(10 + index, 1, index, "ETC_0%02d".formatted(index), "FAILED", "E" + index, null, "2026-12-01T01:01:00Z", "2026-12-01T01:02:00Z");
        }
        deploy(2, "COMPLETED", "2026-12-01T02:00:00Z");
        target(30, 2, 1, "ETC_001", "COMPLETED", null, null, "2026-12-01T02:01:00Z", "2026-12-01T02:02:00Z");
        // 전체 범위라면 상한에 걸려 빠졌을 순번이어도 물은 설비의 대상은 나옵니다.
        var result = read("ETC_012");
        assertEquals(List.of("deploy:1", "deploy:1:22"), refs(result));
        assertEquals(12, deploys(result).getFirst().totalTargets());
        assertEquals(12, deploys(result).getFirst().failedTargets());
        assertEquals(List.of("deploy:2", "deploy:2:30", "deploy:1", "deploy:1:11"), refs(read("ETC_001")));
        assertEquals(Status.EMPTY, read("ETC_999").status());
    }

    @Test
    void wholeScopeKeepsTenTargetsWithEveryKindOfFailureFirst() {
        deploy(1, "PARTIAL_FAILED", "2026-12-01T01:00:00Z");
        var failures = List.of("FAILED", "COMPENSATION_FAILED", "ROLLED_BACK", "ROLLING_BACK");
        for (int index = 1; index <= 14; index++) {
            target(100 + index, 1, index, "ETC_0%02d".formatted(index), index <= 10 ? "COMPLETED" : failures.get(index - 11), null, null,
                    "2026-12-01T01:01:00Z", "2026-12-01T01:02:00Z");
        }
        var result = read(null);
        assertEquals(Status.SUCCESS, result.status());
        assertEquals(List.of(111L, 112L, 113L, 114L, 101L, 102L, 103L, 104L, 105L, 106L), targets(result).stream().map(Target::deployTargetKey).toList());
        var deploy = deploys(result).getFirst();
        assertEquals(List.of(14L, 10L, 1L), List.of(deploy.totalTargets(), deploy.completedTargets(), deploy.failedTargets()));
    }

    @Test
    void newestDeployComesFirstAndUnknownCommandsAreLeftOutLikeTheScreen() {
        deploy(1, "COMPLETED", "2026-12-01T03:00:00Z");
        deploy(2, "COMPLETED", "2026-12-01T05:00:00Z");
        deploy(3, "COMPLETED", "2026-12-01T05:00:00Z");
        deploy(4, "COMPLETED", "2026-12-01T06:00:00Z");
        jdbc.update("UPDATE tc_deploy SET event_type = 'OLD_COMMAND' WHERE deploy_key = 4");
        jdbc.update("UPDATE tc_deploy SET desired_common_state_json = CAST('{}' AS " + jsonType() + ") WHERE deploy_key = 1");
        var result = read(null);
        assertEquals(List.of(3L, 2L, 1L), deployKeys(result));
        // 대상이 없는 배포도 배포 항목은 남습니다. 저장되지 않은 값은 비워 둡니다.
        assertEquals(new Deploy(1, "배포 1", "COMPLETED", Instant.parse("2026-12-01T03:00:00Z"), null, null, null, null, null, 0, 0, 0),
                deploys(result).getLast());
    }

    @Test
    void targetsAndCountsEqualTheDeployDetailScreen() {
        deploy(1, "PARTIAL_FAILED", "2026-12-01T01:00:00Z");
        var statuses = List.of("COMPLETED", "FAILED", "NO_CHANGE", "ROLLED_BACK", "COMPENSATION_FAILED", "CANCELED", "COMPLETED");
        for (int index = 0; index < statuses.size(); index++) {
            target(10 + index, 1, index, "ETC_00" + index, statuses.get(index), "CODE" + index, "사유 " + index,
                    "2026-12-01T01:01:00Z", "2026-12-01T01:02:00Z");
        }
        var result = read(null);
        var counts = screen.summarizeTargets(1);
        var deploy = deploys(result).getFirst();
        assertEquals(List.of((long) counts.total(), (long) counts.completed(), (long) counts.failed()),
                List.of(deploy.totalTargets(), deploy.completedTargets(), deploy.failedTargets()));
        var shown = screen.findDeployTargets(1, 0, 50, null, null).targets();
        assertEquals(statuses.size(), shown.size());
        assertEquals(statuses.size(), targets(result).size());
        for (DeployTargetSnapshot row : shown) {
            var target = targets(result).stream().filter(found -> found.deployTargetKey() == row.deployTargetKey()).findFirst().orElseThrow();
            assertEquals(List.of(row.eqpId(), row.targetStatus().name(), row.lastErrorCode(), row.lastErrorMessage()),
                    List.of(target.eqpId(), target.status(), target.errorCode(), target.errorMessage()));
        }
    }

    @Test
    void noDeployIsEmptyAndABrokenSourceIsUnavailable() {
        assertEquals(Status.EMPTY, read(null).status());
        assertEquals(Status.TIMEOUT, adapter.history(null, FROM, TO, Instant.now()).status());
        jdbc.execute("ALTER TABLE tc_deploy_target_state RENAME TO moved_target_state");
        assertEquals(Status.SOURCE_UNAVAILABLE, read(null).status());
    }

    final TcAiSourceResult<Entry> read(String eqpId) {
        return adapter.history(eqpId, FROM, TO, Instant.now().plusSeconds(30));
    }

    static List<Deploy> deploys(TcAiSourceResult<Entry> result) {
        return result.items().stream().filter(Deploy.class::isInstance).map(Deploy.class::cast).toList();
    }

    private static List<Target> targets(TcAiSourceResult<Entry> result) {
        return result.items().stream().filter(Target.class::isInstance).map(Target.class::cast).toList();
    }

    private static List<Long> deployKeys(TcAiSourceResult<Entry> result) {
        return deploys(result).stream().map(Deploy::deployKey).toList();
    }

    private static List<String> refs(TcAiSourceResult<Entry> result) {
        return result.items().stream().map(Entry::ref).toList();
    }

    final void deploy(long key, String status, String createdAt) {
        jdbc.update("INSERT INTO tc_deploy VALUES (?, ?, 'EQP_REGISTER_DEPLOY', ?, 'BEST_EFFORT', FALSE, CAST(? AS " + jsonType() + "), ?, 'tester')",
                key, "배포 " + key, status, STATE, time(createdAt));
    }

    final void target(long key, long deployKey, int order, String eqpId, String status, String errorCode, String errorMessage,
                      String startedAt, String finishedAt) {
        jdbc.update("INSERT INTO tc_deploy_target_plan VALUES (?, ?, ?, ?)", key, deployKey, order, eqpId);
        jdbc.update("""
                INSERT INTO tc_deploy_target_state (deploy_target_key, target_status, rollback_required, last_error_code, last_error_message,
                    started_at, finished_at, updated_at) VALUES (?, ?, FALSE, ?, ?, ?, ?, ?)
                """, key, status, errorCode, errorMessage, time(startedAt), time(finishedAt), time("2026-12-01T00:00:00Z"));
    }

    private static OffsetDateTime time(String text) {
        return text == null ? null : Instant.parse(text).atOffset(ZoneOffset.UTC);
    }
}
