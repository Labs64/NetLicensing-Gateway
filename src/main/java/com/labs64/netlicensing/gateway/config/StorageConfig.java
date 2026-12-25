package com.labs64.netlicensing.gateway.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

import javax.sql.DataSource;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.flyway.autoconfigure.FlywayConfigurationCustomizer;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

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

    private static final Log LOG = LogFactory.getLog(StorageConfig.class);

    @Bean
    DataSource dataSource(@Value("${gateway.database.url}") final String url,
            @Value("${gateway.database.user}") final String user,
            @Value("${gateway.database.password}") final String password,
            @Value("${gateway.data-dir}") final Path dataDir) {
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
        return DataSourceBuilder.create().url("jdbc:h2:file:" + directory.resolve("gateway") + H2_OPTIONS).build();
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
    FlywayConfigurationCustomizer unlimitedMigration(@Value("${gateway.database.url}") final String url,
            @Value("${gateway.database.user}") final String user,
            @Value("${gateway.database.password}") final String password) {
        return configuration -> {
            if (!url.isBlank()) {
                configuration.dataSource(url, user, password);
            }
        };
    }

    private static void requireWritable(final Path directory) {
        try {
            Files.delete(Files.createTempFile(directory, "write", ".tmp"));
        } catch (final IOException e) {
            throw new IllegalStateException("Cannot write to the data directory " + directory
                    + ". Mount a writable volume there, or set GATEWAY_DATABASE_URL.", e);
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
