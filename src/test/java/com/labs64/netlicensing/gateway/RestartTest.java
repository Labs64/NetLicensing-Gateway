package com.labs64.netlicensing.gateway;

import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import com.labs64.netlicensing.gateway.config.StorageConfig;

/**
 * The application as a process of its own: killed or stopped, then started again on the same data directory. A shell
 * starts it, which adds variables of its own.
 */
class RestartTest {

    @RegisterExtension
    static final WireMockExtension NLIC = WireMockExtension.newInstance().build();

    private static final Duration LONG = Duration.ofSeconds(60);
    private static final Pattern PORT = Pattern.compile("Tomcat started on port (\\d+)");
    /** Must arrive as it is, otherwise no event is accepted. */
    private static final String TOKEN = "test-${x}-token${";

    @TempDir
    private Path dataDir;

    @TempDir
    private Path logs;

    private Process process;
    private Path log;

    /** Remembers which licenses were created, also if nobody waited for the answer. */
    @BeforeEach
    void netLicensing() {
        NLIC.stubFor(get(urlPathMatching(".*/licensee/.*"))
                .willReturn(NlicStubs.error(400, "NotFoundException", "none")));
        NLIC.stubFor(get(urlPathMatching(".*/licensetemplate/.*")).willReturn(NlicStubs.item("LicenseTemplate",
                Map.of("number", "E1", "active", "true", "licenseType", "FEATURE", "productModuleNumber", "M1"))));
        NLIC.stubFor(post(urlPathMatching(".*/licensee")).willReturn(NlicStubs.item("Licensee",
                Map.of("number", "c1", "active", "true", "productNumber", "P1"))));
        for (final String number : List.of("o1-pro-1", "o1-pro-2")) {
            final var license = NlicStubs.item("License", Map.of("number", number, "active", "true",
                    "licenseeNumber", "c1", "licenseTemplateNumber", "E1"));
            NLIC.stubFor(get(urlPathMatching(".*/license/" + number)).inScenario(number)
                    .whenScenarioStateIs(Scenario.STARTED)
                    .willReturn(NlicStubs.error(400, "NotFoundException", "none")));
            NLIC.stubFor(get(urlPathMatching(".*/license/" + number)).inScenario(number)
                    .whenScenarioStateIs("created").willReturn(license));
            NLIC.stubFor(post(urlPathMatching(".*/license")).withRequestBody(containing("number=" + number))
                    .inScenario(number).whenScenarioStateIs(Scenario.STARTED).willSetStateTo("created")
                    // long enough to end the process meanwhile
                    .willReturn(license.withFixedDelay(1000)));
            NLIC.stubFor(post(urlPathMatching(".*/license")).withRequestBody(containing("number=" + number))
                    .inScenario(number).whenScenarioStateIs("created")
                    .willReturn(NlicStubs.error(400, "DuplicateEntityException", "exists")));
        }
    }

    @AfterEach
    void endProcess() throws InterruptedException {
        if (process != null) {
            process.destroyForcibly().waitFor();
        }
    }

    @Test
    void aConfirmedEventSurvivesAKill() throws Exception {
        start();
        assertThat(buy()).isEqualTo(200);
        process.destroyForcibly().waitFor();

        start();
        await().atMost(LONG).until(() -> attempts("o1-pro-2") > 0 && log().contains("number=o1-pro-2 outcome="));
        assertThat(buy()).as("the source sends it again").isEqualTo(200);
        assertThat(explain()).contains("example/o1-pro", "o1-pro-2 active");
        stop();
        assertThat(explain()).isEqualTo("The Gateway is not running here\n");

        assertThat(units()).containsExactly("1 ACTIVE", "2 ACTIVE");
        assertThat(created()).containsExactly("o1-pro-1", "o1-pro-2");
        assertThat(jdbc().sql("SELECT license FROM change_log ORDER BY seq").query(String.class).list())
                .containsExactly("o1-pro-1", "o1-pro-2");
    }

    @Test
    void aKillDuringACallCreatesNothingTwice() throws Exception {
        start();
        assertThat(buy()).isEqualTo(200);
        await().atMost(LONG).until(() -> attempts("o1-pro-1") == 1);
        process.destroyForcibly().waitFor();

        start();
        // the lease of the killed process must not hold up the work until it runs out
        await().atMost(Duration.ofSeconds(30)).until(() -> log().contains("number=o1-pro-2 outcome="));
        stop();

        assertThat(units()).containsExactly("1 ACTIVE", "2 ACTIVE");
        assertThat(created()).containsExactly("o1-pro-1", "o1-pro-2");
        assertThat(attempts("o1-pro-1")).as("the second try finds it").isEqualTo(2);
    }

    @Test
    void aStopFinishesTheRunningCallBeforeTheDatabaseCloses() throws Exception {
        start();
        assertThat(buy()).isEqualTo(200);
        await().atMost(LONG).until(() -> attempts("o1-pro-1") == 1);

        stop();

        assertThat(units()).containsExactly("1 ACTIVE");
        assertThat(attempts("o1-pro-2")).isZero();
        assertThat(jdbc().sql("SELECT dirty, attempts, last_error FROM license_grant").query().singleRow())
                .containsEntry("dirty", true).containsEntry("attempts", 0).containsEntry("last_error", null);
        assertThat(jdbc().sql("SELECT COUNT(*) FROM lease").query(Integer.class).single()).isZero();
        assertThat(log()).doesNotContain("ERROR", "Exception");
    }

    @Test
    void aSecondGatewayOnTheSameDataDirectoryStopsWithAMessage() throws Exception {
        start();
        final Process first = process;
        try {
            launch();

            assertThat(process.waitFor(60, TimeUnit.SECONDS)).as("stopped by itself").isTrue();
            assertThat(process.exitValue()).isNotZero();
            assertThat(log()).contains("Another Gateway uses the data directory " + dataDir);
            assertThat(first.isAlive()).isTrue();
        } finally {
            first.destroyForcibly().waitFor();
        }
    }

    private void start() throws IOException {
        launch();
        await().atMost(LONG).until(() -> !process.isAlive() || PORT.matcher(log()).find());
        assertThat(process.isAlive()).as(log()).isTrue();
    }

    private void launch() throws IOException {
        log = Files.createTempFile(logs, "gateway", ".log");
        final ProcessBuilder builder = new ProcessBuilder("bash", "-c", "exec \"$@\"", "bash",
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                GatewayApplication.class.getName(), "--server.port=0", "--gateway.data-dir=" + dataDir,
                "--gateway.ops-socket=" + socket(),
                "--gateway.netlicensing.base-url=" + NLIC.baseUrl() + "/core/v2/rest",
                "--gateway.netlicensing.api-key=test-key",
                "--gateway.sources.example.product-number=P1", "--gateway.sources.example.products=pro=E1");
        builder.environment().put("CLASSPATH", System.getProperty("java.class.path"));
        builder.environment().put("EXAMPLE_TOKEN", TOKEN);
        process = builder.redirectErrorStream(true).redirectOutput(log.toFile()).start();
    }

    private Path socket() {
        return logs.resolve("ops.sock");
    }

    /** As an operator does, in a process of its own: the kill has left a socket that nobody answers on. */
    private String explain() throws Exception {
        final ProcessBuilder builder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                GatewayApplication.class.getName(), "ops", "explain", "o1-pro");
        builder.environment().put("CLASSPATH", System.getProperty("java.class.path"));
        builder.environment().put("GATEWAY_OPS_SOCKET", socket().toString());
        final Process command = builder.redirectErrorStream(true).start();
        final String output = new String(command.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(command.waitFor(30, TimeUnit.SECONDS)).isTrue();
        return output;
    }

    /** As {@code docker stop} does. */
    private void stop() throws InterruptedException {
        process.destroy();
        assertThat(process.waitFor(60, TimeUnit.SECONDS)).as("stopped").isTrue();
    }

    private int buy() throws Exception {
        final Matcher port = PORT.matcher(log());
        assertThat(port.find()).isTrue();
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest
                    .newBuilder(URI.create("http://localhost:" + port.group(1) + "/webhooks/example"))
                    .header("X-Gateway-Token", TOKEN)
                    .POST(HttpRequest.BodyPublishers
                            .ofString("event=purchase&order_id=o1&customer_id=c1&product=pro&quantity=2"))
                    .build(), HttpResponse.BodyHandlers.discarding()).statusCode();
        }
    }

    private String log() {
        try {
            return Files.readString(log);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** How often the Gateway tried to create the license. */
    private static int attempts(final String license) {
        return NLIC.findAll(postRequestedFor(urlPathEqualTo("/core/v2/rest/license"))
                .withRequestBody(containing("number=" + license))).size();
    }

    /** The licenses that NetLicensing has really created, once for each time. */
    private static List<String> created() {
        return NLIC.getAllServeEvents().stream()
                .filter(event -> event.getRequest().getUrl().endsWith("/license")
                        && event.getResponse().getStatus() == 200)
                .map(event -> event.getRequest().getBodyAsString().replaceAll(".*\\bnumber=([^&]*).*", "$1"))
                .sorted().toList();
    }

    private List<String> units() {
        return jdbc().sql("SELECT n || ' ' || state FROM license_unit ORDER BY n").query(String.class).list();
    }

    /** Only while no process has the database open. */
    private JdbcClient jdbc() {
        return JdbcClient.create(new DriverManagerDataSource(
                "jdbc:h2:file:" + dataDir.resolve("gateway") + StorageConfig.H2_OPTIONS));
    }
}
