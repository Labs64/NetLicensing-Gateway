package com.labs64.netlicensing.gateway.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.labs64.netlicensing.gateway.Databases;
import com.labs64.netlicensing.gateway.GatewayApplication;
import com.zaxxer.hikari.HikariDataSource;

@ExtendWith(OutputCaptureExtension.class)
class StorageConfigTest {

    private static final String WARNING = "history is lost with the container";

    @TempDir
    private Path dir;

    private ConfigurableApplicationContext start(final String... args) {
        return new SpringApplicationBuilder(GatewayApplication.class).web(WebApplicationType.NONE)
                .properties("gateway.ops-socket=" + dir.resolve("ops.sock")).run(args);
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

    /** As an expression it would fail the start, with the password in the message. */
    @Test
    void aPasswordIsNoExpression() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test",
                    Map.of("gateway.database.url", "jdbc:postgresql://localhost/none", "gateway.database.user", "u",
                            "gateway.database.password", "a#{1 + 1}b#{c")));
            context.register(StorageConfig.class);
            context.refresh();

            assertThat(context.getBean(HikariDataSource.class).getPassword()).isEqualTo("a#{1 + 1}b#{c");
        }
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

    /** A worker that waits for a lock without end does nothing any more, and nobody notices. */
    @Test
    void theBuiltInDatabaseGivesUpWaitingForALock() {
        try (ConfigurableApplicationContext context = startBuiltIn()) {
            assertThat(context.getBean(JdbcClient.class).sql("SELECT LOCK_TIMEOUT()").query(Integer.class).single())
                    .isBetween(1, 10_000);
        }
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
                assertThat(lockTimeout(connection)).isEqualTo("5s");

                // a migration may take as long as it needs
                try (Connection migration = context.getBean(Flyway.class).getConfiguration().getDataSource()
                        .getConnection()) {
                    assertThat(migration.getNetworkTimeout()).isZero();
                    assertThat(lockTimeout(migration)).isEqualTo("0");
                }
            }
        }

        @Test
        void aConnectionNeverWaitsWithoutEnd() throws SQLException {
            try (HikariDataSource database = postgres(""); Connection connection = database.getConnection()) {
                assertThat(lockTimeout(connection)).isEqualTo("5s");
                assertThat(connection.getNetworkTimeout()).isEqualTo(60_000);
                assertThat(database.getDataSourceProperties()).containsEntry("tcpKeepAlive", "true");
            }
        }

        @ParameterizedTest
        @CsvSource({ "2s, 2s", "0, 0" })
        void whatTheUrlSaysCounts(final String inUrl, final String expected) throws SQLException {
            try (HikariDataSource database = postgres("socketTimeout=7&options=-c%20lock_timeout=" + inUrl);
                    Connection connection = database.getConnection()) {
                assertThat(connection.getNetworkTimeout()).isEqualTo(7000);
                assertThat(lockTimeout(connection)).isEqualTo(expected);
            }
        }

        private HikariDataSource postgres(final String parameters) {
            final PostgreSQLContainer server = Databases.postgresServer();
            final String url = server.getJdbcUrl();
            return StorageConfig.postgres(url + (url.contains("?") ? "&" : "?") + parameters, server.getUsername(),
                    server.getPassword());
        }

        private String lockTimeout(final Connection connection) {
            return JdbcClient.create(new SingleConnectionDataSource(connection, true)).sql("SHOW lock_timeout")
                    .query(String.class).single();
        }
    }
}
