package com.nori.tc.ui.adapter.db;

import com.nori.tc.ui.core.ai.source.TcAiFleetPort;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Status;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.junit.jupiter.api.Assertions.*;

/** H2에서 실제 SQL을 돌립니다. */
public class TcAiFleetReadAdapterTest extends TcAiFleetReadCases {
    private static final AtomicInteger SLOW_ROWS = new AtomicInteger();

    @Override DataSource emptyDatabase() {
        return new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "");
    }

    /** H2가 부르는 함수입니다. 그래서 이 메서드와 클래스는 public입니다. */
    public static String slow(String value) throws InterruptedException {
        SLOW_ROWS.incrementAndGet();
        Thread.sleep(10);
        return value;
    }

    @Test
    void slowStateReadStopsAtTheDeadlineAndIsNotAPartialResult() {
        // H2는 취소를 128행마다 확인하므로 그보다 충분히 많은 행을 둡니다. 끝까지 읽으면 5초가 넘습니다.
        eqps(1, 500, 1, "SECS");
        connections(IntStream.rangeClosed(1, 500), "REMOTE");
        jdbc.execute("CREATE ALIAS slow FOR '" + getClass().getName() + ".slow'");
        jdbc.execute("ALTER TABLE tc_eqp_state_hist RENAME TO real_hist");
        jdbc.execute("CREATE VIEW tc_eqp_state_hist AS SELECT state_hist_key, eqp_key, state_type, changed_at, slow(to_state) AS to_state FROM real_hist");
        SLOW_ROWS.set(0);
        assertEquals(Status.TIMEOUT, adapter.overview("ALL", Instant.now().plusMillis(900)).status());
        assertTrue(SLOW_ROWS.get() > 0 && SLOW_ROWS.get() < 500, "읽은 행: " + SLOW_ROWS.get());
    }

    @Test
    void moduleRegistersThePortOnlyWhenTheIntegrationIsOn() {
        assertTrue(List.of(UiDbAdapterModuleConfiguration.class.getAnnotation(Import.class).value()).contains(TcAiFleetReadAdapter.class));
        var runner = new ApplicationContextRunner().withUserConfiguration(TcAiFleetReadAdapter.class)
                .withBean(JdbcTemplate.class, () -> Mockito.mock(JdbcTemplate.class));
        runner.run(context -> assertEquals(0, context.getBeansOfType(TcAiFleetPort.class).size()));
        runner.withPropertyValues("nori.ai.integration.enabled=true")
                .run(context -> assertEquals(1, context.getBeansOfType(TcAiFleetPort.class).size()));
    }
}
