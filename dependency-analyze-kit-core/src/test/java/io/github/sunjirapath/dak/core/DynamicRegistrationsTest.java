package io.github.sunjirapath.dak.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DynamicRegistrationsTest {
    private static final ArtifactId LIB = new ArtifactId("example", "provider");
    @TempDir Path dir;

    @Test void servicesFileRetains() throws IOException {
        assertEquals(Map.of(LIB, "META-INF/services"), scan(Map.of("META-INF/services/example.Service", "example.Provider")));
    }

    @Test void springFactoriesRetains() throws IOException {
        assertEquals(Map.of(LIB, "spring.factories"), scan(Map.of("META-INF/spring.factories", "example.Listener")));
    }

    @Test void springImportsRetain() throws IOException {
        assertEquals(Map.of(LIB, "spring/*.imports"), scan(Map.of("META-INF/spring/example.Config.imports", "example.Config")));
    }

    @Test void emptyServicesAndOrdinaryResourcesAreIgnored() throws IOException {
        assertEquals(Map.of(), scan(Map.of("META-INF/services/example.Service", "", "example/config.properties", "value")));
    }

    @Test void servicesTakePrecedenceOverSpringMetadata() throws IOException {
        assertEquals(Map.of(LIB, "META-INF/services"), scan(Map.of("META-INF/services/example.Service", "example.Provider",
                "META-INF/spring.factories", "example.Listener", "META-INF/spring/example.Config.imports", "example.Config")));
    }

    @Test void unreadableJarRetains() throws IOException {
        Path broken = Files.writeString(dir.resolve("broken.jar"), "not a zip");
        assertEquals(Map.of(LIB, "jar unreadable"), DynamicRegistrations.scan(Map.of(LIB, broken)));
        assertEquals(Map.of(LIB, "jar unreadable"), DynamicRegistrations.scan(Map.of(LIB, dir.resolve("missing.jar"))));
    }

    @Test void unsafeEntriesAndOversizedCompressedMetadataRetain() throws IOException {
        assertEquals(Map.of(LIB, "jar unreadable"), scan(Map.of("../outside", "bad")));
        assertEquals(Map.of(LIB, "jar unreadable"), scan(Map.of("META-INF/services/example.Service", "x".repeat(1024 * 1024 + 1))));
    }

    @Test void springFactoriesListenerIsNotExcusedByAutoConfigurationEvidence() throws IOException {
        // Regression: a listener registered next to an auto-configuration runs at startup without bean or condition
        // evidence, so matched auto-configuration must not lift the registration as it does for auto-configuration only.
        var registrations = scan(Map.of("META-INF/spring.factories",
                "org.springframework.boot.autoconfigure.EnableAutoConfiguration=example.Config\n"
                        + "org.springframework.context.ApplicationListener=example.Listener\n"));
        assertEquals(Verdict.UNKNOWN, verdictWithMatchedAutoConfiguration(registrations));
    }

    @Test void autoConfigurationOnlySpringFactoriesStayExcusable() throws IOException {
        var registrations = scan(Map.of("META-INF/spring.factories",
                "# legacy auto-configuration\norg.springframework.boot.autoconfigure.EnableAutoConfiguration=\\\n"
                        + "  example.Config,\\\n  example.OtherConfig\nexample.EmptyKey=\n"));
        assertEquals(Map.of(LIB, "spring.factories"), registrations);
        assertEquals(Verdict.UNUSED_CANDIDATE, verdictWithMatchedAutoConfiguration(registrations));
    }

    @Test void nonAutoConfigurationAndUnparseableSpringFactoriesRetain() throws IOException {
        String reason = "spring.factories non-auto-configuration entries";
        assertEquals(Map.of(LIB, reason), scan(Map.of("META-INF/spring.factories",
                "org.springframework.boot.env.EnvironmentPostProcessor=example.Processor")));
        assertEquals(Map.of(LIB, reason), scan(Map.of("META-INF/spring.factories", "broken=\\uZZZZ")));
        // services still win over every spring.factories reason
        assertEquals(Map.of(LIB, "META-INF/services"), scan(Map.of("META-INF/services/example.Service", "example.Provider",
                "META-INF/spring.factories", "org.springframework.context.ApplicationListener=example.Listener")));
    }

    private static Verdict verdictWithMatchedAutoConfiguration(Map<ArtifactId, String> registrations) {
        var probe = new ProbeReport("app", true, List.of(), List.of(
                new ProbeReport.AutoConfig("example.Config", true, Set.of(LIB), List.of())), List.of());
        return new Classifier(List.of(), List.of()).classify(List.of(new Classifier.Declared(LIB, "compile")),
                Map.of(LIB, LIB), Map.of(), List.of(probe), List.of(), registrations).get(0).verdict();
    }

    private Map<ArtifactId, String> scan(Map<String, String> entries) throws IOException {
        Path path = dir.resolve("provider.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(path))) {
            for (var entry : entries.entrySet()) {
                out.putNextEntry(new ZipEntry(entry.getKey()));
                out.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return DynamicRegistrations.scan(Map.of(LIB, path));
    }
}
