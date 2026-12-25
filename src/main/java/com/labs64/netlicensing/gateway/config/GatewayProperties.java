package com.labs64.netlicensing.gateway.config;

import java.util.List;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("gateway")
public record GatewayProperties(Netlicensing netlicensing, String mappingsDir, Map<String, Source> sources,
        Map<String, Target> targets) {

    public record Netlicensing(String baseUrl, String apiKey) {
    }

    public record Source(String secret, String productNumber, String products, List<String> ignoredProducts,
            Boolean acceptTestEvents, String apiKey, String baseUrl) {
    }

    public record Target(String url, String secret) {
    }
}
