package com.labs64.netlicensing.gateway.check;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.AbstractMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import com.labs64.netlicensing.gateway.config.Accounts;
import com.labs64.netlicensing.gateway.config.GatewayProperties;
import com.labs64.netlicensing.gateway.config.SourceRegistry;
import com.labs64.netlicensing.gateway.config.SourceRuntime;
import com.labs64.netlicensing.gateway.config.StorageConfig;
import com.labs64.netlicensing.gateway.inbox.Event;
import com.labs64.netlicensing.gateway.inbox.EventFailedException;
import com.labs64.netlicensing.gateway.inbox.EventParser;
import com.labs64.netlicensing.gateway.inbox.EventSource;
import com.labs64.netlicensing.gateway.inbox.MappingRunner;
import com.labs64.netlicensing.gateway.inbox.RequestVerifier;
import com.labs64.netlicensing.gateway.inbox.YamlEventSource;
import com.labs64.netlicensing.gateway.ledger.Grant;
import com.labs64.netlicensing.gateway.ledger.Ledger;
import com.labs64.netlicensing.gateway.licensing.Account;
import com.labs64.netlicensing.gateway.mapping.Mapping;
import com.labs64.netlicensing.gateway.mapping.MappingException;
import com.labs64.netlicensing.gateway.mapping.MappingLoader;
import com.labs64.netlicensing.gateway.sync.GrantSync;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;

/** {@code check <mapping> <sample>}: shows what a mapping would do, without a server, keys or NetLicensing. */
public final class CheckCommand {

    private static final String USAGE =
            "Usage: check <mapping.yaml> <sample> [--products id=template,...] [--existing number,...]";

    private CheckCommand() {
    }

    public static int run(final String[] args, final PrintStream out) {
        return run(args, out, Instant.now());
    }

    static int run(final String[] args, final PrintStream out, final Instant now) {
        if (args.length < 3 || args.length % 2 == 0) {
            out.println(USAGE);
            return 1;
        }
        String products = null;
        Set<String> existing = Set.of();
        for (int i = 3; i < args.length; i += 2) {
            switch (args[i]) {
                case "--products" -> products = args[i + 1];
                case "--existing" -> existing = Set.of(args[i + 1].split(","));
                default -> {
                    out.println("Unknown option " + args[i] + ". " + USAGE);
                    return 1;
                }
            }
        }
        // the command prints its own lines
        final Logger log = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        final Level level = log.getLevel();
        log.setLevel(Level.OFF);
        try {
            return run(Path.of(args[1]), Path.of(args[2]), products, existing, out, now);
        } catch (final IOException e) {
            out.println("Cannot read " + e.getMessage());
        } catch (final MappingException | IllegalArgumentException | EventFailedException e) {
            out.println("Failed: " + e.getMessage());
        } finally {
            log.setLevel(level);
        }
        return 1;
    }

    private static int run(final Path file, final Path sample, final String products, final Set<String> existing,
            final PrintStream out, final Instant now) throws IOException {
        final Mapping mapping = new MappingLoader().load(Files.readString(file), file.getFileName().toString());
        final EventSource source = new YamlEventSource(new SourceRuntime(mapping, "unused",
                new Account("unused", "unused"), "PRODUCT",
                products == null ? anyProduct() : SourceRegistry.parseProducts(mapping.source(), products), Set.of(),
                false), new RequestVerifier(), new EventParser(), new MappingRunner());
        final DataSource database = database();
        final Ledger ledger = new Ledger(database);
        final TransactionTemplate transaction =
                new TransactionTemplate(new DataSourceTransactionManager(database));
        final RecordingLicensing licensing = new RecordingLicensing(out, existing);
        final GrantSync sync = new GrantSync(ledger, licensing, accounts(source.name()));
        for (final Event event : source.parse(Files.readAllBytes(sample))) {
            out.println("event " + event.id() + " " + event.type() + (event.skip() ? " (skipped)" : ""));
            if (!event.skip()) {
                transaction.executeWithoutResult(status -> source.apply(event, ledger));
                sync(ledger, sync, licensing, now);
            }
        }
        ledger.reportWaiting();
        ledger.problems().forEach(problem -> out.println(
                ("waiting".equals(problem.kind()) ? "waiting " : "problem ") + problem.reference() + ": "
                        + problem.reason()));
        final List<String> failures = failures(database);
        failures.forEach(failure -> out.println("Failed: " + failure));
        return failures.isEmpty() ? 0 : 1;
    }

    private static void sync(final Ledger ledger, final GrantSync sync, final RecordingLicensing licensing,
            final Instant now) {
        for (final Grant grant : ledger.dueGrants(now, Integer.MAX_VALUE)) {
            for (int unit = 1; unit <= grant.bought(); unit++) {
                licensing.owned(grant.license(unit), grant.customer());
            }
        }
        while (sync.syncNext(now) || sync.adoptNext(now)) {
            // goes on with the next one
        }
    }

    /** What the sync would try again later. */
    static List<String> failures(final DataSource database) {
        return JdbcClient.create(database).sql("""
                SELECT number, COALESCE(last_error, 'not finished') FROM license_grant
                WHERE dirty OR last_error IS NOT NULL
                UNION ALL SELECT number, last_error FROM customer WHERE last_error IS NOT NULL
                """).query((row, index) -> row.getString(1) + ": " + row.getString(2)).list();
    }

    /** Empty, and gone with the process. */
    private static DataSource database() {
        final DataSource database = new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + StorageConfig.H2_OPTIONS + ";DB_CLOSE_DELAY=-1");
        Flyway.configure().dataSource(database).load().migrate();
        return database;
    }

    private static Accounts accounts(final String source) {
        return new Accounts(new GatewayProperties(new GatewayProperties.Netlicensing("unused", "unused"), null,
                Map.of(source, new GatewayProperties.Source("unused", null, null, null, null, null, null)), null));
    }

    /** Without a product map, every product counts as mapped. */
    private static Map<String, String> anyProduct() {
        return new AbstractMap<>() {
            @Override
            public String get(final Object key) {
                return "?";
            }

            @Override
            public Set<Entry<String, String>> entrySet() {
                return new LinkedHashMap<String, String>().entrySet();
            }
        };
    }
}
