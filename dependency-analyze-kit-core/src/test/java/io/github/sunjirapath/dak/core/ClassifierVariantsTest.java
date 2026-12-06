package io.github.sunjirapath.dak.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A dependency resolved as several jars (a module and its test-jar, classifier variants) is judged on all of them. */
class ClassifierVariantsTest {
    private static final ArtifactId MODULE = new ArtifactId("example", "module");
    private static final ArtifactId OTHER = new ArtifactId("other", "library");
    @TempDir Path dir;

    @Test void classReferencesInAnyVariantCreditTheDependency() throws IOException {
        Path main = jar("module.jar", Map.of("example/Main.class", ""));
        Path tests = jar("module-tests.jar", Map.of("example/Fixture.class", ""));
        var owners = ClassReferenceScanner.ownersAll(Set.of("example.Main", "example.Fixture"),
                Map.of(MODULE, List.of(main, tests)));
        assertEquals(Map.of(MODULE, Set.of("example.Fixture", "example.Main")), owners);
    }

    @Test void aClassInTwoVariantsKeepsTheClasspathTieBreak() throws IOException {
        // Both artifacts hold shared.Type and share no groupId segment with it: the first on the classpath keeps it,
        // however many of its own variants hold it.
        Path first = jar("other.jar", Map.of("shared/Type.class", ""));
        Path main = jar("module.jar", Map.of("shared/Type.class", ""));
        Path tests = jar("module-tests.jar", Map.of("shared/Type.class", ""));
        Map<ArtifactId, List<Path>> jars = new LinkedHashMap<>();
        jars.put(OTHER, List.of(first));
        jars.put(MODULE, List.of(main, tests));
        assertEquals(Map.of(OTHER, Set.of("shared.Type")), ClassReferenceScanner.ownersAll(Set.of("shared.Type"), jars));
    }

    @Test void aLaterVariantNeverTakesAClassFromAnotherDependencysJar() throws IOException {
        // Regression (review of this change): on the classpath module.jar, other.jar, module-all.jar, only other.jar and
        // the module's second variant hold shared.Api. Grouped by dependency, the module came first and took the
        // class, so other.jar lost the credit it had when only the first jar per dependency was scanned.
        Path main = jar("module.jar", Map.of("example/Main.class", ""));
        Path other = jar("other.jar", Map.of("shared/Api.class", ""));
        Path all = jar("module-all.jar", Map.of("shared/Api.class", "", "example/Extra.class", ""));
        Map<ArtifactId, List<Path>> jars = new LinkedHashMap<>();
        jars.put(MODULE, List.of(main, all));
        jars.put(OTHER, List.of(other));
        assertEquals(Map.of(OTHER, Set.of("shared.Api"), MODULE, Set.of("example.Extra", "example.Main")),
                ClassReferenceScanner.ownersAll(Set.of("shared.Api", "example.Main", "example.Extra"), jars));
    }

    @Test void variantsNeverChangeWhatTheFirstJarsOwn() throws IOException {
        // Even a variant whose groupId matches the class better only fills in classes no first jar holds.
        ArtifactId shared = new ArtifactId("shared", "api");
        Path first = jar("api.jar", Map.of("example/Unrelated.class", ""));
        Path variant = jar("api-all.jar", Map.of("shared/Api.class", ""));
        Path bundle = jar("bundle.jar", Map.of("shared/Api.class", ""));
        Map<ArtifactId, List<Path>> jars = new LinkedHashMap<>();
        jars.put(shared, List.of(first, variant));
        jars.put(OTHER, List.of(bundle));
        Map<ArtifactId, Path> firstJars = Map.of(shared, first, OTHER, bundle);
        assertEquals(ClassReferenceScanner.owners(Set.of("shared.Api"), firstJars),
                ClassReferenceScanner.ownersAll(Set.of("shared.Api"), jars));
    }

    @Test void claimsAreScopedPerArtifact() {
        ArtifactId x = new ArtifactId("shared", "x");
        Map<ArtifactId, Set<ArtifactId>> closures = Map.of(MODULE, Set.of(MODULE, x), OTHER, Set.of(OTHER, x));
        // the module reaches x only through its test-jar: the other dependency's compile claim decides
        assertEquals(OTHER, Classifier.owners(closures, (d, a) -> d.equals(MODULE) && a.equals(x), (d, a) -> false).get(x));
        // two compile claims share x: no single owner, as for any two compile dependencies that bring the same jar
        assertNull(Classifier.owners(closures, (d, a) -> false, (d, a) -> false).get(x));
        // per-dependency scopes give the same owners as before
        assertEquals(Classifier.owners(closures, Set.of(MODULE), Set.of()),
                Classifier.owners(closures, (d, a) -> d.equals(MODULE), (d, a) -> false));
    }

    @Test void singleJarOwnersAreUnchanged() throws IOException {
        Path main = jar("module.jar", Map.of("example/Main.class", ""));
        assertEquals(ClassReferenceScanner.owners(Set.of("example.Main"), Map.of(MODULE, main)),
                ClassReferenceScanner.ownersAll(Set.of("example.Main"), Map.of(MODULE, List.of(main))));
    }

    @Test void registrationsInAnyVariantRetainAndTheStrongestReasonWins() throws IOException {
        Path plain = jar("module.jar", Map.of("example/Main.class", ""));
        Path services = jar("module-tests.jar", Map.of("META-INF/services/example.Service", "example.Provider"));
        assertEquals(Map.of(MODULE, "META-INF/services"),
                DynamicRegistrations.scanAll(Map.of(MODULE, List.of(plain, services))));

        Path imports = jar("module-imports.jar", Map.of("META-INF/spring/example.Config.imports", "example.Config"));
        Path broken = Files.writeString(dir.resolve("module-broken.jar"), "not a zip");
        assertEquals(Map.of(MODULE, "jar unreadable"),
                DynamicRegistrations.scanAll(Map.of(MODULE, List.of(imports, broken))));
        assertEquals(Map.of(), DynamicRegistrations.scanAll(Map.of(MODULE, List.of(plain))));
    }

    private Path jar(String name, Map<String, String> entries) throws IOException {
        Path path = dir.resolve(name);
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(path))) {
            for (var entry : entries.entrySet()) {
                out.putNextEntry(new ZipEntry(entry.getKey()));
                out.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return path;
    }
}
