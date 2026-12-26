package com.labs64.netlicensing.gateway.out;

import java.net.URI;
import java.net.http.HttpRequest;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.ScalarNode;

import com.labs64.netlicensing.gateway.mapping.Expression;
import com.labs64.netlicensing.gateway.mapping.YamlFileParser;

/** Reads a target file and rejects anything it does not fully understand. */
public final class TargetLoader {

    /** What expressions see. */
    static final String CHANGE = "change";

    private static final Set<String> TYPES = Set.of("license.created", "license.deactivated", "attention.needed");
    /** Those that the Gateway sets itself, or that change how a request is read. */
    private static final Set<String> RESERVED_HEADERS = Set.of("content-type", "transfer-encoding",
            YamlTarget.ID_HEADER, YamlTarget.TIMESTAMP_HEADER, YamlTarget.SIGNATURE_HEADER);
    /** The HTTP client drops these without a word. */
    private static final String PROXY_HEADERS = "proxy-";

    public TargetFile load(final String yaml, final String fileName) {
        return new Parser(fileName).target(yaml);
    }

    private static final class Parser extends YamlFileParser {

        Parser(final String file) {
            super(file);
        }

        TargetFile target(final String yaml) {
            final Node root = root(yaml);
            final Map<String, Node> top = object(root, "target", "target", "auth", "on");
            final String name = name(top, root, "target");
            final String authHeader = top.containsKey("auth") ? authHeader(top.get("auth")) : null;
            final Map<String, TargetFile.Rule> on = new LinkedHashMap<>();
            entries(required(top, root, "on"), "on").forEach((type, node) -> {
                if (!TYPES.contains(type)) {
                    throw error(node, "unknown change " + type);
                }
                on.put(type, rule(node, type));
            });
            return new TargetFile(name, authHeader, on);
        }

        /** @return null for signed messages */
        private String authHeader(final Node node) {
            if (node instanceof ScalarNode) {
                choice(node, Map.of("standard-webhooks", true));
                return null;
            }
            final Map<String, Node> fields = object(node, "auth", "type", "header");
            choice(required(fields, node, "type"), Map.of("header", true));
            final Node header = required(fields, node, "header");
            if (!canCarryTheSecret(text(header))) {
                throw error(header, "'" + text(header) + "' cannot be used for the secret");
            }
            return text(header);
        }

        private static boolean canCarryTheSecret(final String header) {
            final String name = header.toLowerCase(Locale.ROOT);
            if (RESERVED_HEADERS.contains(name) || name.startsWith(PROXY_HEADERS)) {
                return false;
            }
            try {
                HttpRequest.newBuilder(URI.create("http://localhost")).header(header, "x");
                return true;
            } catch (final IllegalArgumentException e) {
                return false;
            }
        }

        private TargetFile.Rule rule(final Node node, final String type) {
            final Set<String> scope = Set.of(CHANGE);
            final Map<String, Node> fields = object(node, type, "when", "send");
            Map<String, Expression> send = null;
            if (fields.containsKey("send")) {
                send = new LinkedHashMap<>();
                for (final Map.Entry<String, Node> field : entries(fields.get("send"), "send").entrySet()) {
                    send.put(field.getKey(), expression(field.getValue(), scope));
                }
            }
            return new TargetFile.Rule(optional(fields, "when", scope), send);
        }
    }
}
