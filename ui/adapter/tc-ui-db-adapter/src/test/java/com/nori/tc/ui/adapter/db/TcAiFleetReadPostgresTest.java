package com.nori.tc.ui.adapter.db;

import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/** 같은 사례를 실제 PostgreSQL에서 돌립니다. */
@Testcontainers(disabledWithoutDocker = true)
class TcAiFleetReadPostgresTest extends TcAiFleetReadCases {
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"));

    @Override DataSource emptyDatabase() {
        String schema = "s" + UUID.randomUUID().toString().replace("-", "");
        var database = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        new JdbcTemplate(database).execute("CREATE SCHEMA " + schema);
        database.setSchema(schema);
        return database;
    }
}
