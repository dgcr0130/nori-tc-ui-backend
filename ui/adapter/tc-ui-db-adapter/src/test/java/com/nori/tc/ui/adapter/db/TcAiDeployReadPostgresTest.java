package com.nori.tc.ui.adapter.db;

import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Status;
import com.nori.tc.ui.core.deploy.DeployHistoryView;
import com.nori.tc.ui.core.model.UiPageRequest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import static org.junit.jupiter.api.Assertions.*;

/** 같은 사례를 실제 PostgreSQL에서 돌리고, H2가 지원하지 않는 배포 이력 화면의 SQL과 값을 견줍니다. */
@Testcontainers(disabledWithoutDocker = true)
class TcAiDeployReadPostgresTest extends TcAiDeployReadCases {
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"));

    @Override DataSource emptyDatabase() {
        String schema = "s" + UUID.randomUUID().toString().replace("-", "");
        var database = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        new JdbcTemplate(database).execute("CREATE SCHEMA " + schema);
        database.setSchema(schema);
        return database;
    }

    @Override String jsonType() { return "JSONB"; }

    @Test
    void deploysEqualTheHistoryScreen() {
        deploy(1, "PARTIAL_FAILED", "2026-12-01T01:00:00Z");
        target(10, 1, 1, "ETC_001", "COMPLETED", null, null, "2026-12-01T01:01:00Z", "2026-12-01T01:02:00Z");
        target(11, 1, 2, "ETC_002", "FAILED", "E", "사유", "2026-12-01T01:01:30Z", "2026-12-01T01:03:00Z");
        deploy(2, "RUNNING", "2026-12-01T02:00:00Z");
        target(20, 2, 1, "ETC_001", "COMPLETED", null, null, "2026-12-01T02:01:00Z", "2026-12-01T02:02:00Z");
        target(21, 2, 2, "ETC_002", "RUNNING", null, null, "2026-12-01T02:02:00Z", null);
        // 화면은 진행 중인 배포와 끝난 배포를 따로 묻습니다.
        var shown = Stream.of(false, true).flatMap(ended -> screen.findDeployHistory(null, null, null, null, ended,
                UiPageRequest.of(0, 50)).items().stream()).toList();
        assertEquals(2, shown.size());
        assertEquals(shown.stream().map(TcAiDeployReadPostgresTest::values).toList(),
                deploys(read(null)).stream().map(deploy -> Arrays.<Object>asList(deploy.deployKey(), deploy.deployName(), deploy.deployStatus(),
                        deploy.createdAt(), deploy.startedAt(), deploy.finishedAt(), deploy.modelName(), deploy.modelVersion(),
                        deploy.businessJarName(), deploy.totalTargets(), deploy.completedTargets(), deploy.failedTargets())).toList());
    }

    @Test
    void queryBlockedPastTheDeadlineIsCutAndReportedAsATimeout() throws Exception {
        try (var connection = jdbc.getDataSource().getConnection(); var statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute("LOCK TABLE tc_deploy IN ACCESS EXCLUSIVE MODE");
            assertEquals(Status.TIMEOUT, adapter.history(null, FROM, TO, Instant.now().plusMillis(900)).status());
            connection.rollback();
        }
    }

    private static List<Object> values(DeployHistoryView view) {
        return Arrays.asList(view.deployKey(), view.deployName(), view.deployStatus().name(), instant(view.createdAt()), instant(view.startedAt()),
                instant(view.finishedAt()), view.selectedModelName(), view.selectedModelVersion(), view.selectedBusinessJarName(),
                (long) view.targetSummary().total(), (long) view.targetSummary().completed(), (long) view.targetSummary().failed());
    }

    private static Instant instant(OffsetDateTime time) { return time == null ? null : time.toInstant(); }
}
