package com.labs64.netlicensing.gateway.check;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import org.slf4j.LoggerFactory;

import com.labs64.netlicensing.gateway.config.SourceRegistry;
import com.labs64.netlicensing.gateway.config.SourceRuntime;
import com.labs64.netlicensing.gateway.engine.Event;
import com.labs64.netlicensing.gateway.engine.EventFailedException;
import com.labs64.netlicensing.gateway.engine.MappingEngine;
import com.labs64.netlicensing.gateway.licensing.Account;
import com.labs64.netlicensing.gateway.mapping.Mapping;
import com.labs64.netlicensing.gateway.mapping.MappingException;
import com.labs64.netlicensing.gateway.mapping.MappingLoader;
import com.labs64.netlicensing.gateway.web.EventParser;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;

/** {@code check <mapping> <sample>}: shows what a mapping would do, without a server, keys or NetLicensing. */
public final class CheckCommand {

    private static final String USAGE =
            "Usage: check <mapping.yaml> <sample> [--products id=template,...] [--existing number,...]";

    private CheckCommand() {
    }

    public static int run(final String[] args, final PrintStream out) {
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
        try {
            final Mapping mapping = new MappingLoader()
                    .load(Files.readString(Path.of(args[1])), Path.of(args[1]).getFileName().toString());
            final SourceRuntime source = new SourceRuntime(mapping, "unused", new Account("unused", "unused"),
                    "PRODUCT", products == null ? anyProduct() : SourceRegistry.parseProducts(mapping.source(), products),
                    Set.of(), false);
            quiet();
            final MappingEngine engine = new MappingEngine();
            final RecordingLicensing licensing = new RecordingLicensing(out, existing);
            for (final Event event : new EventParser().parse(source, Files.readAllBytes(Path.of(args[2])))) {
                out.println("event " + event.id() + " " + event.type() + (event.skip() ? " (skipped)" : ""));
                if (!event.skip()) {
                    engine.process(source, event, licensing);
                }
            }
            return 0;
        } catch (final IOException e) {
            out.println("Cannot read " + e.getMessage());
        } catch (final MappingException | IllegalArgumentException | EventFailedException e) {
            out.println("Failed: " + e.getMessage());
        }
        return 1;
    }

    /** The command prints its own lines; the engine's log would repeat them. */
    private static void quiet() {
        ((Logger) LoggerFactory.getLogger(MappingEngine.class)).setLevel(Level.WARN);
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
