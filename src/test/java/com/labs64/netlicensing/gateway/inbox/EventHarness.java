package com.labs64.netlicensing.gateway.inbox;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.sql.DataSource;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.labs64.netlicensing.gateway.Databases;
import com.labs64.netlicensing.gateway.config.Accounts;
import com.labs64.netlicensing.gateway.config.GatewayProperties;
import com.labs64.netlicensing.gateway.config.SourceRegistry;
import com.labs64.netlicensing.gateway.config.SourceRuntime;
import com.labs64.netlicensing.gateway.ledger.Ledger;
import com.labs64.netlicensing.gateway.licensing.Account;
import com.labs64.netlicensing.gateway.licensing.InMemoryLicensing;
import com.labs64.netlicensing.gateway.mapping.MappingLoader;
import com.labs64.netlicensing.gateway.sync.GrantSync;

/** Applies events of one mapping to a ledger of its own and brings a NetLicensing in memory in line with it. */
public final class EventHarness {

    private static final Instant NOW = Instant.parse("2026-12-25T10:00:00Z");

    public final InMemoryLicensing nlic = new InMemoryLicensing();
    public final EventSource source;
    public final Ledger ledger;
    public final JdbcClient jdbc;
    private final TransactionTemplate transaction;
    private final GrantSync sync;
    private final Inbox inbox;

    public EventHarness(final String yaml, final String fileName, final Map<String, String> products) {
        final SourceRuntime runtime = new SourceRuntime(new MappingLoader().load(yaml, fileName), "secret",
                new Account("u", "k"), "P1", products, Set.of("free"), false);
        source = new YamlEventSource(runtime, new RequestVerifier(), new EventParser(), new MappingRunner());
        final DataSource database = Databases.h2();
        jdbc = JdbcClient.create(database);
        ledger = new Ledger(database);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(database));
        inbox = new Inbox(database, new EventSources(
                new SourceRegistry(new GatewayProperties(null, null, Map.of(), null)), List.of(source),
                new RequestVerifier(), new EventParser(), new MappingRunner()), ledger);
        sync = new GrantSync(ledger, nlic, new Accounts(new GatewayProperties(
                new GatewayProperties.Netlicensing("u", "k"), null, Map.of(source.name(),
                        new GatewayProperties.Source("secret", "P1", "", List.of(), false, null, null)), null)));
    }

    /** One event as the Gateway applies it: all of it or nothing, then the sync until nothing is due. */
    public void apply(final Event event) {
        transaction.executeWithoutResult(status -> source.apply(event, ledger));
        sync();
    }

    /** A request as the Gateway handles it, through the inbox: an event that fails is kept as failed. */
    public void receive(final byte[] body) {
        inbox.save(source, source.parse(body));
        while (inbox.applyNext()) {
            // goes on with the next one
        }
        sync();
    }

    public String state(final String eventId) {
        return jdbc.sql("SELECT state FROM event WHERE event_id = ?").param(eventId).query(String.class).single();
    }

    private void sync() {
        while (sync.syncNext(NOW) || sync.adoptNext(NOW)) {
            // goes on with the next one
        }
        ledger.reportWaiting();
    }

    /** What is reported, as {@code reference: reason}. */
    public List<String> problems() {
        return ledger.problems().stream().map(problem -> problem.reference() + ": " + problem.reason()).toList();
    }

    public int count(final String table) {
        return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Integer.class).single();
    }
}
