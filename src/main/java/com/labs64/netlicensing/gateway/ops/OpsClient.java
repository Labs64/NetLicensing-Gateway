package com.labs64.netlicensing.gateway.ops;

import java.io.IOException;
import java.io.PrintStream;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import tools.jackson.core.io.JsonStringEncoder;

/**
 * {@code ops <command...>}: has the running Gateway of this container run a command, as only one process can open the
 * built-in database. Starts nothing but this class.
 */
public final class OpsClient {

    /** The same as in {@code application.yml}. */
    static final String DEFAULT_SOCKET = "/tmp/gateway.sock";
    private static final int NOT_RUNNING = 2;

    private OpsClient() {
    }

    /** @param args without the leading {@code ops} */
    public static int run(final List<String> args, final PrintStream out) {
        final String socket = System.getenv("GATEWAY_OPS_SOCKET");
        return run(args, Path.of(socket == null || socket.isBlank() ? DEFAULT_SOCKET : socket), out);
    }

    static int run(final List<String> args, final Path socket, final PrintStream out) {
        try (SocketChannel channel = SocketChannel.open(UnixDomainSocketAddress.of(socket))) {
            return exchange(args, channel, out);
        } catch (final IOException e) {
            out.println("The Gateway is not running here");
            return NOT_RUNNING;
        }
    }

    private static int exchange(final List<String> args, final SocketChannel channel, final PrintStream out) {
        String answer = "";
        try {
            final ByteBuffer request = StandardCharsets.UTF_8.encode(json(args) + "\n");
            while (request.hasRemaining()) {
                channel.write(request);
            }
            answer = new String(Channels.newInputStream(channel).readAllBytes(), StandardCharsets.UTF_8);
        } catch (final IOException e) {
            // no answer either
        }
        final int end = answer.indexOf('\n');
        if (end < 0) {
            out.println("The Gateway did not answer");
            return NOT_RUNNING;
        }
        out.print(answer.substring(end + 1));
        out.flush();
        return Integer.parseInt(answer.substring(0, end));
    }

    /** Without a mapper, which would take longer to start than the rest. */
    private static String json(final List<String> args) {
        return "[" + String.join(",", args.stream()
                .map(arg -> "\"" + new String(JsonStringEncoder.getInstance().quoteAsCharArray(arg)) + "\"")
                .toList()) + "]";
    }
}
