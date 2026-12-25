package com.labs64.netlicensing.gateway.inbox;

import java.util.List;
import java.util.function.UnaryOperator;

import com.labs64.netlicensing.gateway.config.SourceRuntime;
import com.labs64.netlicensing.gateway.ledger.LedgerWriter;
import com.labs64.netlicensing.gateway.mapping.Verify;

/** A source described by a mapping file. */
public class YamlEventSource implements EventSource {

    private final SourceRuntime source;
    private final RequestVerifier verifier;
    private final EventParser parser;
    private final MappingRunner runner;

    public YamlEventSource(final SourceRuntime source, final RequestVerifier verifier, final EventParser parser,
            final MappingRunner runner) {
        this.source = source;
        this.verifier = verifier;
        this.parser = parser;
        this.runner = runner;
    }

    @Override
    public String name() {
        return source.mapping().source();
    }

    @Override
    public boolean verify(final byte[] body, final UnaryOperator<String> header) {
        final Verify rule = source.mapping().verify();
        return verifier.verify(rule, source.secret(), body, header.apply(rule.header()));
    }

    @Override
    public List<Event> parse(final byte[] body) {
        return parser.parse(source, body);
    }

    @Override
    public boolean handles(final String type) {
        return source.mapping().on().containsKey(type);
    }

    @Override
    public void apply(final Event event, final LedgerWriter ledger) {
        runner.run(source, event, ledger);
    }
}
