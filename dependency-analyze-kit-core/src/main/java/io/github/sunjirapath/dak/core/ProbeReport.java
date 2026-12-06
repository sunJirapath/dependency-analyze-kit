package io.github.sunjirapath.dak.core;

import com.fasterxml.jackson.jr.ob.JSON;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/** One application context as dumped by the spring-probe, with class locations resolved to artifacts. */
public record ProbeReport(String id, boolean fullAutoConfig, List<String> profiles,
                          List<AutoConfig> autoConfigs, List<Bean> beans, String contextKey, String parentContextKey,
                          String projectDirectory, long capturedAt) {

    public ProbeReport(String id, boolean fullAutoConfig, List<String> profiles,
                       List<AutoConfig> autoConfigs, List<Bean> beans, String contextKey, String parentContextKey) {
        this(id, fullAutoConfig, profiles, autoConfigs, beans, contextKey, parentContextKey, null, 0L);
    }

    /** Compatibility with reports collected before context hierarchy identifiers were recorded. */
    public ProbeReport(String id, boolean fullAutoConfig, List<String> profiles,
                       List<AutoConfig> autoConfigs, List<Bean> beans) {
        this(id, fullAutoConfig, profiles, autoConfigs, beans, null, null);
    }

    /** A condition-report source: an auto-configuration (or other conditional) class. */
    public record AutoConfig(String name, boolean matched, Set<ArtifactId> artifacts, List<String> messages) {}

    /**
     * A bean definition: the artifacts its classes came from and the beans injected into it.
     *
     * @param sideEffect a non-framework startup runner or listener
     * @param migration  a Flyway or Liquibase bean: it runs at startup, and the probe links it to every
     *                   {@code DataSource} because it takes one through an {@code ObjectProvider}, which Spring
     *                   does not record as a dependency
     */
    public record Bean(String name, String type, Set<ArtifactId> artifacts, String factoryBean, List<String> dependencies,
                       Set<String> unmappedLocations, boolean sideEffect, boolean migration) {
        public Bean(String name, String type, Set<ArtifactId> artifacts, String factoryBean, List<String> dependencies) {
            this(name, type, artifacts, factoryBean, dependencies, Set.of(), false, false);
        }

        public Bean(String name, String type, Set<ArtifactId> artifacts, String factoryBean, List<String> dependencies,
                    boolean sideEffect) {
            this(name, type, artifacts, factoryBean, dependencies, Set.of(), sideEffect, false);
        }

        public Bean(String name, String type, Set<ArtifactId> artifacts, String factoryBean, List<String> dependencies,
                    Set<String> unmappedLocations, boolean sideEffect) {
            this(name, type, artifacts, factoryBean, dependencies, unmappedLocations, sideEffect, false);
        }
    }

    /**
     * Reads one probe file. {@code locate} maps a class location (jar file or classes directory), as recorded or as
     * keyed by {@link #location}, to its artifact, {@link ArtifactId#PROJECT} for the project's own output, or null when unknown.
     */
    public static ProbeReport read(Path file, Function<String, ArtifactId> locate) throws IOException {
        return read(file, locate, new java.util.ArrayList<>());
    }

    /** Preserve diagnostics across all contexts: another valid context cannot repair missing evidence. */
    public static ProbeReport read(Path file, Function<String, ArtifactId> locate, List<String> problems) throws IOException {
        if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Probe report must be a regular file");
        }
        byte[] data;
        try (var in = Files.newInputStream(file)) {
            data = in.readNBytes(16 * 1024 * 1024 + 1);
        }
        if (data.length > 16 * 1024 * 1024) throw new IOException("Probe report exceeds 16 MiB");
        try {
            JsonFactory factory = JsonFactory.builder().streamReadConstraints(StreamReadConstraints.builder()
                    .maxNestingDepth(64).maxStringLength(1024 * 1024).maxNumberLength(20).build()).build();
            try (JsonParser parser = factory.createParser(data)) {
                parser.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
                if (parser.nextToken() != JsonToken.START_OBJECT) throw new IOException("Expected probe object");
                int depth = 1;
                while (depth > 0) {
                    JsonToken token = parser.nextToken();
                    if (token == null) throw new IOException("Truncated probe object");
                    if (token.isStructStart()) depth++;
                    if (token.isStructEnd()) depth--;
                    if (token == JsonToken.VALUE_STRING) parser.getText();
                }
                if (parser.nextToken() != null) throw new IOException("Trailing probe data");
            }
            Map<String, Object> m = JSON.std.mapFrom(data);
            if (Boolean.TRUE.equals(m.get("probeFailed"))) {
                throw new CaptureFailed(m.get("projectDirectory") instanceof String dir ? dir : null,
                        m.get("capturedAt") instanceof Number time ? time.longValue() : 0L);
            }
            return decode(m, locate, problems);
        } catch (CaptureFailed e) {
            throw e;
        } catch (RuntimeException | IOException e) {
            // Parser exceptions can contain source excerpts, including credentials.
            throw new IOException("Invalid probe report (JSON, schema or field types)");
        }
    }

    private static ProbeReport decode(Map<String, Object> m, Function<String, ArtifactId> locate,
                                      List<String> problems) throws IOException {
        if (m.containsKey("schemaVersion") && !Integer.valueOf(1).equals(m.get("schemaVersion"))) {
            throw new IOException("Unsupported probe schema");
        }
        Set<String> names = new LinkedHashSet<>();
        boolean complete = m.get("autoConfigs") instanceof List && m.get("beans") instanceof List
                && m.get("profiles") instanceof List && m.get("id") instanceof String id && !id.isBlank()
                && m.get("capturedAt") instanceof Number time && time.longValue() > 0;
        for (Map<String, Object> config : maps(m.get("autoConfigs"))) {
            complete &= config.get("locations") instanceof List && config.get("messages") instanceof List
                    && config.get("matched") instanceof Boolean;
        }
        for (Map<String, Object> bean : maps(m.get("beans"))) {
            if (!(bean.get("name") instanceof String name) || !names.add(name)) {
                throw new IOException("Missing or duplicate bean identity");
            }
            complete &= bean.get("locations") instanceof List && bean.get("dependencies") instanceof List;
        }
        if (Boolean.TRUE.equals(m.get("fullAutoConfig")) && !complete) {
            problems.add("Incomplete full-context probe report");
        }
        if (m.get("capturedAt") instanceof Number captured && captured.longValue() > System.currentTimeMillis()) {
            problems.add("Future probe capture timestamp");
        }
        return new ProbeReport(
                (String) m.get("id"),
                Boolean.TRUE.equals(m.get("fullAutoConfig")) && complete,
                strings(m.get("profiles")),
                maps(m.get("autoConfigs")).stream()
                        .map(a -> new AutoConfig(requiredString(a.get("name")), Boolean.TRUE.equals(a.get("matched")),
                                artifacts(a.get("locations"), locate).artifacts(), strings(a.get("messages"))))
                        .toList(),
                maps(m.get("beans")).stream()
                        .map(b -> {
                            Located locations = artifacts(b.get("locations"), locate);
                            return new Bean((String) b.get("name"), (String) b.get("type"),
                                    locations.artifacts(), (String) b.get("factoryBean"), strings(b.get("dependencies")),
                                    locations.unmappedLocations(), Boolean.TRUE.equals(b.get("sideEffect")),
                                    Boolean.TRUE.equals(b.get("migration")));
                        })
                        .toList(), (String) m.get("contextKey"), (String) m.get("parentContextKey"),
                (String) m.get("projectDirectory"),
                m.get("capturedAt") instanceof Number time ? time.longValue() : 0L);
    }

    /** Missing identity (including older probe versions) cannot establish which module produced evidence. */
    public boolean belongsTo(Path project) {
        return belongsTo(projectDirectory, capturedAt, project);
    }

    private static boolean belongsTo(String projectDirectory, long capturedAt, Path project) {
        return capturedAt <= System.currentTimeMillis() && sameModule(projectDirectory, project);
    }

    private static boolean sameModule(String projectDirectory, Path project) {
        if (projectDirectory == null || projectDirectory.isBlank()) return false;
        try {
            Path producer = Path.of(projectDirectory);
            return producer.isAbsolute() && location(producer).equals(location(project));
        } catch (java.nio.file.InvalidPathException e) {
            return false;
        }
    }

    /**
     * A marker the probe leaves when it could not capture a context: that context's evidence is missing, so the
     * analysis is incomplete however many other contexts were captured. It carries no context ID or error text.
     */
    public static final class CaptureFailed extends IOException {
        private final String projectDirectory;
        private final long capturedAt;

        CaptureFailed(String projectDirectory, long capturedAt) {
            super("Probe capture failed; runtime evidence incomplete");
            this.projectDirectory = projectDirectory;
            this.capturedAt = capturedAt;
        }

        public long capturedAt() {
            return capturedAt;
        }

        /**
         * Same module identity rule as {@link ProbeReport#belongsTo}: a marker from another module is not this one's.
         * A capture time in the future does not disown a marker, as it does a report: a report could otherwise pass
         * for current evidence, but a marker only ever makes the analysis incomplete, so skipping it would fail open.
         */
        public boolean belongsTo(Path project) {
            return sameModule(projectDirectory, project);
        }
    }

    /**
     * The key a class location is looked up by: its real path. {@code getCanonicalPath} resolves links on Windows only
     * from JDK 24, so a test JVM and a build JVM on different JDKs would key a jar under a junction differently.
     */
    public static String location(Path path) {
        try {
            return path.toRealPath().toString();
        } catch (IOException e) {
            return path.toAbsolutePath().normalize().toString();
        }
    }

    private record Located(Set<ArtifactId> artifacts, Set<String> unmappedLocations) {}

    private static Located artifacts(Object locations, Function<String, ArtifactId> locate) {
        Set<ArtifactId> out = new LinkedHashSet<>();
        Set<String> unmapped = new LinkedHashSet<>();
        for (String s : strings(locations)) {
            ArtifactId id = locate.apply(s);
            if (id == null) id = locate.apply(location(Path.of(s)));
            if (id != null) out.add(id);
            else unmapped.add(s);
        }
        return new Located(out, unmapped);
    }

    @SuppressWarnings("unchecked")
    private static List<String> strings(Object o) {
        if (o == null) return List.of();
        List<?> values = (List<?>) o;
        values.forEach(ProbeReport::requiredString);
        return (List<String>) values;
    }

    private static String requiredString(Object value) {
        if (!(value instanceof String s)) throw new IllegalArgumentException("Expected string");
        return s;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> maps(Object o) {
        return o == null ? List.of() : (List<Map<String, Object>>) o;
    }
}
