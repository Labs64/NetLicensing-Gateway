package com.labs64.netlicensing.gateway.config;

import static com.labs64.netlicensing.gateway.config.SourceRegistry.hasText;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

import com.labs64.netlicensing.gateway.licensing.Account;
import com.labs64.netlicensing.gateway.mapping.MappingException;

/** The NetLicensing account of each source: its own key and URL, otherwise the global ones. */
@Component
public class Accounts {

    /** Scheme, authority and the rest. Not {@code java.net.URI}, which finds no host in a name with an underscore. */
    private static final Pattern URL = Pattern.compile("([A-Za-z][A-Za-z0-9+.-]*)://([^/?#]*)(.*)");

    private final GatewayProperties properties;

    public Accounts(final GatewayProperties properties) {
        this.properties = properties;
    }

    /**
     * A source counts as configured if it has a product number or a secret: the shipped sources always have an entry,
     * with blank values when they are not used.
     *
     * @throws IllegalStateException if the source is not configured, or has no key or URL to use
     */
    public Account of(final String source) {
        final Map<String, GatewayProperties.Source> sources = properties.sources();
        final GatewayProperties.Source settings = sources == null ? null : sources.get(source);
        if (settings != null && isConfigured(settings)) {
            final Account account = account(settings, properties.netlicensing());
            if (hasText(account.baseUrl()) && hasText(account.apiKey())) {
                return account;
            }
        }
        throw new IllegalStateException("source not configured");
    }

    /**
     * Whether a license of one source can be one of the other. The keys say nothing about that, as a vendor can have
     * several. If a source is not configured, nobody knows.
     */
    public boolean mayShareLicenses(final String source, final String other) {
        try {
            return url(source).equals(url(other));
        } catch (final IllegalStateException e) {
            return true;
        }
    }

    /** The base URL in one spelling: scheme and host have no case, a default port means the same as none. */
    private String url(final String source) {
        final String url = of(source).baseUrl().strip().replaceAll("/+$", "");
        final Matcher parts = URL.matcher(url);
        if (!parts.matches()) {
            return url;
        }
        final String scheme = parts.group(1).toLowerCase(Locale.ROOT);
        String authority = parts.group(2).toLowerCase(Locale.ROOT);
        final String defaultPort = "https".equals(scheme) ? ":443" : "http".equals(scheme) ? ":80" : null;
        if (defaultPort != null && authority.endsWith(defaultPort)) {
            authority = authority.substring(0, authority.length() - defaultPort.length());
        }
        return scheme + "://" + authority + parts.group(3);
    }

    /** Whether no other configured source may share its licenses. */
    public boolean isAlone(final String source) {
        return properties.sources().entrySet().stream()
                .filter(other -> !other.getKey().equals(source) && isConfigured(other.getValue()))
                .noneMatch(other -> mayShareLicenses(source, other.getKey()));
    }

    private static boolean isConfigured(final GatewayProperties.Source settings) {
        return hasText(settings.productNumber()) || hasText(settings.secret());
    }

    /** The license template that the source maps the product to; empty if it has no product map or not this product. */
    public Optional<String> template(final String source, final String product) {
        final GatewayProperties.Source settings = properties.sources().get(source);
        try {
            return settings == null ? Optional.empty()
                    : Optional.ofNullable(SourceRegistry.parseProducts(source, settings.products()).get(product));
        } catch (final MappingException e) {
            // a source written in Java can have a format of its own
            return Optional.empty();
        }
    }

    /** Its values are blank or null if neither the source nor the deployment has them. */
    static Account account(final GatewayProperties.Source source, final GatewayProperties.Netlicensing global) {
        return new Account(first(source.baseUrl(), global == null ? null : global.baseUrl()),
                first(source.apiKey(), global == null ? null : global.apiKey()));
    }

    private static String first(final String preferred, final String fallback) {
        return hasText(preferred) ? preferred : fallback;
    }
}
