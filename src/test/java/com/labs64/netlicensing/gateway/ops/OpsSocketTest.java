package com.labs64.netlicensing.gateway.ops;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.ToIntBiFunction;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class OpsSocketTest {

    private static final Duration PATIENCE = Duration.ofMillis(300);
    private static final Duration LONG = Duration.ofSeconds(30);

    @TempDir
    private Path dir;

    private final List<OpsServer> servers = new ArrayList<>();
    private String output;

    private Path socket() {
        return dir.resolve("ops.sock");
    }

    private OpsServer server(final ToIntBiFunction<List<String>, PrintStream> commands) {
        final OpsServer server = new OpsServer(commands, socket(), PATIENCE);
        servers.add(server);
        server.start();
        return server;
    }

    @AfterEach
    void stop() {
        servers.forEach(OpsServer::stop);
    }

    private static int echo(final List<String> args, final PrintStream out) {
        args.forEach(out::println);
        return args.size();
    }

    private int run(final String... args) {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final int code = OpsClient.run(List.of(args), socket(), LONG, new PrintStream(bytes, true, UTF_8));
        output = bytes.toString(UTF_8);
        return code;
    }

    private static SocketChannel connect(final Path socket) throws IOException {
        return SocketChannel.open(UnixDomainSocketAddress.of(socket));
    }

    /** The whole answer to a request. */
    private String send(final byte[] request) throws IOException {
        try (SocketChannel channel = connect(socket())) {
            channel.write(ByteBuffer.wrap(request));
            return new String(Channels.newInputStream(channel).readAllBytes(), UTF_8);
        }
    }

    @Test
    void aCommandRunsThroughTheSocket() {
        assertThat(server(OpsSocketTest::echo).isRunning()).isTrue();

        assertThat(run("explain", "a \"b\"\\\n\u00fc")).isEqualTo(2);
        assertThat(output).isEqualTo("explain\na \"b\"\\\n\u00fc\n");
        assertThat(run()).isZero();
        assertThat(output).isEmpty();
    }

    @Test
    void theAnswerIsTheExitCodeAndTheLengthThenTheText() throws IOException {
        server(OpsSocketTest::echo);

        assertThat(send("[\"a\",\"b\"]\n".getBytes(UTF_8))).isEqualTo("2 4\na\nb\n");
    }

    @Test
    void aLongAnswerArrivesInFull() {
        server((args, out) -> {
            out.print("x".repeat(3_000_000));
            return 0;
        });

        assertThat(run("a")).isZero();
        assertThat(output).hasSize(3_000_000);
    }

    @Test
    void onlyTheOwnerMayUseTheSocketAndNothingElseIsLeftBehind() throws IOException {
        final OpsServer server = server(OpsSocketTest::echo);

        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(socket()))).isEqualTo("rw-------");
        try (var files = Files.list(dir)) {
            assertThat(files).containsExactly(socket());
        }

        server.stop();
        assertThat(server.isRunning()).isFalse();
        assertThat(socket()).doesNotExist();
    }

    @Test
    void withoutARunningGatewayTheClientSaysSo() throws IOException {
        assertThat(run("status")).isEqualTo(2);
        assertThat(output).isEqualTo("The Gateway is not running here\n");

        leaveStaleSocket();
        assertThat(run("status")).isEqualTo(2);
        assertThat(output).isEqualTo("The Gateway is not running here\n");
    }

    /** As after a kill. */
    private void leaveStaleSocket() throws IOException {
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(UnixDomainSocketAddress.of(socket())).close();
        assertThat(Files.exists(socket(), LinkOption.NOFOLLOW_LINKS)).isTrue();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
            ""                    | The Gateway gave no complete answer
            "0"                   | The Gateway gave no complete answer
            "0 9\nhalf of"        | The Gateway gave no complete answer
            "0\nold answer\n"     | is not a Gateway of this version
            "HTTP/1.1 400\r\n"    | is not a Gateway of this version
            "0 99999999999\nx"    | is not a Gateway of this version
            "a line without end " | is not a Gateway of this version
            """)
    void anAnswerThatIsNotCompleteOrNotFromAGatewayIsNotTakenForSuccess(final String answer, final String message)
            throws Exception {
        try (ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
                .bind(UnixDomainSocketAddress.of(socket()))) {
            final CompletableFuture<Void> answering = CompletableFuture.runAsync(() -> {
                try (SocketChannel client = server.accept()) {
                    // closed before the request is there, the connection would break while the client still sends it
                    client.read(ByteBuffer.allocate(1024));
                    client.write(UTF_8.encode(answer.translateEscapes()));
                } catch (final IOException e) {
                    throw new IllegalStateException(e);
                }
            });

            assertThat(run("status")).isEqualTo(2);

            answering.get(10, TimeUnit.SECONDS);
            assertThat(output).contains(message).doesNotContain("half", "old answer");
        }
    }

    @Test
    void theClientDoesNotWaitForAHungGatewayForEver() throws IOException {
        // it accepts connections, as the system does that, but never answers
        try (ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
                .bind(UnixDomainSocketAddress.of(socket()))) {
            final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

            assertThat(OpsClient.run(List.of("status"), socket(), PATIENCE, new PrintStream(bytes, true, UTF_8)))
                    .isEqualTo(2);

            assertThat(bytes.toString(UTF_8)).startsWith("The Gateway did not answer in time");
            assertThat(server.isOpen()).isTrue();
        }
    }

    @Test
    void aStaleSocketIsReplaced() throws IOException {
        leaveStaleSocket();

        server(OpsSocketTest::echo);

        assertThat(run("a")).isEqualTo(1);
    }

    @Test
    void theSocketOfARunningGatewayIsLeftAlone(final CapturedOutput log) {
        server((args, out) -> 7);

        final OpsServer second = server(OpsSocketTest::echo);

        assertThat(second.isRunning()).isFalse();
        assertThat(log.getAll()).contains("WARN", "not available");
        second.stop();
        assertThat(run("a")).as("still the first one").isEqualTo(7);
    }

    @ParameterizedTest
    @ValueSource(strings = { "file", "directory", "link" })
    void anythingButASocketStopsTheStart(final String kind) throws IOException {
        switch (kind) {
            case "file" -> Files.writeString(socket(), "keep");
            case "directory" -> Files.createDirectory(socket());
            default -> Files.createSymbolicLink(socket(), dir.resolve("elsewhere"));
        }

        assertThatThrownBy(() -> server(OpsSocketTest::echo)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(socket().toString()).hasMessageContaining("is not a socket");

        servers.getFirst().stop();
        assertThat(Files.exists(socket(), LinkOption.NOFOLLOW_LINKS)).as("untouched").isTrue();
    }

    @Test
    void withoutAPlaceForTheSocketTheGatewayRunsOn(final CapturedOutput log) {
        final OpsServer server = new OpsServer(OpsSocketTest::echo, dir.resolve("missing/ops.sock"), PATIENCE);

        server.start();

        assertThat(server.isRunning()).isFalse();
        assertThat(log.getAll()).contains("WARN", "missing/ops.sock");
        server.stop();
    }

    @Test
    void aFailingCommandEndsNothingAndShowsNoDetails(final CapturedOutput log) {
        server((args, out) -> {
            out.println("half of it");
            if ("error".equals(args.getFirst())) {
                throw new StackOverflowError("private");
            }
            throw new IllegalStateException("private");
        });

        for (int time = 1; time <= 5; time++) {
            assertThat(run("exception")).isEqualTo(1);
            assertThat(output).isEqualTo("The command failed\n");
            assertThat(run("error")).isEqualTo(1);
        }
        assertThat(log.getAll()).contains("IllegalStateException", "StackOverflowError").doesNotContain("private");
    }

    @ParameterizedTest
    @ValueSource(strings = { "status", "{\"a\":1}", "[1", "", "[[\"a\"]]" })
    void whatIsNoRequestIsAFailedCommand(final String request) throws IOException {
        server((args, out) -> args.stream().mapToInt(String::length).sum());

        assertThat(send((request + "\n").getBytes(UTF_8))).isEqualTo("1 19\nThe command failed\n");
        assertThat(run("abc")).isEqualTo(3);
    }

    @Test
    void aRequestHasALimit() throws IOException {
        server(OpsSocketTest::echo);
        final String longest = "[\"" + "x".repeat(64 * 1024 - 4) + "\"]";

        assertThat(send((longest + "\n").getBytes(UTF_8))).startsWith("1 65533\nxxx");
        assertThat(send(("[\"x" + longest.substring(2) + "\n").getBytes(UTF_8)))
                .isEqualTo("1 25\nThe request is too large\n");
    }

    @Test
    void theClientHearsThatItsRequestIsFarTooLarge() {
        server(OpsSocketTest::echo);

        assertThat(run("x".repeat(3_000_000))).isEqualTo(1);

        assertThat(output).isEqualTo("The request is too large\n");
    }

    @Test
    void aRequestWithoutAnEndIsCutOff() throws IOException {
        server(OpsSocketTest::echo);
        try (SocketChannel client = connect(socket())) {
            client.write(ByteBuffer.wrap("x".repeat(70_000).getBytes(UTF_8)));

            assertThat(new String(Channels.newInputStream(client).readAllBytes(), UTF_8))
                    .isEqualTo("1 25\nThe request is too large\n");
        }
    }

    @Test
    void aClientThatSendsNothingOrReadsNothingIsCutOff() throws IOException {
        server((args, out) -> {
            out.print("x".repeat(3_000_000));
            return 5;
        });
        final List<SocketChannel> clients = new ArrayList<>();
        try {
            for (int n = 0; n < 6; n++) {
                clients.add(connect(socket()));
            }
            // not the whole request
            clients.get(0).write(ByteBuffer.wrap("[\"a\"".getBytes(UTF_8)));
            clients.get(1).write(ByteBuffer.wrap("[\"a\"]\n".getBytes(UTF_8)));

            assertThat(run("a")).as("the next one gets its turn").isEqualTo(5);

            assertThat(clients.get(0).read(ByteBuffer.allocate(1))).as("closed").isEqualTo(-1);
        } finally {
            for (final SocketChannel client : clients) {
                client.close();
            }
        }
    }

    @Test
    void onlyAFewCommandsRunAtOnceAndAStopWaitsForThem() throws Exception {
        final CountDownLatch go = new CountDownLatch(1);
        final List<Boolean> running = new CopyOnWriteArrayList<>();
        final OpsServer server = server((args, out) -> {
            running.add(true);
            try {
                go.await(30, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
                return 99;
            }
            return 0;
        });
        final List<CompletableFuture<Integer>> clients = new ArrayList<>();
        for (int n = 0; n < 6; n++) {
            clients.add(CompletableFuture.supplyAsync(() -> OpsClient.run(List.of("a"), socket(), LONG,
                    new PrintStream(new ByteArrayOutputStream(), true, UTF_8)), Thread::startVirtualThread));
        }
        await().until(() -> running.size() == 4);
        await().during(Duration.ofMillis(500)).until(() -> running.size() == 4);

        final CompletableFuture<Void> stop = CompletableFuture.runAsync(server::stop);
        await().until(() -> !Files.exists(socket()));
        assertThat(stop.isDone()).isFalse();
        go.countDown();
        stop.get(10, TimeUnit.SECONDS);

        final List<Integer> codes = new ArrayList<>();
        for (final CompletableFuture<Integer> client : clients) {
            codes.add(client.get(10, TimeUnit.SECONDS));
        }
        assertThat(codes).containsOnly(0, 2);
        assertThat(codes.stream().filter(code -> code == 0)).as("those that were running").hasSize(4);
    }

    @Test
    void clientAndServerHaveTheSameDefault() throws IOException {
        assertThat(Files.readString(Path.of("src/main/resources/application.yml")))
                .contains("ops-socket: ${GATEWAY_OPS_SOCKET:" + OpsClient.DEFAULT_SOCKET + "}");
    }

    /** A line without a value in an env file sets a variable to nothing. */
    @ParameterizedTest
    @ValueSource(strings = { "", " " })
    void aBlankSocketMeansTheDefaultOnBothSides(final String blank) {
        assertThat(OpsClient.socket(blank)).isEqualTo(OpsClient.socket(null))
                .isEqualTo(Path.of(OpsClient.DEFAULT_SOCKET));
        assertThat(OpsClient.socket("/x/y.sock")).isEqualTo(Path.of("/x/y.sock"));

        assertThat(new OpsServer(new Commands(null, null, null), blank).socket()).isEqualTo(Path.of(OpsClient.DEFAULT_SOCKET));
    }
}
