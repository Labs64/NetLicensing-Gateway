package com.labs64.netlicensing.gateway;

import static com.tngtech.archunit.base.DescribedPredicate.not;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static java.util.Map.entry;
import static java.util.stream.Collectors.toCollection;
import static java.util.stream.Collectors.toSet;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import com.labs64.netlicensing.gateway.ledger.Ledger;
import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;

/**
 * The modules and what each may use, as in the design. The build fails if a module uses one it may not, if a package
 * is not listed here, or if the core names a specific system.
 */
class ModulesTest {

    private static final String ROOT = "com.labs64.netlicensing.gateway";
    /** Open to all. */
    private static final String SUPPORT = "support";

    private static final Map<String, Set<String>> MAY_USE = Map.ofEntries(
            entry(SUPPORT, Set.of()),
            entry("web", Set.of("inbox")),
            entry("inbox", Set.of("ledger", "mapping", "config")),
            entry("ledger", Set.of()),
            entry("mapping", Set.of()),
            entry("config", Set.of("mapping", "licensing")),
            entry("sync", Set.of("ledger", "licensing", "config")),
            entry("licensing", Set.of()),
            entry("out", Set.of("ledger", "mapping", "config")),
            entry("worker", Set.of("inbox", "sync", "out", "ledger")),
            entry("check", Set.of("inbox", "ledger", "mapping", "config", "sync", "licensing", "out", "worker")),
            entry("ops", Set.of("inbox", "ledger", "mapping", "config", "sync", "licensing", "out", "worker")));

    private static final Pattern SYSTEM_NAMES = Pattern
            .compile("(?i)fastspring|stripe|paddle|hubspot|salesforce|keycloak|auth0");

    private static JavaClasses core;

    @BeforeAll
    static void importCore() {
        core = new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages(ROOT);
    }

    /** Also proves that the classes were read: the rules would hold for nothing. */
    @Test
    void everyPackageIsAListedModule() {
        assertThat(core.contain(Ledger.class)).isTrue();

        final Set<String> modules = MAY_USE.keySet().stream().map(ModulesTest::packageOf)
                .collect(toCollection(HashSet::new));
        modules.add(ROOT);
        assertThat(core.stream().map(JavaClass::getPackageName).collect(toSet())).isEqualTo(modules);
    }

    static Set<String> modules() {
        return MAY_USE.keySet();
    }

    @ParameterizedTest
    @MethodSource("modules")
    void aModuleUsesOnlyWhatItMay(final String module) {
        DescribedPredicate<JavaClass> allowed = not(resideInAPackage(ROOT + ".."))
                .or(resideInAPackage(packageOf(SUPPORT)))
                .or(resideInAPackage(packageOf(module)));
        for (final String used : MAY_USE.get(module)) {
            allowed = allowed.or(resideInAPackage(packageOf(used)));
        }

        classes().that().resideInAPackage(packageOf(module)).should().onlyDependOnClassesThat(allowed).check(core);
    }

    /** No module may use the root package, so a class there could not connect two modules either. */
    @Test
    void theRootPackageHoldsOnlyTheApplication() {
        final String application = GatewayApplication.class.getName();

        classes().that().resideInAPackage(ROOT).should().haveNameMatching(Pattern.quote(application) + "(\\$.*)?")
                .check(core);
    }

    /** Also proves that the client is recognised: the rule would hold for a name that nobody uses. */
    @Test
    void onlyLicensingUsesTheNetLicensingClient() {
        final DescribedPredicate<JavaClass> client = resideInAPackage("com.labs64.netlicensing..")
                .and(not(resideInAPackage(ROOT + "..")));
        assertThat(core.stream().filter(user -> user.getDirectDependenciesFromSelf().stream()
                .anyMatch(dependency -> client.test(dependency.getTargetClass())))
                .map(JavaClass::getPackageName)).isNotEmpty().containsOnly(packageOf("licensing"));

        noClasses().that().resideOutsideOfPackage(packageOf("licensing")).should().dependOnClassesThat(client)
                .check(core);
    }

    /** What comes in never reaches out: an account is only passed on inside the settings of a source. */
    @Test
    void receivingEventsNeverReachesNetLicensing() {
        noClasses().that().resideInAnyPackage(packageOf("inbox"), packageOf("web")).should().dependOnClassesThat()
                .resideInAnyPackage(packageOf("sync"), packageOf("licensing")).check(core);
    }

    @Test
    void noSystemIsNamedInTheCore() throws IOException {
        final List<Path> files;
        try (Stream<Path> all = Files.walk(Path.of("src/main/java"))) {
            files = all.filter(Files::isRegularFile).toList();
        }
        assertThat(files).isNotEmpty();

        final List<String> found = new ArrayList<>();
        for (final Path file : files) {
            final List<String> lines = Files.readAllLines(file);
            for (int line = 0; line < lines.size(); line++) {
                if (SYSTEM_NAMES.matcher(lines.get(line)).find()) {
                    found.add(file + ":" + (line + 1) + ": " + lines.get(line).strip());
                }
            }
        }
        assertThat(found).isEmpty();
    }

    private static String packageOf(final String module) {
        return ROOT + "." + module;
    }
}
