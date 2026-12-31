package com.investmanager.api.shared.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import javax.sql.DataSource;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
class MigrationCredentialsIntegrationTest {
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    @Test
    void productionFlywaySettingsSeparateSchemaOwnerFromRuntimeConnection() throws Exception {
        try (var connection = DriverManager.getConnection(postgres.getJdbcUrl(),
                postgres.getUsername(), postgres.getPassword());
             var sql = connection.createStatement()) {
            sql.execute("CREATE ROLE fixture_ddl LOGIN PASSWORD 'fixture-migration-02389'");
            sql.execute("CREATE ROLE fixture_app LOGIN PASSWORD 'fixture-runtime-02389'");
            sql.execute("GRANT USAGE, CREATE ON SCHEMA public TO fixture_ddl");
            sql.execute("GRANT USAGE ON SCHEMA public TO fixture_app");
            sql.execute("ALTER DEFAULT PRIVILEGES FOR ROLE fixture_ddl IN SCHEMA public GRANT SELECT ON TABLES TO fixture_app");
        }

        new ApplicationContextRunner()
                .withInitializer(context -> {
                    var sources = context.getEnvironment().getPropertySources();
                    sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
                    sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
                    new ConfigDataApplicationContextInitializer().initialize(context);
                })
                .withPropertyValues("spring.config.location=classpath:/application-prod.yaml",
                        "spring.datasource.url=" + postgres.getJdbcUrl(),
                        "spring.datasource.username=fixture_app", "spring.datasource.password=fixture-runtime-02389",
                        "FLYWAY_USER=fixture_ddl", "FLYWAY_PASSWORD=fixture-migration-02389")
                .withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var jdbc = new JdbcTemplate(context.getBean(DataSource.class));
                    assertThat(jdbc.queryForObject("SELECT current_user", String.class)).isEqualTo("fixture_app");
                    assertThat(jdbc.queryForObject("SELECT has_schema_privilege('public', 'CREATE')", Boolean.class)).isFalse();
                    assertThat(jdbc.queryForList("SELECT DISTINCT installed_by FROM flyway_schema_history WHERE success",
                            String.class)).containsExactly("fixture_ddl");
                    assertThat(jdbc.queryForObject("SELECT count(*) FROM assets", Long.class)).isNotNull();
                });
    }
}
