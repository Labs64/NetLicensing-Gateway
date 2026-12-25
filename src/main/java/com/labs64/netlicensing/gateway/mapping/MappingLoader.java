package com.labs64.netlicensing.gateway.mapping;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;

/** Reads a mapping file and rejects anything it does not fully understand. */
public final class MappingLoader {

    private static final Logger LOG = LoggerFactory.getLogger(MappingLoader.class);
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]*");
    private static final Pattern VARIABLE = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Set<String> OPERATIONS = Set.of("forEach", "claim", "licensee.ensure",
            "licensee.setProperty", "licensee.link", "license.create", "license.deactivate");

    public Mapping load(final String yaml, final String fileName) {
        final Node root;
        try {
            root = new Yaml(new SafeConstructor(new LoaderOptions())).compose(new StringReader(yaml));
        } catch (final YAMLException e) {
            throw new MappingException(fileName + ": invalid YAML: " + e.getMessage());
        }
        return new Parser(fileName).mapping(root);
    }

    private static final class Parser {

        private final String file;

        Parser(final String file) {
            this.file = file;
        }

        Mapping mapping(final Node root) {
            final Map<String, Node> top = object(root, "mapping", "source", "verify", "input", "events", "ack", "on");
            final String source = text(required(top, root, "source"));
            if (!NAME.matcher(source).matches()) {
                throw error(top.get("source"), "source must match " + NAME.pattern());
            }
            final Verify verify = verify(required(top, root, "verify"));
            final InputFormat input = top.containsKey("input")
                    ? choice(top.get("input"), Map.of("json", InputFormat.JSON, "form", InputFormat.FORM))
                    : InputFormat.JSON;
            final Events events = events(required(top, root, "events"));
            if (top.containsKey("ack")) {
                choice(top.get("ack"), Map.of("all-or-nothing", true, "processed-ids", true));
                LOG.warn("{}: ack has no effect since 3.1 and can be removed", at(top.get("ack")));
            }
            final Map<String, List<Step>> on = new LinkedHashMap<>();
            entries(required(top, root, "on"), "on").forEach(
                    (type, node) -> on.put(type, steps(node, Set.of("event", "config"))));
            return new Mapping(source, verify, input, events, on);
        }

        private Verify verify(final Node node) {
            final Map<String, Node> fields = object(node, "verify", "type", "header", "encoding");
            final VerifyType type = choice(required(fields, node, "type"), Map.of("hmac-sha256",
                    VerifyType.HMAC_SHA256, "token", VerifyType.TOKEN, "standard-webhooks",
                    VerifyType.STANDARD_WEBHOOKS));
            if (type == VerifyType.STANDARD_WEBHOOKS) {
                allow(node, fields, "verify", "type");
                return new Verify(type, null, null);
            }
            final Encoding encoding = type == VerifyType.HMAC_SHA256
                    ? choice(required(fields, node, "encoding"), Map.of("base64", Encoding.BASE64, "hex", Encoding.HEX))
                    : null;
            return new Verify(type, text(required(fields, node, "header")), encoding);
        }

        private Events events(final Node node) {
            final Map<String, Node> fields = object(node, "events", "each", "id", "type", "skip");
            final Set<String> perEvent = Set.of("event", "config");
            return new Events(
                    optional(fields, "each", Set.of("body", "config")),
                    expression(required(fields, node, "id"), perEvent),
                    expression(required(fields, node, "type"), perEvent),
                    optional(fields, "skip", perEvent));
        }

        private List<Step> steps(final Node node, final Set<String> outer) {
            if (!(node instanceof SequenceNode sequence)) {
                throw error(node, "expected a list of steps");
            }
            final Set<String> scope = new HashSet<>(outer);
            final List<Step> steps = new ArrayList<>();
            for (final Node item : sequence.getValue()) {
                final Step step = step(item, scope);
                if (step instanceof Step.Claim claim) {
                    scope.add(claim.as());
                }
                steps.add(step);
            }
            return List.copyOf(steps);
        }

        private Step step(final Node node, final Set<String> scope) {
            final Map<String, Node> fields = entries(node, "step");
            if (fields.containsKey("licensee.read")) {
                throw error(node, "licensee.read was removed in 3.1, use claim");
            }
            final List<String> operations = fields.keySet().stream().filter(OPERATIONS::contains).toList();
            if (operations.size() > 1) {
                throw error(node, "a step has exactly one operation, found " + operations);
            }
            if (operations.isEmpty()) {
                throw error(node, "unknown operation in " + fields.keySet());
            }
            final String operation = operations.getFirst();
            final Expression when = optional(fields, "when", scope);
            if ("forEach".equals(operation)) {
                return forEach(node, fields, when, scope);
            }
            allow(node, fields, operation, operation, "when");
            final Node arguments = fields.get(operation);
            return switch (operation) {
                case "claim" -> {
                    final Map<String, Node> args = object(arguments, operation, "key", "by", "as");
                    yield new Step.Claim(when, expression(required(args, arguments, "key"), scope),
                            expression(required(args, arguments, "by"), scope),
                            variable(required(args, arguments, "as")));
                }
                case "licensee.ensure" -> {
                    final Map<String, Node> args = object(arguments, operation, "number", "alias", "properties");
                    yield new Step.EnsureLicensee(when, expression(required(args, arguments, "number"), scope),
                            optional(args, "alias", scope), properties(args, scope));
                }
                case "licensee.setProperty" -> {
                    final Map<String, Node> args = object(arguments, operation, "number", "name", "value");
                    yield new Step.SetLicenseeProperty(when, expression(required(args, arguments, "number"), scope),
                            expression(required(args, arguments, "name"), scope),
                            expression(required(args, arguments, "value"), scope));
                }
                case "licensee.link" -> {
                    final Map<String, Node> args = object(arguments, operation, "number", "system", "id");
                    yield new Step.LinkLicensee(when, expression(required(args, arguments, "number"), scope),
                            expression(required(args, arguments, "system"), scope),
                            expression(required(args, arguments, "id"), scope));
                }
                case "license.create" -> {
                    final Map<String, Node> args = object(arguments, operation, "licensee", "number", "product",
                            "quantity", "properties");
                    yield new Step.CreateLicense(when, expression(required(args, arguments, "licensee"), scope),
                            expression(required(args, arguments, "number"), scope),
                            expression(required(args, arguments, "product"), scope),
                            optional(args, "quantity", scope), properties(args, scope));
                }
                default -> deactivate(arguments, when, scope);
            };
        }

        private Step forEach(final Node node, final Map<String, Node> fields, final Expression when,
                final Set<String> scope) {
            allow(node, fields, "forEach", "forEach", "as", "do", "requireMatch", "when");
            final String as = variable(required(fields, node, "as"));
            final Set<String> inner = new HashSet<>(scope);
            inner.add(as);
            final boolean requireMatch = fields.containsKey("requireMatch")
                    && choice(fields.get("requireMatch"), Map.of("true", true, "false", false));
            return new Step.ForEach(when, expression(fields.get("forEach"), scope), as,
                    steps(required(fields, node, "do"), inner), requireMatch);
        }

        private Step deactivate(final Node arguments, final Expression when, final Set<String> scope) {
            final Map<String, Node> args = object(arguments, "license.deactivate", "number", "product", "units",
                    "reason", "onMissing");
            Expression units = null;
            boolean all = false;
            if (args.containsKey("units")) {
                all = "all".equals(text(args.get("units")));
                units = all
                        ? ExpressionCompiler.compile("\"all\"", Set.of(), at(args.get("units")))
                        : expression(args.get("units"), scope);
            }
            final Expression reason = optional(args, "reason", scope);
            if (units != null && !all && reason == null) {
                throw error(arguments, "units needs a reason, so that a repeated event deactivates nothing more");
            }
            final OnMissing onMissing = args.containsKey("onMissing")
                    ? choice(args.get("onMissing"), Map.of("fail", OnMissing.FAIL, "skip", OnMissing.SKIP))
                    : OnMissing.FAIL;
            return new Step.DeactivateLicense(when, expression(required(args, arguments, "number"), scope),
                    optional(args, "product", scope), units, reason, onMissing);
        }

        private Map<String, Expression> properties(final Map<String, Node> args, final Set<String> scope) {
            final Map<String, Expression> properties = new LinkedHashMap<>();
            if (args.containsKey("properties")) {
                entries(args.get("properties"), "properties")
                        .forEach((name, value) -> properties.put(name, expression(value, scope)));
            }
            return properties;
        }

        private Expression optional(final Map<String, Node> fields, final String name, final Set<String> scope) {
            return fields.containsKey(name) ? expression(fields.get(name), scope) : null;
        }

        private Expression expression(final Node node, final Set<String> scope) {
            return ExpressionCompiler.compile(text(node), scope, at(node));
        }

        private String variable(final Node node) {
            final String name = text(node);
            if (!VARIABLE.matcher(name).matches() || "event".equals(name) || "config".equals(name)) {
                throw error(node, "not a usable variable name: " + name);
            }
            return name;
        }

        private <T> T choice(final Node node, final Map<String, T> choices) {
            final T value = choices.get(text(node));
            if (value == null) {
                throw error(node, "'" + text(node) + "' is not one of " + choices.keySet());
            }
            return value;
        }

        private String text(final Node node) {
            if (node instanceof ScalarNode scalar) {
                return scalar.getValue();
            }
            throw error(node, "expected a value");
        }

        private Map<String, Node> entries(final Node node, final String what) {
            if (!(node instanceof MappingNode mapping)) {
                throw error(node, what + " must be a map");
            }
            final Map<String, Node> entries = new LinkedHashMap<>();
            mapping.getValue().forEach(tuple -> {
                if (entries.put(text(tuple.getKeyNode()), tuple.getValueNode()) != null) {
                    throw error(tuple.getKeyNode(), "duplicate key " + text(tuple.getKeyNode()));
                }
            });
            return entries;
        }

        private Map<String, Node> object(final Node node, final String what, final String... allowed) {
            final Map<String, Node> entries = entries(node, what);
            allow(node, entries, what, allowed);
            return entries;
        }

        private void allow(final Node node, final Map<String, Node> entries, final String what,
                final String... allowed) {
            final Set<String> unknown = new HashSet<>(entries.keySet());
            List.of(allowed).forEach(unknown::remove);
            if (!unknown.isEmpty()) {
                throw error(node, "unknown key in " + what + ": " + unknown);
            }
        }

        private Node required(final Map<String, Node> fields, final Node parent, final String name) {
            final Node node = fields.get(name);
            if (node == null) {
                throw error(parent, "missing " + name);
            }
            return node;
        }

        private String at(final Node node) {
            return node == null ? file : file + ":" + (node.getStartMark().getLine() + 1);
        }

        private MappingException error(final Node node, final String message) {
            return new MappingException(at(node) + ": " + message);
        }
    }
}
