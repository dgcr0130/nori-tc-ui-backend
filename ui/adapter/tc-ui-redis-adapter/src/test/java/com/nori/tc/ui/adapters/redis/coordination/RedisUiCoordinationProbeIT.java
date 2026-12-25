package com.nori.tc.ui.adapters.redis.coordination;

import com.nori.tc.common.coordination.script.CoordinationScriptExecutor;
import com.nori.tc.common.coordination.store.CatalogHeadRedisStore;
import com.nori.tc.common.coordination.store.ClusterEpochRedisStore;
import com.nori.tc.ui.adapters.redis.support.AbstractRedisContainerTest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 여러 Pod 가 같은 probe key 를 함께 쓸 때의 준비 상태 확인을 실 Redis 위에서 검증합니다(§13.11). */
class RedisUiCoordinationProbeIT extends AbstractRedisContainerTest {

    private static final int ROUNDS = 200;

    private static LettuceConnectionFactory podAConnection;
    private static LettuceConnectionFactory podBConnection;

    @BeforeAll
    static void createConnectionFactories() {
        podAConnection = newConnectionFactory();
        podBConnection = newConnectionFactory();
    }

    @AfterAll
    static void closeConnectionFactories() {
        if (podAConnection != null) {
            podAConnection.destroy();
        }
        if (podBConnection != null) {
            podBConnection.destroy();
        }
    }

    @BeforeEach
    void issueClusterEpoch() {
        new ClusterEpochRedisStore(new CoordinationScriptExecutor(podAConnection))
                .initializeIfAbsent(UUID.randomUUID().toString());
    }

    @Test
    @DisplayName("두 Pod 가 동시에 확인해 커밋이 충돌해도 모두 성공한다")
    void concurrentProbesAllSucceed() throws Exception {
        final UiCoordinationContext podA = new UiCoordinationContext(podAConnection);
        final UiCoordinationContext podB = new UiCoordinationContext(podBConnection);
        final long before = revision(podA);
        final CyclicBarrier sameMoment = new CyclicBarrier(2);

        try (var pods = Executors.newFixedThreadPool(2)) {
            final var resultA = pods.submit(failures(probe(podA, podA.clusterEpoch()), sameMoment));
            final var resultB = pods.submit(failures(probe(podB, podB.clusterEpoch()), sameMoment));
            assertEquals(0, resultA.get(60, TimeUnit.SECONDS));
            assertEquals(0, resultB.get(60, TimeUnit.SECONDS));
        }

        // 충돌한 커밋은 revision 을 올리지 않으므로, 덜 오른 만큼 실제로 충돌했다.
        final long committed = revision(podA) - before;
        assertTrue(committed >= ROUNDS && committed < 2L * ROUNDS, "충돌이 없었습니다. committed=" + committed);
    }

    @Test
    @DisplayName("cluster epoch 이 다르면 실패하고 revision 을 올리지 않는다")
    void otherClusterEpochFails() {
        final UiCoordinationContext pod = new UiCoordinationContext(podAConnection);
        final long before = revision(pod);

        assertFalse(probe(pod, UUID.randomUUID().toString()).verifyAtomicScriptReadWrite());
        assertEquals(before, revision(pod));
    }

    private static Callable<Integer> failures(
            final RedisUiCoordinationProbeAdapter probe, final CyclicBarrier sameMoment) {
        return () -> {
            int failures = 0;
            for (int round = 0; round < ROUNDS; round++) {
                sameMoment.await(30, TimeUnit.SECONDS);
                if (!probe.verifyAtomicScriptReadWrite()) {
                    failures++;
                }
            }
            return failures;
        };
    }

    private static RedisUiCoordinationProbeAdapter probe(final UiCoordinationContext pod, final String clusterEpoch) {
        return new RedisUiCoordinationProbeAdapter(
                new CatalogHeadRedisStore(pod.executor(), clusterEpoch), pod.clusterEpochStore(), clusterEpoch);
    }

    private static long revision(final UiCoordinationContext pod) {
        return pod.catalogHeadStore().readHead("ui-backend-probe").revision();
    }
}
