package com.labs64.netlicensing.gateway.sources;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import com.labs64.netlicensing.gateway.inbox.EventHarness;
import com.labs64.netlicensing.gateway.licensing.InMemoryLicensing;

/** Runs a shipped mapping file against sample payloads. */
final class SourceTestSupport {

    final InMemoryLicensing nlic;
    private final EventHarness gateway;

    SourceTestSupport(final String name, final Map<String, String> products) {
        gateway = new EventHarness(read("src/main/resources/sources/" + name + ".yaml"), name + ".yaml", products);
        nlic = gateway.nlic;
    }

    static String read(final String path) {
        try {
            return Files.readString(Path.of(path));
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    void send(final String body) {
        gateway.source.parse(body.getBytes(StandardCharsets.UTF_8)).stream().filter(event -> !event.skip())
                .forEach(gateway::apply);
    }

    /** Through the inbox, which keeps the state of each event. */
    void receive(final String body) {
        gateway.receive(body.getBytes(StandardCharsets.UTF_8));
    }

    String state(final String eventId) {
        return gateway.state(eventId);
    }

    int count(final String table) {
        return gateway.count(table);
    }

    List<String> revokedProducts() {
        return gateway.jdbc.sql("SELECT product FROM revocation").query(String.class).list();
    }

    /** As {@code customer system id}. */
    List<String> links() {
        return gateway.jdbc.sql("""
                SELECT customer_number || ' ' || system || ' ' || external_id FROM customer_link
                """).query(String.class).list();
    }

    List<String> problems() {
        return gateway.problems();
    }
}
