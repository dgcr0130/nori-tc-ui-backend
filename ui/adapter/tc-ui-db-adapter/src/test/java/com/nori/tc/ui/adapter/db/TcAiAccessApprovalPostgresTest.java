package com.nori.tc.ui.adapter.db;

import com.nori.tc.db.jpa.common.mapper.user.*;
import com.nori.tc.db.jpa.common.repository.user.*;
import com.nori.tc.db.jpa.common.store.user.*;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort.Boundary;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort.QueryUse;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort.Scope;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.beans.MutablePropertyValues;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.orm.jpa.support.PersistenceAnnotationBeanPostProcessor;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import tools.jackson.databind.json.JsonMapper;
import static com.nori.tc.ui.core.port.db.TcAiApprovalPort.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "NORI_TC_AI_TEST_ADMIN_JDBC", matches = "jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/nori_tc_ai_phase3_test")
class TcAiAccessApprovalPostgresTest {
    private static final String EQP = "P3_TEST_EQP";
    private static final String SUBJECT = "99000901";
    private static final long VERSION = 99000901L;
    private static final String ROW_A = flowRow(EQP, VERSION, 99000901L);
    private static final String ROW_B = flowRow(EQP, VERSION, 99000902L);
    private static final String DIGEST = "d".repeat(64);
    private static final Set<String> PERMISSIONS = Set.of("EQP_READ", "MODEL_READ", "AI_DOC_READ", "AI_ADMIN_DOC_READ");

    @Test void ordersJpaPolicyReadApprovalAndAuthoritativeWritesUsingTheSamePostgresLock() throws Exception {
        String url = System.getenv("NORI_TC_AI_TEST_ADMIN_JDBC");
        var admin = new DriverManagerDataSource(url, System.getenv("NORI_TC_AI_TEST_ADMIN_USER"), System.getenv("NORI_TC_AI_TEST_ADMIN_PASSWORD"));
        var runtime = new DriverManagerDataSource(url, System.getenv("NORI_TC_AI_TEST_RUNTIME_USER"), System.getenv("NORI_TC_AI_TEST_RUNTIME_PASSWORD"));
        new ResourceDatabasePopulator(new ClassPathResource("db/ai-access-fixture.sql")).execute(admin);
        var writes = new JdbcTemplate(admin);
        var connection = new LocalContainerEntityManagerFactoryBean();
        connection.setDataSource(runtime);
        connection.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
        connection.setPackagesToScan("com.nori.tc.db.jpa.common.entity.user");
        connection.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", "none"));
        connection.afterPropertiesSet();
        try (var factory = connection.getObject(); var threads = Executors.newVirtualThreadPerTaskExecutor()) {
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
            var users = new JpaUserPort(userStore);
            var permissions = new JpaPermissionPort(memberStore, mappingStore,
                    new TcUiPermissionJpaStore(em, repositories.getRepository(TcUiPermissionJpaRepository.class), new TcUiPermissionEntityMapperImpl()));
            var manager = new JpaTransactionManager(factory);
            manager.setDataSource(runtime);
            var store = new TcAiApprovalStore(new JdbcTemplate(runtime), manager, users, permissions, JsonMapper.builder().build());
            var resource = boundary("QUERY_SEND", scope(null, null));
            var grant = store.approveSend(resource);
            assertTrue(grant.allowed());
            assertFalse(store.approveSend(resource).allowed());
            var wrong = new QueryUse(grant.id(), "TC", SUBJECT, resource.jobId(), DIGEST, FLOW_TOOL, EQP, "0".repeat(64), "phase3", end());
            assertFalse(store.consumeQuery(wrong));
            var use = new QueryUse(grant.id(), "TC", SUBJECT, resource.jobId(), DIGEST, FLOW_TOOL, EQP, DIGEST, "phase3", end());
            assertTrue(store.consumeQuery(use));
            assertFalse(store.consumeQuery(use));
            var connectionTool = TcAiPublicTool.CONNECTION;
            var entry = new Scope(connectionTool.id(), EQP, null, null, DIGEST, connectionTool.permissions());
            var boundConnection = boundary("QUERY_SEND", entry);
            assertFalse(store.approveSend(boundConnection).allowed());
            var fieldName = "runtimeState.connectionState";
            for (var row : List.of(List.of("", ""), List.of(EQP, ""), List.of(EQP, fieldName))) {
                writes.update("INSERT INTO tc_ai_public_scope VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
                        Long.parseLong(SUBJECT), connectionTool.id(), EQP, row.get(0), row.get(1));
            }
            var connectionGrant = store.approveSend(boundConnection);
            assertTrue(connectionGrant.allowed());
            var connectionUse = new QueryUse(connectionGrant.id(), "TC", SUBJECT, boundConnection.jobId(), DIGEST,
                    connectionTool.id(), EQP, DIGEST, "phase3", end());
            assertTrue(store.consumeQuery(connectionUse));
            assertFalse(store.consumeQuery(connectionUse));
            var connectionField = boundary("RESULT_READ",
                    new Scope(connectionTool.id(), EQP, EQP, fieldName, DIGEST, connectionTool.permissions()));
            assertTrue(store.checkCurrent(connectionField).allowed());
            assertEquals(Map.of(EQP, Set.of(fieldName)), store.readPublic(SUBJECT, PERMISSIONS, connectionTool, EQP,
                    end(), TcAiApprovalPort.PublicAccess::fieldsByRow, Map.<String, Set<String>>of()));
            writes.update("DELETE FROM tc_ai_public_scope WHERE user_pk=? AND tool_id=? AND row_id<>''",
                    Long.parseLong(SUBJECT), connectionTool.id());
            assertFalse(store.checkCurrent(connectionField).allowed());
            assertTrue(store.checkCurrent(boundary("QUERY_RESULT", entry)).allowed());
            assertThrows(org.springframework.dao.DataAccessException.class, () ->
                    writes.update("UPDATE tc_ai_send_approval SET input_digest = ? WHERE decision_id = ?", DIGEST, grant.id()));

            var field = boundary("RESULT_READ", scope(ROW_A, WORKFLOW_FIELD));
            var sibling = boundary("RESULT_READ", scope(ROW_A, MESSAGE_FIELD));
            var another = boundary("RESULT_READ", scope(ROW_B, WORKFLOW_FIELD));
            assertTrue(store.checkCurrent(field).allowed());
            assertTrue(store.checkCurrent(sibling).allowed());
            assertTrue(store.checkCurrent(another).allowed());
            assertEquals(Map.of(), store.readFlows("99000902", PERMISSIONS, EQP, end(),
                    TcAiApprovalPort.FlowAccess::fieldsByFlow, Map.<Long, Set<String>>of()));
            writes.update("DELETE FROM tc_ai_public_scope WHERE user_pk=? AND row_id=? AND field_id=?", Long.parseLong(SUBJECT), ROW_A, WORKFLOW_FIELD);
            assertFalse(store.checkCurrent(field).allowed());
            assertTrue(store.checkCurrent(sibling).allowed());
            assertTrue(store.checkCurrent(another).allowed());
            var projected = store.readFlows(SUBJECT, PERMISSIONS, EQP, end(), TcAiApprovalPort.FlowAccess::fieldsByFlow, Map.<Long, Set<String>>of());
            assertEquals(Map.of(99000901L, Set.of(MESSAGE_FIELD), 99000902L, FLOW_FIELDS), projected);
            writes.update("INSERT INTO tc_ai_public_scope VALUES (?, ?, ?, ?, ?)", Long.parseLong(SUBJECT), FLOW_TOOL, EQP, ROW_A, WORKFLOW_FIELD);
            writes.update("DELETE FROM tc_ai_public_scope WHERE user_pk=? AND row_id=? AND field_id=''", Long.parseLong(SUBJECT), ROW_A);
            assertFalse(store.checkCurrent(sibling).allowed());
            assertTrue(store.checkCurrent(another).allowed());
            assertEquals(Map.of(), store.readFlows("99000902", PERMISSIONS, EQP, end(),
                    TcAiApprovalPort.FlowAccess::fieldsByFlow, Map.<Long, Set<String>>of()));
            writes.update("INSERT INTO tc_ai_public_scope VALUES (?, ?, ?, ?, '')", Long.parseLong(SUBJECT), FLOW_TOOL, EQP, ROW_A);
            for (String code : FLOW_PERMISSIONS) {
                writes.update("UPDATE tc_ui_permission SET is_active=false WHERE perm_code=?", code);
                assertFalse(store.checkCurrent(sibling).allowed());
                writes.update("UPDATE tc_ui_permission SET is_active=true WHERE perm_code=?", code);
                assertTrue(store.checkCurrent(sibling).allowed());
            }
            var userDoc = boundary("RESULT_READ", new Scope("document.user", "user", null, null, DIGEST, Set.of("AI_DOC_READ")));
            var adminDoc = boundary("RESULT_READ", new Scope("document.admin", "admin", null, null, DIGEST, Set.of("AI_DOC_READ", "AI_ADMIN_DOC_READ")));
            assertTrue(store.checkCurrent(userDoc).allowed() && store.checkCurrent(adminDoc).allowed());
            writes.update("UPDATE tc_ui_permission SET is_active=false WHERE perm_code='AI_ADMIN_DOC_READ'");
            assertTrue(store.checkCurrent(userDoc).allowed());
            assertFalse(store.checkCurrent(adminDoc).allowed());
            writes.update("UPDATE tc_ui_permission SET is_active=true WHERE perm_code='AI_ADMIN_DOC_READ'");
            try (var revocation = admin.getConnection()) {
                revocation.setAutoCommit(false);
                try (var statement = revocation.createStatement()) {
                    statement.executeUpdate("UPDATE tc_user_group SET is_active=false WHERE group_id=99000901");
                }
                var denied = boundary("QUERY_SEND", scope(null, null));
                var waiting = threads.submit(() -> store.approveSend(denied));
                assertThrows(TimeoutException.class, () -> waiting.get(200, TimeUnit.MILLISECONDS));
                revocation.commit();
                assertFalse(waiting.get(4, TimeUnit.SECONDS).allowed());
                assertEquals(0L, writes.queryForObject("SELECT count(*) FROM tc_ai_send_approval WHERE boundary_id=?", Long.class, denied.boundaryId()));
            }
            writes.update("UPDATE tc_user_group SET is_active=true WHERE group_id=99000901");
            var beforeMove = boundary("QUERY_SEND", scope(null, null));
            var oldModel = store.approveSend(beforeMove);
            assertTrue(oldModel.allowed());
            writes.update("UPDATE tc_eqp SET model_version_key=99000902 WHERE eqp_id=?", EQP);
            assertFalse(store.checkCurrent(sibling).allowed());
            assertFalse(store.approveSend(boundary("MODEL_SEND", scope(ROW_A, MESSAGE_FIELD))).allowed());
            assertFalse(store.consumeQuery(new QueryUse(oldModel.id(), "TC", SUBJECT, beforeMove.jobId(),
                    DIGEST, FLOW_TOOL, EQP, DIGEST, "phase3", end())));
        }
    }

    private static Scope scope(String row, String field) { return new Scope(FLOW_TOOL, EQP, row, field, DIGEST, FLOW_PERMISSIONS); }
    private static Boundary boundary(String purpose, Scope scope) {
        return new Boundary("TC", SUBJECT, UUID.randomUUID().toString(), purpose, UUID.randomUUID(), 1, "phase3",
                end(), List.of(scope), purpose.endsWith("SEND") ? DIGEST : null, DIGEST, PERMISSIONS);
    }
    private static Instant end() { return Instant.now().plusSeconds(20); }
}
