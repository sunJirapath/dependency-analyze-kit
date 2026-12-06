package io.github.sunjirapath.dak.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProbeReportTest {
    @Test
    void probeIdentityRejectsOtherModulesAndLegacyReports(@TempDir Path dir) throws IOException {
        Path module = Files.createDirectories(dir.resolve("app-a"));
        Path other = Files.createDirectories(dir.resolve("app-b"));
        Path file = dir.resolve("context-identity.json");
        String identity = ProbeReport.location(module).replace("\\", "\\\\");
        Files.writeString(file, "{\"projectDirectory\":\"" + identity + "\",\"capturedAt\":123,\"fullAutoConfig\":true}");
        ProbeReport report = ProbeReport.read(file, location -> null);
        assertEquals(123L, report.capturedAt());
        assertTrue(report.belongsTo(module));
        assertFalse(report.belongsTo(other));
        Files.writeString(file, "{\"fullAutoConfig\":true}");
        ProbeReport legacy = ProbeReport.read(file, location -> null);
        assertFalse(legacy.belongsTo(module));
        assertEquals(0L, legacy.capturedAt());
        for (String invalid : new String[]{"", "app-a"}) {
            Files.writeString(file, "{\"projectDirectory\":\"" + invalid + "\"}");
            assertFalse(ProbeReport.read(file, location -> null).belongsTo(module));
        }
    }

    @Test
    void jarRecordedThroughALinkResolvesToTheSameArtifact(@TempDir Path dir) throws IOException {
        Path real = Files.createDirectories(dir.resolve("real"));
        Path jar = Files.createFile(real.resolve("lib.jar"));
        Path link = dir.resolve("link");
        try {
            Files.createSymbolicLink(link, real);
        } catch (IOException | UnsupportedOperationException e) {
            // Windows needs a privilege for symbolic links but not for junctions, the case seen in the field (~/.m2)
            assumeTrue(System.getProperty("os.name").startsWith("Windows"), "symbolic links not available: " + e);
            assumeTrue(junction(link, real), "neither symbolic links nor junctions available: " + e);
        }
        ArtifactId lib = new ArtifactId("g", "lib");
        // the build sees the jar through the link, the test JVM (JDK 24+ on Windows) recorded where the link points
        Map<String, ArtifactId> locations = Map.of(ProbeReport.location(link.resolve("lib.jar")), lib);
        Path file = dir.resolve("context-1.json");
        Files.writeString(file, "{\"id\":\"1\",\"autoConfigs\":[{\"name\":\"A\",\"matched\":true,\"locations\":[\""
                + jar.toAbsolutePath().toString().replace("\\", "\\\\") + "\"]}]}");

        ProbeReport report = ProbeReport.read(file, locations::get);

        assertEquals(Set.of(lib), report.autoConfigs().get(0).artifacts());
    }

    private static boolean junction(Path link, Path target) {
        try {
            return new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
                    .redirectErrorStream(true).start().waitFor() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Test
    void optionalSideEffectAndUnmappedLocationsPreserveFullContext(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("context.json");
        Files.writeString(file, """
                {"id":"app","capturedAt":1,"fullAutoConfig":true,"profiles":[],"autoConfigs":[],
                 "beans":[{"name":"runner","type":"example.Runner","locations":["/known","/unknown"],
                           "dependencies":[],"sideEffect":true},
                          {"name":"legacy","type":"example.Legacy","locations":["/known"],"dependencies":[]}]}
                """);
        ArtifactId lib = new ArtifactId("example", "lib");
        var problems = new java.util.ArrayList<String>();
        ProbeReport report = ProbeReport.read(file, location -> location.equals("/known") ? lib : null, problems);
        assertTrue(report.fullAutoConfig());
        assertTrue(problems.isEmpty());
        assertTrue(report.beans().get(0).sideEffect());
        assertEquals(Set.of(lib), report.beans().get(0).artifacts());
        assertEquals(Set.of("/unknown"), report.beans().get(0).unmappedLocations());
        assertFalse(report.beans().get(1).sideEffect());
        assertEquals(Set.of(lib), report.beans().get(1).artifacts());
        assertTrue(report.beans().get(1).unmappedLocations().isEmpty());
    }

    @Test
    void migrationMarkIsOptional(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("context.json");
        Files.writeString(file, """
                {"id":"app","capturedAt":1,"fullAutoConfig":true,"profiles":[],"autoConfigs":[],
                 "beans":[{"name":"flyway","type":"org.flywaydb.core.Flyway","locations":[],
                           "dependencies":["dataSource"],"migration":true},
                          {"name":"dataSource","type":"example.DataSource","locations":[],"dependencies":[]}]}
                """);
        var problems = new java.util.ArrayList<String>();
        ProbeReport report = ProbeReport.read(file, location -> null, problems);
        assertTrue(report.fullAutoConfig());
        assertTrue(problems.isEmpty());
        assertTrue(report.beans().get(0).migration());
        assertFalse(report.beans().get(0).sideEffect());
        assertFalse(report.beans().get(1).migration());
    }
}
