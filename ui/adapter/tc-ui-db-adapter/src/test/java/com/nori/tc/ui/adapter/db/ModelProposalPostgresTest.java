package com.nori.tc.ui.adapter.db;

import com.nori.tc.db.core.model.store.TcModelStore;
import com.nori.tc.db.jpa.common.config.TcDbJpaMapperConfiguration;
import com.nori.tc.db.jpa.common.config.TcDbJpaStoreConfiguration;
import com.nori.tc.ui.core.exception.UiConflictException;
import com.nori.tc.ui.core.exception.UiNotFoundException;
import com.nori.tc.ui.core.modelchange.ModelChangePreview.Cell;
import com.nori.tc.ui.core.modelchange.ModelProposal;
import com.nori.tc.ui.core.modelchange.ModelProposal.Status;
import com.nori.tc.ui.core.modelchange.ModelProposalService;
import com.nori.tc.ui.core.port.db.EqpQueryPort;
import com.nori.tc.ui.core.port.db.ModelBranchCommandPort;
import com.nori.tc.ui.core.port.db.ModelBranchCommandPort.CheckinBranchEditVersionCommand;
import com.nori.tc.ui.core.port.db.ModelBranchCommandPort.CheckoutBranchVersionCommand;
import com.nori.tc.ui.core.port.db.ModelCrudPort;
import com.nori.tc.ui.core.port.db.ModelDetailCommandPort;
import com.nori.tc.ui.core.port.db.ModelDetailCommandPort.DetailRowCommand;
import com.nori.tc.ui.core.port.db.ModelDetailQueryPort;
import com.nori.tc.ui.core.port.db.ModelProposalPort;
import com.nori.tc.ui.core.port.db.ModelRootCommandPort;
import com.nori.tc.ui.core.port.db.PermissionPort;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort.Boundary;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort.QueryUse;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort.Scope;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort.Verdict;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import com.nori.tc.ui.core.port.db.UserPort;
import com.nori.tc.ui.domain.auth.UiUserAccount;
import com.nori.tc.ui.domain.auth.UiUserStatus;
import jakarta.persistence.EntityManager;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 실제 마이그레이션 전체를 적용한 PostgreSQL에서 변경안의 저장, 적용, 되돌림과 화면 저장과의 경합을 확인합니다. */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class ModelProposalPostgresTest {
    /** 마이그레이션의 정본은 옆 저장소에 있습니다. */
    private static final Path MIGRATIONS = Path.of("..", "..", "..", "..", "nori-tc-exec", "db", "migration");
    private static final long KIM = 7;
    private static final long LEE = 8;
    private static final String DIGEST = "d".repeat(64);

    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"));

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        try (var connection = open(); var statement = connection.createStatement()) {
            // Flyway처럼 파일마다 한 트랜잭션으로 적용합니다.
            for (Path file : migrations()) {
                statement.execute(Files.readString(file));
                connection.commit();
            }
        }
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "none");
    }

    private static List<Path> migrations() throws IOException {
        try (var files = Files.list(MIGRATIONS)) {
            var sorted = files.filter(file -> file.getFileName().toString().matches("V\\d+__.*\\.sql"))
                    .sorted(Comparator.comparingInt(file -> Integer.parseInt(file.getFileName().toString().replaceAll("^V(\\d+)__.*", "$1")))).toList();
            assertEquals(13, sorted.size());
            return sorted;
        }
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @EntityScan("com.nori.tc.db.jpa.common.entity")
    @EnableJpaRepositories("com.nori.tc.db.jpa.common.repository")
    @Import({TcDbJpaStoreConfiguration.class, TcDbJpaMapperConfiguration.class, JpaModelManagementPort.class, JpaModelDetailCommandPort.class,
            JpaModelDetailQueryPort.class, JpaModelCrudPort.class, JpaEqpQueryPort.class})
    static class TestApp {
        @Bean UserPort users() {
            var users = mock(UserPort.class);
            when(users.findByUserPk(KIM)).thenReturn(Optional.of(new UiUserAccount(KIM, "kim", "시험", "unused", UiUserStatus.ACTIVE, null)));
            when(users.findByUserPk(LEE)).thenReturn(Optional.of(new UiUserAccount(LEE, "lee", "시험", "unused", UiUserStatus.ACTIVE, null)));
            return users;
        }

        @Bean JdbcModelProposalPort proposals(JdbcTemplate jdbc, TcModelStore models, PlatformTransactionManager manager) {
            return new JdbcModelProposalPort(jdbc, models, manager);
        }

        @Bean ModelProposalService service(ModelProposalPort proposals, ModelCrudPort models, ModelDetailQueryPort details,
                                           ModelDetailCommandPort commands, ModelBranchCommandPort branches, EqpQueryPort equipment, UserPort users) {
            return new ModelProposalService(proposals, models, details, commands, branches, equipment, users);
        }
    }

    @Autowired private ModelProposalService service;
    @Autowired private ModelDetailCommandPort screen;
    @Autowired private ModelBranchCommandPort branches;
    @Autowired private ModelRootCommandPort models;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private EntityManager entities;
    @Autowired private PlatformTransactionManager manager;
    @Autowired private UserPort users;
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final String model = "모델 #" + UUID.randomUUID();

    @AfterEach
    void stopThreads() { threads.shutdownNow(); }

    @Test
    void mixedChangesOfSeveralKindsAreSavedAndOtherRowsStay() {
        long edit = version("EDIT", "SOCKET", "kim");
        parameters(edit, "C", "3", "A", "1", "B", "2");
        socketMessage(edit, "WO", "작업 시작");
        socketMessage(edit, "END", null);
        var proposal = propose("[" + set("A", "10") + "," + remove("model-parameter", "B") + "," + add("model-parameter", "가/나 '#\\\"", "x") + ","
                + change("SET", "socket-message", "WO", "{\"description\":null}") + "," + remove("socket-message", "END") + "," + add("mes-message", "MES_A", null) + "]");
        assertEquals(proposal, service.find(proposal.id(), KIM));
        assertEquals(List.of(new Cell("value", "2", null), new Cell("description", null, null)), proposal.preview().get(1).cells());
        assertEquals(List.of("C=3", "A=1", "B=2"), parameters(edit));

        var applied = service.apply(proposal.id(), KIM, "kim");
        assertEquals(List.of(Status.APPLIED, "kim", edit), List.of(applied.status(), applied.appliedBy(), applied.appliedVersionKey()));
        assertEquals(applied, service.find(proposal.id(), KIM));
        assertEquals(List.of("C=3", "A=10", "가/나 '#\"=x"), parameters(edit));
        assertEquals(List.of("WO=null"), rows("SELECT socket_msg_name || '=' || coalesce(description, 'null') FROM tc_model_socket_message WHERE model_version_key = ?", edit));
        assertEquals(List.of("MES_A"), rows("SELECT mes_msg_name FROM tc_model_mes_message WHERE model_version_key = ?", edit));
    }

    @ParameterizedTest
    @CsvSource({"SECS, secs-message, tc_model_secs_message, secs_msg", "SOCKET, socket-message, tc_model_socket_message, socket_msg",
            "PLC, mes-message, tc_model_mes_message, mes_msg"})
    void messageRowsKeepTheScreenOrder(String protocol, String node, String table, String column) {
        long edit = version("EDIT", protocol, "kim");
        for (String name : List.of("M3", "M1", "M2")) {
            jdbc.update("INSERT INTO " + table + " (model_version_key, " + column + "_name, description) VALUES (?, ?, ?)", edit, name, "설명 " + name);
        }
        service.apply(propose("[" + remove(node, "M1") + "," + add(node, "M0", null) + "]").id(), KIM, "kim");
        assertEquals(List.of("M3=설명 M3", "M2=설명 M2", "M0=-"), rows("SELECT " + column + "_name || '=' || coalesce(description, '-') FROM " + table
                + " WHERE model_version_key = ? ORDER BY " + column + "_key", edit));
    }

    @Test
    void valuesUpToTheColumnSizeAreSaved() {
        long edit = version("EDIT", "SOCKET", "kim");
        String name = "N".repeat(1000);
        String value = "가".repeat(2000);
        service.apply(propose("[" + add("model-parameter", name, value) + "]").id(), KIM, "kim");
        assertEquals(List.of(name + "=" + value), parameters(edit));
    }

    @Test
    void withoutAnEditVersionApplyingChecksOutAndLeavesTheSourceVersion() {
        long source = version("26.07.09.0000", "SOCKET", "lee");
        everyKind(source);
        var proposal = propose("[" + set("P1", "30") + "]");
        assertFalse(proposal.baseIsEdit());
        long edit = service.apply(proposal.id(), KIM, "kim").appliedVersionKey();
        assertNotEquals(source, edit);
        assertEquals(List.of("EDIT/kim"), rows("SELECT model_version || '/' || updated_by FROM tc_model_version WHERE model_version_key = ?", edit));
        assertEquals(List.of("P1=1", "P2=2"), parameters(source));
        assertEquals(List.of("P1=30", "P2=2"), parameters(edit));
        for (String table : List.of("tc_model_socket_message", "tc_model_mes_message", "tc_model_variableid", "tc_model_message_flow", "tc_model_mdf",
                "tc_model_dcop_item", "tc_model_message_flow_dcop_item", "tc_model_plc_group")) {
            assertEquals(1, count("SELECT count(*) FROM " + table + " WHERE model_version_key = ?", edit), table);
        }
    }

    @Test
    void digestIsTheSameAfterCheckoutAndChangesWithEveryKind() {
        long source = version("26.07.09.0000", "SOCKET", "lee");
        everyKind(source);
        String original = digest();
        long edit = checkout(source, "kim");
        assertEquals(original, digest());

        String before = original;
        for (String update : List.of("tc_model_param SET description = 'x'", "tc_model_secs_message SET description = 'x'",
                "tc_model_socket_message SET description = 'x'", "tc_model_mes_message SET description = 'x'", "tc_model_variableid SET variable_id_type = 'DVID'",
                "tc_model_reportid SET enabled = NOT enabled", "tc_model_eventid SET report_id = 'x'", "tc_model_message_flow SET workflow_filter = '{}'",
                "tc_model_mdf SET mdf_file = '\\x02'", "tc_model_dcop_item SET order_rule = 9", "tc_model_plc_group SET start_address = 9")) {
            assertTrue(jdbc.update("UPDATE " + update + " WHERE model_version_key = ?", edit) > 0, update);
            before = changedFrom(before, update);
        }
        assertEquals(1, jdbc.update("UPDATE tc_model_plc_register SET scale = 0.5 WHERE group_key IN "
                + "(SELECT group_key FROM tc_model_plc_group WHERE model_version_key = ?)", edit));
        before = changedFrom(before, "plc register");
        long item = jdbc.queryForObject("INSERT INTO tc_model_dcop_item (model_version_key, dcop_item_name) VALUES (?, 'ITEM2') RETURNING dcop_item_key", Long.class, edit);
        before = changedFrom(before, "dcop item");
        jdbc.update("INSERT INTO tc_model_message_flow_dcop_item (message_flow_key, dcop_item_key, model_version_key) "
                + "SELECT message_flow_key, ?, model_version_key FROM tc_model_message_flow WHERE model_version_key = ?", item, edit);
        before = changedFrom(before, "flow dcop item");

        jdbc.update("UPDATE tc_model_param SET updated_at = now() + interval '1 day' WHERE model_version_key = ?", edit);
        assertEquals(before, digest());
    }

    @Test
    void anotherUsersEditVersionIsRejectedBeforeAndRefusedAfterTheProposal() {
        long source = version("26.07.09.0000", "SOCKET", "lee");
        parameters(source, "A", "1");
        var proposal = propose("[" + set("A", "2") + "]");
        long edit = checkout(source, "lee");
        assertThrows(UiConflictException.class, () -> service.apply(proposal.id(), KIM, "kim"));
        assertEquals(List.of("A=1"), parameters(edit));
        var answer = service.propose("other", KIM, model, "[" + set("A", "2") + "]").orElseThrow();
        assertNull(answer.proposal());
        assertEquals(List.of("lee님이 편집 중인 모델이라 바꿀 수 없습니다."), answer.problems());
    }

    @Test
    void applyingAgainReturnsTheFirstResultEvenAfterTheModelMoved() {
        long edit = version("EDIT", "SOCKET", "kim");
        var proposal = propose("[" + add("model-parameter", "A", "1") + "]");
        var first = service.apply(proposal.id(), KIM, "kim");
        screen.saveDetailRows(edit, "model-parameter", List.of(row("A", "5")));
        assertEquals(first, service.apply(proposal.id(), KIM, "kim"));
        assertEquals(List.of("A=5"), parameters(edit));
    }

    @Test
    void twoApplicationsAtOnceSaveOnce() throws Exception {
        for (int round = 0; round < 5; round++) {
            String name = "모델 동시 " + UUID.randomUUID();
            parameters(version(name, "26.07.09.0000", "SOCKET", "lee"), "A", "1");
            var proposal = service.propose("job", KIM, name, "[" + add("model-parameter", "B", "2") + "]").orElseThrow().proposal();
            var results = together(() -> service.apply(proposal.id(), KIM, "kim"), () -> service.apply(proposal.id(), KIM, "kim"));
            assertEquals(results.get(0).get(20, TimeUnit.SECONDS), results.get(1).get(20, TimeUnit.SECONDS));
            assertEquals(List.of("A=1", "B=2"), parameters(results.getFirst().get().appliedVersionKey()));
            assertEquals(1, count("SELECT count(*) FROM tc_model_version v JOIN tc_model m USING (model_key) WHERE model_version = 'EDIT' AND model_name = ?", name));
        }
    }

    @Test
    void screenSaveAfterTheProposalMakesItStale() {
        long edit = version("EDIT", "SOCKET", "kim");
        parameters(edit, "A", "1");
        var proposal = propose("[" + set("A", "2") + "]");
        // 바꾸려는 종류가 아니어도 기준이 달라진 것입니다.
        screen.saveDetailRows(edit, "mes-message", List.of(row("NEW", null)));
        for (int attempt = 0; attempt < 2; attempt++) {
            assertTrue(assertThrows(UiConflictException.class, () -> service.apply(proposal.id(), KIM, "kim")).getMessage().contains("모델이 바뀌어"));
            assertEquals(Status.STALE, service.find(proposal.id(), KIM).status());
        }
        assertEquals(List.of("A=1"), parameters(edit));
        assertNotEquals(proposal.id(), propose("next", "[" + set("A", "2") + "]").id());
    }

    @Test
    void savingTheSameRowsOnTheScreenKeepsTheProposal() {
        long edit = version("EDIT", "SOCKET", "kim");
        parameters(edit, "A", "1", "B", "2");
        var proposal = propose("[" + set("A", "2") + "]");
        screen.saveDetailRows(edit, "model-parameter", List.of(row("A", "1"), row("B", "2")));
        assertEquals(Status.APPLIED, service.apply(proposal.id(), KIM, "kim").status());
    }

    @Test
    void checkedInOrDeletedModelMakesTheProposalStale() {
        long edit = version("EDIT", "SOCKET", "kim");
        var checkedIn = propose("[" + add("model-parameter", "A", "1") + "]");
        branches.checkinBranchEditVersion(new CheckinBranchEditVersionCommand(edit, "체크인", "kim"));
        assertThrows(UiConflictException.class, () -> service.apply(checkedIn.id(), KIM, "kim"));
        var deleted = propose("next", "[" + add("model-parameter", "A", "1") + "]");
        models.deleteModel(jdbc.queryForObject("SELECT model_key FROM tc_model WHERE model_name = ?", Long.class, model));
        assertThrows(UiConflictException.class, () -> service.apply(deleted.id(), KIM, "kim"));
        assertEquals(Status.STALE, service.find(deleted.id(), KIM).status());
    }

    @Test
    void expiredAndOtherPeoplesProposalsAreNotApplied() {
        long edit = version("EDIT", "SOCKET", "kim");
        var proposal = propose("[" + add("model-parameter", "A", "1") + "]");
        assertThrows(UiNotFoundException.class, () -> service.find(proposal.id(), LEE));
        assertThrows(UiNotFoundException.class, () -> service.apply(proposal.id(), LEE, "lee"));
        assertThrows(UiNotFoundException.class, () -> service.find(UUID.randomUUID(), KIM));
        assertThrows(UiNotFoundException.class, () -> service.apply(UUID.randomUUID(), KIM, "kim"));
        jdbc.update("UPDATE tc_model_change_proposal SET expires_at = now() - interval '1 second' WHERE proposal_id = ?", proposal.id());
        assertTrue(assertThrows(UiConflictException.class, () -> service.apply(proposal.id(), KIM, "kim")).getMessage().contains("유효 시간"));
        assertEquals(Status.EXPIRED, service.find(proposal.id(), KIM).statusAt(Instant.now()));
        assertEquals(List.of(), parameters(edit));
    }

    @Test
    void failureInTheMiddleLeavesTheModelAndTheProposalAsTheyWere() {
        parameters(version("26.07.09.0000", "SOCKET", "lee"), "A", "1");
        var proposal = propose("[" + set("A", "2") + "," + add("mes-message", "BOOM", null) + "]");
        jdbc.execute("ALTER TABLE tc_model_mes_message ADD CONSTRAINT ck_test_boom CHECK (mes_msg_name <> 'BOOM')");
        try {
            assertThrows(RuntimeException.class, () -> service.apply(proposal.id(), KIM, "kim"));
        } finally {
            jdbc.execute("ALTER TABLE tc_model_mes_message DROP CONSTRAINT ck_test_boom");
        }
        assertEquals(proposal, service.find(proposal.id(), KIM));
        assertEquals(List.of("26.07.09.0000"), rows("SELECT model_version FROM tc_model_version v JOIN tc_model m USING (model_key) WHERE model_name = ?", model));
        assertEquals(List.of("A=2"), parameters(service.apply(proposal.id(), KIM, "kim").appliedVersionKey()));
    }

    @Test
    void sameJobAndChangesGiveOneProposalEvenAtOnce() throws Exception {
        version("EDIT", "SOCKET", "kim");
        String changes = "[" + add("model-parameter", "A", "1") + "]";
        var both = together(() -> propose("same", changes), () -> propose("same", changes));
        assertEquals(both.get(0).get(20, TimeUnit.SECONDS), both.get(1).get(20, TimeUnit.SECONDS));
        assertEquals(both.getFirst().get(), propose("same", changes));
        assertNotEquals(both.getFirst().get().id(), propose("other", changes).id());
        assertEquals(2, count("SELECT count(*) FROM tc_model_change_proposal WHERE model_name = ?", model));
    }

    @Test
    void equipmentUsingTheEditVersionIsNamedAndFindsItsModel() {
        long edit = version("EDIT", "SOCKET", "kim");
        String equipment = equipment(edit);
        var proposal = service.propose("job", KIM, equipment, "[" + add("model-parameter", "A", "1") + "]").orElseThrow().proposal();
        assertEquals(model, proposal.modelName());
        assertEquals(1, proposal.warnings().size());
        assertTrue(proposal.warnings().getFirst().contains(equipment));
        assertEquals(1, service.read(equipment, KIM).orElseThrow().equipmentCount());
    }

    @Test
    void approvalFindsTheModelByNameThenByEquipmentWithItsPermission() {
        long edit = version("EDIT", "SOCKET", "kim");
        String equipment = equipment(edit);
        long group = grant(KIM, "MODEL_READ", "MODEL_WRITE");
        assertEquals(List.of(Verdict.ALLOW, Verdict.DENY, Verdict.DENY), approve(model, equipment, "없는 모델"));
        jdbc.update("INSERT INTO tc_user_group_permission (group_id, perm_id) SELECT ?, perm_id FROM tc_ui_permission WHERE perm_code = 'EQP_READ'", group);
        assertEquals(List.of(Verdict.ALLOW, Verdict.ALLOW, Verdict.DENY), approve(model, equipment, "없는 모델"));

        // 설비로 찾은 질의는 그 설비가 같은 모델에 연결되어 있을 때만 소비됩니다.
        assertTrue(consume(equipment, () -> { }));
        long other = version(model + " 다른", "EDIT", "SOCKET", "kim");
        assertFalse(consume(equipment, () -> jdbc.update("UPDATE tc_eqp SET model_version_key = ? WHERE eqp_id = ?", other, equipment)));
        assertTrue(consume(model, () -> { }));
    }

    private TcAiApprovalStore approvals() {
        var permissions = mock(PermissionPort.class);
        when(permissions.findPermissionCodesByUserPk(KIM)).thenReturn(Set.of("MODEL_READ", "MODEL_WRITE", "EQP_READ"));
        return new TcAiApprovalStore(jdbc, manager, users, permissions, JsonMapper.builder().build());
    }

    private List<Verdict> approve(String... resources) {
        return approvals().checkCurrent(boundary(UUID.randomUUID(), Stream.of(resources).map(ModelProposalPostgresTest::scope).toList())).verdicts();
    }

    private boolean consume(String resource, Runnable between) {
        var boundary = boundary(UUID.randomUUID(), List.of(scope(resource)));
        var decision = approvals().approveSend(boundary);
        assertEquals(List.of(Verdict.ALLOW), decision.verdicts());
        between.run();
        return approvals().consumeQuery(new QueryUse(decision.id(), "TC", String.valueOf(KIM), boundary.jobId(), DIGEST,
                TcAiPublicTool.MODEL_CHANGE_CONTEXT.id(), resource, DIGEST, DIGEST, boundary.expiresAt()));
    }

    private static Scope scope(String resource) {
        return new Scope(TcAiPublicTool.MODEL_CHANGE_CONTEXT.id(), resource, null, null, DIGEST, TcAiPublicTool.MODEL_CHANGE_CONTEXT.permissions());
    }

    private static Boundary boundary(UUID id, List<Scope> scopes) {
        return new Boundary("TC", String.valueOf(KIM), id.toString(), "QUERY_SEND", id, 1, Instant.now().plusSeconds(20), scopes, DIGEST, DIGEST,
                Set.of("MODEL_READ", "MODEL_WRITE", "EQP_READ"));
    }

    /** 권한 정의 셋과, 그중 {@code codes}를 가진 그룹에 속한 사용자를 만듭니다. */
    private long grant(long user, String... codes) {
        jdbc.update("INSERT INTO tc_user_info (user_pk, company, department, user_name, user_id, user_id_norm, password_hash, email, password_changed_at) "
                + "VALUES (?, 'C', 'D', '시험', 'kim', 'kim', 'unused', 'kim@example.invalid', now())", user);
        for (String code : List.of("MODEL_READ", "MODEL_WRITE", "EQP_READ")) {
            jdbc.update("INSERT INTO tc_ui_permission (perm_code, perm_name, resource_type, resource) SELECT ?, ?, 'API', ? "
                    + "WHERE NOT EXISTS (SELECT 1 FROM tc_ui_permission WHERE perm_code = ?)", code, code, "/api/test/" + code, code);
        }
        long group = jdbc.queryForObject("INSERT INTO tc_user_group (group_code, group_name) VALUES ('TEST', '시험') RETURNING group_id", Long.class);
        jdbc.update("INSERT INTO tc_user_group_member (user_pk, group_id) VALUES (?, ?)", user, group);
        for (String code : codes) {
            jdbc.update("INSERT INTO tc_user_group_permission (group_id, perm_id) SELECT ?, perm_id FROM tc_ui_permission WHERE perm_code = ?", group, code);
        }
        return group;
    }

    /** 화면 저장이 행을 지운 뒤 적용이 버전을 잠그면 서로 기다립니다. 물러나는 쪽은 언제나 적용입니다. */
    @Test
    void screenSaveInProgressWinsAndTheApplicationSeesIt() throws Exception {
        long edit = version("EDIT", "SOCKET", "kim");
        parameters(edit, "A", "1", "B", "2");
        var proposal = propose("[" + set("A", "10") + "]");
        Future<ModelProposal> applying = new TransactionTemplate(manager).execute(status -> {
            screen.saveDetailRows(edit, "model-parameter", List.of());
            entities.flush();
            var started = threads.submit(() -> service.apply(proposal.id(), KIM, "kim"));
            awaitBlocked();
            screen.saveDetailRows(edit, "model-parameter", List.of(row("A", "7"), row("B", "2")));
            return started;
        });
        assertInstanceOf(UiConflictException.class, failure(applying));
        assertEquals(List.of("A=7", "B=2"), parameters(edit));
        assertEquals(Status.STALE, service.find(proposal.id(), KIM).status());
    }

    @Test
    void screenSaveAndApplicationAtTheSameTimeNeverMixTheirRows() throws Exception {
        for (int round = 0; round < 12; round++) {
            long screenDelay = round * 25L;
            String name = "모델 경합 " + UUID.randomUUID();
            long edit = version(name, "EDIT", "SOCKET", "kim");
            parameters(edit, "A", "1", "B", "2", "C", "3");
            var proposal = service.propose("job", KIM, name, "[" + set("A", "10") + "," + remove("model-parameter", "C") + "]").orElseThrow().proposal();
            var both = together(() -> {
                // 시작을 조금씩 늦춰 화면이 먼저인 경우와 적용이 먼저인 경우를 모두 만듭니다.
                Thread.sleep(screenDelay);
                screen.saveDetailRows(edit, "model-parameter", List.of(row("A", "7"), row("B", "2"), row("C", "3")));
                return null;
            }, () -> service.apply(proposal.id(), KIM, "kim"));
            Throwable screenFailure = failure(both.get(0));
            Throwable applyFailure = failure(both.get(1));
            var rows = parameters(edit);
            // 옛 행을 읽은 사이 적용이 끝나면 화면 저장은 이미 없는 행을 지우려다 실패합니다. 교착이나 잠금 실패는 없어야 합니다.
            if (screenFailure != null) assertTrue(overtaken(screenFailure), () -> "화면 저장 실패: " + causes(screenFailure));
            if (applyFailure != null) assertInstanceOf(UiConflictException.class, applyFailure);
            assertEquals(screenFailure == null ? List.of("A=7", "B=2", "C=3") : List.of("A=10", "B=2"), rows);
            assertEquals(applyFailure == null ? Status.APPLIED : Status.STALE, service.find(proposal.id(), KIM).status());
        }
    }

    @Test
    void checkoutsOfDifferentModelsAtOnceDoNotBlockEachOtherForever() throws Exception {
        for (int round = 0; round < 3; round++) {
            var works = new ArrayList<Callable<ModelProposal>>();
            for (int index = 0; index < 2; index++) {
                String name = "모델 체크아웃 " + UUID.randomUUID();
                everyKind(version(name, "26.07.09.0000", "SOCKET", "lee"));
                var proposal = service.propose("job", KIM, name, "[" + set("P1", "30") + "]").orElseThrow().proposal();
                works.add(() -> service.apply(proposal.id(), KIM, "kim"));
            }
            for (var work : together(works.get(0), works.get(1))) assertEquals(Status.APPLIED, work.get(20, TimeUnit.SECONDS).status());
        }
    }

    @Test
    void saveThatDoesNotEndLeavesTheProposalPending() throws Exception {
        long edit = version("EDIT", "SOCKET", "kim");
        parameters(edit, "A", "1");
        var proposal = propose("[" + set("A", "2") + "]");
        try (Connection other = open(); var statement = other.createStatement()) {
            statement.execute("SELECT 1 FROM tc_model_version WHERE model_version_key = " + edit + " FOR UPDATE");
            assertTrue(assertThrows(UiConflictException.class, () -> service.apply(proposal.id(), KIM, "kim")).getMessage().contains("다른 저장이 진행 중"));
            other.rollback();
        }
        assertEquals(proposal, service.find(proposal.id(), KIM));
        assertEquals(Status.APPLIED, service.apply(proposal.id(), KIM, "kim").status());
    }

    @Test
    void checkoutWaitsForTheAiPolicyLockAndThenFinishes() throws Exception {
        long source = version("26.07.09.0000", "SOCKET", "lee");
        everyKind(source);
        var proposal = propose("[" + set("P1", "30") + "]");
        Future<ModelProposal> applying;
        try (Connection other = open(); var statement = other.createStatement()) {
            statement.execute("SELECT public.tc_ai_lock_policy()");
            applying = threads.submit(() -> service.apply(proposal.id(), KIM, "kim"));
            awaitBlocked();
            // 정책 잠금을 기다리는 동안 모델은 잠그지 않아 화면 저장이 막히지 않습니다.
            statement.execute("SELECT 1 FROM tc_model_version WHERE model_version_key = " + source + " FOR UPDATE NOWAIT");
            other.rollback();
        }
        assertEquals(Status.APPLIED, applying.get(20, TimeUnit.SECONDS).status());
    }

    private ModelProposal propose(String changes) { return propose("job", changes); }

    private ModelProposal propose(String job, String changes) {
        var answer = service.propose(job, KIM, model, changes).orElseThrow();
        assertEquals(List.of(), answer.problems());
        return answer.proposal();
    }

    private String digest() { return propose(UUID.randomUUID().toString(), "[" + set("P1", "30") + "]").baseDigest(); }

    private String changedFrom(String before, String what) {
        String now = digest();
        assertNotEquals(before, now, what);
        return now;
    }

    private long checkout(long source, String user) {
        return branches.checkoutBranchVersion(new CheckoutBranchVersionCommand(source, user)).modelVersionKey();
    }

    private <T> List<Future<T>> together(Callable<T> first, Callable<T> second) {
        var barrier = new CyclicBarrier(2);
        return List.of(first, second).stream().map(work -> threads.submit(() -> {
            barrier.await();
            return work.call();
        })).toList();
    }

    private static Throwable failure(Future<?> work) throws Exception {
        try {
            work.get(20, TimeUnit.SECONDS);
            return null;
        } catch (ExecutionException failed) {
            return failed.getCause();
        }
    }

    /** 다른 저장이 먼저 끝나 행이 없어졌거나(낙관적 잠금) 같은 이름이 이미 있는(23505) 실패입니다. */
    private static boolean overtaken(Throwable failure) {
        return causes(failure).stream().anyMatch(cause -> cause instanceof OptimisticLockingFailureException
                || cause instanceof SQLException sql && "23505".equals(sql.getSQLState()));
    }

    private static List<Throwable> causes(Throwable failure) {
        return Stream.iterate(failure, Objects::nonNull, Throwable::getCause).toList();
    }

    private static void awaitBlocked() {
        try (Connection watcher = open(); var statement = watcher.createStatement()) {
            Instant limit = Instant.now().plusSeconds(10);
            while (Instant.now().isBefore(limit)) {
                try (var row = statement.executeQuery("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND datname = current_database()")) {
                    row.next();
                    if (row.getInt(1) > 0) return;
                }
                watcher.rollback();
                Thread.sleep(5);
            }
        } catch (SQLException | InterruptedException failure) {
            throw new IllegalStateException(failure);
        }
        fail("적용이 잠금을 기다리지 않았습니다.");
    }

    private static Connection open() throws SQLException {
        Connection connection = POSTGRES.createConnection("");
        connection.setAutoCommit(false);
        return connection;
    }

    private String equipment(long version) {
        String equipment = "E" + UUID.randomUUID();
        long line = jdbc.queryForObject("INSERT INTO tc_line (line_code, line_name) VALUES (?, 'L') RETURNING line_key", Long.class, equipment);
        jdbc.update("INSERT INTO tc_eqp (eqp_id, line_key, comm_interface, comm_mode, is_dev, eqp_ip, eqp_port, model_version_key) "
                + "VALUES (?, ?, 'SOCKET', 'ACTIVE', true, '127.0.0.1', 5000, ?)", equipment, line, version);
        return equipment;
    }

    private long version(String version, String protocol, String owner) { return version(model, version, protocol, owner); }

    private long version(String name, String version, String protocol, String owner) {
        jdbc.update("INSERT INTO tc_model (model_name, comm_interface) VALUES (?, ?) ON CONFLICT DO NOTHING", "ROOT_" + protocol, protocol);
        long key = jdbc.queryForObject("INSERT INTO tc_model (model_name, comm_interface, parent_model, created_by, updated_by) VALUES (?, ?, ?, ?, ?) RETURNING model_key",
                Long.class, name, protocol, "ROOT_" + protocol, owner, owner);
        return jdbc.queryForObject("INSERT INTO tc_model_version (model_key, model_version, status, created_by, updated_by) VALUES (?, ?, 'DEVELOP', ?, ?) RETURNING model_version_key",
                Long.class, key, version, owner, owner);
    }

    private void parameters(long version, String... namesAndValues) {
        for (int index = 0; index < namesAndValues.length; index += 2) {
            jdbc.update("INSERT INTO tc_model_param (model_version_key, param_name, param_value) VALUES (?, ?, ?)", version, namesAndValues[index], namesAndValues[index + 1]);
        }
    }

    private List<String> parameters(long version) {
        return rows("SELECT param_name || '=' || coalesce(param_value, 'null') FROM tc_model_param WHERE model_version_key = ? ORDER BY model_param_key", version);
    }

    private void socketMessage(long version, String name, String description) {
        jdbc.update("INSERT INTO tc_model_socket_message (model_version_key, socket_msg_name, description) VALUES (?, ?, ?)", version, name, description);
    }

    /** 상세 12개 종류에 한 행 이상씩 넣습니다. */
    private void everyKind(long version) {
        parameters(version, "P1", "1", "P2", "2");
        socketMessage(version, "WO", "설명");
        jdbc.update("INSERT INTO tc_model_secs_message (model_version_key, secs_msg_name) VALUES (?, 'S1F1')", version);
        jdbc.update("INSERT INTO tc_model_mes_message (model_version_key, mes_msg_name) VALUES (?, 'MES_A')", version);
        jdbc.update("INSERT INTO tc_model_variableid (model_version_key, variable_id, variable_id_type) VALUES (?, '1001', 'SVID')", version);
        jdbc.update("INSERT INTO tc_model_reportid (model_version_key, report_id, variable_id, enabled) VALUES (?, 'R1', '1001', true)", version);
        jdbc.update("INSERT INTO tc_model_eventid (model_version_key, event_id, report_id, enabled) VALUES (?, 'E1', 'R1', true)", version);
        long flow = jdbc.queryForObject("INSERT INTO tc_model_message_flow (model_version_key, workflow_name, message_name, action_name) "
                + "VALUES (?, 'WORK', 'WO', 'ACT') RETURNING message_flow_key", Long.class, version);
        jdbc.update("INSERT INTO tc_model_mdf (model_version_key, mdf_name, mdf_file) VALUES (?, 'MDF', '\\x01')", version);
        long item = jdbc.queryForObject("INSERT INTO tc_model_dcop_item (model_version_key, dcop_item_name, event_id, order_rule) "
                + "VALUES (?, 'ITEM', 'E1', 1) RETURNING dcop_item_key", Long.class, version);
        jdbc.update("INSERT INTO tc_model_message_flow_dcop_item (message_flow_key, dcop_item_key, model_version_key) VALUES (?, ?, ?)", flow, item, version);
        long group = jdbc.queryForObject("INSERT INTO tc_model_plc_group (model_version_key, message_name, area, start_address, read_count, poll_period_ms) "
                + "VALUES (?, 'GROUP_A', 'COIL', 1, 1, 1000) RETURNING group_key", Long.class, version);
        jdbc.update("INSERT INTO tc_model_plc_register (group_key, word_offset, variable_name, data_type, scale) VALUES (?, 0, 'V', 'BOOL', 0.1)", group);
    }

    private List<String> rows(String sql, Object... arguments) { return jdbc.queryForList(sql, String.class, arguments); }

    private int count(String sql, Object argument) { return jdbc.queryForObject(sql, Integer.class, argument); }

    private static DetailRowCommand row(String name, String value) {
        var cells = new ArrayList<String>();
        cells.add(name);
        cells.add(value);
        return new DetailRowCommand(null, cells);
    }

    private static String set(String name, String value) { return change("SET", "model-parameter", name, "{\"value\":\"" + value + "\"}"); }

    private static String add(String node, String name, String value) {
        return change("ADD", node, name, value == null ? "{}" : "{\"value\":\"" + value + "\"}");
    }

    private static String remove(String node, String name) { return change("REMOVE", node, name, "{}"); }

    private static String change(String op, String node, String name, String cells) {
        return "{\"op\":\"" + op + "\",\"node\":\"" + node + "\",\"name\":\"" + name + "\",\"workflowName\":null,\"type\":null,\"like\":null,\"cells\":" + cells + "}";
    }
}
