package com.nori.tc.ui.adapters.redis.coordination;

import com.nori.common.delivery.store.CoordinationOutcome;
import com.nori.tc.common.coordination.store.CatalogHeadRedisStore;
import com.nori.tc.common.coordination.store.ClusterEpochRedisStore;
import com.nori.tc.common.coordination.types.CatalogHead;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.data.redis.RedisConnectionFailureException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * script 결과 코드마다 준비 상태 확인이 무엇을 돌려주는지 고정합니다.
 *
 * <p>{@code STALE_REVISION} 과 모르는 코드는 실 Redis 로 만들 수 없어 store 를 대역으로 둡니다. 실제 충돌은
 * {@link RedisUiCoordinationProbeIT} 가 확인합니다.</p>
 */
class RedisUiCoordinationProbeAdapterTest {

    private final CatalogHeadRedisStore store = mock(CatalogHeadRedisStore.class);
    private final RedisUiCoordinationProbeAdapter probe =
            new RedisUiCoordinationProbeAdapter(store, mock(ClusterEpochRedisStore.class), "epoch-1");

    @BeforeEach
    void headIsAtSeven() {
        when(store.readHead(anyString())).thenReturn(new CatalogHead("ui-backend-probe", 7L, null));
    }

    @ParameterizedTest
    @CsvSource({"OK,true", "REVISION_CONFLICT,true", "STALE_REVISION,false", "EPOCH_MISMATCH,false", "UNKNOWN_CODE,false"})
    @DisplayName("쓰기가 확인된 OK 와 REVISION_CONFLICT 만 성공이다")
    void onlyConfirmedWritesSucceed(final String code, final boolean expected) {
        when(store.commitHead(anyString(), eq(8L), anyString(), eq(7L), anyLong()))
                .thenReturn(new CoordinationOutcome(code, List.of("8")));

        assertEquals(expected, probe.verifyAtomicScriptReadWrite());
    }

    @Test
    @DisplayName("읽기나 커밋이 예외로 끝나면 실패다")
    void exceptionsFail() {
        when(store.commitHead(anyString(), anyLong(), anyString(), any(), anyLong()))
                .thenThrow(new RedisConnectionFailureException("connection refused"));
        assertFalse(probe.verifyAtomicScriptReadWrite());

        when(store.readHead(anyString())).thenThrow(new RedisConnectionFailureException("connection refused"));
        assertFalse(probe.verifyAtomicScriptReadWrite());
    }
}
