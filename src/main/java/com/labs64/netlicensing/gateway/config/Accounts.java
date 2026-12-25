package com.labs64.netlicensing.gateway.config;

import static com.labs64.netlicensing.gateway.config.SourceRegistry.hasText;

import java.util.Map;

import org.springframework.stereotype.Component;

import com.labs64.netlicensing.gateway.licensing.Account;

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

    /** Its values are blank or null if neither the source nor the deployment has them. */
    static Account account(final GatewayProperties.Source source, final GatewayProperties.Netlicensing global) {
        return new Account(first(source.baseUrl(), global == null ? null : global.baseUrl()),
                first(source.apiKey(), global == null ? null : global.apiKey()));
    }

    private static String first(final String preferred, final String fallback) {
        return hasText(preferred) ? preferred : fallback;
    }
}
