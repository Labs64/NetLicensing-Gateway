package com.labs64.netlicensing.gateway.ops;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.ConnectException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.locks.LockSupport;
import java.util.function.ToIntBiFunction;
import java.util.stream.IntStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs the commands that come through a Unix socket, which only the user of the Gateway can open. A connection carries
 * one request, a line with a JSON array of arguments, and its answer: a line with the exit code and the length of the
 * text in bytes, so that a cut-off answer is noticed, then the text.
 * Spring starts it when the database is ready, and stops it before the database closes.
 */
@Component
public class OpsServer implements SmartLifecycle {

    private static final Logger LOG = LoggerFactory.getLogger(OpsServer.class);
    private static final Duration PATIENCE = Duration.ofSeconds(5);
    private static final Duration FAILURE_PAUSE = Duration.ofMillis(200);
    private static final int CONNECTIONS = 4;
    private static final int LONGEST_REQUEST = 64 * 1024;
    private static final int FILE_TYPE = 0170000;
    private static final int SOCKET = 0140000;
    private static final TypeReference<List<String>> ARGS = new TypeReference<>() {
    };

    private final ToIntBiFunction<List<String>, PrintStream> commands;
    private final Path socket;
    private final Duration patience;
    private final JsonMapper json = JsonMapper.builder().build();
    private volatile ServerSocketChannel server;
    private List<Thread> threads = List.of();

    @Autowired
    public OpsServer(final Commands commands, @Value("${gateway.ops-socket}") final String socket) {
        this(commands::run, OpsClient.socket(socket), PATIENCE);
    }

    Path socket() {
        return socket;
    }

    /** @param patience how long a client may take to send its request, and to read the answer */
    OpsServer(final ToIntBiFunction<List<String>, PrintStream> commands, final Path socket, final Duration patience) {
        this.commands = commands;
        this.socket = socket.toAbsolutePath();
        this.patience = patience;
    }

    /** @throws IllegalStateException if there is a file in the way that is not a socket */
    @Override
    public void start() {
        try {
            if (isAnswering()) {
                LOG.warn("The operator commands are not available: another Gateway uses {}", socket);
                return;
            }
            server = listen();
        } catch (final IOException e) {
            LOG.warn("The operator commands are not available: cannot create the socket {}: {}", socket,
                    e.getClass().getSimpleName());
            return;
        }
        final ServerSocketChannel started = server;
        threads = IntStream.range(0, CONNECTIONS)
                .mapToObj(n -> Thread.ofVirtual().name("ops " + n).start(() -> serve(started))).toList();
    }

    /** @throws IOException if that is not certain, for example because the socket belongs to another user */
    private boolean isAnswering() throws IOException {
        try {
            final int mode = (Integer) Files.getAttribute(socket, "unix:mode", LinkOption.NOFOLLOW_LINKS);
            if ((mode & FILE_TYPE) != SOCKET) {
                throw new IllegalStateException(socket + " is not a socket. Remove it, or set GATEWAY_OPS_SOCKET.");
            }
            SocketChannel.open(UnixDomainSocketAddress.of(socket)).close();
            return true;
        } catch (final NoSuchFileException | ConnectException e) {
            return false;
        }
    }

    /**
     * Takes the place of a file that nobody answers on. The system creates a socket with wider rights than wanted, so
     * that happens in a directory that nobody else can enter.
     */
    private ServerSocketChannel listen() throws IOException {
        final Path closed = Files.createTempDirectory(socket.getParent(), "",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        final Path created = closed.resolve("s");
        final ServerSocketChannel channel = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            channel.bind(UnixDomainSocketAddress.of(created));
            Files.setPosixFilePermissions(created, PosixFilePermissions.fromString("rw-------"));
            Files.move(created, socket, StandardCopyOption.ATOMIC_MOVE);
            return channel;
        } catch (final IOException e) {
            channel.close();
            Files.deleteIfExists(created);
            throw e;
        } finally {
            Files.deleteIfExists(closed);
        }
    }

    /** Commands that are running are finished, but nobody is waited for longer than a client may take. */
    @Override
    public void stop() {
        if (server == null) {
            return;
        }
        // the channel comes last: once nobody answers, the next Gateway may have put its own file there
        try (ServerSocketChannel closing = server) {
            Files.deleteIfExists(socket);
        } catch (final IOException e) {
            LOG.warn("Cannot remove the socket {}: {}", socket, e.getClass().getSimpleName());
        }
        server = null;
        try {
            for (final Thread thread : threads) {
                thread.join(patience.multipliedBy(2));
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return server != null;
    }

    /** One of a few threads that each serve one client after the other. Nothing but a stop ends it. */
    private void serve(final ServerSocketChannel from) {
        while (from.isOpen()) {
            try (SocketChannel client = from.accept()) {
                answer(client);
            } catch (final ClosedChannelException e) {
                // the Gateway stops
            } catch (final Throwable e) {
                // the message may hold anything
                LOG.warn("An operator command got no answer: {}", e.getClass().getSimpleName());
                // the reason may last, for example if there are too many open files
                LockSupport.parkNanos(FAILURE_PAUSE.toNanos());
            }
        }
    }

    private void answer(final SocketChannel client) throws IOException {
        client.configureBlocking(false);
        try (Selector selector = Selector.open()) {
            final SelectionKey key = client.register(selector, SelectionKey.OP_READ);
            final ByteBuffer request = ByteBuffer.allocate(LONGEST_REQUEST + 1);
            if (!read(client, key, request)) {
                return;
            }
            final String answer;
            if (isComplete(request)) {
                answer = run(request);
            } else {
                discardRest(client, key, request);
                answer = answer(1, "The request is too large\n");
            }
            key.interestOps(SelectionKey.OP_WRITE);
            write(client, key, answer);
        }
    }

    /** @return false if the client has ended before its request did, or was too slow */
    private boolean read(final SocketChannel client, final SelectionKey key, final ByteBuffer request)
            throws IOException {
        final long end = System.nanoTime() + patience.toNanos();
        while (!isComplete(request) && request.hasRemaining()) {
            if (!await(key, end) || client.read(request) < 0) {
                return false;
            }
        }
        return true;
    }

    /** The client writes all of its request before it reads, and a close with bytes left unread can drop the answer. */
    private void discardRest(final SocketChannel client, final SelectionKey key, final ByteBuffer request)
            throws IOException {
        final long end = System.nanoTime() + patience.toNanos();
        while (!isComplete(request) && await(key, end)) {
            if (client.read(request.clear()) < 0) {
                return;
            }
        }
    }

    private void write(final SocketChannel client, final SelectionKey key, final String answer) throws IOException {
        final long end = System.nanoTime() + patience.toNanos();
        final ByteBuffer bytes = UTF_8.encode(answer);
        while (bytes.hasRemaining() && await(key, end)) {
            client.write(bytes);
        }
    }

    /** @return false if nothing happened by then */
    private static boolean await(final SelectionKey key, final long end) throws IOException {
        final long millis = (end - System.nanoTime()) / 1_000_000;
        // 0 would mean without end
        return millis > 0 && key.selector().select(selected -> {
        }, millis) > 0;
    }

    private static boolean isComplete(final ByteBuffer request) {
        return request.position() > 0 && request.get(request.position() - 1) == '\n';
    }

    private static String answer(final int code, final String text) {
        return code + " " + text.getBytes(UTF_8).length + "\n" + text;
    }

    private String run(final ByteBuffer request) {
        final ByteArrayOutputStream text = new ByteArrayOutputStream();
        try {
            final PrintStream out = new PrintStream(text, false, UTF_8);
            final int code = commands.applyAsInt(json.readValue(UTF_8.decode(request.flip()).toString(), ARGS), out);
            out.flush();
            return answer(code, text.toString(UTF_8));
        } catch (final Throwable e) {
            // the message may hold anything
            LOG.warn("An operator command failed: {}", e.getClass().getSimpleName());
            return answer(1, "The command failed\n");
        }
    }
}
