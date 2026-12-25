package com.labs64.netlicensing.gateway.config;

import static com.labs64.netlicensing.gateway.config.SourceRegistry.hasText;

import java.util.Map;
import java.util.Optional;

import org.springframework.stereotype.Component;

import com.labs64.netlicensing.gateway.licensing.Account;
import com.labs64.netlicensing.gateway.mapping.MappingException;

/** The NetLicensing account of each source: its own key and URL, otherwise the global ones. */
@Component
public class Accounts {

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
        if (settings != null && (hasText(settings.productNumber()) || hasText(settings.secret()))) {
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

    private String url(final String source) {
        return of(source).baseUrl().strip().replaceAll("/+$", "");
    }

    /** Whether no other source that is enabled may share its licenses. */
    public boolean isAlone(final String source) {
        return properties.sources().entrySet().stream()
                .filter(other -> !other.getKey().equals(source) && hasText(other.getValue().secret()))
                .noneMatch(other -> mayShareLicenses(source, other.getKey()));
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
