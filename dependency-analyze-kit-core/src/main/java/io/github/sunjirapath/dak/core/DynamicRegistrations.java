package io.github.sunjirapath.dak.core;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.jar.JarFile;

/** Registrations in a declared dependency's own jar that can cause invisible runtime usage. */
public final class DynamicRegistrations {
    static final String UNREADABLE = "jar unreadable";
    static final String SERVICES = "META-INF/services";
    /** spring.factories registering something other than legacy auto-configuration: listeners, initializers, ... */
    static final String FACTORIES_RUNTIME = "spring.factories non-auto-configuration entries";
    static final String FACTORIES = "spring.factories";
    static final String IMPORTS = "spring/*.imports";

    /** Strongest first: a GA with several jars (classifier variants) reports its strongest reason. */
    private static final List<String> PRIORITY = List.of(UNREADABLE, SERVICES, FACTORIES_RUNTIME, FACTORIES, IMPORTS);
    private static final String AUTO_CONFIGURATION_KEY = "org.springframework.boot.autoconfigure.EnableAutoConfiguration";
    private static final int METADATA_LIMIT = 1024 * 1024;

    private DynamicRegistrations() {}

    /** Unsafe or unreadable jars retain their dependency rather than establishing absence of registrations. */
    public static Map<ArtifactId, String> scan(Map<ArtifactId, Path> jars) {
        Map<ArtifactId, List<Path>> variants = new LinkedHashMap<>();
        jars.forEach((id, path) -> variants.put(id, List.of(path)));
        return scanAll(variants);
    }

    /**
     * As {@link #scan}, for every jar of each artifact: a dependency resolved as several files (classifier variants)
     * is retained by a registration in any of them.
     */
    public static Map<ArtifactId, String> scanAll(Map<ArtifactId, ? extends Collection<Path>> jars) {
        Map<ArtifactId, String> out = new LinkedHashMap<>();
        jars.forEach((id, paths) -> {
            String strongest = null;
            for (Path path : paths) {
                String reason;
                try {
                    reason = scan(path);
                } catch (IOException | SecurityException e) {
                    reason = UNREADABLE;
                }
                if (reason != null && (strongest == null || PRIORITY.indexOf(reason) < PRIORITY.indexOf(strongest))) {
                    strongest = reason;
                }
            }
            if (strongest != null) out.put(id, strongest);
        });
        return out;
    }

    private static String scan(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Non-regular jar");
        if (Files.size(path) > 256L * 1024 * 1024) throw new IOException("Jar exceeds 256 MiB");
        // Metadata only: avoid signature verification loading a manifest before its size is checked.
        try (JarFile jar = new JarFile(path.toFile(), false)) {
            if (jar.size() > 100_000) throw new IOException("Jar exceeds 100000 entries");
            Set<String> names = new HashSet<>();
            String reason = null;
            var entries = jar.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                String name = entry.getName();
                if (!names.add(name) || name.startsWith("/") || name.contains("\\")
                        || List.of(name.split("/")).contains("..")) {
                    throw new IOException("Unsafe or duplicate jar entry name");
                }
                boolean service = name.startsWith("META-INF/services/");
                boolean factories = name.equals("META-INF/spring.factories");
                boolean imports = name.startsWith("META-INF/spring/") && name.endsWith(".imports");
                if ((service || factories || imports || name.equalsIgnoreCase("META-INF/MANIFEST.MF"))
                        && (entry.getSize() < 0 || entry.getSize() > METADATA_LIMIT)) {
                    throw new IOException("Jar metadata exceeds 1 MiB");
                }
                if (entry.isDirectory()) continue;
                if (service) {
                    // A single byte establishes non-emptiness without inflating arbitrary metadata.
                    try (var in = jar.getInputStream(entry)) {
                        if (in.read() != -1) reason = SERVICES;
                    }
                } else if (factories && !SERVICES.equals(reason)) {
                    byte[] data;
                    try (var in = jar.getInputStream(entry)) {
                        data = in.readNBytes(METADATA_LIMIT + 1);
                    }
                    if (data.length > METADATA_LIMIT) throw new IOException("Jar metadata exceeds 1 MiB");
                    reason = onlyAutoConfiguration(data) ? FACTORIES : FACTORIES_RUNTIME;
                } else if (imports && reason == null) {
                    reason = IMPORTS;
                }
            }
            return reason;
        }
    }

    /**
     * Whether spring.factories registers nothing but legacy auto-configuration, which the probe's condition report
     * covers. Any other key with a value (listeners, initializers, environment post-processors, failure analyzers)
     * runs without leaving bean or condition evidence; unparseable content counts as such a registration.
     */
    private static boolean onlyAutoConfiguration(byte[] data) {
        Properties properties = new Properties();
        try {
            properties.load(new ByteArrayInputStream(data));
        } catch (IOException | IllegalArgumentException e) {
            return false;
        }
        for (String key : properties.stringPropertyNames()) {
            if (!key.equals(AUTO_CONFIGURATION_KEY) && !properties.getProperty(key).isBlank()) return false;
        }
        return true;
    }
}
