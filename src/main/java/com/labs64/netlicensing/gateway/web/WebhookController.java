package com.labs64.netlicensing.gateway.web;

import static com.labs64.netlicensing.gateway.support.SafeLog.mask;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import com.labs64.netlicensing.gateway.config.SourceRegistry;
import com.labs64.netlicensing.gateway.config.SourceRuntime;
import com.labs64.netlicensing.gateway.engine.Event;
import com.labs64.netlicensing.gateway.engine.EventFailedException;
import com.labs64.netlicensing.gateway.engine.MappingEngine;
import com.labs64.netlicensing.gateway.licensing.Licensing;
import com.labs64.netlicensing.gateway.mapping.AckMode;
import com.labs64.netlicensing.gateway.mapping.Verify;

import jakarta.servlet.http.HttpServletRequest;

/** The only business endpoint: verify, parse, apply, acknowledge. */
@RestController
public class WebhookController {

    static final int MAX_BODY_BYTES = 1_048_576;

    private static final Logger LOG = LoggerFactory.getLogger(WebhookController.class);

    private final SourceRegistry sources;
    private final RequestVerifier verifier;
    private final EventParser parser;
    private final MappingEngine engine;
    private final Licensing licensing;

    public WebhookController(final SourceRegistry sources, final RequestVerifier verifier, final EventParser parser,
            final MappingEngine engine, final Licensing licensing) {
        this.sources = sources;
        this.verifier = verifier;
        this.parser = parser;
        this.engine = engine;
        this.licensing = licensing;
    }

    @PostMapping("/webhooks/{source}")
    public ResponseEntity<String> receive(@PathVariable("source") final String name, final HttpServletRequest request)
            throws IOException {
        final SourceRuntime source = sources.find(name).orElse(null);
        if (source == null) {
            return status(HttpStatus.NOT_FOUND);
        }
        final byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) {
            return status(HttpStatus.CONTENT_TOO_LARGE);
        }
        final Verify rule = source.mapping().verify();
        if (!verifier.verify(rule, source.secret(), body, request.getHeader(rule.header()))) {
            LOG.warn("source={} rejected: verification failed", source.mapping().source());
            return status(HttpStatus.UNAUTHORIZED);
        }
        final List<Event> events;
        try {
            events = parser.parse(source, body);
        } catch (final IllegalArgumentException e) {
            LOG.warn("source={} rejected: unreadable body", source.mapping().source());
            return status(HttpStatus.BAD_REQUEST);
        }
        return acknowledge(source, events, apply(source, events));
    }

    private List<String> apply(final SourceRuntime source, final List<Event> events) {
        final List<String> processed = new ArrayList<>();
        for (final Event event : events) {
            try {
                if (!event.skip()) {
                    engine.process(source, event, licensing);
                }
                processed.add(event.id());
            } catch (final EventFailedException e) {
                LOG.error("source={} event={} type={} failed: {}", source.mapping().source(), mask(event.id()),
                        mask(event.type()), e.getMessage());
            }
        }
        return processed;
    }

    private static ResponseEntity<String> acknowledge(final SourceRuntime source, final List<Event> events,
            final List<String> processed) {
        if (processed.size() == events.size()) {
            return status(HttpStatus.OK);
        }
        if (source.mapping().ack() == AckMode.PROCESSED_IDS && !processed.isEmpty()) {
            return ResponseEntity.status(HttpStatus.ACCEPTED).contentType(MediaType.TEXT_PLAIN)
                    .body(String.join("\n", processed));
        }
        return status(HttpStatus.INTERNAL_SERVER_ERROR);
    }

    private static ResponseEntity<String> status(final HttpStatus status) {
        return ResponseEntity.status(status).build();
    }
}
