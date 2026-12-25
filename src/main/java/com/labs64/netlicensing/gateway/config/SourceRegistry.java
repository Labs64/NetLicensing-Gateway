package com.labs64.netlicensing.gateway.config;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

import com.labs64.netlicensing.gateway.licensing.Account;
import com.labs64.netlicensing.gateway.mapping.Mapping;
import com.labs64.netlicensing.gateway.mapping.MappingException;
import com.labs64.netlicensing.gateway.mapping.MappingLoader;
import com.labs64.netlicensing.gateway.mapping.VerifyType;
import com.labs64.netlicensing.gateway.support.StandardWebhooks;

/** Loads all mappings and holds those this deployment has a secret for. */
@Component
public class SourceRegistry {

    private static final Log LOG = LogFactory.getLog(SourceRegistry.class);

    private final Map<String, SourceRuntime> sources = new LinkedHashMap<>();
    private final Set<String> withoutMapping = new LinkedHashSet<>();

    @Autowired
    public SourceRegistry(final GatewayProperties properties) {
        this(properties, "classpath*:sources/*.yaml");
    }

    SourceRegistry(final GatewayProperties properties, final String builtinPattern) {
        final Map<String, Mapping> mappings = builtin(builtinPattern);
        mappings.putAll(external(properties.mappingsDir()));
        if (properties.sources() != null) {
            properties.sources().forEach((name, source) -> {
                if (!hasText(source.secret())) {
                    return;
                }
                if (mappings.containsKey(name)) {
                    sources.put(name, runtime(name, source, mappings.get(name), properties.netlicensing()));
                } else {
                    withoutMapping.add(name);
                }
            });
        }
    }

    public Optional<SourceRuntime> find(final String source) {
        return Optional.ofNullable(sources.get(source));
    }

    public Collection<SourceRuntime> enabled() {
        return Collections.unmodifiableCollection(sources.values());
    }

    /** Names with a secret but no mapping file, which only makes sense for a source written in Java. */
    public Set<String> withoutMapping() {
        return Collections.unmodifiableSet(withoutMapping);
    }

    private static SourceRuntime runtime(final String name, final GatewayProperties.Source source,
            final Mapping mapping, final GatewayProperties.Netlicensing global) {
        final Account account = Accounts.account(source, global);
        require(name, "base-url", account.baseUrl());
        require(name, "api-key", account.apiKey());
        if (mapping.verify().type() == VerifyType.STANDARD_WEBHOOKS) {
            requireSigningKey(name, source.secret());
        }
        final List<String> ignored = source.ignoredProducts() == null ? List.of() : source.ignoredProducts();
        return new SourceRuntime(mapping, source.secret(), account,
                require(name, "product-number", source.productNumber()), parseProducts(name, source.products()),
                Collections.unmodifiableSet(new LinkedHashSet<>(ignored)),
                Boolean.TRUE.equals(source.acceptTestEvents()));
    }

    private static void requireSigningKey(final String source, final String secret) {
        try {
            StandardWebhooks.key(secret);
        } catch (final IllegalArgumentException e) {
            throw new MappingException("source '" + source + "': " + e.getMessage());
        }
    }

    /** Parses {@code id=template,id=template}. */
    public static Map<String, String> parseProducts(final String name, final String value) {
        final Map<String, String> products = new LinkedHashMap<>();
        if (hasText(value)) {
            for (final String pair : value.split(",")) {
                final int split = pair.lastIndexOf('=');
                final String product = split < 0 ? "" : pair.substring(0, split).strip();
                final String template = split < 0 ? "" : pair.substring(split + 1).strip();
                if (product.isEmpty() || template.isEmpty()) {
                    throw new MappingException(
                            "source '" + name + "': products must be 'id=template,id=template'");
                }
                products.put(product, template);
            }
        }
        return Collections.unmodifiableMap(products);
    }

    private static String require(final String source, final String setting, final String value) {
        if (!hasText(value)) {
            throw new MappingException("source '" + source + "' is enabled but has no " + setting);
        }
        return value;
    }

    static boolean hasText(final String value) {
        return value != null && !value.isBlank();
    }

    private static Map<String, Mapping> builtin(final String pattern) {
        final Map<String, Mapping> mappings = new LinkedHashMap<>();
        try {
            for (final Resource resource : new PathMatchingResourcePatternResolver().getResources(pattern)) {
                try (InputStream stream = resource.getInputStream()) {
                    add(mappings, new String(stream.readAllBytes(), StandardCharsets.UTF_8), resource.getFilename());
                }
            }
        } catch (final java.io.FileNotFoundException e) {
            LOG.debug("No built-in mappings at " + pattern);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        return mappings;
    }

    private static Map<String, Mapping> external(final String directory) {
        final Map<String, Mapping> mappings = new LinkedHashMap<>();
        if (!hasText(directory)) {
            return mappings;
        }
        try (DirectoryStream<Path> files = Files.newDirectoryStream(Path.of(directory), "*.{yaml,yml}")) {
            for (final Path file : files) {
                add(mappings, Files.readString(file), file.getFileName().toString());
            }
        } catch (final IOException e) {
            throw new MappingException("cannot read mappings directory " + directory);
        }
        return mappings;
    }

    private static void add(final Map<String, Mapping> mappings, final String yaml, final String file) {
        final Mapping mapping = new MappingLoader().load(yaml, file);
        if (mappings.put(mapping.source(), mapping) != null) {
            throw new MappingException(file + ": source '" + mapping.source() + "' is defined twice");
        }
    }
}
