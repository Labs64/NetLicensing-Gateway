package com.labs64.netlicensing.gateway.ops;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import tools.jackson.core.io.JsonStringEncoder;

/**
 * {@code ops <command...>}: has the running Gateway of this container run a command, as only one process can open the
 * built-in database. Starts nothing but this class.
 */
public final class OpsClient {

    /** The same as in {@code application.yml}. */
    static final String DEFAULT_SOCKET = "/tmp/gateway.sock";
    private static final Duration PATIENCE = Duration.ofSeconds(30);
    private static final int NO_ANSWER = 2;
    /** The exit code and the length of the text in bytes. */
    private static final Pattern FIRST_LINE = Pattern.compile("(\\d{1,3}) (\\d{1,9})");
    private static final int LONGEST_FIRST_LINE = 13;

    private record Answer(int code, String text) {

        static Answer none(final String why) {
            return new Answer(NO_ANSWER, why + System.lineSeparator());
        }
    }

    private OpsClient() {
    }

    /** @param args without the leading {@code ops} */
    public static int run(final List<String> args, final PrintStream out) {
        return run(args, socket(System.getenv("GATEWAY_OPS_SOCKET")), PATIENCE, out);
    }

    /** @param setting blank or null for the default */
    static Path socket(final String setting) {
        return Path.of(setting == null || setting.isBlank() ? DEFAULT_SOCKET : setting);
    }

    /** @param patience how long to wait for the answer; a Gateway that hangs still accepts connections */
    static int run(final List<String> args, final Path socket, final Duration patience, final PrintStream out) {
        final Answer answer = ask(args, socket, patience);
        out.print(answer.text());
        out.flush();
        return answer.code();
    }

    private static Answer ask(final List<String> args, final Path socket, final Duration patience) {
        final FutureTask<Answer> exchange = new FutureTask<>(() -> exchange(args, socket));
        Thread.ofPlatform().daemon().start(exchange);
        try {
            return exchange.get(patience.toMillis(), TimeUnit.MILLISECONDS);
        } catch (final TimeoutException e) {
            // closes the connection
            exchange.cancel(true);
            return Answer.none("The Gateway did not answer in time. The command may still be carried out.");
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return Answer.none("Interrupted");
        } catch (final ExecutionException e) {
            return Answer.none("The command failed: " + e.getCause().getClass().getSimpleName());
        }
    }

    private static Answer exchange(final List<String> args, final Path socket) {
        try (SocketChannel channel = SocketChannel.open(UnixDomainSocketAddress.of(socket))) {
            return exchange(args, socket, channel);
        } catch (final IOException e) {
            return Answer.none("The Gateway is not running here");
        }
    }

    private static Answer exchange(final List<String> args, final Path socket, final SocketChannel channel) {
        try {
            final ByteBuffer request = StandardCharsets.UTF_8.encode(json(args) + "\n");
            while (request.hasRemaining()) {
                channel.write(request);
            }
            final InputStream in = Channels.newInputStream(channel);
            final String start = firstLine(in);
            final Matcher line = FIRST_LINE.matcher(start.stripTrailing());
            if (start.endsWith("\n") && line.matches()) {
                final int length = Integer.parseInt(line.group(2));
                final byte[] text = in.readNBytes(length);
                if (text.length == length) {
                    return new Answer(Integer.parseInt(line.group(1)), new String(text, StandardCharsets.UTF_8));
                }
            } else if (!start.matches("[0-9 ]*")) {
                return Answer.none("What answers at " + socket + " is not a Gateway of this version");
            }
        } catch (final IOException e) {
            // cut off as well
        }
        return Answer.none("The Gateway gave no complete answer. The command may have been carried out.");
    }

    /** @return with its end, unless the answer ends before or the line is longer than that of a Gateway */
    private static String firstLine(final InputStream in) throws IOException {
        final StringBuilder line = new StringBuilder();
        while (line.length() <= LONGEST_FIRST_LINE && line.indexOf("\n") < 0) {
            final int next = in.read();
            if (next < 0) {
                break;
            }
            line.append((char) next);
        }
        return line.toString();
    }

    /** Without a mapper, which would take longer to start than the rest. */
    private static String json(final List<String> args) {
        return "[" + String.join(",", args.stream()
                .map(arg -> "\"" + new String(JsonStringEncoder.getInstance().quoteAsCharArray(arg)) + "\"")
                .toList()) + "]";
    }
}
