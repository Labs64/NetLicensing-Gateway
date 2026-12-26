package com.labs64.netlicensing.gateway.config;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import com.labs64.netlicensing.gateway.mapping.MappingException;
import com.labs64.netlicensing.gateway.mapping.YamlFileParser;

/**
 * The files of one kind: those shipped with the Gateway and those of this deployment, which replace a shipped one of the
 * same name. A deployment keeps its source and target files in one directory; the key at the top level tells them apart.
 *
 * @param <T> what a file is loaded as
 */
public final class MappingFiles<T> {

    private static final Log LOG = LogFactory.getLog(MappingFiles.class);
    private static final String SOURCE = "source";
    private static final String TARGET = "target";

    private final String kind;
    private final BiFunction<String, String, T> loader;
    private final Function<T, String> name;

    private MappingFiles(final String kind, final BiFunction<String, String, T> loader,
            final Function<T, String> name) {
        this.kind = kind;
        this.loader = loader;
        this.name = name;
    }

    /** @param loader takes the text and the name of a file */
    public static <T> MappingFiles<T> sources(final BiFunction<String, String, T> loader,
            final Function<T, String> name) {
        return new MappingFiles<>(SOURCE, loader, name);
    }

    /** @param loader takes the text and the name of a file */
    public static <T> MappingFiles<T> targets(final BiFunction<String, String, T> loader,
            final Function<T, String> name) {
        return new MappingFiles<>(TARGET, loader, name);
    }

    /** @param directory of this deployment; may be blank */
    public Map<String, T> load(final String builtinPattern, final String directory) {
        final Map<String, T> files = builtin(builtinPattern);
        files.putAll(external(directory));
        return files;
    }

    private Map<String, T> builtin(final String pattern) {
        final Map<String, T> files = new LinkedHashMap<>();
        try {
            for (final Resource resource : new PathMatchingResourcePatternResolver().getResources(pattern)) {
                try (InputStream stream = resource.getInputStream()) {
                    add(files, new String(stream.readAllBytes(), StandardCharsets.UTF_8), resource.getFilename());
                }
            }
        } catch (final FileNotFoundException e) {
            LOG.debug("No built-in mappings at " + pattern);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        return files;
    }

    private Map<String, T> external(final String directory) {
        final Map<String, T> files = new LinkedHashMap<>();
        if (directory == null || directory.isBlank()) {
            return files;
        }
        try (DirectoryStream<Path> paths = Files.newDirectoryStream(Path.of(directory), "*.{yaml,yml}")) {
            for (final Path path : paths) {
                final String yaml = Files.readString(path);
                final String file = path.getFileName().toString();
                if (isOfThisKind(yaml, file)) {
                    add(files, yaml, file);
                }
            }
        } catch (final IOException e) {
            throw new MappingException("cannot read mappings directory " + directory);
        }
        return files;
    }

    private boolean isOfThisKind(final String yaml, final String file) {
        final Set<String> keys = YamlFileParser.topLevel(yaml, file);
        if (keys.contains(SOURCE) == keys.contains(TARGET)) {
            throw new MappingException(file + ": needs either source or target at the top level");
        }
        return keys.contains(kind);
    }

    private void add(final Map<String, T> files, final String yaml, final String file) {
        final T loaded = loader.apply(yaml, file);
        if (files.put(name.apply(loaded), loaded) != null) {
            throw new MappingException(file + ": " + kind + " '" + name.apply(loaded) + "' is defined twice");
        }
    }
}
