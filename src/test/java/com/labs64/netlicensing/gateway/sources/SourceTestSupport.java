package com.labs64.netlicensing.gateway.sources;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.labs64.netlicensing.gateway.config.SourceRuntime;
import com.labs64.netlicensing.gateway.engine.Event;
import com.labs64.netlicensing.gateway.engine.MappingEngine;
import com.labs64.netlicensing.gateway.licensing.Account;
import com.labs64.netlicensing.gateway.licensing.InMemoryLicensing;
import com.labs64.netlicensing.gateway.mapping.MappingLoader;
import com.labs64.netlicensing.gateway.web.EventParser;

/** Runs a shipped mapping file against sample payloads. */
final class SourceTestSupport {

    final InMemoryLicensing nlic = new InMemoryLicensing();
    final SourceRuntime source;
    private final EventParser parser = new EventParser();
    private final MappingEngine engine = new MappingEngine();

    SourceTestSupport(final String name, final Map<String, String> products) {
        source = new SourceRuntime(
                new MappingLoader().load(read("src/main/resources/sources/" + name + ".yaml"), name + ".yaml"),
                "secret", new Account("u", "k"), "P1", products, Set.of("free"), false);
    }

    static String read(final String path) {
        try {
            return Files.readString(Path.of(path));
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    List<Event> parse(final String body) {
        return parser.parse(source, body.getBytes(StandardCharsets.UTF_8));
    }

    void send(final String body) {
        parse(body).stream().filter(event -> !event.skip()).forEach(event -> engine.process(source, event, nlic));
    }
}
