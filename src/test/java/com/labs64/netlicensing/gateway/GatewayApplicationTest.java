package com.labs64.netlicensing.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.zaxxer.hikari.HikariDataSource;

// closes the database before its directory is removed
@DirtiesContext
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayApplicationTest {

    @TempDir
    private static Path dataDir;

    @LocalServerPort
    private int port;

    @Autowired
    private DataSource dataSource;

    @DynamicPropertySource
    static void properties(final DynamicPropertyRegistry registry) {
        registry.add("gateway.data-dir", dataDir::toString);
        registry.add("gateway.ops-socket", () -> dataDir.resolve("ops.sock").toString());
    }

    @Test
    void healthIsUp() throws Exception {
        final HttpResponse<String> response = get("/actuator/health");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"UP\"");
    }

    @Test
    @DirtiesContext
    void healthIsDownWithoutTheDatabase() throws Exception {
        ((HikariDataSource) dataSource).close();

        assertThat(get("/actuator/health").statusCode()).isEqualTo(503);
    }

    @Test
    void otherActuatorEndpointsHidden() throws Exception {
        assertThat(get("/actuator/env").statusCode()).isEqualTo(404);
    }

    /** 2.x showed API keys and buyer data there, to every key that could read the product. */
    @ParameterizedTest
    @ValueSource(strings = { "/fastspring/log/P001", "/mycommerce/log/P001", "/fastspring/codegen",
            "/mycommerce/codegen/P001", "/monitoring", "/monitoring/" })
    void theEndpointsOf2xAreGone(final String path) throws Exception {
        assertThat(get(path).statusCode()).isEqualTo(404);
        assertThat(send(request(path).header("Authorization", "Basic YXBpS2V5OmtleQ==")
                .POST(HttpRequest.BodyPublishers.ofString("apiKey=a-key&email=jane@x.test"))).statusCode())
                .isEqualTo(404);
    }

    private HttpResponse<String> get(final String path) throws Exception {
        return send(request(path));
    }

    private HttpRequest.Builder request(final String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    private static HttpResponse<String> send(final HttpRequest.Builder request) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
