package com.labs64.netlicensing.gateway.out;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Clock;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.labs64.netlicensing.gateway.config.GatewayProperties;
import com.labs64.netlicensing.gateway.config.MappingFiles;
import com.labs64.netlicensing.gateway.mapping.MappingException;
import com.labs64.netlicensing.gateway.support.StandardWebhooks;

/**
 * All targets of this deployment: the files that have an address and a secret, and those written in Java. No message
 * shows an address, as it may hold a key.
 */
@Component
public class Targets {

    private static final Logger LOG = LoggerFactory.getLogger(Targets.class);
    private static final String BUILTIN = "classpath*:targets/*.yaml";
    private static final Pattern HEADER_VALUE = Pattern.compile("[\\x20-\\x7E]+");
    private static final int HIGHEST_PORT = 65535;

    private final Map<String, ChangeTarget> targets = new LinkedHashMap<>();

    @Autowired
    public Targets(final GatewayProperties properties, final ObjectProvider<ChangeTarget> beans) {
        this(properties, beans.orderedStream().toList());
    }

    Targets(final GatewayProperties properties, final List<ChangeTarget> beans) {
        final Map<String, TargetFile> files = MappingFiles.targets(new TargetLoader()::load, TargetFile::name)
                .load(BUILTIN, properties.mappingsDir());
        for (final ChangeTarget bean : beans) {
            // also if the file is not in use: nobody could tell which of the two is meant
            if (files.containsKey(bean.name()) || targets.put(bean.name(), bean) != null) {
                throw new MappingException("target '" + bean.name() + "' is defined twice");
            }
        }
        if (properties.targets() != null) {
            properties.targets().forEach((name, settings) -> {
                if (!targets.containsKey(name) && (hasText(settings.url()) || hasText(settings.secret()))) {
                    targets.put(name, target(name, files.get(name), settings));
                }
            });
        }
        LOG.info("Enabled targets: {}", targets.keySet());
    }

    public Collection<ChangeTarget> all() {
        return Collections.unmodifiableCollection(targets.values());
    }

    public Optional<ChangeTarget> find(final String name) {
        return Optional.ofNullable(targets.get(name));
    }

    private static ChangeTarget target(final String name, final TargetFile file,
            final GatewayProperties.Target settings) {
        if (file == null) {
            throw new MappingException("target '" + name + "' has settings but no file");
        }
        if (!hasText(settings.secret())) {
            throw new MappingException("target '" + name + "' has a url but no secret");
        }
        if (!hasText(settings.url())) {
            throw new MappingException("target '" + name + "' has a secret but no url");
        }
        final URI url = url(name, settings.url());
        requireUsable(name, file, settings.secret());
        if ("http".equalsIgnoreCase(url.getScheme())) {
            LOG.warn("target '{}' is called with plain http: anybody on the way can read what is sent", name);
        }
        return new YamlTarget(file, url, settings.secret(), Clock.systemUTC(), ChangeTarget.TIMEOUT);
    }

    private static URI url(final String name, final String value) {
        try {
            final URI url = new URI(value);
            if (("http".equalsIgnoreCase(url.getScheme()) || "https".equalsIgnoreCase(url.getScheme()))
                    && url.getHost() != null && url.getRawUserInfo() == null && url.getPort() <= HIGHEST_PORT) {
                return url;
            }
        } catch (final URISyntaxException e) {
            // reported below, as the message holds the value
        }
        throw new MappingException("target '" + name
                + "': url must be an absolute http or https address with a host and without a user name");
    }

    private static void requireUsable(final String name, final TargetFile file, final String secret) {
        if (file.authHeader() != null) {
            if (!HEADER_VALUE.matcher(secret).matches()) {
                throw new MappingException("target '" + name + "': the secret cannot be sent in a header");
            }
            return;
        }
        try {
            StandardWebhooks.key(secret);
        } catch (final IllegalArgumentException e) {
            throw new MappingException("target '" + name + "': " + e.getMessage());
        }
    }

    private static boolean hasText(final String value) {
        return value != null && !value.isBlank();
    }
}
