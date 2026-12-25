package com.labs64.netlicensing.gateway.web;

import static com.labs64.netlicensing.gateway.support.SafeLog.mask;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import com.labs64.netlicensing.gateway.config.SourceRegistry;
import com.labs64.netlicensing.gateway.inbox.Event;
import com.labs64.netlicensing.gateway.inbox.EventFailedException;
import com.labs64.netlicensing.gateway.inbox.EventSource;
import com.labs64.netlicensing.gateway.inbox.EventSources;
import com.labs64.netlicensing.gateway.ledger.Ledger;
import com.labs64.netlicensing.gateway.mapping.AckMode;
import com.labs64.netlicensing.gateway.sync.GrantSync;

import jakarta.servlet.http.HttpServletRequest;

/** The only business endpoint: verify, parse, apply, sync, acknowledge. */
@RestController
public class WebhookController {

    static final int MAX_BODY_BYTES = 1_048_576;

    private static final Logger LOG = LoggerFactory.getLogger(WebhookController.class);

    private final EventSources sources;
    private final SourceRegistry mappings;
    private final Ledger ledger;
    private final GrantSync sync;
    private final TransactionTemplate transaction;

    public WebhookController(final EventSources sources, final SourceRegistry mappings, final Ledger ledger,
            final GrantSync sync, final TransactionTemplate transaction) {
        this.sources = sources;
        this.mappings = mappings;
        this.ledger = ledger;
        this.sync = sync;
        this.transaction = transaction;
    }

    @PostMapping("/webhooks/{source}")
    public ResponseEntity<String> receive(@PathVariable("source") final String name, final HttpServletRequest request)
            throws IOException {
        final EventSource source = sources.find(name).orElse(null);
        if (source == null) {
            return status(HttpStatus.NOT_FOUND);
        }
        final byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) {
            return status(HttpStatus.CONTENT_TOO_LARGE);
        }
        if (!source.verify(body, request::getHeader)) {
            LOG.warn("source={} rejected: verification failed", source.name());
            return status(HttpStatus.UNAUTHORIZED);
        }
        final List<Event> events;
        try {
            events = source.parse(body);
        } catch (final IllegalArgumentException e) {
            LOG.warn("source={} rejected: unreadable body", source.name());
            return status(HttpStatus.BAD_REQUEST);
        }
        final List<String> processed = apply(source, events);
        sync();
        return acknowledge(source, events, processed);
    }

    private List<String> apply(final EventSource source, final List<Event> events) {
        final List<String> processed = new ArrayList<>();
        for (final Event event : events) {
            try {
                if (!event.skip() && source.handles(event.type())) {
                    transaction.executeWithoutResult(status -> source.apply(event, ledger));
                } else {
                    LOG.info("source={} event={} type={} ignored: {}", source.name(), mask(event.id()),
                            mask(event.type()), event.skip() ? "skipped" : "no rule");
                }
                processed.add(event.id());
            } catch (final EventFailedException e) {
                failed(source, event, e.getMessage());
            } catch (final DataAccessException | TransactionException e) {
                // the message may hold values of the event
                failed(source, event, e.getClass().getSimpleName());
            }
        }
        return processed;
    }

    private static void failed(final EventSource source, final Event event, final String reason) {
        LOG.error("source={} event={} type={} failed: {}", source.name(), mask(event.id()), mask(event.type()),
                reason);
    }

    /** What fails here stays in the ledger and is due again with a later request. */
    private void sync() {
        try {
            final Instant now = Instant.now();
            while (sync.syncNext(now)) {
                // goes on with the next one
            }
            ledger.reportWaiting();
        } catch (final DataAccessException | TransactionException e) {
            LOG.error("sync stopped: {}", e.getClass().getSimpleName());
        }
    }

    private ResponseEntity<String> acknowledge(final EventSource source, final List<Event> events,
            final List<String> processed) {
        if (processed.size() == events.size()) {
            return status(HttpStatus.OK);
        }
        final boolean byId = mappings.find(source.name())
                .filter(mapping -> mapping.mapping().ack() == AckMode.PROCESSED_IDS).isPresent();
        if (byId && !processed.isEmpty()) {
            return ResponseEntity.status(HttpStatus.ACCEPTED).contentType(MediaType.TEXT_PLAIN)
                    .body(String.join("\n", processed));
        }
        return status(HttpStatus.INTERNAL_SERVER_ERROR);
    }

    private static ResponseEntity<String> status(final HttpStatus status) {
        return ResponseEntity.status(status).build();
    }
}
