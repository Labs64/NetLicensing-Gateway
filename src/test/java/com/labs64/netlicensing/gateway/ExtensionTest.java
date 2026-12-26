package com.labs64.netlicensing.gateway;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.UnaryOperator;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.labs64.netlicensing.gateway.inbox.Event;
import com.labs64.netlicensing.gateway.inbox.EventSource;
import com.labs64.netlicensing.gateway.ledger.Change;
import com.labs64.netlicensing.gateway.ledger.GrantRequest;
import com.labs64.netlicensing.gateway.ledger.LedgerWriter;
import com.labs64.netlicensing.gateway.out.ChangeTarget;
import com.labs64.netlicensing.gateway.support.StandardWebhooks;

/** A system is added with a bean of its own or with a file: nothing in the core knows it. */
// closes the database before its directory is removed
@DirtiesContext
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ExtensionTest {

    @RegisterExtension
    static final WireMockExtension NLIC = WireMockExtension.newInstance().build();

    @RegisterExtension
    static final WireMockExtension CRM = WireMockExtension.newInstance().build();

    private static final String TOKEN = "sample-token";
    private static final String SHOP_SECRET = "shop-secret";
    private static final String CRM_SECRET = "crm-secret";

    @TempDir
    private static Path dataDir;

    @TempDir
    private static Path mappingsDir;

    /** Reads lines of {@code customer;product;quantity}. */
    private static final class SampleSource implements EventSource {

        private final String token;

        SampleSource(final String token) {
            this.token = token;
        }

        @Override
        public String name() {
            return "sample";
        }

        @Override
        public boolean verify(final byte[] body, final UnaryOperator<String> header) {
            final String sent = header.apply("X-Sample-Token");
            return sent != null && MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8),
                    sent.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public List<Event> parse(final byte[] body) {
            return new String(body, StandardCharsets.UTF_8).lines().map(line -> {
                final String[] fields = line.split(";");
                if (fields.length != 3) {
                    throw new IllegalArgumentException("not customer;product;quantity");
                }
                return new Event(line, "purchase", false, Map.of("customer", fields[0], "product", fields[1],
                        "quantity", Integer.parseInt(fields[2])));
            }).toList();
        }

        @Override
        public boolean handles(final String type) {
            return "purchase".equals(type);
        }

        @Override
        public void apply(final Event event, final LedgerWriter ledger) {
            final String customer = (String) event.raw().get("customer");
            final String product = (String) event.raw().get("product");
            ledger.customer(name(), "P1", customer, null, Map.of());
            ledger.grant(new GrantRequest(name(), customer + "-" + product, customer, product, "E1", Map.of(),
                    (Integer) event.raw().get("quantity"), true));
        }
    }

    private static final class SampleTarget implements ChangeTarget {

        private final List<Change> changes = new CopyOnWriteArrayList<>();

        @Override
        public String name() {
            return "collector";
        }

        @Override
        public boolean wants(final Change change) {
            return "sample".equals(change.source());
        }

        @Override
        public void deliver(final Change change) {
            changes.add(change);
        }
    }

    // only with its secret, as tests that start the application on their own would find this class too
    @TestConfiguration
    @ConditionalOnProperty("gateway.sources.sample.secret")
    static class Sample {

        @Bean
        EventSource sampleSource(@Value("${gateway.sources.sample.secret}") final String token) {
            return new SampleSource(token);
        }

        @Bean
        SampleTarget sampleTarget() {
            return new SampleTarget();
        }
    }

    @DynamicPropertySource
    static void properties(final DynamicPropertyRegistry registry) throws IOException {
        Files.writeString(mappingsDir.resolve("mycrm.yaml"), """
                target: mycrm
                on:
                  license.created:
                    when: '"mycrm" in change.customerIds'
                    send:
                      contact: change.customerIds["mycrm"]
                      license: change.license
                """);
        registry.add("gateway.mappings-dir", mappingsDir::toString);
        registry.add("gateway.targets.mycrm.url", () -> CRM.baseUrl() + "/licenses");
        registry.add("gateway.targets.mycrm.secret", () -> CRM_SECRET);
        registry.add("gateway.sources.shop.secret", () -> SHOP_SECRET);
        registry.add("gateway.sources.shop.product-number", () -> "P1");
        registry.add("gateway.sources.shop.products", () -> "pro=E1");
        registry.add("gateway.data-dir", dataDir::toString);
        registry.add("gateway.ops-socket", () -> dataDir.resolve("ops.sock").toString());
        registry.add("gateway.netlicensing.base-url", () -> NLIC.baseUrl() + "/core/v2/rest");
        registry.add("gateway.netlicensing.api-key", () -> "test-key");
        registry.add("gateway.sources.sample.secret", () -> TOKEN);
    }

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private SampleTarget collector;

    @BeforeEach
    void netLicensing() {
        NLIC.stubFor(get(urlPathMatching(".*/(licensee|license)/.*"))
                .willReturn(NlicStubs.error(400, "NotFoundException", "none")));
        NLIC.stubFor(get(urlPathMatching(".*/licensetemplate/.*")).willReturn(NlicStubs.item("LicenseTemplate",
                Map.of("number", "E1", "active", "true", "licenseType", "FEATURE", "productModuleNumber", "M1"))));
        NLIC.stubFor(post(urlPathMatching(".*/licensee")).willReturn(NlicStubs.item("Licensee",
                Map.of("number", "acc1", "active", "true", "productNumber", "P1"))));
        NLIC.stubFor(post(urlPathMatching(".*/license")).willReturn(NlicStubs.item("License",
                Map.of("number", "acc1-a-1", "active", "true", "licenseeNumber", "acc1", "licenseTemplateNumber",
                        "E1"))));
    }

    @Test
    void aSourceAndATargetWrittenInJavaWorkTogether() throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            assertThat(client.send(HttpRequest
                    .newBuilder(URI.create("http://localhost:" + port + "/webhooks/sample"))
                    .header("X-Sample-Token", TOKEN).POST(HttpRequest.BodyPublishers.ofString("acc1;a;2")).build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(200);
        }

        await().untilAsserted(() -> assertThat(jdbc.sql("""
                SELECT g.number || '-' || u.n || ' ' || u.state FROM license_unit u
                JOIN license_grant g ON g.id = u.grant_id WHERE g.source = 'sample' ORDER BY u.n
                """).query(String.class).list()).containsExactly("acc1-a-1 ACTIVE", "acc1-a-2 ACTIVE"));
        for (final String number : List.of("acc1-a-1", "acc1-a-2")) {
            NLIC.verify(1, postRequestedFor(urlPathMatching(".*/license"))
                    .withRequestBody(containing("number=" + number)));
        }
        await().untilAsserted(() -> assertThat(collector.changes).extracting(Change::license)
                .containsExactly("acc1-a-1", "acc1-a-2"));
    }

    /** In through a shipped source, out through a file that was only added to the directory. */
    @Test
    void anOrderReachesTheSystemThatTheCustomerIsLinkedTo() throws Exception {
        CRM.stubFor(post(urlPathEqualTo("/licenses")).willReturn(aResponse().withStatus(202)));
        final byte[] order = Files.readAllBytes(Path.of("samples/shop/order-paid.json"));
        final long now = Instant.now().getEpochSecond();
        try (HttpClient client = HttpClient.newHttpClient()) {
            assertThat(client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/webhooks/shop"))
                    .header("webhook-id", "m-1").header("webhook-timestamp", Long.toString(now))
                    .header("webhook-signature", StandardWebhooks.sign(SHOP_SECRET, "m-1", now, order))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(order)).build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(200);
        }

        await().untilAsserted(() -> CRM.verify(3, postRequestedFor(urlPathEqualTo("/licenses"))));

        final List<LoggedRequest> messages = CRM.findAll(postRequestedFor(urlPathEqualTo("/licenses")));
        assertThat(messages).extracting(LoggedRequest::getBodyAsString).containsExactlyInAnyOrder(
                "{\"contact\":\"crm-77\",\"license\":\"ord-1-pro-1\"}",
                "{\"contact\":\"crm-77\",\"license\":\"ord-1-pro-2\"}",
                "{\"contact\":\"crm-77\",\"license\":\"ord-1-pro-3\"}");
        assertThat(messages).allSatisfy(message -> assertThat(StandardWebhooks.verify(CRM_SECRET,
                message.getHeader("webhook-id"), message.getHeader("webhook-timestamp"),
                message.getHeader("webhook-signature"), message.getBody(), Instant.now())).isTrue());
        assertThat(messages).extracting(message -> message.getHeader("webhook-id")).doesNotHaveDuplicates();
        assertThat(collector.changes).as("wants another source").noneMatch(change -> "shop".equals(change.source()));
    }
}
