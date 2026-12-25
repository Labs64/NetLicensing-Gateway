package com.labs64.netlicensing.gateway.web;

import java.io.IOException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import com.labs64.netlicensing.gateway.inbox.EventSource;
import com.labs64.netlicensing.gateway.inbox.EventSources;
import com.labs64.netlicensing.gateway.inbox.Inbox;

import jakarta.servlet.http.HttpServletRequest;

/** The only business endpoint: verify, parse, save, acknowledge. What the events mean is worked out afterwards. */
@RestController
public class WebhookController {

    static final int MAX_BODY_BYTES = 1_048_576;

    private static final Logger LOG = LoggerFactory.getLogger(WebhookController.class);

    private final EventSources sources;
    private final Inbox inbox;

    public WebhookController(final EventSources sources, final Inbox inbox) {
        this.sources = sources;
        this.inbox = inbox;
    }

    @PostMapping("/webhooks/{source}")
    public ResponseEntity<Void> receive(@PathVariable("source") final String name, final HttpServletRequest request)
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
        try {
            inbox.save(source, source.parse(body));
        } catch (final IllegalArgumentException e) {
            LOG.warn("source={} rejected: unreadable body", source.name());
            return status(HttpStatus.BAD_REQUEST);
        } catch (final RuntimeException e) {
            // not confirmed, so the source sends it again; the message may hold values of the events
            LOG.error("source={} not saved: {}", source.name(), e.getClass().getSimpleName());
            return status(HttpStatus.INTERNAL_SERVER_ERROR);
        }
        return status(HttpStatus.OK);
    }

    private static ResponseEntity<Void> status(final HttpStatus status) {
        return ResponseEntity.status(status).build();
    }
}
