package com.nori.tc.ui.adapter.db;

import com.nori.ai.integration.admission.AiAdmissionOriginStore.Issuance;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "NORI_TC_AI_PHASE7_TEST_JDBC",
        matches = "jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/nori_tc_ai_phase7_test")
class TcAiAdmissionOriginPostgresTest {
    private static final long FIRST_EPOCH = 1L;
    private static final long NEXT_EPOCH = 2L;
    private static final String SYSTEM = "TC";
    private static final String SUBJECT = "100";
    private static final String PATH = "/v1/query";

    @Test
    void preservesTheOriginalIssuanceAcrossConnectionsAndFencesRetiredEpochs() throws Exception {
        var admin = dataSource("ADMIN");
        var writes = new JdbcTemplate(admin);
        var runtimeA = dataSource("RUNTIME");
        var runtimeB = dataSource("RUNTIME");
        var manager = new DataSourceTransactionManager(runtimeA);
        var first = new TcAiAdmissionOriginStore(new JdbcTemplate(runtimeA), manager);
        var second = new TcAiAdmissionOriginStore(new JdbcTemplate(runtimeB), new DataSourceTransactionManager(runtimeB));
        var signedA = issuance(PATH, 'a');
        var signedB = issuance(PATH, 'a');
        String nonce = UUID.randomUUID().toString();

        assertEquals(12, writes.queryForObject("SELECT max(version::int) FROM public.flyway_schema_history", Integer.class));
        assertTrue(first.issue(FIRST_EPOCH, SYSTEM, SUBJECT, nonce, signedA).isEmpty());
        assertTrue(first.find(FIRST_EPOCH, SYSTEM, SUBJECT, signedA.idempotencyKey()).isEmpty());
        assertEquals(1, writes.update("""
                UPDATE public.tc_ai_admission_origin_epoch SET epoch = 1, state = 'OPEN'
                WHERE singleton AND epoch = 0 AND state = 'CLOSED'
                """));

        Issuance original;
        try (var held = admin.getConnection(); var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            held.setAutoCommit(false);
            try (var statement = held.createStatement()) {
                statement.executeQuery("SELECT epoch FROM public.tc_ai_admission_origin_epoch WHERE singleton FOR UPDATE").close();
            }
            var a = threads.submit(() -> first.issue(FIRST_EPOCH, SYSTEM, SUBJECT, nonce, signedA));
            var b = threads.submit(() -> second.issue(FIRST_EPOCH, SYSTEM, SUBJECT, nonce, signedB));
            // 제3 연결에서 두 JDBC 세션이 같은 epoch 잠금에 들어간 뒤 풀어 줍니다.
            awaitBlocked(writes, 2);
            assertFalse(a.isDone());
            assertFalse(b.isDone());
            held.commit();
            original = a.get(5, TimeUnit.SECONDS).orElseThrow();
            assertEquals(original, b.get(5, TimeUnit.SECONDS).orElseThrow());
            assertTrue(original.equals(signedA) || original.equals(signedB));
        }
        assertEquals(1L, writes.queryForObject("""
                SELECT count(*) FROM public.tc_ai_admission_origin_issuance
                WHERE epoch = ? AND system_id = ? AND subject = ? AND nonce = ?
                """, Long.class, FIRST_EPOCH, SYSTEM, SUBJECT, nonce));
        assertEquals(original, second.issue(FIRST_EPOCH, SYSTEM, SUBJECT, nonce, issuance("/v1/analyses", 'b')).orElseThrow());
        assertEquals(original, second.find(FIRST_EPOCH, SYSTEM, SUBJECT, original.idempotencyKey()).orElseThrow());
        assertTrue(second.find(FIRST_EPOCH, SYSTEM, "101", original.idempotencyKey()).isEmpty());
        assertTrue(second.find(FIRST_EPOCH, "WM", SUBJECT, original.idempotencyKey()).isEmpty());
        assertThrows(DataAccessException.class, () -> first.issue(FIRST_EPOCH, SYSTEM, SUBJECT, "different-nonce", original));
        assertThrows(DataAccessException.class, () -> writes.update("UPDATE public.tc_ai_admission_origin_issuance SET path = '/v1/analyses'"));
        assertThrows(DataAccessException.class, () -> writes.update("DELETE FROM public.tc_ai_admission_origin_issuance"));
        assertThrows(DataAccessException.class, () -> writes.execute("TRUNCATE public.tc_ai_admission_origin_issuance"));
        assertThrows(DataAccessException.class, () -> new JdbcTemplate(runtimeA).update("""
                UPDATE public.tc_ai_admission_origin_epoch SET state = 'CLOSED' WHERE singleton
                """));
        assertThrows(DataAccessException.class, () -> writes.update("UPDATE public.tc_ai_admission_origin_epoch SET epoch = 2"));

        // 상위 업무 트랜잭션이 되돌아가도 이미 확정한 발급 응답은 같은 키로 복구되어야 합니다.
        var committed = issuance(PATH, 'c');
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            assertEquals(committed, first.issue(FIRST_EPOCH, SYSTEM, SUBJECT, "rollback-retry", committed).orElseThrow());
            status.setRollbackOnly();
        });
        assertEquals(committed, second.find(FIRST_EPOCH, SYSTEM, SUBJECT, committed.idempotencyKey()).orElseThrow());

        try (var closer = admin.getConnection(); var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            closer.setAutoCommit(false);
            try (var statement = closer.createStatement()) {
                assertEquals(1, statement.executeUpdate("""
                        UPDATE public.tc_ai_admission_origin_epoch SET state = 'CLOSED' WHERE singleton AND epoch = 1
                        """));
            }
            var rejectedIssue = threads.submit(() -> first.issue(FIRST_EPOCH, SYSTEM, SUBJECT, "while-closing", signedA));
            var rejectedFind = threads.submit(() -> second.find(FIRST_EPOCH, SYSTEM, SUBJECT, original.idempotencyKey()));
            awaitBlocked(writes, 2);
            closer.commit();
            assertTrue(rejectedIssue.get(5, TimeUnit.SECONDS).isEmpty());
            assertTrue(rejectedFind.get(5, TimeUnit.SECONDS).isEmpty());
        }
        assertThrows(DataAccessException.class, () -> writes.update("UPDATE public.tc_ai_admission_origin_epoch SET state = 'OPEN'"));
        assertThrows(DataAccessException.class, () -> writes.update("DELETE FROM public.tc_ai_admission_origin_epoch"));
        assertEquals(1, writes.update("""
                UPDATE public.tc_ai_admission_origin_epoch SET epoch = 2, state = 'OPEN'
                WHERE singleton AND epoch = 1 AND state = 'CLOSED'
                """));
        assertTrue(first.find(FIRST_EPOCH, SYSTEM, SUBJECT, original.idempotencyKey()).isEmpty());
        assertTrue(second.find(NEXT_EPOCH, SYSTEM, SUBJECT, original.idempotencyKey()).isEmpty());
        assertThrows(DataAccessException.class, () -> second.issue(NEXT_EPOCH, SYSTEM, SUBJECT, nonce, original));
        var next = issuance(PATH, 'a');
        assertEquals(next, second.issue(NEXT_EPOCH, SYSTEM, SUBJECT, nonce, next).orElseThrow());
        assertEquals(3L, writes.queryForObject("SELECT count(*) FROM public.tc_ai_admission_origin_issuance", Long.class));
    }

    private static Issuance issuance(String path, char fingerprintDigit) {
        String key = UUID.randomUUID().toString();
        return new Issuance(key, key + "." + "a".repeat(43), path, String.valueOf(fingerprintDigit).repeat(64));
    }

    private static DriverManagerDataSource dataSource(String role) {
        return new DriverManagerDataSource(System.getenv("NORI_TC_AI_PHASE7_TEST_JDBC"),
                System.getenv("NORI_TC_AI_PHASE7_TEST_" + role + "_USER"),
                System.getenv("NORI_TC_AI_PHASE7_TEST_" + role + "_PASSWORD"));
    }

    private static void awaitBlocked(JdbcTemplate admin, int expected) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(4).toNanos();
        int count;
        do {
            count = admin.queryForObject("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE datname = current_database() AND usename = ? AND wait_event_type = 'Lock'
                      AND query LIKE 'SELECT public.tc_ai_lock_admission_origin_epoch(%'
                    """, Integer.class, System.getenv("NORI_TC_AI_PHASE7_TEST_RUNTIME_USER"));
            if (count == expected) return;
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        assertEquals(expected, count, "두 DB 연결이 활성 epoch 잠금에서 대기해야 합니다.");
    }
}
