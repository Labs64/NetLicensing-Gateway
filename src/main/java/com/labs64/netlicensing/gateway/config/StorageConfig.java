package com.labs64.netlicensing.gateway.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.flyway.autoconfigure.FlywayConfigurationCustomizer;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import com.zaxxer.hikari.HikariDataSource;

/** PostgreSQL when a database URL is set, otherwise the built-in database in the data directory. */
@Configuration(proxyBeanMethods = false)
public class StorageConfig {

    /**
     * Makes the built-in database take the same SQL as PostgreSQL and write every commit to disk at once. It does not
     * close itself when the JVM ends, as the worker may still need it then: Spring closes it after that.
     */
    public static final String H2_OPTIONS =
            ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;WRITE_DELAY=0;DB_CLOSE_ON_EXIT=FALSE";

    private static final String URL = "gateway.database.url";
    private static final String USER = "gateway.database.user";
    private static final String PASSWORD = "gateway.database.password";

    /** The error code of H2. */
    private static final int ALREADY_OPEN = 90020;

    /** A login in the URL would be shown by the pool, the driver and Flyway. */
    private static final Pattern LOGIN = Pattern.compile("@|[?&]\\s*(user|password)\\s*=", Pattern.CASE_INSENSITIVE);
    private static final String HOST = "([A-Za-z0-9._-]+|\\[[0-9A-Fa-f:.]+])(:\\d{1,5})?";
    /** Hosts and a database, or only a database. Leaves no room for a login in another spelling. */
    private static final Pattern ADDRESS = Pattern.compile(
            "jdbc:postgresql:(//" + HOST + "(," + HOST + ")*/[^?]*|[^/:?%]*)(\\?.*)?");

    private static final Log LOG = LogFactory.getLog(StorageConfig.class);

    @Bean
    DataSource dataSource(final Environment settings, @Value("${gateway.data-dir}") final Path dataDir) {
        final String url = settings.getRequiredProperty(URL);
        final String user = settings.getRequiredProperty(USER);
        final String password = settings.getRequiredProperty(PASSWORD);
        if (!url.isBlank()) {
            requireAddress(url);
            requireConnection(url, user, password);
        }
        return dataSource(url, user, password, dataDir, Path.of("/proc/self/mountinfo"));
    }

    static DataSource dataSource(final String url, final String user, final String password, final Path dataDir,
            final Path mountTable) {
        if (!url.isBlank()) {
            return postgres(url, user, password);
        }
        final Path directory = dataDir.toAbsolutePath();
        requireWritable(directory);
        warnIfNotMounted(directory, mountTable);
        final String file = "jdbc:h2:file:" + directory.resolve("gateway") + H2_OPTIONS;
        requireUnused(file, directory);
        return DataSourceBuilder.create().url(file).build();
    }

    /**
     * PostgreSQL as every part of the Gateway uses it. By default it waits for a lock without end, and its driver for
     * an answer from a server that is gone, so both get a limit. Values in the URL come first.
     */
    public static HikariDataSource postgres(final String url, final String user, final String password) {
        final HikariDataSource database = DataSourceBuilder.create().type(HikariDataSource.class).url(url)
                .username(user).password(password).build();
        // the driver prefers its URL to these
        database.addDataSourceProperty("socketTimeout", "60");
        database.addDataSourceProperty("tcpKeepAlive", "true");
        // not as a property, which options in the URL would replace as a whole
        database.setConnectionInitSql("""
                SELECT set_config('lock_timeout', '5s', FALSE) FROM pg_settings
                WHERE name = 'lock_timeout' AND source = 'default'
                """);
        return database;
    }

    /** A migration may take longer than anything the Gateway does later, so it gets connections without limits. */
    @Bean
    FlywayConfigurationCustomizer unlimitedMigration(final Environment settings) {
        return configuration -> {
            final String url = settings.getRequiredProperty(URL);
            if (!url.isBlank()) {
                configuration.dataSource(url, settings.getRequiredProperty(USER),
                        settings.getRequiredProperty(PASSWORD));
            }
        };
    }

    private static void requireAddress(final String url) {
        if (!url.startsWith("jdbc:postgresql:") || LOGIN.matcher(url).find()) {
            throw new IllegalStateException("GATEWAY_DATABASE_URL must start with jdbc:postgresql: and hold no login. "
                    + "Set GATEWAY_DATABASE_USER and GATEWAY_DATABASE_PASSWORD instead.");
        }
        if (!ADDRESS.matcher(url).matches() || !isReadable(url)) {
            throw new IllegalStateException("GATEWAY_DATABASE_URL is not an address like "
                    + "jdbc:postgresql://host:5432/database. A login belongs in GATEWAY_DATABASE_USER and "
                    + "GATEWAY_DATABASE_PASSWORD.");
        }
    }

    private static boolean isReadable(final String url) {
        try {
            DriverManager.getDriver(url);
            return true;
        } catch (final SQLException e) {
            return false;
        }
    }

    /** What the server answers can name the user, so the message has only the kind of error, and no cause. */
    private static void requireConnection(final String url, final String user, final String password) {
        try {
            DriverManager.getConnection(url, user, password).close();
        } catch (final SQLException e) {
            final String state = String.valueOf(e.getSQLState());
            throw new IllegalStateException(switch (state) {
                case "28P01", "28000" -> "The database refuses the login in GATEWAY_DATABASE_USER and "
                        + "GATEWAY_DATABASE_PASSWORD, or connections from here";
                case "3D000" -> "The database named in GATEWAY_DATABASE_URL does not exist";
                default -> "Cannot connect to the database in GATEWAY_DATABASE_URL: SQL state " + state
                        + (e.getCause() == null ? "" : ", " + e.getCause().getClass().getSimpleName());
            });
        }
    }

    /**
     * Without this, "#{" in a setting would start an expression wherever {@code @Value} is used, and the message that
     * it fails would show the setting.
     */
    @Bean
    static BeanFactoryPostProcessor noExpressions() {
        return beans -> beans.setBeanExpressionResolver(null);
    }

    private static void requireWritable(final Path directory) {
        try {
            Files.delete(Files.createTempFile(directory, "write", ".tmp"));
        } catch (final IOException e) {
            throw new IllegalStateException("Cannot write to the data directory " + directory
                    + ". Mount a volume there that the user of the Gateway, 10001 in the image, can write to, or set "
                    + "GATEWAY_DATABASE_URL.", e);
        }
    }

    /** Only one process can open the built-in database. What the database itself says then is of no help here. */
    private static void requireUnused(final String url, final Path directory) {
        try {
            DriverManager.getConnection(url).close();
        } catch (final SQLException e) {
            throw new IllegalStateException(e.getErrorCode() == ALREADY_OPEN
                    ? "Another Gateway uses the data directory " + directory
                            + ". Stop it first. To run several, set GATEWAY_DATABASE_URL."
                    : "Cannot open the database in " + directory, e);
        }
    }

    /** The mount table exists on Linux only; elsewhere there is nothing to check. */
    private static void warnIfNotMounted(final Path directory, final Path mountTable) {
        if (!Files.exists(mountTable)) {
            return;
        }
        try {
            final Path real = directory.toRealPath();
            // the fifth field of a line is the mount point; "/" is the container's own file system
            final boolean mounted = Files.readAllLines(mountTable).stream()
                    .map(line -> Path.of(line.split(" ")[4]))
                    .anyMatch(point -> point.getNameCount() > 0 && real.startsWith(point));
            if (!mounted) {
                LOG.warn("The data directory " + directory + " is not a mounted volume: history is lost with the "
                        + "container. Mount a volume there, or set GATEWAY_DATABASE_URL.");
            }
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
