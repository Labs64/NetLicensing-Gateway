package com.labs64.netlicensing.gateway.inbox;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.labs64.netlicensing.gateway.config.SourceRegistry;
import com.labs64.netlicensing.gateway.mapping.MappingException;

/** All sources of this deployment: the enabled mapping files and those written in Java. */
@Component
public class EventSources {

    private static final Logger LOG = LoggerFactory.getLogger(EventSources.class);

    private final Map<String, EventSource> sources = new LinkedHashMap<>();

    @Autowired
    public EventSources(final SourceRegistry registry, final ObjectProvider<EventSource> beans,
            final RequestVerifier verifier, final EventParser parser, final MappingRunner runner) {
        this(registry, beans.orderedStream().toList(), verifier, parser, runner);
    }

    EventSources(final SourceRegistry registry, final List<EventSource> beans, final RequestVerifier verifier,
            final EventParser parser, final MappingRunner runner) {
        registry.enabled().forEach(source -> add(new YamlEventSource(source, verifier, parser, runner)));
        beans.forEach(this::add);
        for (final String name : registry.withoutMapping()) {
            if (!sources.containsKey(name)) {
                throw new MappingException("source '" + name + "' has a secret but no mapping file");
            }
        }
        if (sources.isEmpty()) {
            LOG.warn("No source is enabled: set a verification secret to enable one.");
        } else {
            LOG.info("Enabled sources: {}", sources.keySet());
        }
    }

    public Optional<EventSource> find(final String name) {
        return Optional.ofNullable(sources.get(name));
    }

    private void add(final EventSource source) {
        if (sources.put(source.name(), source) != null) {
            throw new MappingException("source '" + source.name() + "' is defined twice");
        }
    }
}
