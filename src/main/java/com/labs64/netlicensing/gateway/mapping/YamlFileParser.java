package com.labs64.netlicensing.gateway.mapping;

import java.io.StringReader;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.ScalarNode;

/** What reading a source file and a target file have in common. Every error names the file and, if possible, the line. */
public abstract class YamlFileParser {

    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]*");

    private final String file;

    protected YamlFileParser(final String file) {
        this.file = file;
    }

    /** The names at the top level, which tell the kinds of files apart. */
    public static Set<String> topLevel(final String yaml, final String file) {
        final YamlFileParser parser = new YamlFileParser(file) {
        };
        return parser.entries(parser.root(yaml), "the file").keySet();
    }

    protected final Node root(final String yaml) {
        try {
            return new Yaml(new SafeConstructor(new LoaderOptions())).compose(new StringReader(yaml));
        } catch (final YAMLException e) {
            throw new MappingException(file + ": invalid YAML: " + e.getMessage());
        }
    }

    /** What a source or a target is called: a part of addresses and of the names of settings. */
    protected final String name(final Map<String, Node> fields, final Node parent, final String field) {
        final Node node = required(fields, parent, field);
        final String name = text(node);
        if (!NAME.matcher(name).matches()) {
            throw error(node, field + " must match " + NAME.pattern());
        }
        return name;
    }

    protected final Expression optional(final Map<String, Node> fields, final String name, final Set<String> scope) {
        return fields.containsKey(name) ? expression(fields.get(name), scope) : null;
    }

    protected final Expression expression(final Node node, final Set<String> scope) {
        return ExpressionCompiler.compile(text(node), scope, at(node));
    }

    protected final <T> T choice(final Node node, final Map<String, T> choices) {
        final T value = choices.get(text(node));
        if (value == null) {
            throw error(node, "'" + text(node) + "' is not one of " + choices.keySet());
        }
        return value;
    }

    protected final String text(final Node node) {
        if (node instanceof ScalarNode scalar) {
            return scalar.getValue();
        }
        throw error(node, "expected a value");
    }

    protected final Map<String, Node> entries(final Node node, final String what) {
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

    protected final Map<String, Node> object(final Node node, final String what, final String... allowed) {
        final Map<String, Node> entries = entries(node, what);
        allow(entries, what, allowed);
        return entries;
    }

    protected final void allow(final Map<String, Node> entries, final String what, final String... allowed) {
        final Set<String> known = new HashSet<>(List.of(allowed));
        final List<String> unknown = entries.keySet().stream().filter(key -> !known.contains(key)).toList();
        if (!unknown.isEmpty()) {
            throw error(entries.get(unknown.getFirst()), "unknown key in " + what + ": " + unknown);
        }
    }

    protected final Node required(final Map<String, Node> fields, final Node parent, final String name) {
        final Node node = fields.get(name);
        if (node == null) {
            throw error(parent, "missing " + name);
        }
        return node;
    }

    protected final String at(final Node node) {
        return node == null ? file : file + ":" + (node.getStartMark().getLine() + 1);
    }

    protected final MappingException error(final Node node, final String message) {
        return new MappingException(at(node) + ": " + message);
    }
}
