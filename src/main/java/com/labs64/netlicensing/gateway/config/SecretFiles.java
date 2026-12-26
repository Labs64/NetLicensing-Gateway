package com.labs64.netlicensing.gateway.config;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.commons.logging.Log;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import com.labs64.netlicensing.gateway.support.SafeLog;

/**
 * Settings from environment variables and from files, as Docker and Kubernetes provide secrets: a file named like a
 * variable sets it, unless the variable is there. Spring's own config tree does not take such names for what is only
 * bound by its name, such as {@code GATEWAY_TARGETS_MYCRM_URL}. Values from both are taken as they are, blank ones mean
 * the default. Neither messages nor the log show a value.
 */
public class SecretFiles implements EnvironmentPostProcessor {

    static final Path DIRECTORY = Path.of("/run/secrets");
    private static final String VARIABLES = StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME;
    /** Spring treats a source as environment variables if its name ends like this. */
    private static final String SOURCE = "secretFiles-" + VARIABLES;
    /** How a file has to be named. */
    private static final Pattern VARIABLE = Pattern.compile("[A-Z][A-Z0-9_]*");
    /** The start of a placeholder up to its brace. */
    private static final Pattern DOLLAR = Pattern.compile("\\\\*\\$(?=\\{)");
    /** The source that resolves what {@link #literal} puts there instead. */
    private static final String DOLLARS = "literal.dollar-";
    private static final Pattern LAST_NEWLINE = Pattern.compile("\\r?\\n\\z");

    private final Log log;
    private final Path directory;
    private final Map<String, Object> dollars = new HashMap<>();

    public SecretFiles(final DeferredLogFactory logs) {
        this(logs, DIRECTORY);
    }

    SecretFiles(final DeferredLogFactory logs, final Path directory) {
        this.log = logs.getLog(SecretFiles.class);
        this.directory = directory;
    }

    /** @throws IllegalStateException if a file cannot be read; the message names it */
    @Override
    public void postProcessEnvironment(final ConfigurableEnvironment environment,
            final SpringApplication application) {
        final Map<String, Object> variables = variables(environment);
        final Map<String, Object> files = Files.isDirectory(directory) ? read() : new TreeMap<>();
        // also a blank variable wins
        files.keySet().removeAll(variables.keySet());
        variables.values().removeIf(value -> value.toString().isBlank());

        final MutablePropertySources sources = environment.getPropertySources();
        sources.replace(VARIABLES, new SystemEnvironmentPropertySource(VARIABLES, variables));
        if (!files.isEmpty()) {
            log.info("Settings from files in " + directory + ": " + files.keySet());
            sources.addAfter(VARIABLES, new SystemEnvironmentPropertySource(SOURCE, files));
        }
        // before every other source, so that none of them can have a different answer
        sources.addFirst(new MapPropertySource(DOLLARS, dollars));
    }

    private Map<String, Object> variables(final ConfigurableEnvironment environment) {
        final Map<String, Object> values = new HashMap<>();
        if (environment.getPropertySources().get(VARIABLES) instanceof MapPropertySource source) {
            source.getSource().forEach((name, value) -> values.put(name, literal(value.toString())));
        }
        return values;
    }

    private Map<String, Object> read() {
        final Map<String, Object> values = new TreeMap<>();
        final Set<String> ignored = new TreeSet<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, Files::isRegularFile)) {
            for (final Path file : files) {
                final String name = file.getFileName().toString();
                if (!VARIABLE.matcher(name).matches()) {
                    ignored.add(SafeLog.mask(name));
                    continue;
                }
                final String content = content(file);
                if (!content.isBlank()) {
                    values.put(name, literal(LAST_NEWLINE.matcher(content).replaceFirst("")));
                }
            }
        } catch (final IOException e) {
            throw new IllegalStateException("Cannot read the directory " + directory, e);
        }
        if (!ignored.isEmpty()) {
            log.info("Ignored files in " + directory + ", as the name of a setting has only capitals, digits and _: "
                    + ignored);
        }
        return values;
    }

    /**
     * Keeps Spring from replacing what looks like a placeholder, and from showing the value if it cannot: each dollar
     * sign before a brace becomes a placeholder of our own that stands for it, together with the backslashes before it,
     * which would escape that placeholder. An escape character would not do, as it stays where the brace is never
     * closed.
     */
    private String literal(final String value) {
        return DOLLAR.matcher(value).replaceAll(start -> {
            final String name = DOLLARS + start.group().length();
            dollars.put(name, start.group());
            return Matcher.quoteReplacement("${" + name + "}");
        });
    }

    private static String content(final Path file) {
        try {
            return Files.readString(file);
        } catch (final CharacterCodingException e) {
            throw new IllegalStateException(file + " is not UTF-8 text", e);
        } catch (final IOException e) {
            throw new IllegalStateException("Cannot read " + file + ". The user of the Gateway, 10001 in the "
                    + "image, needs the right to read it.", e);
        }
    }
}
