package io.github.sunjirapath.dak.probe;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.json.BasicJsonParser;
import org.springframework.context.support.GenericApplicationContext;

/** A context the probe cannot capture must leave a trace, or the analysis trusts the contexts that were captured. */
class ProbeFailureMarkerTest {
    @TempDir Path dir;

    @Test void captureFailureLeavesAMarkerWithoutErrorDetails() throws Exception {
        // Regression: a failed capture printed a warning and wrote nothing.
        Path output = dir.resolve("probe");
        String stderr = withOutput(output, () -> {
            try (GenericApplicationContext context = new GenericApplicationContext()) {
                context.setId("planted-secret-context");
                context.setClassLoader(new HostileLocations(getClass().getClassLoader()));
                context.registerBean("exploding", ExplodingLocation.class);
                new ProbeInitializer().initialize(context);
                context.refresh();
            }
        });
        assertTrue(stderr.contains("probe failed"), stderr);
        assertFalse(stderr.contains("planted"), stderr);
        List<Path> files;
        try (var paths = Files.list(output)) { files = paths.toList(); }
        assertEquals(1, files.size(), files.toString());
        assertTrue(files.get(0).getFileName().toString().matches("context-.*\\.json"));
        String json = Files.readString(files.get(0));
        assertFalse(json.contains("planted"), json);
        Map<String, Object> marker = new BasicJsonParser().parseMap(json);
        assertTrue(json.startsWith("{\"probeFailed\":true,"), json); // a JSON boolean, as the analyzer requires
        assertEquals(Path.of(System.getProperty("user.dir")).toRealPath().toString(), marker.get("projectDirectory"));
        assertTrue(((Number) marker.get("capturedAt")).longValue() > 0);
        assertEquals(Set.of("probeFailed", "projectDirectory", "capturedAt"), marker.keySet());
    }

    @Test void successfulCaptureWritesNoMarker() throws Exception {
        Path output = dir.resolve("probe");
        withOutput(output, () -> {
            try (GenericApplicationContext context = new GenericApplicationContext()) {
                context.registerBean("service", Object.class);
                new ProbeInitializer().initialize(context);
                context.refresh();
            }
        });
        try (var paths = Files.list(output)) {
            List<Path> files = paths.toList();
            assertEquals(1, files.size());
            assertFalse(Files.readString(files.get(0)).contains("probeFailed"));
        }
    }

    /** Fails the probe's class-location lookup, as a broken or hostile class loader could. */
    private static final class HostileLocations extends ClassLoader {
        HostileLocations(ClassLoader parent) {
            super(parent);
        }

        @Override
        public URL getResource(String name) {
            if (name.endsWith("$ExplodingLocation.class")) throw new IllegalStateException("planted-secret-location");
            return super.getResource(name);
        }
    }

    public static class ExplodingLocation {}

    private static String withOutput(Path output, Capture capture) throws Exception {
        String enabled = System.getProperty("dak.enabled");
        String previous = System.getProperty("dak.outputDirectory");
        var err = System.err;
        var bytes = new java.io.ByteArrayOutputStream();
        try (var errors = new java.io.PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            System.setProperty("dak.enabled", "true");
            System.setProperty("dak.outputDirectory", output.toString());
            System.setErr(errors);
            capture.run();
        } finally {
            System.setErr(err);
            restore("dak.enabled", enabled);
            restore("dak.outputDirectory", previous);
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    private static void restore(String key, String value) {
        if (value == null) System.clearProperty(key); else System.setProperty(key, value);
    }

    @FunctionalInterface private interface Capture { void run() throws Exception; }
}
