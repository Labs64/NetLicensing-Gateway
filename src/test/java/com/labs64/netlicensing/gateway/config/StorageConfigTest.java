package com.labs64.netlicensing.gateway.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;

import javax.sql.DataSource;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.labs64.netlicensing.gateway.Databases;
import com.labs64.netlicensing.gateway.GatewayApplication;

@ExtendWith(OutputCaptureExtension.class)
class StorageConfigTest {

    private static final String WARNING = "history is lost with the container";

    @TempDir
    private Path dir;

    private static ConfigurableApplicationContext start(final String... args) {
        return new SpringApplicationBuilder(GatewayApplication.class).web(WebApplicationType.NONE).run(args);
    }

    private ConfigurableApplicationContext startBuiltIn() {
        return start("--gateway.data-dir=" + dir);
    }

    @Test
    void withoutAUrlAFileDatabaseIsUsed() {
        try (ConfigurableApplicationContext context = startBuiltIn()) {
            context.getBean(JdbcClient.class)
                    .sql("INSERT INTO claim (source, claim_key, claimed_by) VALUES ('s', 'k', 'o1')").update();
        }

        try (ConfigurableApplicationContext context = startBuiltIn()) {
            assertThat(context.getBean(JdbcClient.class).sql("SELECT claimed_by FROM claim").query(String.class)
                    .single()).isEqualTo("o1");
        }
        assertThat(dir.resolve("gateway.mv.db")).exists();
    }

    @Test
    void anUnwritableDataDirStopsTheStart() {
        final Path missing = dir.resolve("missing");

        assertThatThrownBy(() -> start("--gateway.data-dir=" + missing))
                .hasStackTraceContaining("Cannot write to the data directory " + missing);
    }

    @Test
    void aDatabaseOfANewerVersionStopsTheStart() {
        try (ConfigurableApplicationContext context = startBuiltIn()) {
            context.getBean(JdbcClient.class).sql("""
                    INSERT INTO flyway_schema_history (installed_rank, version, description, type, script,
                        installed_by, execution_time, success)
                    VALUES (999, '999', 'newer', 'SQL', 'V999__newer.sql', 'test', 0, TRUE)
                    """).update();
        }

        assertThatThrownBy(this::startBuiltIn).hasStackTraceContaining("not resolved locally: 999");
    }

    @Test
    void warnsWhenTheDataDirIsNotAMount(final CapturedOutput output) throws IOException {
        StorageConfig.dataSource("", "", "", dir, mountTable("/", "/proc"));

        assertThat(output).contains(WARNING);
    }

    @Test
    void noWarningWhenTheDataDirIsAMount(final CapturedOutput output) throws IOException {
        StorageConfig.dataSource("", "", "", dir, mountTable("/", dir.toRealPath().toString()));

        assertThat(output).doesNotContain(WARNING);
    }

    @Test
    void noWarningBelowAMount(final CapturedOutput output) throws IOException {
        final Path below = Files.createDirectory(dir.resolve("below"));

        StorageConfig.dataSource("", "", "", below, mountTable("/", dir.toRealPath().toString()));

        assertThat(output).doesNotContain(WARNING);
    }

    @Test
    void noWarningWithoutAMountTable(final CapturedOutput output) {
        StorageConfig.dataSource("", "", "", dir, dir.resolve("no-mountinfo"));

        assertThat(output).doesNotContain(WARNING);
    }

    @Test
    void noWarningForPostgres(final CapturedOutput output) throws IOException {
        StorageConfig.dataSource("jdbc:postgresql://localhost/gateway", "u", "p", dir, mountTable("/"));

        assertThat(output).doesNotContain(WARNING);
    }

    private Path mountTable(final String... mountPoints) throws IOException {
        final StringBuilder table = new StringBuilder();
        for (final String point : mountPoints) {
            table.append("36 35 98:0 / ").append(point).append(" rw,noatime - ext4 /dev/root rw\n");
        }
        return Files.writeString(dir.resolve("mountinfo"), table);
    }

    @Nested
    @Testcontainers(disabledWithoutDocker = true)
    class WithPostgres {

        @Test
        void aUrlSelectsPostgres() throws SQLException {
            final PostgreSQLContainer server = Databases.postgresServer();

            try (ConfigurableApplicationContext context = start(
                    "--GATEWAY_DATABASE_URL=" + server.getJdbcUrl(),
                    "--GATEWAY_DATABASE_USER=" + server.getUsername(),
                    "--GATEWAY_DATABASE_PASSWORD=" + server.getPassword());
                    Connection connection = context.getBean(DataSource.class).getConnection()) {
                assertThat(connection.getMetaData().getDatabaseProductName()).isEqualTo("PostgreSQL");
            }
        }
    }
}
