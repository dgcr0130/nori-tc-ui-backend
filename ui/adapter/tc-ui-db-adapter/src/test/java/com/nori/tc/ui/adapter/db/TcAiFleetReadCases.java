package com.nori.tc.ui.adapter.db;

import com.nori.tc.db.core.eqp.store.TcEqpParamStore;
import com.nori.tc.db.core.eqp.store.TcEqpParamVersionStore;
import com.nori.tc.db.core.eqp.store.TcEqpStore;
import com.nori.tc.db.domain.eqp.TcEqp;
import com.nori.tc.db.jpa.common.entity.eqp.TcEqpStateEntity;
import com.nori.tc.db.jpa.common.entity.eqp.TcEqpStateHistEntity;
import com.nori.tc.db.jpa.common.mapper.eqp.TcEqpStateEntityMapperImpl;
import com.nori.tc.db.jpa.common.mapper.eqp.TcEqpStateHistEntityMapperImpl;
import com.nori.tc.db.jpa.common.repository.eqp.TcEqpStateHistJpaRepository;
import com.nori.tc.db.jpa.common.repository.eqp.TcEqpStateJpaRepository;
import com.nori.tc.db.jpa.common.store.eqp.TcEqpStateHistJpaStore;
import com.nori.tc.db.jpa.common.store.eqp.TcEqpStateJpaStore;
import com.nori.tc.ui.core.ai.source.TcAiFleetPort;
import com.nori.tc.ui.core.ai.source.TcAiFleetPort.Entry;
import com.nori.tc.ui.core.ai.source.TcAiFleetPort.Group;
import com.nori.tc.ui.core.ai.source.TcAiFleetPort.Grouping;
import com.nori.tc.ui.core.ai.source.TcAiFleetPort.Summary;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Status;
import com.nori.tc.ui.core.port.db.EqpQueryPort.EqpRuntimeStateView;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 설비 전체 현황 조회의 실제 SQL을 확인하는 사례입니다. DB 종류별 시험이 같은 사례를 돌립니다. */
abstract class TcAiFleetReadCases {
    /** V1 기준 스키마에서 이 조회와 단일 조회가 읽는 칸입니다. */
    private static final List<String> TABLES = List.of(
            "CREATE TABLE tc_line (line_key BIGINT PRIMARY KEY, line_code VARCHAR(50) NOT NULL UNIQUE)", """
            CREATE TABLE tc_eqp (
                eqp_key BIGINT PRIMARY KEY, eqp_id VARCHAR(64) NOT NULL UNIQUE, line_key BIGINT NOT NULL REFERENCES tc_line(line_key),
                comm_interface VARCHAR(16) NOT NULL, enabled BOOLEAN NOT NULL)
            """, """
            CREATE TABLE tc_eqp_state (
                eqp_key BIGINT PRIMARY KEY, control_state VARCHAR(20), eqp_state VARCHAR(20), desired_state VARCHAR(10),
                since_at TIMESTAMP(3) WITH TIME ZONE, reason_code VARCHAR(50), reason_detail TEXT, updated_at TIMESTAMP(3) WITH TIME ZONE)
            """, """
            CREATE TABLE tc_eqp_state_hist (
                state_hist_key BIGINT PRIMARY KEY, eqp_key BIGINT NOT NULL, state_type VARCHAR(10) NOT NULL, from_state VARCHAR(50),
                to_state VARCHAR(50), changed_at TIMESTAMP(3) WITH TIME ZONE NOT NULL, reason_code VARCHAR(50), reason_detail TEXT)
            """);
    private static final String HISTORY =
            "INSERT INTO tc_eqp_state_hist (state_hist_key, eqp_key, state_type, to_state, changed_at) VALUES (?, ?, ?, ?, ?)";
    private DataSource database;
    private long historyKey;
    JdbcTemplate jdbc;
    TcAiFleetReadAdapter adapter;

    /** 시험마다 비어 있는 새 저장 공간입니다. */
    abstract DataSource emptyDatabase();

    @BeforeEach
    void createTables() {
        database = emptyDatabase();
        jdbc = new JdbcTemplate(database);
        TABLES.forEach(jdbc::execute);
        jdbc.update("INSERT INTO tc_line VALUES (1, 'A_LINE'), (2, 'B_LINE'), (3, 'EMPTY_LINE')");
        adapter = new TcAiFleetReadAdapter(jdbc);
    }

    @Test
    void totalComesFirstAndEveryGroupingFollowsInOrder() {
        eqp(3, "ETC_003", 2, "PLC", false);
        eqp(2, "ETC_002", 1, "SOCKET", true);
        eqp(1, "ETC_001", 1, "SECS", true);
        eqpState(1, "RUN");
        eqpState(2, "RUN");
        connection(1, "REMOTE", "2026-12-01T00:00:00Z");
        connection(2, "OFFLINE", "2026-12-01T00:00:00Z");
        var result = read("ALL");
        assertEquals(Status.SUCCESS, result.status());
        assertEquals(List.of(
                new Summary("fleet:ALL:total", 3, List.of("A_LINE", "B_LINE")),
                group("ALL", Grouping.CONNECTION, "NOT_REPORTED", "ETC_003"),
                group("ALL", Grouping.CONNECTION, "OFFLINE", "ETC_002"),
                group("ALL", Grouping.CONNECTION, "REMOTE", "ETC_001"),
                group("ALL", Grouping.EQP_STATE, "NOT_REPORTED", "ETC_003"),
                group("ALL", Grouping.EQP_STATE, "RUN", "ETC_001", "ETC_002"),
                group("ALL", Grouping.INTERFACE, "PLC", "ETC_003"),
                group("ALL", Grouping.INTERFACE, "SECS", "ETC_001"),
                group("ALL", Grouping.INTERFACE, "SOCKET", "ETC_002"),
                group("ALL", Grouping.USE, "DISABLED", "ETC_003"),
                group("ALL", Grouping.USE, "ENABLED", "ETC_001", "ETC_002")), result.items());
    }

    @Test
    void lineScopeReadsOnlyThatLine() {
        eqp(1, "ETC_001", 1, "SECS", true);
        eqp(2, "ETC_002", 2, "SOCKET", true);
        connection(1, "REMOTE", "2026-12-01T00:00:00Z");
        connection(2, "OFFLINE", "2026-12-01T00:00:00Z");
        var result = read("B_LINE");
        assertEquals(Status.SUCCESS, result.status());
        assertEquals(List.of(
                new Summary("fleet:B_LINE:total", 1, List.of("B_LINE")),
                group("B_LINE", Grouping.CONNECTION, "OFFLINE", "ETC_002"),
                group("B_LINE", Grouping.EQP_STATE, "NOT_REPORTED", "ETC_002"),
                group("B_LINE", Grouping.INTERFACE, "SOCKET", "ETC_002"),
                group("B_LINE", Grouping.USE, "ENABLED", "ETC_002")), result.items());
    }

    @Test
    void aLineWithoutEquipmentIsEmpty() {
        eqp(1, "ETC_001", 1, "SECS", true);
        assertEquals(Status.EMPTY, read("EMPTY_LINE").status());
    }

    @Test
    void moreThanAHundredEquipmentContinueInLaterPiecesAndEveryGroupingAddsUpToTheTotal() {
        // 넣는 순서와 이름 순서를 다르게 하고, 100대에 딱 맞는 묶음도 둡니다.
        eqps(251, 350, 2, "SOCKET");
        eqps(1, 250, 1, "SECS");
        connections(IntStream.rangeClosed(1, 350).filter(key -> key % 3 == 0), "REMOTE");
        var result = read("ALL");
        assertEquals(Status.SUCCESS, result.status());
        assertEquals(350, ((Summary) result.items().getFirst()).count());
        for (var grouping : Grouping.values()) {
            assertEquals(350, groups(result, grouping).stream().filter(group -> group.count() != null).mapToLong(Group::count).sum());
            assertEquals(350, groups(result, grouping).stream().flatMap(group -> group.eqpIds().stream()).distinct().count());
        }
        var secs = groups(result, Grouping.INTERFACE).stream().filter(group -> group.state().equals("SECS")).toList();
        assertEquals(List.of("fleet:ALL:byInterface:SECS:1", "fleet:ALL:byInterface:SECS:2", "fleet:ALL:byInterface:SECS:3"),
                secs.stream().map(Group::ref).toList());
        assertEquals(List.of(100, 100, 50), secs.stream().map(group -> group.eqpIds().size()).toList());
        assertEquals(Stream.of(250L, null, null).toList(), secs.stream().map(Group::count).toList());
        assertEquals(IntStream.rangeClosed(1, 250).mapToObj("ETC_%03d"::formatted).toList(),
                secs.stream().flatMap(group -> group.eqpIds().stream()).toList());
        assertEquals(1, groups(result, Grouping.INTERFACE).stream().filter(group -> group.state().equals("SOCKET")).count());
    }

    @Test
    void statesEqualTheSingleEquipmentLookup() {
        IntStream.rangeClosed(1, 8).forEach(key -> eqp(key, "ETC_00" + key, 1, "SECS", key % 2 == 0));
        var states = List.of("IDLE", "RUN", "DOWN", "MAINTENANCE", "PAUSE", "SERVICE_UNAVAILABLE");
        for (int index = 0; index < states.size(); index++) eqpState(index + 1, states.get(index));
        // 상태 행은 있지만 값이 비어 있습니다.
        eqpState(7, null);
        connection(1, "OFFLINE", "2026-12-01T00:00:00Z");
        connection(1, "REMOTE", "2026-12-02T00:00:00Z");
        // 나중에 적힌 이전 관측은 최신 관측이 아닙니다.
        connection(2, "ENDED", "2026-12-02T00:00:00Z");
        connection(2, "STARTED", "2026-12-01T00:00:00Z");
        // 같은 시각이면 나중에 적힌 관측이 최신입니다.
        connection(3, "STARTED", "2026-12-01T00:00:00Z");
        connection(3, "REMOTE", "2026-12-01T00:00:00Z");
        connection(4, " UNKNOWN ", "2026-12-01T00:00:00Z");
        // 최신 관측이 비었으면 앞의 관측으로 대신하지 않습니다.
        connection(5, "REMOTE", "2026-12-01T00:00:00Z");
        connection(5, null, "2026-12-02T00:00:00Z");
        connection(6, "REMOTE", "2026-12-01T00:00:00Z");
        connection(6, " ", "2026-12-02T00:00:00Z");
        // 연결 이력이 아닌 행은 더 늦어도 연결 상태가 아닙니다.
        connection(7, "OFFLINE", "2026-12-01T00:00:00Z");
        history(7, "OPER", "RUN", "2026-12-03T00:00:00Z");
        history(8, "OPER", "RUN", "2026-12-03T00:00:00Z");

        var result = read("ALL");
        var single = singleLookup();
        assertEquals(8, single.size());
        var connections = new LinkedHashMap<String, String>();
        var eqpStates = new LinkedHashMap<String, String>();
        single.forEach((id, view) -> {
            connections.put(id, reported(view.connectionState()));
            eqpStates.put(id, reported(view.eqpState()));
        });
        assertEquals(connections, stateById(result, Grouping.CONNECTION));
        assertEquals(eqpStates, stateById(result, Grouping.EQP_STATE));
        assertEquals(Map.of("ETC_001", "REMOTE", "ETC_002", "ENDED", "ETC_003", "REMOTE", "ETC_004", "UNKNOWN", "ETC_005", "NOT_REPORTED",
                "ETC_006", "NOT_REPORTED", "ETC_007", "OFFLINE", "ETC_008", "NOT_REPORTED"), connections);
    }

    @Test
    void aStateThatCannotBeReadLeavesOnlyItsGroupingOut() {
        eqp(1, "ETC_001", 1, "SECS", true);
        eqpState(1, "RUN");
        connection(1, "REMOTE", "2026-12-01T00:00:00Z");
        jdbc.execute("ALTER TABLE tc_eqp_state_hist RENAME TO moved_hist");
        var result = read("ALL");
        assertEquals(Status.PARTIAL, result.status());
        assertEquals(List.of("byConnection"), result.missingReasons());
        assertEquals(List.of("fleet:ALL:total", "fleet:ALL:byEqpState:RUN:1", "fleet:ALL:byInterface:SECS:1", "fleet:ALL:byUse:ENABLED:1"),
                refs(result));
        jdbc.execute("ALTER TABLE tc_eqp_state RENAME TO moved_state");
        result = read("ALL");
        assertEquals(List.of("byConnection", "byEqpState"), result.missingReasons());
        assertEquals(List.of("fleet:ALL:total", "fleet:ALL:byInterface:SECS:1", "fleet:ALL:byUse:ENABLED:1"), refs(result));
    }

    @Test
    void brokenEquipmentSourceIsUnavailableAndAPassedDeadlineIsATimeout() {
        eqp(1, "ETC_001", 1, "SECS", true);
        assertEquals(Status.TIMEOUT, adapter.overview("ALL", Instant.now()).status());
        jdbc.execute("ALTER TABLE tc_eqp RENAME TO moved_eqp");
        assertEquals(Status.SOURCE_UNAVAILABLE, read("ALL").status());
    }

    @Test
    void refsKeepOnlySafeCharacters() {
        jdbc.update("INSERT INTO tc_line VALUES (4, '1동 라인:A')");
        eqp(1, "ETC_001", 4, "SECS", true);
        connection(1, "원격 연결", "2026-12-01T00:00:00Z");
        var result = read("1동 라인:A");
        assertEquals(List.of("1동 라인:A"), ((Summary) result.items().getFirst()).lineCodes());
        assertEquals("원격 연결", groups(result, Grouping.CONNECTION).getFirst().state());
        assertTrue(refs(result).getFirst().matches("fleet:[0-9a-f]{64}:total"));
        assertTrue(refs(result).get(1).matches("fleet:[0-9a-f]{64}:byConnection:[0-9a-f]{64}:1"));
        assertEquals(refs(result), refs(read("1동 라인:A")));
    }

    final TcAiSourceResult<Entry> read(String scope) {
        return adapter.overview(scope, Instant.now().plusSeconds(30));
    }

    /** 연결·운영 상태 도구와 설비 상세 화면이 쓰는 조회를 발행된 JPA 저장소로 설비마다 부릅니다. */
    private Map<String, EqpRuntimeStateView> singleLookup() {
        var configuration = new Configuration().addAnnotatedClass(TcEqpStateEntity.class).addAnnotatedClass(TcEqpStateHistEntity.class)
                .setProperty("hibernate.hbm2ddl.auto", "none");
        configuration.getProperties().put("hibernate.connection.datasource", database);
        try (var factory = configuration.buildSessionFactory(); var em = factory.createEntityManager()) {
            var repositories = new JpaRepositoryFactory(em);
            var equipment = mock(TcEqpStore.class);
            when(equipment.findByEqpId(anyString())).thenAnswer(call -> {
                var row = mock(TcEqp.class);
                when(row.eqpKey()).thenReturn(jdbc.queryForObject("SELECT eqp_key FROM tc_eqp WHERE eqp_id = ?", Long.class,
                        call.<String>getArgument(0)));
                return Optional.of(row);
            });
            var port = new JpaEqpQueryPort(equipment, mock(TcEqpParamStore.class), mock(TcEqpParamVersionStore.class),
                    new TcEqpStateJpaStore(repositories.getRepository(TcEqpStateJpaRepository.class), new TcEqpStateEntityMapperImpl()),
                    new TcEqpStateHistJpaStore(repositories.getRepository(TcEqpStateHistJpaRepository.class), new TcEqpStateHistEntityMapperImpl()));
            var views = new LinkedHashMap<String, EqpRuntimeStateView>();
            for (String id : jdbc.queryForList("SELECT eqp_id FROM tc_eqp ORDER BY eqp_id", String.class)) {
                views.put(id, port.findRuntimeStateByEqpId(id).orElseThrow());
            }
            return views;
        }
    }

    private static String reported(String state) {
        return state == null || state.isEmpty() ? TcAiFleetPort.NOT_REPORTED : state;
    }

    private static Map<String, String> stateById(TcAiSourceResult<Entry> result, Grouping grouping) {
        var states = new HashMap<String, String>();
        groups(result, grouping).forEach(group -> group.eqpIds().forEach(id -> assertNull(states.put(id, group.state()))));
        return states;
    }

    private static List<Group> groups(TcAiSourceResult<Entry> result, Grouping grouping) {
        var groups = new ArrayList<Group>();
        for (var entry : result.items()) if (entry instanceof Group group && group.grouping() == grouping) groups.add(group);
        return groups;
    }

    private static Group group(String scope, Grouping grouping, String state, String... ids) {
        return new Group("fleet:" + scope + ":" + grouping.field() + ":" + state + ":1", grouping, state, (long) ids.length, List.of(ids));
    }

    private static List<String> refs(TcAiSourceResult<Entry> result) {
        return result.items().stream().map(Entry::ref).toList();
    }

    private void eqp(long key, String id, long lineKey, String commInterface, boolean enabled) {
        jdbc.update("INSERT INTO tc_eqp VALUES (?, ?, ?, ?, ?)", key, id, lineKey, commInterface, enabled);
    }

    /** 키가 첫 번호부터 끝 번호까지인 설비를 큰 번호부터 한 번에 넣습니다. */
    final void eqps(int first, int last, long lineKey, String commInterface) {
        jdbc.batchUpdate("INSERT INTO tc_eqp VALUES (?, ?, ?, ?, TRUE)", IntStream.rangeClosed(first, last).map(key -> first + last - key)
                .mapToObj(key -> new Object[]{key, "ETC_%03d".formatted(key), lineKey, commInterface}).toList());
    }

    final void connections(IntStream eqpKeys, String state) {
        jdbc.batchUpdate(HISTORY, eqpKeys.mapToObj(key -> historyRow(key, "CONN", state, "2026-12-01T00:00:00Z")).toList());
    }

    private void eqpState(long eqpKey, String state) {
        jdbc.update("INSERT INTO tc_eqp_state (eqp_key, eqp_state) VALUES (?, ?)", eqpKey, state);
    }

    private void connection(long eqpKey, String state, String changedAt) {
        history(eqpKey, "CONN", state, changedAt);
    }

    private void history(long eqpKey, String type, String state, String changedAt) {
        jdbc.update(HISTORY, historyRow(eqpKey, type, state, changedAt));
    }

    private Object[] historyRow(long eqpKey, String type, String state, String changedAt) {
        return new Object[]{++historyKey, eqpKey, type, state, OffsetDateTime.parse(changedAt)};
    }
}
