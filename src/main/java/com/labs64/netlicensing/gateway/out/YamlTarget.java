package com.labs64.netlicensing.gateway.out;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.labs64.netlicensing.gateway.ledger.Change;
import com.labs64.netlicensing.gateway.mapping.ExpressionException;
import com.labs64.netlicensing.gateway.support.StandardWebhooks;

import tools.jackson.databind.json.JsonMapper;

/** A target described by a file. Gets each message as JSON in a request of its own. */
public class YamlTarget implements ChangeTarget {

    static final String ID_HEADER = "webhook-id";
    static final String TIMESTAMP_HEADER = "webhook-timestamp";
    static final String SIGNATURE_HEADER = "webhook-signature";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final TargetFile file;
    private final URI url;
    private final String secret;
    private final Clock clock;
    private final Duration timeout;
    // the older version, as some servers cannot cope with the offer of a newer one that comes with plain http
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER).build();

    /** @param timeout for the whole exchange, until the last byte of the answer */
    public YamlTarget(final TargetFile file, final URI url, final String secret, final Clock clock,
            final Duration timeout) {
        this.file = file;
        this.url = url;
        this.secret = secret;
        this.clock = clock;
        this.timeout = timeout;
    }

    @Override
    public String name() {
        return file.name();
    }

    @Override
    public boolean wants(final Change change) {
        return file.wants(change);
    }

    @Override
    public void deliver(final Change change) throws DeliveryException {
        final int status = send(request(change.id(), body(change)));
        if (status < 200 || status > 299) {
            throw new DeliveryException("HTTP " + status);
        }
    }

    private byte[] body(final Change change) throws DeliveryException {
        try {
            // a condition that fails counts as wanted, and is the reason why the message cannot be sent
            file.wants(change);
            return render(file, change);
        } catch (final ExpressionException e) {
            throw new DeliveryException(e.location());
        }
    }

    /**
     * The message for a change that is wanted, exactly as it is sent.
     *
     * @throws ExpressionException if a value is missing or does not fit into JSON
     */
    public static byte[] render(final TargetFile file, final Change change) {
        return JSON.writeValueAsBytes(file.message(change));
    }

    private HttpRequest request(final String id, final byte[] body) {
        final HttpRequest.Builder request = HttpRequest.newBuilder(url).header("Content-Type", "application/json")
                .header(ID_HEADER, id).POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (file.authHeader() != null) {
            return request.header(file.authHeader(), secret).build();
        }
        final long timestamp = clock.instant().getEpochSecond();
        return request.header(TIMESTAMP_HEADER, Long.toString(timestamp))
                .header(SIGNATURE_HEADER, StandardWebhooks.sign(secret, id, timestamp, body)).build();
    }

    /** @return the status of the answer, whose body is thrown away as it comes in */
    private int send(final HttpRequest request) throws DeliveryException {
        final CompletableFuture<HttpResponse<Void>> answer = client.sendAsync(request,
                HttpResponse.BodyHandlers.discarding());
        try {
            return answer.get(timeout.toMillis(), TimeUnit.MILLISECONDS).statusCode();
        } catch (final TimeoutException e) {
            throw new DeliveryException("Timeout");
        } catch (final ExecutionException e) {
            // its message may hold the address
            throw new DeliveryException("connection failed");
        } catch (final InterruptedException e) {
            // not passed on: the built-in database closes its file if an interrupted thread uses it
            throw new DeliveryException("connection failed");
        } finally {
            // closes the connection if the answer is not complete
            answer.cancel(true);
        }
    }
}
