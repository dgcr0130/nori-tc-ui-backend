package com.nori.tc.ui.adapter.db;

import com.nori.tc.db.core.line.store.TcLineStore;
import com.nori.tc.db.core.model.store.TcModelStore;
import com.nori.tc.db.core.work.store.TcWorkLotStore;
import com.nori.tc.db.core.work.store.TcWorkStore;
import com.nori.tc.db.jpa.common.config.TcDbJpaMapperConfiguration;
import com.nori.tc.db.jpa.common.config.TcDbJpaStoreConfiguration;
import com.nori.tc.ui.core.exception.UiConflictException;
import com.nori.tc.ui.core.exception.UiNotFoundException;
import com.nori.tc.ui.core.modelchange.ModelChangePreview.Cell;
import com.nori.tc.ui.core.modelchange.ModelProposal;
import com.nori.tc.ui.core.modelchange.ModelProposal.Status;
import com.nori.tc.ui.core.modelchange.ModelProposalService;
import com.nori.tc.ui.core.modelchange.NewModel;
import com.nori.tc.ui.core.port.db.EqpQueryPort;
import com.nori.tc.ui.core.port.db.ModelBranchCommandPort;
import com.nori.tc.ui.core.port.db.ModelBranchCommandPort.CheckinBranchEditVersionCommand;
import com.nori.tc.ui.core.port.db.ModelBranchCommandPort.CheckoutBranchVersionCommand;
import com.nori.tc.ui.core.port.db.ModelCrudPort;
import com.nori.tc.ui.core.port.db.ModelDetailCommandPort;
import com.nori.tc.ui.core.port.db.ModelDetailCommandPort.DetailRowCommand;
import com.nori.tc.ui.core.port.db.ModelDetailQueryPort;
import com.nori.tc.ui.core.port.db.ModelFlowCommandPort;
import com.nori.tc.ui.core.port.db.ModelProposalPort;
import com.nori.tc.ui.core.port.db.ModelRootCommandPort;
import com.nori.tc.ui.core.port.db.ModelRootCommandPort.CreateRootModelCommand;
import com.nori.tc.ui.core.port.db.PermissionPort;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort.Boundary;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort.FlowAccess;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort.PublicAccess;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort.QueryUse;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort.Scope;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort.Verdict;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import com.nori.tc.ui.core.port.db.UserPort;
import com.nori.tc.ui.domain.auth.UiUserAccount;
import com.nori.tc.ui.domain.auth.UiUserStatus;
import com.nori.tc.ui.domain.common.model.UiProtocolType;
import jakarta.persistence.EntityManager;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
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
    private static final Set<String> READS = Set.of("MODEL_READ", "EQP_READ");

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
            JpaModelDetailQueryPort.class, JpaModelFlowCommandPort.class, JpaModelCrudPort.class, JpaEqpQueryPort.class})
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
                                           ModelDetailCommandPort commands, ModelFlowCommandPort flows, ModelRootCommandPort roots,
                                           ModelBranchCommandPort branches, EqpQueryPort equipment, UserPort users) {
            return new ModelProposalService(proposals, models, details, commands, flows, roots, branches, equipment, users);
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
    @Autowired private EqpQueryPort equipmentPort;
    @Autowired private ModelCrudPort modelPort;
    @Autowired private ModelDetailQueryPort details;
    @Autowired private ModelProposalPort proposals;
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

    /** 다른 사람이 편집 중이어도 모델을 고치는 도구가 보이는 편집본과 같은 버전을 읽습니다. */
    @Test
    void readingByModelNameGivesTheVersionThatChangesAreBasedOn() {
        grant(KIM, "MODEL_READ", "EQP_READ");
        long saved = version("26.07.09.0000", "SOCKET", "lee");
        everyKind(saved);
        assertReads(saved, model);
        assertEquals(List.of("P1=1", "P2=2"), readParameters(model));
        assertEquals(List.of(Verdict.ALLOW, Verdict.ALLOW), modelRows(model, saved));

        long edit = checkout(saved, "lee");
        jdbc.update("UPDATE tc_model_param SET param_value = '9' WHERE model_version_key = ? AND param_name = 'P1'", edit);
        assertEquals(edit, service.read(model, KIM).orElseThrow().version().modelVersionKey());
        assertReads(edit, model);
        assertEquals(List.of("P1=9", "P2=2"), readParameters(model));
        assertEquals(List.of(Verdict.DENY, Verdict.DENY), modelRows(model, saved));
        assertEquals(List.of(Verdict.ALLOW, Verdict.ALLOW), modelRows(model, edit));

        // 편집본이 없으면 버전 이름이 아니라 가장 나중에 만든 버전입니다.
        jdbc.update("DELETE FROM tc_model_version WHERE model_version_key = ?", edit);
        long newest = jdbc.queryForObject("INSERT INTO tc_model_version (model_key, model_version, status) SELECT model_key, '26.01.01.0000', 'DEVELOP' "
                + "FROM tc_model WHERE model_name = ? RETURNING model_version_key", Long.class, model);
        assertEquals(newest, service.read(model, KIM).orElseThrow().version().modelVersionKey());
        assertReads(newest, model);

        var stored = scope(TcAiPublicTool.MODEL, model, String.valueOf(newest));
        assertEquals(List.of(Verdict.ALLOW), approvals().checkCurrent(boundary(UUID.randomUUID(), List.of(stored))).verdicts());
        jdbc.update("DELETE FROM tc_model WHERE model_name = ?", model);
        assertReads(null, model);
        assertEquals(List.of(Verdict.DENY), approvals().checkCurrent(boundary(UUID.randomUUID(), List.of(stored))).verdicts());
    }

    @Test
    void readingByModelNameComesAfterTheEquipmentAndRefusesOtherNames() {
        long group = grant(KIM, "MODEL_READ", "EQP_READ");
        long linked = version("26.07.09.0000", "SOCKET", "lee");
        String equipment = equipment(linked);
        long sameName = version(equipment, "EDIT", "SOCKET", "lee");
        assertReads(linked, equipment);
        // 모델을 고치는 도구는 모델 이름을 먼저 봅니다.
        assertEquals(sameName, service.read(equipment, KIM).orElseThrow().version().modelVersionKey());

        String name = "Named " + UUID.randomUUID();
        long version = version(name, "26.07.09.0000", "SOCKET", "lee");
        assertReads(version, name);
        for (String other : List.of(name.toUpperCase(Locale.ROOT), " " + name, name + " ", "없는 모델")) assertReads(null, other);
        String empty = "버전 없는 모델 " + UUID.randomUUID();
        jdbc.update("INSERT INTO tc_model (model_name, comm_interface) VALUES (?, 'SOCKET')", empty);
        assertReads(null, empty);

        jdbc.update("DELETE FROM tc_user_group_permission WHERE group_id = ? AND perm_id = (SELECT perm_id FROM tc_ui_permission WHERE perm_code = 'EQP_READ')", group);
        assertEquals(List.of(version, -1L), List.of(modelVersion(name), flowVersion(name)));
        jdbc.update("DELETE FROM tc_user_group_permission WHERE group_id = ?", group);
        assertEquals(List.of(-1L, -1L), List.of(modelVersion(name), flowVersion(name)));
    }

    @Test
    void queryByModelNameIsConsumedOnlyWhileItsVersionStays() {
        grant(KIM, "MODEL_READ", "EQP_READ");
        for (var tool : List.of(TcAiPublicTool.MODEL, TcAiPublicTool.FLOWS)) {
            String name = "소비 모델 " + UUID.randomUUID();
            long saved = version(name, "26.07.09.0000", "SOCKET", "lee");
            assertTrue(consume(tool, name, () -> { }));
            assertFalse(consume(tool, name, () -> checkout(saved, "lee")));
            assertTrue(consume(tool, name, () -> { }));
            assertFalse(consume(tool, name, () -> jdbc.update("DELETE FROM tc_model WHERE model_name = ?", name)));

            // 설비로 읽는 질의는 이름이 같은 모델이 있어도 설비가 연결된 버전만 봅니다.
            String equipment = equipment(version("연결 모델 " + UUID.randomUUID(), "26.07.09.0000", "SOCKET", "lee"));
            long sameName = version(equipment, "26.07.09.0000", "SOCKET", "lee");
            assertTrue(consume(tool, equipment, () -> { }));
            assertFalse(consume(tool, equipment, () -> jdbc.update("UPDATE tc_eqp SET model_version_key = ? WHERE eqp_id = ?", sameName, equipment)));
        }
    }

    /** 두 도구의 판정과 실제로 읽는 모델이 같은 버전인지 확인합니다. {@code expected}가 null이면 두 도구 모두 거절합니다. */
    private void assertReads(Long expected, String resource) {
        long version = expected == null ? -1 : expected;
        assertEquals(List.of(version, version), List.of(modelVersion(resource), flowVersion(resource)), resource);
        var verdict = expected == null ? Verdict.DENY : Verdict.ALLOW;
        assertEquals(List.of(verdict, verdict), approvals().checkCurrent(boundary(UUID.randomUUID(),
                List.of(scope(TcAiPublicTool.MODEL, resource, null), scope(TcAiPublicTool.FLOWS, resource, null)))).verdicts(), resource);
        if (expected != null) assertEquals(version, reads().readModels(resource).getFirst().model().modelVersionKey(), resource);
    }

    private long modelVersion(String resource) {
        return approvals().readPublic(String.valueOf(KIM), READS, TcAiPublicTool.MODEL, resource, Instant.now().plusSeconds(20),
                PublicAccess::modelVersionKey, -1L);
    }

    private long flowVersion(String resource) {
        return approvals().readFlows(String.valueOf(KIM), READS, resource, Instant.now().plusSeconds(20), FlowAccess::modelVersionKey, -1L);
    }

    private TcAiDbReadAdapter reads() {
        return new TcAiDbReadAdapter(equipmentPort, mock(TcWorkStore.class), mock(TcWorkLotStore.class), modelPort, details,
                mock(TcLineStore.class), proposals);
    }

    private List<String> readParameters(String resource) {
        return reads().readModels(resource).getFirst().parameters().stream().map(row -> row.paramName() + "=" + row.paramValue()).toList();
    }

    /** 저장된 답에 남은 그 버전의 파라미터 행과 Flow 행을 다시 판정합니다. */
    private List<Verdict> modelRows(String resource, long version) {
        long flow = jdbc.queryForObject("SELECT message_flow_key FROM tc_model_message_flow WHERE model_version_key = ?", Long.class, version);
        return approvals().checkCurrent(boundary(UUID.randomUUID(), List.of(scope(TcAiPublicTool.MODEL, resource, version + ":model-parameter:1"),
                scope(TcAiPublicTool.FLOWS, resource, resource + ":model:" + version + ":flow:" + flow)))).verdicts();
    }

    private TcAiApprovalStore approvals() {
        var permissions = mock(PermissionPort.class);
        when(permissions.findPermissionCodesByUserPk(KIM)).thenReturn(Set.of("MODEL_READ", "MODEL_WRITE", "EQP_READ"));
        return new TcAiApprovalStore(jdbc, manager, users, permissions, JsonMapper.builder().build());
    }

    private List<Verdict> approve(String... resources) {
        return approvals().checkCurrent(boundary(UUID.randomUUID(), Stream.of(resources).map(ModelProposalPostgresTest::scope).toList())).verdicts();
    }

    private boolean consume(String resource, Runnable between) { return consume(TcAiPublicTool.MODEL_CHANGE_CONTEXT, resource, between); }

    private boolean consume(TcAiPublicTool tool, String resource, Runnable between) {
        var boundary = boundary(UUID.randomUUID(), List.of(scope(tool, resource, null)));
        var decision = approvals().approveSend(boundary);
        assertEquals(List.of(Verdict.ALLOW), decision.verdicts());
        between.run();
        return approvals().consumeQuery(new QueryUse(decision.id(), "TC", String.valueOf(KIM), boundary.jobId(), DIGEST,
                tool.id(), resource, DIGEST, DIGEST, boundary.expiresAt()));
    }

    private static Scope scope(String resource) { return scope(TcAiPublicTool.MODEL_CHANGE_CONTEXT, resource, null); }

    private static Scope scope(TcAiPublicTool tool, String resource, String row) {
        return new Scope(tool.id(), resource, row, null, DIGEST, tool.permissions());
    }

    private static Boundary boundary(UUID id, List<Scope> scopes) {
        return new Boundary("TC", String.valueOf(KIM), id.toString(), "QUERY_SEND", id, 1, Instant.now().plusSeconds(20), scopes, DIGEST, DIGEST,
                Set.of("MODEL_READ", "MODEL_WRITE", "EQP_READ"));
    }

    /** 권한 정의 셋과, 그중 {@code codes}만 가진 그룹에 속한 사용자를 만듭니다. 앞 시험이 만들었으면 권한만 바꿉니다. */
    private long grant(long user, String... codes) {
        jdbc.update("INSERT INTO tc_user_info (user_pk, company, department, user_name, user_id, user_id_norm, password_hash, email, password_changed_at) "
                + "VALUES (?, 'C', 'D', '시험', 'kim', 'kim', 'unused', 'kim@example.invalid', now()) ON CONFLICT DO NOTHING", user);
        for (String code : List.of("MODEL_READ", "MODEL_WRITE", "EQP_READ")) {
            jdbc.update("INSERT INTO tc_ui_permission (perm_code, perm_name, resource_type, resource) SELECT ?, ?, 'API', ? "
                    + "WHERE NOT EXISTS (SELECT 1 FROM tc_ui_permission WHERE perm_code = ?)", code, code, "/api/test/" + code, code);
        }
        long group = jdbc.queryForObject("INSERT INTO tc_user_group (group_code, group_name) VALUES ('TEST', '시험') "
                + "ON CONFLICT (group_code) DO UPDATE SET group_name = EXCLUDED.group_name RETURNING group_id", Long.class);
        jdbc.update("INSERT INTO tc_user_group_member (user_pk, group_id) VALUES (?, ?) ON CONFLICT DO NOTHING", user, group);
        jdbc.update("DELETE FROM tc_user_group_permission WHERE group_id = ?", group);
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

    @Test
    void messageEventItemMdfAndFlowAreAddedTogetherAndEverythingElseStays() {
        long edit = version("EDIT", "SECS", "kim");
        secsModel(edit);
        var before = untouched(edit);
        // Flow를 가장 먼저 적어도 가리키는 것들이 먼저 저장됩니다.
        var proposal = propose("[" + change("ADD", "workflow", "S9F9", "NEW", null, null, "{\"eventId\":\"E9\",\"transactionId\":\"T9\",\"actionName\":\"SEND\","
                + "\"actionDataIndex\":\"{\\\"mdfTemplateName\\\":\\\"M9\\\",\\\"fields\\\":{}}\",\"dcopItems\":\"[\\\"PRESS\\\",\\\"D9\\\"]\"}") + ","
                + change("ADD", "mdf", "M9", null, null, null, "{\"target\":\"EQP\",\"template\":\"S9F10 <A>\"}") + ","
                + change("ADD", "dcop-itemes", "D9", null, null, null, "{\"eventId\":\"E9\",\"variableId\":\"V9\",\"collectionRule\":\"LAST\",\"orderRule\":\"3\"}") + ","
                + change("ADD", "eventides", "E9", null, null, null, "{\"reportId\":\"R9\"}") + "," + change("ADD", "reportides", "R9", null, null, null, "{\"variableId\":\"V9\"}") + ","
                + change("ADD", "variableides", "V9", null, "DVID", null, "{}") + "," + change("ADD", "secs-message", "S9F9", "{\"description\":\"새 메시지\"}") + "]");
        assertEquals(List.of("action 이름 'SEND'은(는) 어느 모델의 Flow에서도 쓴 적이 없습니다. 업무 서버에 있는 이름인지 확인해 주세요."), proposal.warnings());
        service.apply(proposal.id(), KIM, "kim");

        assertEquals(before, untouched(edit).subList(0, before.size()));
        assertEquals(List.of("NEW|S9F9|E9|T9|-|SEND|{\"mdfTemplateName\":\"M9\",\"fields\":{}}"), flows(edit).subList(2, 3));
        assertEquals(List.of("TEMP|WORK_IN", "D9|NEW", "PRESS|NEW"), links(edit));
        assertEquals("D9|E9|V9|LAST|-|3", items(edit).getLast());
        assertEquals(List.of("DVID:V9"), rows("SELECT variable_id_type || ':' || variable_id FROM tc_model_variableid WHERE model_version_key = ? AND variable_id = 'V9'", edit));
        assertEquals(List.of("R9:V9:true"), rows("SELECT report_id || ':' || variable_id || ':' || enabled FROM tc_model_reportid WHERE model_version_key = ? AND report_id = 'R9'", edit));
        assertEquals(List.of("E9:R9:true"), rows("SELECT event_id || ':' || report_id || ':' || enabled FROM tc_model_eventid WHERE model_version_key = ? AND event_id = 'E9'", edit));
        assertEquals(MDF.replace("\r\n</mdf>", "\r\n  <message name=\"M9\" target=\"EQP\" output=\"RAW_MESSAGE\">\r\n    <template>S9F10 &lt;A&gt;</template>\r\n  </message>\r\n</mdf>"), mdf(edit));
        assertEquals("REQ_MDF", rows("SELECT mdf_name FROM tc_model_mdf WHERE model_version_key = ?", edit).getFirst());
        assertEquals(proposal.preview(), service.find(proposal.id(), KIM).preview());
        assertEquals(proposal.changes(), service.find(proposal.id(), KIM).changes());
    }

    @Test
    void everyKindIsChangedInItsOwnRowOnly() {
        long edit = version("EDIT", "SECS", "kim");
        secsModel(edit);
        var keys = rows("SELECT 'F' || message_flow_key FROM tc_model_message_flow WHERE model_version_key = ? ORDER BY 1", edit);
        var itemKeys = rows("SELECT dcop_item_name || dcop_item_key FROM tc_model_dcop_item WHERE model_version_key = ? ORDER BY 1", edit);
        service.apply(propose("[" + change("SET", "variableides", "1001", null, "SVID", null, "{\"description\":\"새 설명\"}") + ","
                + change("SET", "reportides", "R1", null, null, null, "{\"enabled\":\"false\"}") + "," + change("SET", "eventides", "E1", null, null, null, "{\"description\":\"설명\"}") + ","
                + change("SET", "dcop-itemes", "TEMP", null, null, null, "{\"orderRule\":null,\"collectionRule\":\"MAX\"}") + ","
                + change("SET", "mdf", "LOAD_MES", null, null, null, "{\"fields\":\"[{\\\"name\\\":\\\"A\\\",\\\"var\\\":\\\"a\\\",\\\"required\\\":false}]\"}") + ","
                + change("SET", "workflow", "S6F11", "WORK_IN", null, null, "{\"actionName\":\"ACT2\",\"workflowFilter\":null}") + "]").id(), KIM, "kim");
        assertEquals(List.of("SVID:1001:새 설명", "DVID:1001:-"),
                rows("SELECT variable_id_type || ':' || variable_id || ':' || coalesce(description, '-') FROM tc_model_variableid WHERE model_version_key = ? ORDER BY variable_key", edit));
        assertEquals(List.of("R1:1001:false"), rows("SELECT report_id || ':' || variable_id || ':' || enabled FROM tc_model_reportid WHERE model_version_key = ?", edit));
        assertEquals(List.of("E1:R1:설명"), rows("SELECT event_id || ':' || report_id || ':' || description FROM tc_model_eventid WHERE model_version_key = ?", edit));
        assertEquals(List.of("TEMP|E1|1001|MAX|x*2|-", "PRESS|-|-|-|-|2"), items(edit));
        assertEquals(List.of("WORK_IN|S6F11|E1|T|-|ACT2|" + INDEX, "WORK_OUT|S6F11|-|-|-|ACT|-"), flows(edit));
        // 적지 않은 연결은 그대로입니다.
        assertEquals(List.of("TEMP|WORK_IN"), links(edit));
        assertEquals(keys, rows("SELECT 'F' || message_flow_key FROM tc_model_message_flow WHERE model_version_key = ? ORDER BY 1", edit));
        assertEquals(itemKeys, rows("SELECT dcop_item_name || dcop_item_key FROM tc_model_dcop_item WHERE model_version_key = ? ORDER BY 1", edit));
        assertTrue(mdf(edit).startsWith(MDF.substring(0, MDF.indexOf("<message"))) && mdf(edit).endsWith(MDF.substring(MDF.indexOf("</message>"))), mdf(edit));

        service.apply(propose("next", "[" + change("REMOVE", "variableides", "1001", null, "SVID", null, "{}") + "," + change("REMOVE", "reportides", "R1", "{}") + ","
                + change("REMOVE", "eventides", "E1", "{}") + "," + change("REMOVE", "dcop-itemes", "TEMP", "{}") + "," + change("REMOVE", "mdf", "PING_EQP", "{}") + ","
                + change("REMOVE", "workflow", "S6F11", "WORK_OUT", null, null, "{}") + "]").id(), KIM, "kim");
        assertEquals(List.of("DVID"), rows("SELECT variable_id_type FROM tc_model_variableid WHERE model_version_key = ?", edit));
        assertEquals(0, count("SELECT count(*) FROM tc_model_reportid WHERE model_version_key = ?", edit) + count("SELECT count(*) FROM tc_model_eventid WHERE model_version_key = ?", edit));
        assertEquals(List.of("PRESS|-|-|-|-|2"), items(edit));
        assertEquals(List.of(), links(edit));
        assertEquals(1, flows(edit).size());
        assertFalse(mdf(edit).contains("PING_EQP"));
    }

    @Test
    void writtenConnectionsReplaceTheOldOnesAndEmptyRemovesThem() {
        long edit = version("EDIT", "SECS", "kim");
        secsModel(edit);
        service.apply(propose("[" + change("ADD", "dcop-itemes", "D9", "{}") + ","
                + change("SET", "workflow", "S6F11", "WORK_IN", null, null, "{\"dcopItems\":\"[\\\"D9\\\",\\\"TEMP\\\"]\"}") + "]").id(), KIM, "kim");
        assertEquals(List.of("D9|WORK_IN", "TEMP|WORK_IN"), links(edit));
        service.apply(propose("next", "[" + change("SET", "workflow", "S6F11", "WORK_IN", null, null, "{\"dcopItems\":\"[\\\"PRESS\\\"]\"}") + "]").id(), KIM, "kim");
        assertEquals(List.of("PRESS|WORK_IN"), links(edit));
        service.apply(propose("last", "[" + change("SET", "workflow", "S6F11", "WORK_IN", null, null, "{\"dcopItems\":null}") + "]").id(), KIM, "kim");
        assertEquals(List.of(), links(edit));
        assertEquals("WORK_IN|S6F11|E1|T|{\"and\":[]}|ACT|" + INDEX, flows(edit).getFirst());
    }

    @Test
    void copiedFlowAndItemTakeTheSourceValues() {
        long edit = version("EDIT", "SECS", "kim");
        secsModel(edit);
        var before = untouched(edit);
        service.apply(propose("[" + change("ADD", "workflow", "MES_A", "WORK_IN", null, "{\"workflowName\":\"WORK_IN\",\"type\":null,\"name\":\"S6F11\"}", "{\"transactionId\":null}") + ","
                + change("ADD", "dcop-itemes", "TEMP2", null, null, "{\"workflowName\":null,\"type\":null,\"name\":\"TEMP\"}", "{\"variableId\":\"1001 새\"}") + "]").id(), KIM, "kim");
        assertEquals(before, untouched(edit).subList(0, before.size()));
        assertEquals("WORK_IN|MES_A|E1|-|{\"and\":[]}|ACT|" + INDEX, flows(edit).getLast());
        assertEquals("TEMP2|E1|1001 새|LAST|x*2|1", items(edit).getLast());
        assertEquals(2, links(edit).size());
    }

    @Test
    void flowThatAlreadyExistsIsNeverOverwritten() {
        long edit = version("EDIT", "SECS", "kim");
        secsModel(edit);
        var flows = flows(edit);
        var answer = service.propose("job", KIM, model, "[" + change("ADD", "workflow", "S6F11", "WORK_IN", null, null, "{\"actionName\":\"X\"}") + "]").orElseThrow();
        assertEquals(List.of("workflow에 'WORK_IN / S6F11' 이름이 이미 있습니다."), answer.problems());
        // 제안한 뒤 화면이 같은 Flow를 먼저 만들면 적용하지 않습니다.
        var proposal = propose("[" + change("ADD", "workflow", "MES_A", "LATE", null, null, "{\"actionName\":\"X\"}") + "]");
        jdbc.update("INSERT INTO tc_model_message_flow (model_version_key, workflow_name, message_name, action_name) VALUES (?, 'LATE', 'MES_A', 'SCREEN')", edit);
        assertThrows(UiConflictException.class, () -> service.apply(proposal.id(), KIM, "kim"));
        assertEquals(flows, flows(edit).subList(0, 2));
        assertEquals("LATE|MES_A|-|-|-|SCREEN|-", flows(edit).getLast());
    }

    @Test
    void failureInTheLastFlowUndoesEveryKindAndTheCheckout() {
        long source = version("26.07.09.0000", "SECS", "lee");
        secsModel(source);
        var before = untouched(source);
        var proposal = propose("[" + change("ADD", "dcop-itemes", "D9", "{}") + "," + change("REMOVE", "mdf", "PING_EQP", "{}") + "," + change("REMOVE", "reportides", "R1", "{}") + ","
                + change("SET", "workflow", "S6F11", "WORK_IN", null, null, "{\"actionName\":\"OK\",\"dcopItems\":\"[\\\"D9\\\"]\"}") + ","
                + change("ADD", "workflow", "MES_A", "NEW", null, null, "{\"actionName\":\"BOOM\"}") + "]");
        jdbc.execute("ALTER TABLE tc_model_message_flow ADD CONSTRAINT ck_test_boom CHECK (action_name <> 'BOOM')");
        try {
            assertThrows(RuntimeException.class, () -> service.apply(proposal.id(), KIM, "kim"));
        } finally {
            jdbc.execute("ALTER TABLE tc_model_message_flow DROP CONSTRAINT ck_test_boom");
        }
        assertEquals(proposal, service.find(proposal.id(), KIM));
        assertEquals(List.of("26.07.09.0000"), rows("SELECT model_version FROM tc_model_version v JOIN tc_model m USING (model_key) WHERE model_name = ?", model));

        // 편집본이 없으면 새 편집본의 키로 저장하고 원본 버전은 그대로 둡니다.
        long edit = service.apply(proposal.id(), KIM, "kim").appliedVersionKey();
        assertNotEquals(source, edit);
        assertEquals(before, untouched(source));
        // 체크아웃은 Flow와 DCOP 항목을 최신 키부터 복제합니다.
        assertEquals(Set.of("WORK_IN|S6F11|E1|T|{\"and\":[]}|OK|" + INDEX, "WORK_OUT|S6F11|-|-|-|ACT|-", "NEW|MES_A|-|-|-|BOOM|-"), Set.copyOf(flows(edit)));
        assertEquals(List.of("D9|WORK_IN"), links(edit));
        assertEquals(Set.of("TEMP|E1|1001|LAST|x*2|1", "PRESS|-|-|-|-|2", "D9|-|-|LAST|-|-"), Set.copyOf(items(edit)));
        assertFalse(mdf(edit).contains("PING_EQP"));
        assertEquals(MDF, mdf(source));
    }

    /** 화면에 보이지 않는 칸에 잘못 저장된 값도 다른 칸을 고칠 때 그대로 둡니다. */
    @Test
    void hiddenEventIdOfASocketItemStays() {
        long edit = version("EDIT", "SOCKET", "kim");
        jdbc.update("INSERT INTO tc_model_dcop_item (model_version_key, dcop_item_name, event_id, order_rule) VALUES (?, 'OLD', 'V_1', 1)", edit);
        service.apply(propose("[" + change("SET", "dcop-itemes", "OLD", "{\"orderRule\":\"2\"}") + "]").id(), KIM, "kim");
        assertEquals(List.of("OLD|V_1|-|-|-|2"), items(edit));
    }

    /** 화면에서 행을 지우고 같은 이름으로 다시 더해 저장하면 키 없는 행이 옵니다. */
    @Test
    void screenRowWithoutItsKeyKeepsTheItemAndItsConnection() {
        long edit = version("EDIT", "SECS", "kim");
        secsModel(edit);
        String key = "SELECT dcop_item_key::text FROM tc_model_dcop_item WHERE model_version_key = ? AND dcop_item_name = 'TEMP'";
        var before = rows(key, edit);
        screen.saveDetailRows(edit, "dcop-itemes", List.of(new DetailRowCommand(null, Arrays.asList("TEMP", "E1", "1001", "MIN", null, "5"))));
        assertEquals(before, rows(key, edit));
        assertEquals(List.of("TEMP|E1|1001|MIN|-|5"), items(edit));
        assertEquals(List.of("TEMP|WORK_IN"), links(edit));
    }

    @Test
    void flowChangeWaitsForTheAiPolicyLockBeforeLockingTheModel() throws Exception {
        long edit = version("EDIT", "SECS", "kim");
        secsModel(edit);
        var proposal = propose("[" + change("SET", "workflow", "S6F11", "WORK_IN", null, null, "{\"actionName\":\"NEXT\"}") + "]");
        Future<ModelProposal> applying;
        try (Connection other = open(); var statement = other.createStatement()) {
            statement.execute("SELECT public.tc_ai_lock_policy()");
            applying = threads.submit(() -> service.apply(proposal.id(), KIM, "kim"));
            awaitBlocked();
            statement.execute("SELECT 1 FROM tc_model_version WHERE model_version_key = " + edit + " FOR UPDATE NOWAIT");
            other.rollback();
        }
        assertEquals(Status.APPLIED, applying.get(20, TimeUnit.SECONDS).status());
    }

    @Test
    void changingAGroupKeepsItsRegistersAndTheirKeys() {
        long edit = version("EDIT", "PLC", "kim");
        plcModel(edit);
        var before = registers(edit);
        service.apply(propose("[" + change("SET", "plc-group", "STATUS", "{\"pollPeriodMs\":\"500\",\"readCount\":\"20\"}") + "]").id(), KIM, "kim");
        assertEquals(List.of("STATUS|HOLDING_REGISTER|100|20|500", "ALARM|COIL|0|8|1000"), groups(edit));
        assertEquals(before, registers(edit));
    }

    @Test
    void groupAndItsRegistersAreAddedTogether() {
        long edit = version("EDIT", "PLC", "kim");
        plcModel(edit);
        var proposal = propose("[" + change("ADD", "plc-register", "MODE", "TEMP_DATA", null, "{\"workflowName\":\"STATUS\",\"type\":null,\"name\":\"SPEED\"}", "{\"wordOffset\":\"4\"}") + ","
                + change("ADD", "plc-group", "TEMP_DATA", null, null, "{\"workflowName\":null,\"type\":null,\"name\":\"STATUS\"}", "{\"startAddress\":\"300\"}") + ","
                + change("ADD", "plc-register", "RUN", "TEMP_DATA", null, null, "{\"wordOffset\":\"0\",\"dataType\":\"bool\",\"bitIndex\":\"3\"}") + "]");
        assertEquals(List.of("새 plc-group 'TEMP_DATA'은(는) 'STATUS' 그룹의 설정만 본뜹니다. 그 그룹의 레지스터는 따라오지 않습니다."), proposal.warnings());
        service.apply(proposal.id(), KIM, "kim");
        assertEquals("TEMP_DATA|HOLDING_REGISTER|300|10|1000", groups(edit).getLast());
        assertEquals(List.of("STATUS|SPEED|0|FLOAT32|-|BIG_ENDIAN|0.1", "STATUS|READY|2|BOOL|0|-|-", "STATUS|ERROR|2|BOOL|1|-|-", "ALARM|DOOR|7|BOOL|-|-|-",
                "TEMP_DATA|MODE|4|FLOAT32|-|BIG_ENDIAN|0.1", "TEMP_DATA|RUN|0|BOOL|3|-|-"), registerValues(edit));
    }

    @Test
    void removingAGroupNamesAndRemovesItsRegisters() {
        long edit = version("EDIT", "PLC", "kim");
        plcModel(edit);
        var proposal = propose("[" + remove("plc-group", "STATUS") + "," + change("REMOVE", "plc-register", "READY", "STATUS", null, null, "{}") + "]");
        assertEquals(List.of("지우려는 plc-group 'STATUS'의 레지스터 2개도 함께 지워집니다: SPEED, ERROR."), proposal.warnings());
        service.apply(proposal.id(), KIM, "kim");
        assertEquals(List.of("ALARM|COIL|0|8|1000"), groups(edit));
        assertEquals(List.of("ALARM|DOOR|7|BOOL|-|-|-"), registerValues(edit));
    }

    @Test
    void registersThatDoNotFitAreRejectedBeforeSaving() {
        long edit = version("EDIT", "PLC", "kim");
        plcModel(edit);
        var answer = service.propose("job", KIM, model, "[" + change("ADD", "plc-register", "LOAD", "STATUS", null, null, "{\"wordOffset\":\"1\",\"dataType\":\"INT16\"}") + ","
                + change("ADD", "plc-register", "FAR", "STATUS", null, null, "{\"wordOffset\":\"9\",\"dataType\":\"INT32\"}") + ","
                + change("SET", "plc-group", "ALARM", "{\"readCount\":\"7\"}") + "]").orElseThrow();
        assertNull(answer.proposal());
        assertEquals(List.of("plc-register 'STATUS / FAR': wordOffset 9부터 차지하는 자리가 그룹이 읽는 범위(readCount 10)를 벗어납니다.",
                "plc-register 'STATUS / LOAD': wordOffset 1부터 차지하는 자리가 'SPEED'(wordOffset 0)와 겹칩니다.",
                "plc-register 'ALARM / DOOR': wordOffset 7부터 차지하는 자리가 그룹이 읽는 범위(readCount 7)를 벗어납니다."), answer.problems());
        assertEquals(4, registers(edit).size());
    }

    @Test
    void newRootStartsWithTheDefaultMdfAndItsBranchTakesTheChanges() {
        var proposal = proposeNew(spec("SOCKET", "시험 제조사", null, null, null, "[" + add("model-parameter", "A", "1") + ","
                + change("ADD", "mdf", "M1", "{\"target\":\"EQP\",\"template\":\"PING\"}") + "]"));
        String branch = model + "_T01_kim";
        assertEquals(new NewModel(model, true, "T01", "시험 제조사", null, null), proposal.newModel());
        assertEquals(Arrays.asList(ModelProposal.NEW_MODEL, branch, null, null, null), Arrays.asList(proposal.kind(), proposal.modelName(), proposal.baseVersionKey(),
                proposal.baseVersion(), proposal.baseDigest()));
        assertEquals(List.of("새 루트 '" + model + "'에는 내용이 빈 운영(OPERATE) 버전이 생기고, 운영 설비의 모델 선택 목록에 이 루트가 나옵니다."), proposal.warnings());
        assertEquals(proposal, service.find(proposal.id(), KIM));
        assertEquals(List.of(), made());

        var applied = service.apply(proposal.id(), KIM, "kim");
        long edit = applied.appliedVersionKey();
        assertEquals(List.of(model + "|-|OPERATE|시험 제조사|SOCKET|dated", branch + "|" + model + "|DEVELOP|시험 제조사|SOCKET|dated",
                branch + "|" + model + "|DEVELOP|시험 제조사|SOCKET|EDIT"), made());
        assertEquals(List.of(branch), rows("SELECT model_name FROM tc_model JOIN tc_model_version USING (model_key) WHERE model_version_key = ? AND model_version = 'EDIT'", edit));
        assertEquals(List.of("A=1"), parameters(edit));
        assertTrue(mdf(edit).contains("DEFAULT_MES_MESSAGE") && mdf(edit).contains("<message name=\"M1\" target=\"EQP\""), mdf(edit));
        long root = saved(model);
        assertEquals(ModelRootCommandPort.DEFAULT_MDF_XML, mdf(root));
        assertEquals(ModelRootCommandPort.DEFAULT_MDF_XML, mdf(saved(branch)));
        assertEquals(List.of(), parameters(root));

        // 두 번 눌러도 한 번만 만들고 같은 기록을 돌려줍니다.
        assertEquals(applied, service.apply(proposal.id(), KIM, "kim"));
        assertEquals(3, made().size());
    }

    @Test
    void newBranchCopiesTheLatestSavedVersionOfItsRootAndTakesTheNextSuffix() {
        long root = version("26.07.09.0000", "SECS", "lee");
        jdbc.update("UPDATE tc_model SET parent_model = NULL, maker = '루트 제조사' WHERE model_name = ?", model);
        secsModel(root);
        var first = proposeNew(spec(null, null, null, null, null, "[]"));
        assertEquals(new NewModel(model, false, "T01", null, model, "26.07.09.0000"), first.newModel());
        assertEquals(List.of(), first.warnings());
        long edit = service.apply(first.id(), KIM, "kim").appliedVersionKey();
        String branch = model + "_T01_kim";
        assertEquals(first.baseDigest(), digestOf(branch));
        assertEquals(List.of("TEMP|WORK_IN"), links(edit));
        assertEquals(MDF, mdf(edit));
        assertEquals(List.of("루트 제조사"), rows("SELECT maker FROM tc_model WHERE model_name = ?", branch));

        assertEquals(model + "_T02_kim", proposeNew("next", spec("SECS", null, null, null, null, "[]")).modelName());
        assertEquals(List.of("'" + branch + "' 모델이 이미 있습니다. 다른 suffix를 적어 주세요."), refused(model, spec(null, null, "T01", null, null, "[]")));
        assertEquals(List.of("'" + branch + "'은(는) 브랜치입니다. 브랜치 아래에는 만들 수 없습니다. 루트 이름으로 요청해 주세요."),
                refused(branch, spec(null, null, null, null, null, "[]")));
    }

    @ParameterizedTest
    @CsvSource({"SOCKET, true", "SOCKET, false", "PLC, true", "SECS, false"})
    void anotherRootsModelIsCopiedInFull(String protocol, boolean createsRoot) {
        String sourceName = "원본 " + UUID.randomUUID();
        long source = version(sourceName, "26.07.09.0000", protocol, "lee");
        everyKind(source);
        jdbc.update("UPDATE tc_model SET maker = '원본 제조사' WHERE model_name = ?", sourceName);
        parameters(source, "API_TOKEN", "시험값", "password", "");
        if (!createsRoot) root(model, protocol);
        var proposal = proposeNew(spec(null, null, "NEW", sourceName, null, "[]"));
        assertEquals(new NewModel(model, createsRoot, "NEW", null, sourceName, "26.07.09.0000"), proposal.newModel());
        assertEquals(protocol, proposal.commInterface().name());
        assertEquals("본뜨는 모델의 비밀 파라미터 값도 새 모델에 함께 복사됩니다: API_TOKEN.", proposal.warnings().getLast());
        assertEquals(createsRoot ? 2 : 1, proposal.warnings().size());

        long edit = service.apply(proposal.id(), KIM, "kim").appliedVersionKey();
        String branch = model + "_NEW_kim";
        assertEquals(proposal.baseDigest(), digestOf(branch));
        assertEquals(List.of("ITEM|WORK"), links(edit));
        assertEquals(1, registers(edit).size());
        assertEquals(createsRoot ? List.of() : List.of("루트 제조사"), rows("SELECT maker FROM tc_model WHERE maker IS NOT NULL AND model_name = ?", branch));
        // 새 루트에는 본뜬 내용이 들어가지 않습니다.
        assertEquals(List.of(), parameters(saved(model)));
        assertEquals(List.of("P1=1", "P2=2", "API_TOKEN=시험값", "password="), parameters(source));
    }

    @Test
    void equipmentNamesTheModelToCopyOnlyWithItsPermission() {
        String sourceName = "원본 " + UUID.randomUUID();
        String equipment = equipment(version(sourceName, "26.07.09.0000", "SOCKET", "lee"));
        String copy = spec(null, null, null, equipment, null, "[]");
        assertEquals(sourceName, proposeNew(copy).newModel().copyFrom());
        String hidden = "본뜰 모델 '" + equipment + "'을(를) 찾을 수 없습니다. 설비 ID라면 설비 조회 권한이 있어야 합니다.";
        assertEquals(List.of(hidden), service.proposeNew("denied", KIM, model, copy, false).problems());
        // 권한이 없으면 있는 설비와 없는 설비의 답이 같습니다.
        String missing = "E" + UUID.randomUUID();
        String unknown = spec(null, null, null, missing, null, "[]");
        assertEquals(List.of(hidden.replace(equipment, missing)), service.proposeNew("denied", KIM, model, unknown, false).problems());
        assertEquals(List.of("본뜰 모델 '" + missing + "'을(를) 찾을 수 없습니다."), refused(model, unknown));
    }

    @Test
    void versionToCopyIsChosenByNameAndOtherPeoplesEditIsRefused() {
        String sourceName = "원본 " + UUID.randomUUID();
        long source = version(sourceName, "26.07.09.0000", "SOCKET", "lee");
        parameters(source, "A", "1");
        long edit = checkout(source, "lee");
        // 버전을 적지 않으면 편집본이 있어도 저장한 버전을 본뜹니다.
        assertEquals("26.07.09.0000", proposeNew(spec(null, null, null, sourceName, null, "[]")).newModel().copyVersion());
        assertEquals(List.of("lee님이 편집 중인 버전은 본뜰 수 없습니다. 저장한 버전을 골라 주세요."), refused(model, spec(null, null, null, sourceName, "EDIT", "[]")));
        assertEquals(List.of("본뜰 모델 '" + sourceName + "'에 '26.07.10.0000' 버전이 없습니다."), refused(model, spec(null, null, null, sourceName, "26.07.10.0000", "[]")));
        jdbc.update("UPDATE tc_model_version SET updated_by = 'kim' WHERE model_version_key = ?", edit);
        jdbc.update("UPDATE tc_model_param SET param_value = '9' WHERE model_version_key = ?", edit);
        var mine = proposeNew("mine", spec("SOCKET", null, null, sourceName, "EDIT", "[]"));
        assertEquals(List.of("A=9"), parameters(service.apply(mine.id(), KIM, "kim").appliedVersionKey()));
    }

    @Test
    void failureWhileSavingTheChangesLeavesNoModelBehind() {
        var proposal = proposeNew(spec("SOCKET", null, null, null, null, "[" + add("mes-message", "BOOM_NEW", null) + "]"));
        jdbc.execute("ALTER TABLE tc_model_mes_message ADD CONSTRAINT ck_test_boom CHECK (mes_msg_name <> 'BOOM_NEW')");
        try {
            assertThrows(RuntimeException.class, () -> service.apply(proposal.id(), KIM, "kim"));
        } finally {
            jdbc.execute("ALTER TABLE tc_model_mes_message DROP CONSTRAINT ck_test_boom");
        }
        assertEquals(List.of(), names());
        assertEquals(proposal, service.find(proposal.id(), KIM));
        assertEquals(Status.APPLIED, service.apply(proposal.id(), KIM, "kim").status());
    }

    @Test
    void nameTakenOrSourceChangedAfterTheProposalMakesItStale() {
        var rootTaken = proposeNew(spec("SOCKET", null, null, null, null, "[]"));
        root(model, "SOCKET");
        assertStale(rootTaken);
        assertEquals(List.of(model), names());

        var branchTaken = proposeNew("branch", spec(null, null, null, null, null, "[]"));
        service.apply(proposeNew("first", spec(null, null, null, null, null, "[]")).id(), KIM, "kim");
        assertStale(branchTaken);
        assertEquals(3, made().size());

        String sourceName = "원본 " + UUID.randomUUID();
        long source = version(sourceName, "26.07.09.0000", "SOCKET", "lee");
        var sourceChanged = proposeNew("source", spec(null, null, "S", sourceName, null, "[]"));
        parameters(source, "A", "1");
        assertStale(sourceChanged);
        var rootGone = proposeNew("root", spec(null, null, "G", sourceName, null, "[]"));
        models.deleteModel(jdbc.queryForObject("SELECT model_key FROM tc_model WHERE model_name = ?", Long.class, model));
        assertStale(rootGone);
        assertEquals(List.of(), names());
    }

    /** 브랜치 이름만 이미 있으면 먼저 차지한 루트도 남기지 않습니다. */
    @Test
    void rootIsNotLeftWhenOnlyTheBranchNameIsTaken() {
        var proposal = proposeNew(spec("SOCKET", null, null, null, null, "[]"));
        root(model + "_T01_kim", "SOCKET");
        assertStale(proposal);
        assertEquals(List.of(model + "_T01_kim"), names());
    }

    @Test
    void ofTwoNewModelsWithTheSameNameOnlyOneIsMade() throws Exception {
        for (int round = 0; round < 5; round++) {
            String name = "동시 " + UUID.randomUUID();
            var first = service.proposeNew("a", KIM, name, spec("SOCKET", null, null, null, null, "[" + add("model-parameter", "A", "1") + "]"), true).proposal();
            var second = service.proposeNew("b", LEE, name, spec("SOCKET", null, null, null, null, "[" + add("model-parameter", "A", "2") + "]"), true).proposal();
            var results = together(() -> service.apply(first.id(), KIM, "kim"), () -> service.apply(second.id(), LEE, "lee"));
            var failures = Arrays.asList(failure(results.get(0)), failure(results.get(1)));
            int winner = failures.indexOf(null);
            assertTrue(winner >= 0, () -> "둘 다 실패: " + failures);
            assertInstanceOf(UiConflictException.class, failures.get(1 - winner));
            assertEquals(Status.STALE, (winner == 0 ? service.find(second.id(), LEE) : service.find(first.id(), KIM)).status());
            assertEquals(List.of("A=" + (winner + 1)), parameters(results.get(winner).get().appliedVersionKey()));
            assertEquals(2, count("SELECT count(*) FROM tc_model WHERE starts_with(model_name, ?)", name));
        }
    }

    @Test
    void sameNewModelRequestGivesOneProposalEvenAfterApplying() {
        String spec = spec("SOCKET", null, null, null, null, "[]");
        var proposal = proposeNew(spec);
        assertEquals(proposal, proposeNew(" " + spec));
        var applied = service.apply(proposal.id(), KIM, "kim");
        assertEquals(applied, proposeNew(spec));
        assertNotEquals(proposal.id(), proposeNew("other", spec).id());
    }

    private void assertStale(ModelProposal proposal) {
        assertTrue(assertThrows(UiConflictException.class, () -> service.apply(proposal.id(), KIM, "kim")).getMessage().contains("같은 이름의 모델이 생겼거나"));
        assertEquals(Status.STALE, service.find(proposal.id(), KIM).status());
    }

    private ModelProposal proposeNew(String spec) { return proposeNew("job", spec); }

    private ModelProposal proposeNew(String job, String spec) {
        var answer = service.proposeNew(job, KIM, model, spec, true);
        assertEquals(List.of(), answer.problems());
        return answer.proposal();
    }

    private List<String> refused(String name, String spec) {
        var answer = service.proposeNew("refused", KIM, name, spec, true);
        assertNull(answer.proposal());
        return answer.problems();
    }

    private static String spec(String protocol, String maker, String suffix, String copyFrom, String copyVersion, String changes) {
        return "{\"commInterface\":" + quoted(protocol) + ",\"maker\":" + quoted(maker) + ",\"suffix\":" + quoted(suffix) + ",\"copyFrom\":" + quoted(copyFrom)
                + ",\"copyVersion\":" + quoted(copyVersion) + ",\"changes\":" + changes + "}";
    }

    private void root(String name, String protocol) {
        models.createRootModel(new CreateRootModelCommand(name, UiProtocolType.valueOf(protocol), "루트 제조사", "lee"));
    }

    private long saved(String name) {
        return jdbc.queryForObject("SELECT max(model_version_key) FROM tc_model_version JOIN tc_model USING (model_key) WHERE model_name = ? AND model_version <> 'EDIT'", Long.class, name);
    }

    private String digestOf(String name) {
        return service.propose(UUID.randomUUID().toString(), KIM, name, "[" + add("model-parameter", "지문", "1") + "]").orElseThrow().proposal().baseDigest();
    }

    /** 버전이 없는 모델까지 이 시험의 이름으로 남은 모델입니다. */
    private List<String> names() { return rows("SELECT model_name FROM tc_model WHERE starts_with(model_name, ?) ORDER BY 1", model); }

    /** 이 시험의 이름으로 만든 모델의 버전입니다. 날짜로 만든 버전 이름은 dated로 적습니다. */
    private List<String> made() {
        return rows("SELECT concat_ws('|', model_name, coalesce(parent_model, '-'), status, coalesce(maker, '-'), comm_interface, "
                + "CASE WHEN model_version = 'EDIT' THEN 'EDIT' WHEN model_version LIKE '__.__.__.0000' THEN 'dated' END) FROM tc_model JOIN tc_model_version USING (model_key) "
                + "WHERE starts_with(model_name, ?) ORDER BY model_version_key", model);
    }

    /** 레지스터 영역 그룹 하나와 비트 영역 그룹 하나입니다. */
    private void plcModel(long version) {
        long status = group(version, "STATUS", "HOLDING_REGISTER", 100, 10);
        long alarm = group(version, "ALARM", "COIL", 0, 8);
        jdbc.update("INSERT INTO tc_model_plc_register (group_key, word_offset, variable_name, data_type, byte_order, scale) VALUES (?, 0, 'SPEED', 'FLOAT32', 'BIG_ENDIAN', 0.1)", status);
        jdbc.update("INSERT INTO tc_model_plc_register (group_key, word_offset, variable_name, data_type, bit_index) VALUES (?, 2, 'READY', 'BOOL', 0), (?, 2, 'ERROR', 'BOOL', 1)", status, status);
        jdbc.update("INSERT INTO tc_model_plc_register (group_key, word_offset, variable_name, data_type) VALUES (?, 7, 'DOOR', 'BOOL')", alarm);
    }

    private long group(long version, String name, String area, int start, int count) {
        return jdbc.queryForObject("INSERT INTO tc_model_plc_group (model_version_key, message_name, area, start_address, read_count, poll_period_ms) VALUES (?, ?, ?, ?, ?, 1000) "
                + "RETURNING group_key", Long.class, version, name, area, start, count);
    }

    private List<String> groups(long version) {
        return rows("SELECT concat_ws('|', message_name, area, start_address, read_count, poll_period_ms) FROM tc_model_plc_group WHERE model_version_key = ? ORDER BY group_key", version);
    }

    /** 키까지 담은 레지스터입니다. */
    private List<String> registers(long version) {
        return rows("SELECT r::text FROM tc_model_plc_register r JOIN tc_model_plc_group USING (group_key) WHERE model_version_key = ? ORDER BY register_key", version);
    }

    private List<String> registerValues(long version) {
        return rows("SELECT concat_ws('|', message_name, variable_name, word_offset, data_type, coalesce(bit_index::text, '-'), coalesce(byte_order, '-'), coalesce(scale::text, '-')) "
                + "FROM tc_model_plc_register JOIN tc_model_plc_group USING (group_key) WHERE model_version_key = ? ORDER BY group_key, register_key", version);
    }

    private static final String INDEX = "{\"mdfTemplateName\":\"LOAD_MES\",\"fields\":{}}";
    private static final String MDF = "\uFEFF<mdf>\r\n  <!-- 주석 -->\r\n  <PING_EQP>PING &amp; {X}</PING_EQP>\r\n  <message name=\"LOAD_MES\" target=\"MES\">\r\n    <template>{A}</template>\r\n  </message>\r\n</mdf>\r\n";

    /** 두 Flow가 같은 메시지를 쓰고, 앞의 Flow만 Event·MDF·DCOP을 가리킵니다. */
    private void secsModel(long version) {
        jdbc.update("INSERT INTO tc_model_secs_message (model_version_key, secs_msg_name) VALUES (?, 'S6F11')", version);
        jdbc.update("INSERT INTO tc_model_mes_message (model_version_key, mes_msg_name) VALUES (?, 'MES_A')", version);
        jdbc.update("INSERT INTO tc_model_variableid (model_version_key, variable_id, variable_id_type) VALUES (?, '1001', 'SVID')", version);
        jdbc.update("INSERT INTO tc_model_variableid (model_version_key, variable_id, variable_id_type) VALUES (?, '1001', 'DVID')", version);
        jdbc.update("INSERT INTO tc_model_reportid (model_version_key, report_id, variable_id, enabled) VALUES (?, 'R1', '1001', true)", version);
        jdbc.update("INSERT INTO tc_model_eventid (model_version_key, event_id, report_id, enabled) VALUES (?, 'E1', 'R1', true)", version);
        jdbc.update("INSERT INTO tc_model_mdf (model_version_key, mdf_name, mdf_file) VALUES (?, 'REQ_MDF', ?)", version, MDF.getBytes(StandardCharsets.UTF_8));
        long flow = jdbc.queryForObject("INSERT INTO tc_model_message_flow (model_version_key, workflow_name, message_name, event_id, transaction_id, workflow_filter, action_name, action_data_index) "
                + "VALUES (?, 'WORK_IN', 'S6F11', 'E1', 'T', '{\"and\":[]}', 'ACT', ?) RETURNING message_flow_key", Long.class, version, INDEX);
        jdbc.update("INSERT INTO tc_model_message_flow (model_version_key, workflow_name, message_name, action_name) VALUES (?, 'WORK_OUT', 'S6F11', 'ACT')", version);
        long item = jdbc.queryForObject("INSERT INTO tc_model_dcop_item (model_version_key, dcop_item_name, event_id, variable_id, collection_rule, calculation_rule, order_rule) "
                + "VALUES (?, 'TEMP', 'E1', '1001', 'LAST', 'x*2', 1) RETURNING dcop_item_key", Long.class, version);
        jdbc.update("INSERT INTO tc_model_dcop_item (model_version_key, dcop_item_name, order_rule) VALUES (?, 'PRESS', 2)", version);
        jdbc.update("INSERT INTO tc_model_message_flow_dcop_item (message_flow_key, dcop_item_key, model_version_key) VALUES (?, ?, ?)", flow, item, version);
    }

    /** 키까지 담은 Flow, DCOP 항목과 그 연결입니다. 먼저 만든 것이 앞에 옵니다. */
    private List<String> untouched(long version) {
        return rows("SELECT line FROM (SELECT 1 AS kind, message_flow_key AS key, f::text AS line, message_name = 'S6F11' AS old FROM tc_model_message_flow f WHERE model_version_key = ? "
                + "UNION ALL SELECT 2, dcop_item_key, d::text, dcop_item_name IN ('TEMP', 'PRESS') FROM tc_model_dcop_item d WHERE model_version_key = ? "
                + "UNION ALL SELECT 3, l.dcop_item_key, l::text, workflow_name = 'WORK_IN' AND message_name = 'S6F11' FROM tc_model_message_flow_dcop_item l JOIN tc_model_message_flow USING (message_flow_key) "
                + "WHERE l.model_version_key = ?) AS lines ORDER BY old DESC, kind, key", version, version, version);
    }

    private List<String> flows(long version) {
        return rows("SELECT concat_ws('|', workflow_name, message_name, coalesce(event_id, '-'), coalesce(transaction_id, '-'), coalesce(workflow_filter, '-'), action_name, "
                + "coalesce(action_data_index, '-')) FROM tc_model_message_flow WHERE model_version_key = ? ORDER BY message_flow_key", version);
    }

    private List<String> items(long version) {
        return rows("SELECT concat_ws('|', dcop_item_name, coalesce(event_id, '-'), coalesce(variable_id, '-'), coalesce(collection_rule, '-'), coalesce(calculation_rule, '-'), "
                + "coalesce(order_rule::text, '-')) FROM tc_model_dcop_item WHERE model_version_key = ? ORDER BY dcop_item_key", version);
    }

    private List<String> links(long version) {
        return rows("SELECT dcop_item_name || '|' || workflow_name FROM tc_model_message_flow_dcop_item l JOIN tc_model_dcop_item USING (dcop_item_key) "
                + "JOIN tc_model_message_flow USING (message_flow_key) WHERE l.model_version_key = ? ORDER BY message_flow_key, dcop_item_name", version);
    }

    private String mdf(long version) {
        return new String(jdbc.queryForObject("SELECT mdf_file FROM tc_model_mdf WHERE model_version_key = ?", byte[].class, version), StandardCharsets.UTF_8);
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

    private static String change(String op, String node, String name, String cells) { return change(op, node, name, null, null, null, cells); }

    private static String change(String op, String node, String name, String workflow, String type, String like, String cells) {
        return "{\"op\":\"" + op + "\",\"node\":\"" + node + "\",\"name\":\"" + name + "\",\"workflowName\":" + quoted(workflow) + ",\"type\":" + quoted(type)
                + ",\"like\":" + like + ",\"cells\":" + cells + "}";
    }

    private static String quoted(String value) { return value == null ? null : "\"" + value + "\""; }
}
