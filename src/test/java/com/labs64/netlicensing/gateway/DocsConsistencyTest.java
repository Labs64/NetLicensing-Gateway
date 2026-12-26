package com.labs64.netlicensing.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import com.labs64.netlicensing.gateway.config.GatewayProperties;
import com.labs64.netlicensing.gateway.ops.Commands;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The documentation and local files must not drift from the code. */
class DocsConsistencyTest {

    private static final List<String> DOCS = List.of("README.md", "CONTRIBUTING.md", "AGENTS.md",
            "docs/mapping-format.md", "docs/target-format.md", "docs/operations.md", "docs/platforms.md",
            "deploy/ecs/README.md",
            ".claude/skills/gateway-add-source/SKILL.md",
            ".claude/skills/gateway-setup/SKILL.md", ".claude/skills/gateway-troubleshoot/SKILL.md",
            ".github/ISSUE_TEMPLATE/new-integration.md");

    /** Where a vendor looks for a setting. */
    private static final List<String> SETTINGS = List.of("README.md", "docs/operations.md", "docs/mapping-format.md",
            "docs/target-format.md", "docs/platforms.md");

    /** In "gateway gateway status" the first one is the container; printenv is a program in it. */
    private static final Pattern COMMAND = Pattern.compile("\\bgateway (?!gateway |printenv )([a-z]+)");

    /** A block, or a part of a line, that is set as code. */
    private static final Pattern CODE = Pattern.compile("(?s)```.*?```|`[^`]+`");

    private static final Pattern REPO_PATH = Pattern.compile(
            "(?<![\\w/.-])((?:src|local|deploy|docker|samples|schema|docs|\\.claude|\\.github)/[\\w./-]*[\\w-])");

    private static final Pattern VARIABLE = Pattern.compile(
            "\\b((?:NETLICENSING|FASTSPRING|SHOPIFY|WOOCOMMERCE|CHARGEBEE|EXAMPLE|SHOP|BILLING|WEBHOOK|GATEWAY)_[A-Z_]*[A-Z])\\b");

    private static String read(final String file) throws IOException {
        return Files.readString(Path.of(file));
    }

    @Test
    void documentedPathsExist() throws IOException {
        final List<String> missing = new ArrayList<>();
        for (final String doc : DOCS) {
            final Matcher matcher = REPO_PATH.matcher(read(doc));
            while (matcher.find()) {
                if (!Files.exists(Path.of(matcher.group(1)))) {
                    missing.add(doc + ": " + matcher.group(1));
                }
            }
        }
        assertThat(missing).isEmpty();
    }

    @Test
    void documentedVariablesExist() throws IOException {
        final String known = read("src/main/resources/application.yml") + read("docker-compose.yml")
                + read("local/smoke.sh") + read("local/send-event.sh");
        final List<String> unknown = new ArrayList<>();
        for (final String doc : DOCS) {
            final Matcher matcher = VARIABLE.matcher(read(doc));
            while (matcher.find()) {
                // GATEWAY_SOURCES_<NAME>_* and GATEWAY_TARGETS_<NAME>_* are Spring's binding for what the reader adds
                if (!matcher.group(1).startsWith("GATEWAY_SOURCES")
                        && !matcher.group(1).startsWith("GATEWAY_TARGETS") && !known.contains(matcher.group(1))) {
                    unknown.add(doc + ": " + matcher.group(1));
                }
            }
        }
        assertThat(unknown).isEmpty();
    }

    @Test
    void everySettingIsDocumented() throws IOException {
        final StringBuilder docs = new StringBuilder();
        for (final String doc : SETTINGS) {
            docs.append(read(doc));
        }
        final List<String> missing = Pattern.compile("\\$\\{([A-Z_]+):").matcher(read("src/main/resources/application.yml"))
                .results().map(variable -> variable.group(1)).filter(name -> !docs.toString().contains("`" + name + "`"))
                .toList();
        assertThat(missing).isEmpty();
    }

    @Test
    void documentedCommandsExistAndAllAreDocumented() throws IOException {
        final Set<String> commands = commands();
        final List<String> unknown = new ArrayList<>();
        for (final String doc : DOCS) {
            CODE.matcher(read(doc)).results().flatMap(code -> COMMAND.matcher(code.group()).results())
                    .map(command -> command.group(1)).filter(name -> !commands.contains(name))
                    .forEach(name -> unknown.add(doc + ": " + name));
        }
        assertThat(unknown).isEmpty();
        assertThat(commands).contains("status", "check").allSatisfy(
                name -> assertThat(read("docs/operations.md")).containsPattern("`(gateway )?" + name + "[ `]"));
    }

    /** Those the Gateway lists itself, and the one that needs no Gateway. */
    private static Set<String> commands() {
        final ByteArrayOutputStream usage = new ByteArrayOutputStream();
        new Commands(null, null, null).run(List.of(), new PrintStream(usage, true, StandardCharsets.UTF_8));
        final Set<String> names = new TreeSet<>(Set.of("check"));
        usage.toString(StandardCharsets.UTF_8).lines().filter(line -> line.matches("[a-z].*"))
                .forEach(line -> names.add(line.split(" ")[0]));
        return names;
    }

    /** It cannot be deployed here, so at least it is JSON, has settings that exist and names nothing real. */
    @Test
    void theEcsExampleIsUsable() throws IOException {
        final String text = read("deploy/ecs/task-definition.json");
        final JsonNode container = JsonMapper.builder().build().readTree(text).get("containerDefinitions").get(0);
        final String known = read("src/main/resources/application.yml");

        for (final String kind : List.of("environment", "secrets")) {
            assertThat(container.get(kind)).as(kind).isNotEmpty().allSatisfy(
                    variable -> assertThat(known).contains("${" + variable.get("name").asString() + ":"));
        }
        assertThat(container.get("secrets"))
                .allSatisfy(secret -> assertThat(secret.get("valueFrom").asString()).startsWith("<SECRET_ARN>:"));
        assertThat(container.get("stopTimeout").asInt()).as("what Fargate allows").isBetween(60, 120);
        assertThat(text + read("deploy/ecs/README.md")).doesNotContainPattern("[0-9]{12}|[a-z]{2}-[a-z]+-[0-9]");
    }

    @Test
    void skillsDescribeThemselves() throws IOException {
        for (final String doc : DOCS.stream().filter(d -> d.endsWith("SKILL.md")).toList()) {
            assertThat(read(doc)).as(doc).startsWith("---\n").contains("\nname: ", "\ndescription: ");
        }
        assertThat(read("CLAUDE.md")).contains("@AGENTS.md");
    }

    @Test
    void aNewSourceAndTargetCanBeConfiguredByEnvironmentVariables() {
        final StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        Map.of("GATEWAY_SOURCES_MYSHOP_SECRET", "s", "GATEWAY_SOURCES_MYSHOP_PRODUCTNUMBER", "P9",
                                "GATEWAY_SOURCES_MYSHOP_PRODUCTS", "a=E1", "GATEWAY_TARGETS_MYCRM_URL", "https://crm.test",
                                "GATEWAY_TARGETS_MYCRM_SECRET", "t")));

        final GatewayProperties properties = new Binder(ConfigurationPropertySources.get(environment))
                .bind("gateway", GatewayProperties.class).get();

        assertThat(properties.sources().get("myshop").productNumber()).isEqualTo("P9");
        assertThat(properties.sources().get("myshop").products()).isEqualTo("a=E1");
        assertThat(properties.targets().get("mycrm"))
                .isEqualTo(new GatewayProperties.Target("https://crm.test", "t"));
    }

    @Test
    void theLocalSandboxCannotBePointedAtARealAccount() throws IOException {
        // it carries publicly known secrets, so nothing about the account or the secrets may be overridable
        assertThat(read("docker-compose.yml"))
                .doesNotContain("${NETLICENSING", "${FASTSPRING", "${EXAMPLE", "${SHOP", "${BILLING", "${WOOCOMMERCE",
                        "${CHARGEBEE")
                .contains("http://netlicensing:8080/core/v2/rest", "127.0.0.1:");
    }
}
