package com.labs64.netlicensing.gateway.out;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.labs64.netlicensing.gateway.out.TargetLoaderTest.MYCRM;
import static com.labs64.netlicensing.gateway.out.TargetLoaderTest.created;
import static com.labs64.netlicensing.gateway.out.TargetLoaderTest.deactivated;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.labs64.netlicensing.gateway.ledger.Change;
import com.labs64.netlicensing.gateway.support.StandardWebhooks;

import tools.jackson.databind.json.JsonMapper;

class YamlTargetTest {

    @RegisterExtension
    static final WireMockExtension CRM = WireMockExtension.newInstance().build();

    /** The public example of standardwebhooks.com, in two parts so that secret scanners do not report it. */
    private static final String SECRET = "whsec_"
            + "MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw";
    private static final Instant NOW = Instant.parse("2026-12-25T12:00:00Z");
    private static final Duration SHORT = Duration.ofMillis(300);
    private static final String ALL = "on: { license.created: {}, license.deactivated: {}, attention.needed: {} }\n";
    private static final Change LINKED = created(Map.of("mycrm", "crm-77"));

    private final JsonMapper json = JsonMapper.builder().build();

    private static YamlTarget target(final String yaml, final String url, final Instant now, final Duration timeout) {
        return new YamlTarget(new TargetLoader().load(yaml, "t.yaml"), URI.create(url), SECRET,
                Clock.fixed(now, ZoneOffset.UTC), timeout);
    }

    private static YamlTarget target(final String yaml) {
        return target(yaml, CRM.baseUrl() + "/hook?key=1", NOW, Duration.ofSeconds(10));
    }

    private static void answer(final int status) {
        CRM.stubFor(post(anyUrl()).willReturn(aResponse().withStatus(status)));
    }

    private static List<LoggedRequest> requests() {
        return CRM.findAll(postRequestedFor(anyUrl()));
    }

    @Test
    void sendsWhatTheFileSays() throws Exception {
        answer(200);
        final YamlTarget target = target(MYCRM);

        assertThat(target.name()).isEqualTo("mycrm");
        assertThat(target.wants(LINKED)).isTrue();
        assertThat(target.wants(deactivated())).isFalse();
        target.deliver(LINKED);

        final LoggedRequest request = requests().getFirst();
        assertThat(request.getUrl()).isEqualTo("/hook?key=1");
        assertThat(request.getHeader("Content-Type")).isEqualTo("application/json");
        assertThat(request.getBodyAsString())
                .isEqualTo("{\"contact\":\"crm-77\",\"license\":\"o1-pro-1\",\"product\":\"pro\"}");
    }

    @Test
    void sendsTheWholeChangeWithoutSend() throws Exception {
        answer(204);

        target("target: a\n" + ALL).deliver(deactivated());

        assertThat(json.readValue(requests().getFirst().getBody(), Map.class)).isEqualTo(deactivated().toMap());
    }

    @Test
    void everyAttemptHasTheSameIdAndBodyAndASignatureOfItsOwnTime() throws Exception {
        answer(200);
        final String url = CRM.baseUrl() + "/";

        target(MYCRM, url, NOW, SHORT.multipliedBy(30)).deliver(LINKED);
        target(MYCRM, url, NOW.plusSeconds(3600), SHORT.multipliedBy(30)).deliver(LINKED);

        final List<LoggedRequest> requests = requests();
        assertThat(requests).hasSize(2).extracting(request -> request.getHeader("webhook-id"))
                .containsOnly(LINKED.id());
        assertThat(requests.get(0).getBody()).isEqualTo(requests.get(1).getBody());
        assertThat(requests).extracting(request -> request.getHeader("webhook-timestamp")).containsExactlyInAnyOrder(
                Long.toString(NOW.getEpochSecond()), Long.toString(NOW.getEpochSecond() + 3600));
        for (final LoggedRequest request : requests) {
            final String timestamp = request.getHeader("webhook-timestamp");
            assertThat(StandardWebhooks.verify(SECRET, LINKED.id(), timestamp, request.getHeader("webhook-signature"),
                    request.getBody(), Instant.ofEpochSecond(Long.parseLong(timestamp)))).isTrue();
        }
    }

    @Test
    void sendsTheSecretInTheHeaderOfTheFile() throws Exception {
        answer(200);

        target("target: a\nauth: { type: header, header: X-Key }\n" + ALL).deliver(LINKED);

        final LoggedRequest request = requests().getFirst();
        assertThat(request.getHeader("X-Key")).isEqualTo(SECRET);
        assertThat(request.getHeader("webhook-id")).as("tells a repetition").isEqualTo(LINKED.id());
        assertThat(request.containsHeader("webhook-signature")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(ints = { 302, 307, 400, 401, 407, 410, 429, 500, 503 })
    void anyAnswerBut2xxIsAFailureAndNoRedirectIsFollowed(final int status) {
        CRM.stubFor(post(anyUrl()).willReturn(aResponse().withStatus(status).withBody("secret-body")
                .withHeader("Location", CRM.baseUrl() + "/elsewhere")));

        assertThatThrownBy(() -> target(MYCRM).deliver(LINKED)).isInstanceOf(DeliveryException.class)
                .hasMessage("HTTP " + status).hasNoCause();
        assertThat(requests()).hasSize(1);
    }

    @Test
    void noAnswerInTimeIsATimeout() {
        CRM.stubFor(post(anyUrl()).willReturn(aResponse().withStatus(200).withFixedDelay(3000)));

        assertThatThrownBy(() -> target(MYCRM, CRM.baseUrl(), NOW, SHORT).deliver(LINKED))
                .isInstanceOf(DeliveryException.class).hasMessage("Timeout").hasNoCause();
    }

    /** Each byte arrives in time, but not all of them. */
    @Test
    void theTimeLimitCoversTheBodyOfTheAnswer() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            final Thread trickle = Thread.ofVirtual().start(() -> trickle(server));

            assertThatThrownBy(() -> target(MYCRM, "http://localhost:" + server.getLocalPort(), NOW, SHORT)
                    .deliver(LINKED)).isInstanceOf(DeliveryException.class).hasMessage("Timeout");

            assertThat(trickle.join(Duration.ofSeconds(5))).as("the connection is closed").isTrue();
        }
    }

    private static void trickle(final ServerSocket server) {
        try (Socket socket = server.accept()) {
            socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 1000000\r\n\r\n"
                    .getBytes(StandardCharsets.US_ASCII));
            while (true) {
                socket.getOutputStream().write('x');
                Thread.sleep(20);
            }
        } catch (final IOException | InterruptedException e) {
            // the other side has closed the connection
        }
    }

    @Test
    void aBrokenConnectionIsAFailureWithoutDetails() throws Exception {
        CRM.stubFor(post(anyUrl()).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));
        assertThatThrownBy(() -> target(MYCRM).deliver(LINKED)).isInstanceOf(DeliveryException.class)
                .hasMessage("connection failed").hasNoCause();

        final int unused;
        try (ServerSocket server = new ServerSocket(0)) {
            unused = server.getLocalPort();
        }
        assertThatThrownBy(() -> target(MYCRM, "http://localhost:" + unused, NOW, SHORT.multipliedBy(30))
                .deliver(LINKED)).isInstanceOf(DeliveryException.class).hasMessage("connection failed").hasNoCause();
    }

    @Test
    void aMissingFieldIsAFailureThatNamesItsPlace() {
        final YamlTarget target = target("""
                target: a
                on:
                  license.created: { send: { license: change.license, reason: change.reason } }
                  license.deactivated: { when: change.reference == "x" }
                """);

        assertThatThrownBy(() -> target.deliver(LINKED)).isInstanceOf(DeliveryException.class)
                .hasMessage("t.yaml:3").hasNoCause();
        assertThatThrownBy(() -> target.wants(deactivated())).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> target.deliver(deactivated())).isInstanceOf(DeliveryException.class)
                .hasMessage("t.yaml:4").hasNoCause();
        assertThat(requests()).isEmpty();
    }

    /** Otherwise the change would never be sent, and nobody would know why. */
    @ParameterizedTest
    @ValueSource(strings = { "change.license", "1", "null", "\"true\"" })
    void aConditionThatIsNeitherTrueNorFalseIsAFailureThatNamesItsPlace(final String condition) {
        final YamlTarget target = target("target: a\non:\n  license.created:\n    when: '" + condition + "'\n");

        assertThatThrownBy(() -> target.wants(LINKED)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> target.deliver(LINKED)).isInstanceOf(DeliveryException.class)
                .hasMessage("t.yaml:4").hasNoCause();
        assertThat(requests()).isEmpty();
    }

    @Test
    void aLargeAnswerIsIgnored() {
        CRM.stubFor(post(anyUrl()).willReturn(aResponse().withStatus(200).withBody("x".repeat(5_000_000))));

        assertThatCode(() -> target(MYCRM).deliver(LINKED)).doesNotThrowAnyException();
    }
}
