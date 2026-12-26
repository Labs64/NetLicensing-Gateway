package com.labs64.netlicensing.gateway.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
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

    /** Starts with these environment variables only. */
    private ConfigurableApplicationContext startWith(final Map<String, Object> variables) {
        final StandardEnvironment environment = new StandardEnvironment();
        final String name = StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME;
        environment.getPropertySources().replace(name, new SystemEnvironmentPropertySource(name, variables));
        return new SpringApplicationBuilder(GatewayApplication.class).web(WebApplicationType.NONE)
                .environment(environment).run();
    }

    @Test
    void variablesAreTakenAsTheyAre(final CapturedOutput output) throws IOException {
        final Path data = Files.createDirectory(dir.resolve("d${x}#{1+1}"));

        try (ConfigurableApplicationContext context = startWith(Map.of(
                "GATEWAY_DATA_DIR", data.toString(),
                "GATEWAY_OPS_SOCKET", dir.resolve("o#{1+1}").toString(),
                "GATEWAY_DATABASE_PASSWORD", "topsecret${x}",
                "NETLICENSING_API_KEY", "topsecret${",
                "SHOP_SECRET", "topsecret#{1+1}", "SHOP_PRODUCT_NUMBER", "P1",
                "WEBHOOK_URL", "http://localhost:1", "GATEWAY_TARGETS_WEBHOOK_SECRET", "topsecret\\${x}"))) {
            assertThat(context.getBean(GatewayProperties.class).sources().get("shop").secret())
                    .isEqualTo("topsecret#{1+1}");
        }

        assertThat(data.resolve("gateway.mv.db")).exists();
        assertThat(output.getAll()).doesNotContain("topsecret");
    }

    @ParameterizedTest
    @ValueSource(strings = { "NETLICENSING_BASE_URL", "NETLICENSING_API_KEY", "NETLICENSING_TIMEOUT",
            "GATEWAY_MAPPINGS_DIR", "GATEWAY_EVENT_RETENTION", "GATEWAY_OPS_SOCKET", "GATEWAY_DATABASE_URL",
            "GATEWAY_DATABASE_USER", "GATEWAY_DATABASE_PASSWORD", "FASTSPRING_ACCEPT_TEST_EVENTS",
            "SHOP_IGNORED_PRODUCTS", "SHOP_PRODUCTS", "WEBHOOK_URL", "WEBHOOK_SECRET" })
    void aBlankVariableDoesNotStopTheStart(final String name) {
        final Map<String, Object> variables = new HashMap<>(Map.of("GATEWAY_DATA_DIR", dir.toString(),
                "GATEWAY_OPS_SOCKET", dir.resolve("ops.sock").toString(), "SHOP_SECRET", "s",
                "SHOP_PRODUCT_NUMBER", "P1", "NETLICENSING_API_KEY", "k"));
        if ("NETLICENSING_API_KEY".equals(name)) {
            variables.remove("SHOP_SECRET");
        }
        variables.put(name, "");

        startWith(variables).close();
    }

    /** There is no /data here, but the message shows that it was meant. */
    @Test
    void aBlankDataDirIsTheDefault() {
        assumeThat(Path.of("/data")).doesNotExist();

        assertThatThrownBy(() -> startWith(Map.of("GATEWAY_DATA_DIR", " ")))
                .hasStackTraceContaining("Cannot write to the data directory /data.");
    }

    /** Hikari, the driver and Flyway would show such a URL. */
    @ParameterizedTest
    @ValueSource(strings = {
            "jdbc:postgresql://topsecret-u:topsecret-p@localhost:1/db",
            "jdbc:postgresql://topsecret-u:topsecret/p?@localhost:1/db",
            "jdbc:postgresql://localhost:1/db?user=topsecret-u",
            "jdbc:postgresql://localhost:1/db?ssl=false&password=topsecret-p",
            "postgres://topsecret-u:topsecret-p@localhost:1/db",
            "postgresql://localhost:1/topsecret",
            "jdbc:h2:mem:topsecret" })
    void aUrlWithALoginIsRefusedAndNotShown(final String url, final CapturedOutput output) {
        assertThatThrownBy(() -> startWith(Map.of("GATEWAY_DATABASE_URL", url)))
                .hasStackTraceContaining("GATEWAY_DATABASE_URL must start with jdbc:postgresql: and hold no login")
                .hasStackTraceContaining("GATEWAY_DATABASE_USER and GATEWAY_DATABASE_PASSWORD");

        assertThat(output.getAll()).contains("GATEWAY_DATABASE_USER").doesNotContain("topsecret");
    }

    /** The driver would log these, or at least a part. */
    @ParameterizedTest
    @ValueSource(strings = {
            "jdbc:postgresql://name:topsecret%40localhost/db",
            "jdbc:postgresql://name:topsecret@localhost%2Fdb",
            "jdbc:postgresql://name%3Atopsecret%40localhost:1/db",
            "jdbc:postgresql://name:topsecret/localhost/db",
            "jdbc:postgresql://localhost:1,name:topsecret%40localhost:1/db",
            "jdbc:postgresql://localhost:topsecret/db",
            "jdbc:postgresql://[::1]topsecret/db",
            "jdbc:postgresql://[topsecret]:1/db",
            "jdbc:postgresql://topsecret",
            "jdbc:postgresql://localhost:1topsecret/db",
            "jdbc:postgresql://localhost:99999/topsecret",
            "jdbc:postgresql://localhost:1/topsecret%zz",
            "jdbc:postgresql:/topsecret",
            "jdbc:postgresql:name:topsecret%40localhost/db",
            "jdbc:postgresql://,/topsecret" })
    void aWrongAddressIsRefusedAndNotShown(final String url, final CapturedOutput output) {
        assertThatThrownBy(() -> startWith(Map.of("GATEWAY_DATABASE_URL", url)))
                .hasStackTraceContaining("GATEWAY_DATABASE_URL");

        assertThat(output.getAll()).contains("GATEWAY_DATABASE_URL")
                .doesNotContain("topsecret", "SQL state", "JDBC URL")
                .containsAnyOf("is not an address like jdbc:postgresql://host:5432/database", "hold no login");
    }

    @ParameterizedTest
    @ValueSource(strings = { "jdbc:postgresql://nowhere.invalid/db", "jdbc:postgresql://localhost:1/db",
            "jdbc:postgresql://[::1]:1/db?ApplicationName=a%40b", "jdbc:postgresql://localhost:1,my_host.invalid/db" })
    void aDatabaseThatCannotBeReachedStopsTheStart(final String url, final CapturedOutput output) {
        assertThatThrownBy(() -> startWith(login(url, "topsecret-u", "topsecret-p")))
                .hasStackTraceContaining("Cannot connect to the database in GATEWAY_DATABASE_URL");

        assertThat(output.getAll()).contains("GATEWAY_DATABASE_URL").doesNotContain("topsecret");
    }

    private static Map<String, Object> login(final String url, final String user, final String password) {
        return Map.of("GATEWAY_DATABASE_URL", url, "GATEWAY_DATABASE_USER", user, "GATEWAY_DATABASE_PASSWORD",
                password);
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

        /** The server names the user in its answer. */
        @Test
        void aRefusedLoginIsNotShown(final CapturedOutput output) {
            final String url = Databases.postgresServer().getJdbcUrl();

            assertThatThrownBy(() -> startWith(login(url, "topsecret-u", "topsecret-p")))
                    .hasStackTraceContaining("refuses the login in GATEWAY_DATABASE_USER and "
                            + "GATEWAY_DATABASE_PASSWORD");

            assertThat(output.getAll()).contains("GATEWAY_DATABASE_USER").doesNotContain("topsecret");
        }

        @Test
        void aMissingDatabaseStopsTheStart(final CapturedOutput output) {
            final PostgreSQLContainer server = Databases.postgresServer();
            createRole("topsecret_u", "topsecret-p");
            final String url = server.getJdbcUrl().replace("/" + server.getDatabaseName(), "/missing");

            assertThatThrownBy(() -> startWith(login(url, "topsecret_u", "topsecret-p")))
                    .hasStackTraceContaining("The database named in GATEWAY_DATABASE_URL does not exist");

            assertThat(output.getAll()).contains("GATEWAY_DATABASE_URL").doesNotContain("topsecret");
        }

        @Test
        void aPasswordIsTakenAsItIs(final CapturedOutput output) {
            final String password = "topsecret${x}#{1+1}\\${";
            createRole("odd", password);

            // the only password that has to be in the URL, that of a client key
            startWith(login(url(Databases.postgresServer(), "sslpassword=topsecret"), "odd", password)).close();

            assertThat(output.getAll()).doesNotContain("topsecret");
        }

        private void createRole(final String name, final String password) {
            final PostgreSQLContainer server = Databases.postgresServer();
            JdbcClient.create(new DriverManagerDataSource(server.getJdbcUrl(), server.getUsername(),
                    server.getPassword()))
                    .sql("CREATE ROLE " + name + " SUPERUSER LOGIN PASSWORD '" + password + "'").update();
        }

        private HikariDataSource postgres(final String parameters) {
            final PostgreSQLContainer server = Databases.postgresServer();
            return StorageConfig.postgres(url(server, parameters), server.getUsername(), server.getPassword());
        }

        private String url(final PostgreSQLContainer server, final String parameters) {
            final String url = server.getJdbcUrl();
            return url + (url.contains("?") ? "&" : "?") + parameters;
        }

        private String lockTimeout(final Connection connection) {
            return JdbcClient.create(new SingleConnectionDataSource(connection, true)).sql("SHOW lock_timeout")
                    .query(String.class).single();
        }
    }
}
