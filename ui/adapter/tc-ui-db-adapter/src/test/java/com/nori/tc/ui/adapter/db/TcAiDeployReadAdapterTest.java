package com.nori.tc.ui.adapter.db;

import com.nori.tc.ui.core.ai.source.TcAiDeployPort;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Status;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

/** H2에서 실제 SQL을 돌립니다. H2에 없는 PostgreSQL 함수 jsonb_extract_path_text만 같은 뜻의 대역으로 넣습니다. */
public class TcAiDeployReadAdapterTest extends TcAiDeployReadCases {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Override DataSource emptyDatabase() {
        return new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "");
    }

    @Override String jsonType() { return "VARCHAR"; }

    @BeforeEach
    void addJsonFunction() {
        jdbc.execute("CREATE ALIAS jsonb_extract_path_text FOR '" + getClass().getName() + ".extract'");
    }

    /** H2가 부르는 함수입니다. 그래서 이 메서드와 클래스는 public입니다. */
    public static String extract(String json, String... path) {
        JsonNode node = JSON.readTree(json);
        for (String name : path) node = node.path(name);
        return node.isValueNode() ? node.asString() : null;
    }

    @Test
    void remainingTimeLimitsTheQueryAndACutQueryIsATimeout() throws Exception {
        var statement = Mockito.mock(PreparedStatement.class);
        var connection = Mockito.mock(Connection.class);
        var database = Mockito.mock(DataSource.class);
        Mockito.when(database.getConnection()).thenReturn(connection);
        Mockito.when(connection.prepareStatement(Mockito.anyString())).thenReturn(statement);
        var deadline = Instant.now().plusMillis(1_500);
        Mockito.when(statement.executeQuery()).thenAnswer(call -> {
            Thread.sleep(Duration.ofSeconds(2));
            throw new SQLTimeoutException("제한 시간 초과");
        });
        assertEquals(Status.TIMEOUT, new TcAiDeployReadAdapter(new JdbcTemplate(database), JSON).history(null, FROM, TO, deadline).status());
        Mockito.verify(statement).setQueryTimeout(2);
    }

    @Test
    void moduleRegistersThePortOnlyWhenTheIntegrationIsOn() {
        assertTrue(List.of(UiDbAdapterModuleConfiguration.class.getAnnotation(Import.class).value()).contains(TcAiDeployReadAdapter.class));
        var runner = new ApplicationContextRunner().withUserConfiguration(TcAiDeployReadAdapter.class)
                .withBean(JdbcTemplate.class, () -> Mockito.mock(JdbcTemplate.class)).withBean(ObjectMapper.class, () -> JSON);
        runner.run(context -> assertEquals(0, context.getBeansOfType(TcAiDeployPort.class).size()));
        runner.withPropertyValues("nori.ai.integration.enabled=true")
                .run(context -> assertEquals(1, context.getBeansOfType(TcAiDeployPort.class).size()));
    }
}
