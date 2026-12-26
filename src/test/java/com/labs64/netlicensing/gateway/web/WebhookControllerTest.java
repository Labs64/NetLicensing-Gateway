package com.labs64.netlicensing.gateway.web;

import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.actuate.endpoint.CompositeHealthDescriptor;
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.labs64.netlicensing.gateway.NlicStubs;
import com.labs64.netlicensing.gateway.inbox.EventSource;
import com.labs64.netlicensing.gateway.inbox.EventSources;
import com.labs64.netlicensing.gateway.inbox.Inbox;

@ExtendWith(OutputCaptureExtension.class)
// closes the database before its directory is removed
@DirtiesContext
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class WebhookControllerTest {

    @RegisterExtension
    static final WireMockExtension NLIC = WireMockExtension.newInstance().build();

    private static final String SECRET = "whsec-very-secret";
    private static final String TOKEN = "tok-very-secret";
    private static final String API_KEY = "apikey-very-secret";

    @TempDir
    private static Path dataDir;

    @DynamicPropertySource
    static void properties(final DynamicPropertyRegistry registry) {
        registry.add("gateway.data-dir", dataDir::toString);
        registry.add("gateway.ops-socket", () -> dataDir.resolve("ops.sock").toString());
        registry.add("gateway.netlicensing.base-url", () -> NLIC.baseUrl() + "/core/v2/rest");
        registry.add("gateway.netlicensing.api-key", () -> API_KEY);
        registry.add("gateway.mappings-dir", () -> "src/test/resources/mappings/web");
        registry.add("gateway.sources.test-batch.secret", () -> SECRET);
        registry.add("gateway.sources.test-batch.product-number", () -> "P1");
        registry.add("gateway.sources.test-batch.products", () -> "a=E1");
        registry.add("gateway.sources.test-single.secret", () -> TOKEN);
        registry.add("gateway.sources.test-single.product-number", () -> "P1");
        registry.add("gateway.sources.test-single.products", () -> "a=E1");
    }

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private HealthEndpoint health;

    @Autowired
    private EventSources sources;

    @BeforeEach
    void netLicensing() {
        NLIC.stubFor(get(urlPathMatching(".*/(licensee|license)/.*"))
                .willReturn(NlicStubs.error(400, "NotFoundException", "none")));
        NLIC.stubFor(get(urlPathMatching(".*/licensetemplate/.*")).willReturn(NlicStubs.item("LicenseTemplate",
                Map.of("number", "E1", "active", "true", "licenseType", "FEATURE", "productModuleNumber", "M1"))));
        NLIC.stubFor(post(urlPathMatching(".*/licensee")).willReturn(NlicStubs.item("Licensee",
                Map.of("number", "acc1", "active", "true", "productNumber", "P1"))));
        NLIC.stubFor(post(urlPathMatching(".*/license")).willReturn(NlicStubs.item("License",
                Map.of("number", "o1", "active", "true", "licenseeNumber", "acc1", "licenseTemplateNumber", "E1"))));
    }

    private static String event(final String id, final String product) {
        return "{\"id\":\"" + id + "\",\"type\":\"buy\",\"acc\":\"acc1\",\"order\":\"o-" + id + "\",\"p\":\""
                + product + "\",\"mail\":\"jane@x.test\",\"name\":\"Jane Buyer\"}";
    }

    private static String batch(final String... events) {
        return "{\"events\":[" + String.join(",", events) + "]}";
    }

    private static String sign(final String body) throws Exception {
        final Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return Base64.getEncoder().encodeToString(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
    }

    private HttpResponse<String> send(final String source, final String header, final String value, final String body)
            throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/webhooks/" + source))
                    .header(header, value).header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private HttpResponse<String> sendBatch(final String body) throws Exception {
        return send("test-batch", "X-Sig", sign(body), body);
    }

    @Test
    void unknownSourceIs404() throws Exception {
        assertThat(send("nope", "X-Sig", "x", "{}").statusCode()).isEqualTo(404);
    }

    @Test
    void oversizedBodyIs413() throws Exception {
        assertThat(send("test-batch", "X-Sig", "x", "a".repeat(1_048_577)).statusCode()).isEqualTo(413);
    }

    @Test
    void unverifiedBodyIsNeverParsed() throws Exception {
        assertThat(send("test-batch", "X-Sig", "bad", "not json").statusCode()).isEqualTo(401);
        NLIC.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void verifiedButUnparseableIs400() throws Exception {
        assertThat(sendBatch("not json").statusCode()).isEqualTo(400);
    }

    @Test
    void anEventIdOver500CharactersIs400() throws Exception {
        assertThat(sendBatch(batch(event("fits", "a"), event("x".repeat(501), "a"))).statusCode()).isEqualTo(400);

        assertThat(jdbc.sql("SELECT COUNT(*) FROM event WHERE event_id = 'fits'").query(Integer.class).single())
                .as("saved of that request").isZero();
        assertThat(sendBatch(batch(event("x".repeat(500), "a"))).statusCode()).isEqualTo(200);
    }

    @Test
    void savedEventsAre200WithAnEmptyBodyAndLicensedSoonAfter() throws Exception {
        final HttpResponse<String> response = sendBatch(batch(event("first", "a"), event("second", "a")));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEmpty();
        awaitLicense("o-first");
        awaitLicense("o-second");
    }

    @Test
    void theAnswerDoesNotDependOnWhatBecomesOfTheEvents() throws Exception {
        final HttpResponse<String> response = sendBatch(batch(event("unmapped", "zzz"), event("mapped", "a"),
                "{\"id\":\"unhandled\",\"type\":\"other\"}", "{\"id\":\"skipped\",\"type\":\"buy\",\"test\":true}"));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEmpty();
        awaitLicense("o-mapped");
        await().untilAsserted(() -> assertThat(jdbc.sql("""
                SELECT event_id || ' ' || state FROM event
                WHERE event_id IN ('unmapped', 'mapped', 'unhandled', 'skipped') ORDER BY id
                """).query(String.class).list())
                .containsExactly("unmapped FAILED", "mapped APPLIED", "unhandled IGNORED", "skipped IGNORED"));
    }

    @Test
    void anEventThatFailsIs200AndLeavesNothingBehind() throws Exception {
        final String failing = event("failing", "zzz").replace("acc1", "acc-failed");

        assertThat(sendBatch(batch(failing)).statusCode()).isEqualTo(200);

        await().until(() -> "FAILED".equals(jdbc.sql("SELECT state FROM event WHERE event_id = 'failing'")
                .query(String.class).single()));
        assertThat(jdbc.sql("SELECT number FROM customer").query(String.class).list()).doesNotContain("acc-failed");
    }

    @Test
    void healthFollowsTheDatabaseNotNetLicensing() throws Exception {
        NLIC.stubFor(WireMock.any(anyUrl()).willReturn(NlicStubs.error(500, "ServiceException", "down")));

        assertThat(sendBatch(batch(event("outage", "a"))).statusCode()).isEqualTo(200);

        await().untilAsserted(() -> assertThat(jdbc.sql(
                "SELECT dirty, last_error FROM license_grant WHERE number = 'o-outage'").query().singleRow())
                .containsEntry("dirty", true).containsEntry("last_error", "500 ServiceException"));
        assertThat(health.health().getStatus()).isEqualTo(Status.UP);
        assertThat(((CompositeHealthDescriptor) health.health()).getComponents()).containsOnlyKeys("db");
    }

    /** As if it was full or not reachable: whatever goes wrong, the source has to send the event again. */
    @Test
    void aFailingDatabaseIs500(final CapturedOutput output) throws Exception {
        final String body = batch(event("unlucky", "a"));
        jdbc.sql("ALTER TABLE event RENAME TO event_away").update();
        final HttpResponse<String> response;
        try {
            response = sendBatch(body);
        } finally {
            jdbc.sql("ALTER TABLE event_away RENAME TO event").update();
        }

        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(output.getAll()).contains("not saved: BadSqlGrammarException")
                .doesNotContain("jane@x.test", "Jane Buyer", "INSERT INTO");

        assertThat(sendBatch(body).statusCode()).isEqualTo(200);
        awaitLicense("o-unlucky");
    }

    /** Only what the request holds makes it a bad one, which a source may not send again. */
    @Test
    void anIllegalArgumentWhileSavingIs500(final CapturedOutput output) throws Exception {
        final Inbox failing = mock(Inbox.class, invocation -> {
            throw new IllegalArgumentException("secret of the database");
        });
        final String body = batch(event("broken", "a"));
        final MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-Sig", sign(body));
        request.setContent(body.getBytes(StandardCharsets.UTF_8));

        assertThat(new WebhookController(sources, failing).receive("test-batch", request).getStatusCode().value())
                .isEqualTo(500);
        assertThat(output.getAll()).contains("not saved: IllegalArgumentException")
                .doesNotContain("secret of the database");
    }

    /** The server would log an error that it gets, with its message. */
    @ParameterizedTest
    @ValueSource(strings = { "verify", "parse", "save" })
    void anErrorIs500WithoutItsMessage(final String step, final CapturedOutput output) throws Exception {
        final Error error = new StackOverflowError("secret of the event");
        final EventSource source = mock(EventSource.class);
        when(source.name()).thenReturn("broken");
        when(source.verify(any(), any())).thenReturn(true);
        final Inbox inbox = mock(Inbox.class);
        switch (step) {
            case "verify" -> when(source.verify(any(), any())).thenThrow(error);
            case "parse" -> when(source.parse(any())).thenThrow(error);
            default -> doThrow(error).when(inbox).save(any(), any());
        }
        final EventSources broken = mock(EventSources.class);
        when(broken.find("broken")).thenReturn(Optional.of(source));

        assertThat(new WebhookController(broken, inbox).receive("broken", new MockHttpServletRequest())
                .getStatusCode().value()).isEqualTo(500);
        assertThat(output.getAll()).contains("not saved: StackOverflowError").doesNotContain("secret of the event");
    }

    @Test
    void emptyBatchIs200() throws Exception {
        assertThat(sendBatch(batch()).statusCode()).isEqualTo(200);
    }

    @Test
    void aFormWithATokenIsAcceptedToo() throws Exception {
        assertThat(send("test-single", "X-Token", TOKEN, "id=f1&type=buy&acc=acc1&order=o-form&p=a").statusCode())
                .isEqualTo(200);
        awaitLicense("o-form");
        assertThat(send("test-single", "X-Token", "wrong", "id=f2").statusCode()).isEqualTo(401);
    }

    @Test
    void secretsAndBuyerDataNeverLeak(final CapturedOutput output) throws Exception {
        final String body = batch(event("leak", "a"), event("leak-unmapped", "zzz"));
        final StringBuilder seen = new StringBuilder(sendBatch(body).body());
        awaitLicense("o-leak");
        for (final int status : new int[] { 400, 500 }) {
            NLIC.stubFor(WireMock.any(anyUrl()).willReturn(
                    NlicStubs.error(status, "IllegalArgumentException", "jane@x.test Jane Buyer " + API_KEY)));
            // a new event, as nothing is sent for one that is applied already
            seen.append(sendBatch(batch(event("leak-" + status, "a"))).body());
            await().until(() -> output.getAll().contains(
                    "number=o-leak-" + status + " sync failed: " + status + " IllegalArgumentException"));
        }
        seen.append(send("test-batch", "X-Sig", "forged-signature", body).body());

        assertThat(seen.append(output.getAll()).toString()).contains("unmapped product zzz").doesNotContain(
                SECRET, TOKEN, API_KEY, sign(body), "forged-signature", "jane@x.test", "Jane Buyer");
    }

    /** Licenses are created after the answer. */
    private void awaitLicense(final String number) {
        await().until(() -> jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM license_unit u JOIN license_grant g ON g.id = u.grant_id
                    WHERE g.number = ? AND u.state = 'ACTIVE')
                """).param(number).query(Boolean.class).single());
    }
}
