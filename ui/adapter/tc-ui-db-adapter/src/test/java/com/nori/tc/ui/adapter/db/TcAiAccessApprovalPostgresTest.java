package com.nori.tc.ui.adapter.db;

import com.nori.tc.db.jpa.common.mapper.user.*;
import com.nori.tc.db.jpa.common.repository.user.*;
import com.nori.tc.db.jpa.common.store.user.*;
import com.nori.tc.ui.core.port.db.PermissionPort;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort.Boundary;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort.QueryUse;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort.Scope;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort.Verdict;
import com.nori.tc.ui.core.port.db.TcAiDocumentScope;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import com.nori.tc.ui.core.port.db.UserPort;
import jakarta.persistence.EntityManagerFactory;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.MutablePropertyValues;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.support.PersistenceAnnotationBeanPostProcessor;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import tools.jackson.databind.json.JsonMapper;
import static com.nori.tc.ui.core.port.db.TcAiApprovalPort.*;
import static org.junit.jupiter.api.Assertions.*;

/** V12 TC DB에서 권한 코드·그룹 필드 차단·advisory 정책 잠금으로 범위별 판정을 확인합니다. */
@EnabledIfEnvironmentVariable(named = "NORI_TC_AI_TEST_ADMIN_JDBC", matches = "jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/nori_tc_ai_phase3_test")
class TcAiAccessApprovalPostgresTest {
    private static final String EQP = "P3_TEST_EQP";
    private static final String SUBJECT = "99000901";
    private static final long READERS = 99000901L;
    private static final long BLOCKERS = 99000902L;
    private static final long VERSION = 99000901L;
    private static final String ROW_A = flowRow(EQP, VERSION, 99000901L);
    private static final String MODEL_ROW = VERSION + ":secs-message:1";
    private static final String DIGEST = "d".repeat(64);
    private static final Set<String> PERMISSIONS = Set.of("EQP_READ", "MODEL_READ", "COMM_LOG_READ", "AI_DOC_READ", "AI_ADMIN_DOC_READ",
            "DEPLOY_READ", "AI_LOG_READ");
    private static final AtomicInteger USER_LOADS = new AtomicInteger();
    private static final AtomicInteger PERMISSION_LOADS = new AtomicInteger();
    private static DriverManagerDataSource admin;
    private static JdbcTemplate writes;
    private static EntityManagerFactory factory;
    private static TcAiApprovalStore store;

    @BeforeAll
    static void connect() {
        String url = System.getenv("NORI_TC_AI_TEST_ADMIN_JDBC");
        admin = new DriverManagerDataSource(url, System.getenv("NORI_TC_AI_TEST_ADMIN_USER"), System.getenv("NORI_TC_AI_TEST_ADMIN_PASSWORD"));
        var runtime = new DriverManagerDataSource(url, System.getenv("NORI_TC_AI_TEST_RUNTIME_USER"), System.getenv("NORI_TC_AI_TEST_RUNTIME_PASSWORD"));
        writes = new JdbcTemplate(admin);
        var connection = new LocalContainerEntityManagerFactoryBean();
        connection.setDataSource(runtime);
        connection.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
        connection.setPackagesToScan("com.nori.tc.db.jpa.common.entity.user");
        connection.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", "none"));
        connection.afterPropertiesSet();
        factory = connection.getObject();
        assertNotNull(factory);
        var em = SharedEntityManagerCreator.createSharedEntityManager(factory);
        var repositories = new JpaRepositoryFactory(em);
        var userStore = new TcUserInfoJpaStore(repositories.getRepository(TcUserInfoJpaRepository.class),
                new TcUserInfoEntityMapperImpl());
        var memberStore = new TcUserGroupMemberJpaStore(repositories.getRepository(TcUserGroupMemberJpaRepository.class),
                new TcUserGroupMemberEntityMapperImpl());
        var mappingStore = new TcUserGroupPermissionJpaStore(repositories.getRepository(TcUserGroupPermissionJpaRepository.class),
                new TcUserGroupPermissionEntityMapperImpl());
        var entityManagerFactory = new DefaultListableBeanFactory();
        entityManagerFactory.registerSingleton("entityManagerFactory", factory);
        var inject = new PersistenceAnnotationBeanPostProcessor();
        inject.setBeanFactory(entityManagerFactory);
        for (Object repositoryStore : List.of(userStore, memberStore, mappingStore)) {
            inject.postProcessProperties(new MutablePropertyValues(), repositoryStore, repositoryStore.getClass().getName());
        }
        UserPort users = counting(UserPort.class, new JpaUserPort(userStore), "findByUserPk", USER_LOADS);
        PermissionPort permissions = counting(PermissionPort.class, new JpaPermissionPort(memberStore, mappingStore,
                new TcUiPermissionJpaStore(em, repositories.getRepository(TcUiPermissionJpaRepository.class), new TcUiPermissionEntityMapperImpl())),
                "findPermissionCodesByUserPk", PERMISSION_LOADS);
        var manager = new JpaTransactionManager(factory);
        manager.setDataSource(runtime);
        store = new TcAiApprovalStore(new JdbcTemplate(runtime), manager, users, permissions, JsonMapper.builder().build());
    }

    @AfterAll
    static void close() {
        if (factory != null) factory.close();
    }

    @BeforeEach
    void resetPolicy() {
        new ResourceDatabasePopulator(new ClassPathResource("db/ai-access-fixture.sql")).execute(admin);
    }

    @Test void permissionCodeAloneAllowsBusinessRowsAndFields() {
        var log = scope(TcAiPublicTool.COMM_LOG, EQP, "comm-log-content-hash-1", "messageName");
        var state = scope(TcAiPublicTool.CONNECTION, EQP, EQP, "runtimeState.connectionState");
        assertEquals(List.of(Verdict.ALLOW, Verdict.ALLOW), store.checkCurrent(boundary("RESULT_READ", log, state)).verdicts());
    }

    @Test void groupPermissionRevocationDeniesAllScopesOfTool() {
        var resource = scope(TcAiPublicTool.COMM_LOG, EQP, null, null);
        var field = scope(TcAiPublicTool.COMM_LOG, EQP, "comm-log-content-hash-1", "messageName");
        assertEquals(List.of(Verdict.ALLOW, Verdict.ALLOW), store.checkCurrent(boundary("QUERY_RESULT", resource, field)).verdicts());
        writes.update("""
                DELETE FROM tc_user_group_permission WHERE group_id = ?
                   AND perm_id = (SELECT perm_id FROM tc_ui_permission WHERE perm_code = 'COMM_LOG_READ')
                """, READERS);
        assertEquals(List.of(Verdict.DENY, Verdict.DENY), store.checkCurrent(boundary("QUERY_RESULT", resource, field)).verdicts());
    }

    @Test void fieldBlockInAnyActiveGroupDeniesOnlyThatField() {
        var address = scope(TcAiPublicTool.REGISTRATION, EQP, EQP, "eqpIp");
        var port = scope(TcAiPublicTool.REGISTRATION, EQP, EQP, "eqpPort");
        assertEquals(List.of(Verdict.ALLOW, Verdict.ALLOW), store.checkCurrent(boundary("RESULT_READ", address, port)).verdicts());
        assertEquals(Map.of(99000901L, FLOW_FIELDS, 99000902L, FLOW_FIELDS), flows());
        block(BLOCKERS, TcAiPublicTool.REGISTRATION.id(), "eqpIp");
        block(BLOCKERS, FLOW_TOOL, WORKFLOW_FIELD);
        assertEquals(List.of(Verdict.DENY, Verdict.ALLOW), store.checkCurrent(boundary("RESULT_READ", address, port)).verdicts());
        var unblocked = new HashSet<>(TcAiPublicTool.REGISTRATION.fields());
        unblocked.remove("eqpIp");
        assertEquals(unblocked, store.readPublic(SUBJECT, PERMISSIONS, TcAiPublicTool.REGISTRATION, EQP, end(),
                PublicAccess::visibleFields, Set.<String>of()));
        assertEquals(Map.of(99000901L, Set.of(MESSAGE_FIELD), 99000902L, Set.of(MESSAGE_FIELD)), flows());
    }

    @Test void inactiveGroupBlockIsIgnored() {
        var address = scope(TcAiPublicTool.REGISTRATION, EQP, EQP, "eqpIp");
        block(BLOCKERS, TcAiPublicTool.REGISTRATION.id(), "eqpIp");
        assertEquals(List.of(Verdict.DENY), store.checkCurrent(boundary("RESULT_READ", address)).verdicts());
        writes.update("UPDATE tc_user_group SET is_active = false WHERE group_id = ?", BLOCKERS);
        assertEquals(List.of(Verdict.ALLOW), store.checkCurrent(boundary("RESULT_READ", address)).verdicts());
    }

    @Test void missingEquipmentAndStaleModelRowsAreDenied() {
        var missing = scope(TcAiPublicTool.CONNECTION, "P3_MISSING_EQP", null, null);
        var model = scope(TcAiPublicTool.MODEL, EQP, MODEL_ROW, "row.secsMsgName");
        var flow = scope(TcAiPublicTool.FLOWS, EQP, ROW_A, WORKFLOW_FIELD);
        assertEquals(List.of(Verdict.DENY, Verdict.ALLOW, Verdict.ALLOW),
                store.checkCurrent(boundary("RESULT_READ", missing, model, flow)).verdicts());
        writes.update("UPDATE tc_eqp SET model_version_key = 99000902 WHERE eqp_id = ?", EQP);
        assertEquals(List.of(Verdict.DENY, Verdict.DENY, Verdict.DENY),
                store.checkCurrent(boundary("RESULT_READ", missing, model, flow)).verdicts());
    }

    @Test void modelResourceWithoutCurrentVersionIsDeniedForEveryPurpose() {
        var tool = TcAiPublicTool.MODEL;
        var resource = scope(tool, EQP, null, null);
        var field = scope(tool, EQP, null, "modelName");
        var row = scope(tool, EQP, MODEL_ROW, "row.secsMsgName");
        var connection = scope(TcAiPublicTool.CONNECTION, EQP, null, null);
        var reviewResource = new Scope(tool.id(), EQP, null, null, DIGEST, Set.of("MODEL_READ", "AI_REVIEW"));
        writes.update("""
                INSERT INTO tc_ui_permission(perm_code, perm_name, resource_type, resource)
                VALUES ('AI_REVIEW', 'AI 답변 검토', 'API', '/api/ai/permission-codes/AI_REVIEW')
                ON CONFLICT (perm_code) DO UPDATE SET is_active = true
                """);
        // V12에서 금지되는 연결 해제를 재현할 수 있도록 격리 시험 DB에서만 제약을 잠시 완화합니다.
        writes.execute("ALTER TABLE public.tc_eqp ALTER COLUMN model_version_key DROP NOT NULL");
        try {
            writes.update("""
                    INSERT INTO tc_user_group_permission(group_id, perm_id)
                    SELECT ?, perm_id FROM tc_ui_permission WHERE perm_code = 'AI_REVIEW'
                    ON CONFLICT DO NOTHING
                    """, READERS);

            var initialQuery = boundary("QUERY_SEND", resource, row);
            var approval = store.approveSend(initialQuery);
            assertEquals(List.of(Verdict.ALLOW, Verdict.ALLOW), approval.verdicts());
            assertEquals(VERSION, writes.queryForObject("""
                    SELECT resource_model_version FROM tc_ai_send_approval WHERE decision_id = ?
                    """, Long.class, approval.id()));
            assertEquals(List.of(Verdict.ALLOW, Verdict.ALLOW, Verdict.ALLOW, Verdict.ALLOW),
                    store.checkCurrent(boundary("RESULT_READ", resource, connection, field, row)).verdicts());
            assertEquals(List.of(Verdict.ALLOW), store.checkCurrent(boundary("REVIEW_READ", reviewResource)).verdicts());
            assertEquals(VERSION, store.readPublic(SUBJECT, PERMISSIONS, tool, EQP, end(), PublicAccess::modelVersionKey, -1L));

            writes.update("UPDATE tc_eqp SET model_version_key = NULL WHERE eqp_id = ?", EQP);
            var query = boundary("QUERY_SEND", resource, row);
            var model = boundary("MODEL_SEND", resource);
            assertAll(
                    () -> assertEquals(List.of(Verdict.DENY, Verdict.DENY), store.approveSend(query).verdicts(), "QUERY_SEND"),
                    () -> assertEquals(List.of(Verdict.DENY), store.approveSend(model).verdicts(), "MODEL_SEND"),
                    () -> assertEquals(List.of(Verdict.DENY, Verdict.ALLOW, Verdict.DENY, Verdict.DENY),
                            store.checkCurrent(boundary("RESULT_READ", resource, connection, field, row)).verdicts(), "RESULT_READ"),
                    () -> assertEquals(List.of(Verdict.DENY),
                            store.checkCurrent(boundary("REVIEW_READ", reviewResource)).verdicts(), "REVIEW_READ"),
                    () -> assertEquals(0L, writes.queryForObject("""
                            SELECT count(*) FROM tc_ai_send_approval WHERE boundary_id IN (?, ?)
                            """, Long.class, query.boundaryId(), model.boundaryId()), "연결 해제 후 송신 승인 원장"),
                    () -> assertFalse(store.consumeQuery(new QueryUse(approval.id(), "TC", SUBJECT, initialQuery.jobId(),
                            DIGEST, tool.id(), EQP, DIGEST, DIGEST, end())), "연결 해제 후 기존 질의 승인 소비"),
                    () -> assertEquals(-1L,
                            store.readPublic(SUBJECT, PERMISSIONS, tool, EQP, end(), PublicAccess::modelVersionKey, -1L),
                            "연결 해제 후 공개 조회"));
        } finally {
            writes.update("UPDATE tc_eqp SET model_version_key = ? WHERE eqp_id = ?", VERSION, EQP);
            writes.execute("ALTER TABLE public.tc_eqp ALTER COLUMN model_version_key SET NOT NULL");
            writes.update("""
                    DELETE FROM tc_user_group_permission WHERE group_id = ?
                       AND perm_id = (SELECT perm_id FROM tc_ui_permission WHERE perm_code = 'AI_REVIEW')
                    """, READERS);
        }
    }

    @Test void verdictsArePerScopeInRequestOrder() {
        var allowed = scope(TcAiPublicTool.CONNECTION, EQP, EQP, "eqpId");
        var missing = scope(TcAiPublicTool.CONNECTION, "P3_MISSING_EQP", null, null);
        var document = new Scope(TcAiDocumentScope.USER.id(), TcAiDocumentScope.USER.resource(), null, null, DIGEST,
                TcAiDocumentScope.USER.permissions());
        assertEquals(List.of(Verdict.ALLOW, Verdict.DENY, Verdict.ALLOW),
                store.checkCurrent(boundary("RESULT_COMMIT", allowed, missing, document)).verdicts());
    }

    @Test void concurrentDecisionsDoNotSerialize() throws Exception {
        try (Connection held = admin.getConnection()) {
            held.setAutoCommit(false);
            try (var statement = held.createStatement()) {
                statement.executeQuery("SELECT public.tc_ai_lock_policy()").close();
            }
            // 공유 정책 잠금을 다른 판정이 쥐고 있어도 이 판정은 lock_timeout(1.5초) 안에 끝나야 합니다.
            var decision = store.checkCurrent(boundary("RESULT_READ", Instant.now().plusMillis(1_500),
                    List.of(scope(TcAiPublicTool.CONNECTION, EQP, null, null))));
            assertEquals(List.of(Verdict.ALLOW), decision.verdicts());
            held.rollback();
        }
    }

    @Test void waitingPolicyWriteIsNotStarvedByNewDecisions() throws Exception {
        var resource = scope(TcAiPublicTool.CONNECTION, EQP, null, null);
        try (Connection shared = admin.getConnection(); Connection writer = admin.getConnection();
             var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            shared.setAutoCommit(false);
            writer.setAutoCommit(false);
            try (var statement = shared.createStatement()) {
                statement.executeQuery("SELECT public.tc_ai_lock_policy()").close();
            }
            var revocation = threads.submit(() -> {
                try (var statement = writer.prepareStatement("DELETE FROM public.tc_user_group_member WHERE user_pk = ? AND group_id = ?")) {
                    statement.setLong(1, Long.parseLong(SUBJECT));
                    statement.setLong(2, READERS);
                    return statement.executeUpdate();
                }
            });
            awaitBlocked("DELETE FROM public.tc_user_group_member%");
            // 대기 중인 배타 요청 뒤에 줄을 서므로 기한 안에 잠금을 얻지 못하고 DENY가 아니라 예외(UNKNOWN)입니다.
            assertThrows(DataAccessException.class, () -> store.checkCurrent(boundary("RESULT_READ",
                    Instant.now().plusMillis(1_500), List.of(resource))));
            shared.commit();
            assertEquals(1, revocation.get(4, TimeUnit.SECONDS));
            writer.commit();
        }
        assertEquals(List.of(Verdict.DENY), store.checkCurrent(boundary("RESULT_READ", resource)).verdicts());
    }

    @Test void writerHoldingLockBeyondDeadlineMakesDecisionUnknown() throws Exception {
        try (Connection writer = admin.getConnection()) {
            writer.setAutoCommit(false);
            try (var statement = writer.createStatement()) {
                statement.executeUpdate("UPDATE public.tc_user_group SET is_active = false WHERE group_id = " + READERS);
            }
            assertThrows(DataAccessException.class, () -> store.checkCurrent(boundary("RESULT_READ",
                    Instant.now().plusSeconds(1), List.of(scope(TcAiPublicTool.CONNECTION, EQP, null, null)))));
            writer.rollback();
        }
    }

    @Test void sendLedgerFailureThrows() {
        var send = boundary("QUERY_SEND", scope(TcAiPublicTool.CONNECTION, EQP, null, null));
        assertEquals(List.of(Verdict.ALLOW), store.approveSend(send).verdicts());
        assertThrows(IllegalStateException.class, () -> store.approveSend(send));
        assertEquals(1L, writes.queryForObject("SELECT count(*) FROM tc_ai_send_approval WHERE boundary_id = ?",
                Long.class, send.boundaryId()));
    }

    @Test void queryApprovalConsumedOnceAndBoundToContractDigest() throws Exception {
        var tool = TcAiPublicTool.CONNECTION;
        var send = boundary("QUERY_SEND", scope(tool, EQP, null, null));
        var grant = store.approveSend(send);
        var use = new QueryUse(grant.id(), "TC", SUBJECT, send.jobId(), DIGEST, tool.id(), EQP, DIGEST, DIGEST, end());
        var results = Collections.synchronizedList(new ArrayList<Boolean>());
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = threads.submit(() -> results.add(store.consumeQuery(use)));
            var second = threads.submit(() -> results.add(store.consumeQuery(use)));
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
        }
        assertEquals(1, results.stream().filter(Boolean::booleanValue).count());
        var other = boundary("QUERY_SEND", scope(tool, EQP, null, null));
        var otherGrant = store.approveSend(other);
        assertFalse(store.consumeQuery(new QueryUse(otherGrant.id(), "TC", SUBJECT, other.jobId(), DIGEST, tool.id(), EQP,
                DIGEST, "0".repeat(64), end())));
        assertTrue(store.consumeQuery(new QueryUse(otherGrant.id(), "TC", SUBJECT, other.jobId(), DIGEST, tool.id(), EQP,
                DIGEST, DIGEST, end())));
    }

    @Test void scopeAndServiceResourcesAreDecidedAndConsumedWithoutAModelVersion() {
        assertEquals(List.of(Verdict.ALLOW, Verdict.ALLOW, Verdict.DENY, Verdict.DENY, Verdict.ALLOW, Verdict.ALLOW, Verdict.DENY),
                store.checkCurrent(boundary("RESULT_READ",
                        scope(TcAiPublicTool.OVERVIEW, "ALL", null, null), scope(TcAiPublicTool.OVERVIEW, "P3_TEST", null, null),
                        scope(TcAiPublicTool.OVERVIEW, "P3_MISSING", null, null), scope(TcAiPublicTool.OVERVIEW, "all", null, null),
                        scope(TcAiPublicTool.DEPLOYS, EQP, null, null), scope(TcAiPublicTool.LOG_ERRORS, "ALL", null, null),
                        scope(TcAiPublicTool.LOG_ERRORS, "mes-backend", null, null))).verdicts());
        for (var resource : List.of(scope(TcAiPublicTool.OVERVIEW, "P3_TEST", null, null), scope(TcAiPublicTool.DEPLOYS, "ALL", null, null),
                scope(TcAiPublicTool.LOG_ERRORS, "tc-gateway", null, null))) {
            var send = boundary("QUERY_SEND", resource);
            var grant = store.approveSend(send);
            assertEquals(List.of(Verdict.ALLOW), grant.verdicts());
            assertTrue(store.consumeQuery(new QueryUse(grant.id(), "TC", SUBJECT, send.jobId(), DIGEST, resource.toolId(),
                    resource.resourceId(), DIGEST, DIGEST, end())), resource.toolId());
        }
    }

    @Test void userAndPermissionsLoadedOncePerDecision() {
        var scopes = new ArrayList<Scope>();
        for (int index = 0; index < 10; index++) {
            scopes.add(scope(TcAiPublicTool.COMM_LOG, EQP, "comm-log-content-hash-" + index, "messageName"));
        }
        USER_LOADS.set(0);
        PERMISSION_LOADS.set(0);
        var decision = store.checkCurrent(boundary("RESULT_READ", end(), scopes));
        assertEquals(Collections.nCopies(10, Verdict.ALLOW), decision.verdicts());
        assertEquals(1, USER_LOADS.get());
        assertEquals(1, PERMISSION_LOADS.get());
    }

    @Test void fieldBlockQueryFailureIsUnknown() {
        String runtimeUser = System.getenv("NORI_TC_AI_TEST_RUNTIME_USER");
        writes.execute("REVOKE SELECT ON public.tc_ai_field_block FROM " + runtimeUser);
        try {
            // 4.1 적재의 어느 단계든 실패하면 DENY로 바꾸지 않고 예외로 올려 스타터가 UNKNOWN으로 처리하게 합니다.
            assertThrows(DataAccessException.class, () -> store.checkCurrent(boundary("RESULT_READ",
                    scope(TcAiPublicTool.CONNECTION, EQP, null, null))));
        } finally {
            writes.execute("GRANT SELECT ON public.tc_ai_field_block TO " + runtimeUser);
        }
    }

    private static Map<Long, Set<String>> flows() {
        return store.readFlows(SUBJECT, PERMISSIONS, EQP, end(), FlowAccess::fieldsByFlow, Map.<Long, Set<String>>of());
    }

    private static void block(long group, String tool, String field) {
        writes.update("INSERT INTO tc_ai_field_block (group_id, tool_id, field_id) VALUES (?, ?, ?)", group, tool, field);
    }

    private static void awaitBlocked(String query) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(4).toNanos();
        int count;
        do {
            count = writes.queryForObject("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE datname = current_database() AND usename = ? AND wait_event_type = 'Lock' AND query LIKE ?
                    """, Integer.class, System.getenv("NORI_TC_AI_TEST_ADMIN_USER"), query);
            if (count == 1) return;
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        assertEquals(1, count, "정책 쓰기가 공유 정책 잠금 뒤에서 대기해야 합니다.");
    }

    private static <T> T counting(Class<T> type, T target, String method, AtomicInteger calls) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, invoked, arguments) -> {
            if (invoked.getName().equals(method)) calls.incrementAndGet();
            try { return invoked.invoke(target, arguments); }
            catch (InvocationTargetException failure) { throw failure.getCause(); }
        }));
    }

    private static Scope scope(TcAiPublicTool tool, String resource, String row, String field) {
        return new Scope(tool.id(), resource, row, field, DIGEST, tool.permissions());
    }

    private static Boundary boundary(String purpose, Scope... scopes) {
        return boundary(purpose, end(), List.of(scopes));
    }

    private static Boundary boundary(String purpose, Instant expiresAt, List<Scope> scopes) {
        return new Boundary("TC", SUBJECT, UUID.randomUUID().toString(), purpose, UUID.randomUUID(), 1,
                expiresAt, scopes, purpose.endsWith("SEND") ? DIGEST : null, DIGEST, PERMISSIONS);
    }

    private static Instant end() { return Instant.now().plusSeconds(20); }
}
