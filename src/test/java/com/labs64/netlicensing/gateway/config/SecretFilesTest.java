package com.labs64.netlicensing.gateway.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.boot.logging.DeferredLogs;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.SpringFactoriesLoader;

@ExtendWith(OutputCaptureExtension.class)
class SecretFilesTest {

    @TempDir
    private Path dir;

    private final Map<String, Object> variables = new HashMap<>();

    /** What the application sees: the variables, the files and application.yml. */
    private ConfigurableEnvironment environment(final Path files) {
        return environment(files, Map.of());
    }

    /** @param arguments from the command line or -D, which come before the variables */
    private ConfigurableEnvironment environment(final Path files, final Map<String, Object> arguments) {
        final StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("arguments", arguments));
        final String name = StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME;
        environment.getPropertySources().replace(name, new SystemEnvironmentPropertySource(name, variables));
        final DeferredLogs logs = new DeferredLogs();
        new SecretFiles(logs, files).postProcessEnvironment(environment, null);
        logs.switchOverAll();
        ConfigDataEnvironmentPostProcessor.applyTo(environment);
        return environment;
    }

    private String setting(final String name) {
        return environment(dir).getProperty(name);
    }

    private GatewayProperties properties() {
        return Binder.get(environment(dir)).bind("gateway", GatewayProperties.class).get();
    }

    private void file(final String name, final String content) throws IOException {
        Files.writeString(dir.resolve(name), content);
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "\n", "\r\n" })
    void aFileNamedLikeAVariableSetsIt(final String end) throws IOException {
        file("NETLICENSING_API_KEY", "key-1" + end);
        file("GATEWAY_DATABASE_PASSWORD", " p w\n" + end);

        assertThat(setting("gateway.netlicensing.api-key")).isEqualTo("key-1");
        assertThat(setting("gateway.database.password")).as("only the last newline is not part of it")
                .isEqualTo(end.isEmpty() ? " p w" : " p w\n");
    }

    /** These are in no placeholder of application.yml, only their names say what they set. */
    @Test
    void aFileSetsWhatIsOnlyBoundByItsName() throws IOException {
        file("GATEWAY_TARGETS_MYCRM_URL", "https://crm.test/hook\n");
        file("GATEWAY_TARGETS_MYCRM_SECRET", "t\n");
        file("GATEWAY_SOURCES_MYSHOP_SECRET", "s\n");
        file("GATEWAY_SOURCES_MYSHOP_PRODUCTNUMBER", "P9\n");

        assertThat(properties().targets().get("mycrm"))
                .isEqualTo(new GatewayProperties.Target("https://crm.test/hook", "t"));
        assertThat(properties().sources().get("myshop").secret()).isEqualTo("s");
        assertThat(properties().sources().get("myshop").productNumber()).isEqualTo("P9");
    }

    @Test
    void aVariableWinsOverAFile() throws IOException {
        variables.put("NETLICENSING_API_KEY", "variable");
        variables.put("GATEWAY_TARGETS_MYCRM_SECRET", "variable");
        file("NETLICENSING_API_KEY", "file");
        file("GATEWAY_TARGETS_MYCRM_SECRET", "file");
        file("GATEWAY_TARGETS_MYCRM_URL", "https://crm.test");

        assertThat(setting("gateway.netlicensing.api-key")).isEqualTo("variable");
        assertThat(properties().targets().get("mycrm"))
                .isEqualTo(new GatewayProperties.Target("https://crm.test", "variable"));
    }

    /** Spring would otherwise replace parts of a password, or show it in the message that it cannot. */
    @ParameterizedTest
    @ValueSource(strings = { "a${b}c", "a${b:x}c", "${", "a\\b${c}", "a\\${b}", "#{1 + 1}", "a:b\\:c$}", "a${b}c${d",
            "${a${b}\\${c:d}}", "{\\${\\\\a${}", "$${a}$",
            "a\\b", "${x}", "#{1+1}" })
    void aValueIsTakenAsItIs(final String value) throws IOException {
        // bash sets it for everything it starts
        variables.put("_", "/usr/bin/java");
        file("GATEWAY_DATABASE_PASSWORD", value);
        file("GATEWAY_TARGETS_MYCRM_SECRET", value);
        // the other kinds of settings, as variables: in application.yml, or only bound by their names
        for (final String name : List.of("GATEWAY_DATABASE_USER", "NETLICENSING_API_KEY", "SHOP_SECRET",
                "WEBHOOK_SECRET", "GATEWAY_DATA_DIR", "GATEWAY_TARGETS_OTHER_SECRET", "GATEWAY_SOURCES_MYSHOP_SECRET",
                "GATEWAY_SOURCES_MYSHOP_APIKEY")) {
            variables.put(name, value);
        }

        assertThat(setting("gateway.database.password")).isEqualTo(value);
        assertThat(setting("gateway.database.user")).isEqualTo(value);
        assertThat(setting("gateway.data-dir")).isEqualTo(value);
        final GatewayProperties properties = properties();
        assertThat(properties.netlicensing().apiKey()).isEqualTo(value);
        assertThat(properties.sources().get("shop").secret()).isEqualTo(value);
        assertThat(properties.sources().get("myshop").secret()).isEqualTo(value);
        assertThat(properties.sources().get("myshop").apiKey()).isEqualTo(value);
        assertThat(properties.targets().get("webhook").secret()).isEqualTo(value);
        assertThat(properties.targets().get("mycrm").secret()).isEqualTo(value);
        assertThat(properties.targets().get("other").secret()).isEqualTo(value);
        assertThat(environment(dir.resolve("missing")).getProperty("gateway.database.user"))
                .as("without files").isEqualTo(value);
    }

    /** Whatever name stands for a dollar sign meanwhile, nothing else can give it a value. */
    @Test
    void noOtherSettingChangesAValue() throws IOException {
        final String value = "a${b}\\${c}\\\\${";
        file("SHOP_SECRET", value);
        variables.put("NETLICENSING_API_KEY", value);
        final String raw = environment(dir).getPropertySources().get("systemEnvironment")
                .getProperty("NETLICENSING_API_KEY").toString();
        final Map<String, Object> others = new HashMap<>();
        Pattern.compile("\\$\\{([^:}]+)").matcher(raw).results().map(name -> name.group(1)).forEach(name -> {
            others.put(name, "other");
            variables.put(name, "other");
            variables.put(name.replaceAll("[-.]", "_").toUpperCase(Locale.ROOT), "other");
            variables.put(name.replace("-", "").replace('.', '_').toUpperCase(Locale.ROOT), "other");
        });
        assertThat(others).isNotEmpty();

        final ConfigurableEnvironment environment = environment(dir, others);

        assertThat(environment.getProperty("gateway.netlicensing.api-key")).isEqualTo(value);
        assertThat(environment.getProperty("gateway.sources.shop.secret")).isEqualTo(value);
        assertThat(Binder.get(environment).bind("gateway", GatewayProperties.class).get().sources().get("shop")
                .secret()).isEqualTo(value);
    }

    static Stream<Arguments> settings() throws IOException {
        return Pattern.compile("([a-z-]+): \\$\\{([A-Z_]+):(.*)}")
                .matcher(new ClassPathResource("application.yml").getContentAsString(StandardCharsets.UTF_8))
                .results().map(setting -> Arguments.of(setting.group(2), setting.group(3)));
    }

    @ParameterizedTest
    @MethodSource("settings")
    void aBlankVariableMeansTheDefault(final String name, final String normal) throws IOException {
        file(name, "file");
        for (final String blank : List.of("", " \t")) {
            variables.put(name, blank);

            assertThat(environment(dir).resolvePlaceholders("${" + name + ":" + normal + "}")).isEqualTo(normal);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "\n", " \r\n\t" })
    void aBlankFileCountsAsNotSet(final String blank) throws IOException {
        file("GATEWAY_EVENT_RETENTION", blank);

        assertThat(setting("gateway.event-retention")).isEqualTo("30");
    }

    @Test
    void withoutTheDirectoryNothingChanges() throws IOException {
        variables.put("NETLICENSING_API_KEY", "variable");

        assertThat(environment(dir.resolve("missing")).getProperty("gateway.netlicensing.api-key"))
                .isEqualTo("variable");
        assertThat(environment(Files.createFile(dir.resolve("file"))).getProperty("gateway.netlicensing.api-key"))
                .isEqualTo("variable");
    }

    /** Kubernetes links each file to one in a directory that it replaces as a whole. */
    @Test
    void linksAndOtherFilesAreNoTrouble() throws IOException {
        final Path version = Files.createDirectories(dir.resolve("..2026_12_25"));
        Files.writeString(version.resolve("NETLICENSING_API_KEY"), "key-1\n");
        Files.createSymbolicLink(dir.resolve("..data"), Path.of("..2026_12_25"));
        Files.createSymbolicLink(dir.resolve("NETLICENSING_API_KEY"), Path.of("..data/NETLICENSING_API_KEY"));
        Files.createSymbolicLink(dir.resolve("SHOP_SECRET"), Path.of("gone"));
        Files.createDirectories(dir.resolve("kubernetes.io/serviceaccount"));
        Files.createDirectory(dir.resolve("WEBHOOK_SECRET"));
        Files.write(dir.resolve("key.p12"), new byte[] { -1, -2 });

        assertThat(setting("gateway.netlicensing.api-key")).isEqualTo("key-1");
        assertThat(setting("gateway.sources.shop.secret")).isEmpty();
        assertThat(setting("gateway.targets.webhook.secret")).isEmpty();
    }

    /** Many secret files belong to root, while the Gateway runs as another user. */
    @Test
    void aFileThatCannotBeReadStopsTheStart() throws IOException {
        final Path file = Files.createFile(dir.resolve("NETLICENSING_API_KEY"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("---------")));
        assumeThat(Files.isReadable(file)).as("run as root").isFalse();

        assertThatThrownBy(() -> environment(dir)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Cannot read " + file);
    }

    @Test
    void aFileThatIsNotUtf8SaysSo() throws IOException {
        final Path file = Files.write(dir.resolve("SHOP_SECRET"), new byte[] { 'p', 'w', -1 });

        assertThatThrownBy(() -> environment(dir)).isInstanceOf(IllegalStateException.class)
                .hasMessage(file + " is not UTF-8 text");
    }

    /** Otherwise nothing would tell why the setting is missing. */
    @Test
    void ignoredFilesAreNamed(final CapturedOutput output) throws IOException {
        file("netlicensing_api_key", "private-1");
        file("Shop-Secret", "private-2");
        file("a\nb", "private-3");
        Files.createDirectories(dir.resolve("kubernetes.io/serviceaccount"));
        Files.createDirectory(dir.resolve("..data"));

        assertThat(setting("gateway.netlicensing.api-key")).isEmpty();

        assertThat(output.getAll()).containsOnlyOnce("Ignored files in " + dir)
                .contains("[Shop-Secret, a_b, netlicensing_api_key]")
                .doesNotContain("private", "kubernetes.io", "..data");
    }

    @Test
    void nothingIsSaidWithoutIgnoredFiles(final CapturedOutput output) throws IOException {
        file("NETLICENSING_API_KEY", "key-1");
        environment(dir);

        assertThat(output.getAll()).doesNotContain("Ignored files");
    }

    @Test
    void namesAreLoggedAndValuesAreNot(final CapturedOutput output) throws IOException {
        file("NETLICENSING_API_KEY", "private-1");
        Files.write(dir.resolve("SHOP_SECRET"), new byte[] { 'p', 'r', 'i', 'v', 'a', 't', 'e', -1 });
        assertThatThrownBy(() -> environment(dir)).hasMessageContaining("SHOP_SECRET")
                .hasStackTraceContaining("SHOP_SECRET")
                .satisfies(e -> assertThat(e.toString() + e.getCause()).doesNotContain("private"));

        Files.delete(dir.resolve("SHOP_SECRET"));
        final ConfigurableEnvironment environment = environment(dir);

        assertThat(output.getAll()).contains("NETLICENSING_API_KEY").doesNotContain("private");
        assertThat(environment.getPropertySources().toString()).doesNotContain("private");
    }

    @Test
    void theApplicationUsesIt() {
        assertThat(SpringFactoriesLoader.forDefaultResourceLocation().load(EnvironmentPostProcessor.class,
                SpringFactoriesLoader.ArgumentResolver.of(
                        DeferredLogFactory.class, new DeferredLogs())))
                .hasAtLeastOneElementOfType(SecretFiles.class);
        assertThat(SecretFiles.DIRECTORY).isEqualTo(Path.of("/run/secrets"));
    }
}
