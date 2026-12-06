package io.github.sunjirapath.dak.probe;

import java.io.File;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.BeanFactoryUtils;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionEvaluationReport;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.context.annotation.ImportCandidates;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.core.type.classreading.SimpleMetadataReaderFactory;
import org.springframework.util.ClassUtils;
import org.springframework.util.MultiValueMap;

/**
 * Dumps the condition evaluation report and the bean graph of every refreshed context to
 * {@code ${dak.outputDirectory:target/dependency-analyze-kit}/context-<pid>-<n>-<uuid>.json}.
 * Does nothing unless {@code -Ddak.enabled=true}. Never fails the user's tests: a context it cannot capture leaves a
 * {@code "probeFailed":true} marker under the same naming instead, which makes the analysis incomplete.
 */
public class ProbeInitializer implements ApplicationContextInitializer<ConfigurableApplicationContext> {

    private static final AtomicInteger COUNTER = new AtomicInteger();
    private static final Map<ApplicationContext, String> CONTEXT_KEYS = new WeakHashMap<>();

    private static synchronized String contextKey(ApplicationContext context) {
        return context == null ? null : CONTEXT_KEYS.computeIfAbsent(context, c -> UUID.randomUUID().toString());
    }

    @Override
    public void initialize(ConfigurableApplicationContext context) {
        if (!Boolean.getBoolean("dak.enabled")) {
            return;
        }
        context.addApplicationListener((ApplicationListener<ApplicationEvent>) event -> {
            // same identity check as ConditionEvaluationReportLoggingListener: ignore parent/child refreshes
            if (event instanceof ContextRefreshedEvent refreshed && refreshed.getApplicationContext() == context) {
                try {
                    dump(context);
                } catch (Exception | LinkageError e) {
                    System.err.println("[dependency-analyze-kit] probe failed; runtime evidence unavailable");
                    markFailed();
                }
            }
        });
    }

    /**
     * Leaves a marker in place of the context that could not be captured, so the analysis reports incomplete
     * evidence instead of trusting the contexts that were captured. It carries no exception text or context ID.
     * Best effort: a marker that cannot be written leaves only the warning above.
     */
    private static void markFailed() {
        try {
            Path userDir = Path.of(System.getProperty("user.dir"));
            String projectDirectory;
            try {
                projectDirectory = userDir.toRealPath().toString();
            } catch (Exception e) {
                projectDirectory = userDir.toAbsolutePath().normalize().toString();
            }
            write(new Json().open('{').field("probeFailed").raw("true").field("projectDirectory").str(projectDirectory)
                    .field("capturedAt").raw(Long.toString(System.currentTimeMillis())).close('}').toString());
        } catch (Exception | LinkageError ignored) {
            // ponytail: never fail the user's tests; the console warning remains
        }
    }

    private static void dump(ConfigurableApplicationContext context) throws Exception {
        ConfigurableListableBeanFactory bf = context.getBeanFactory();
        ClassLoader cl = context.getClassLoader() != null ? context.getClassLoader() : ClassUtils.getDefaultClassLoader();
        ConditionEvaluationReport report = ConditionEvaluationReport.find(bf);
        Json json = new Json();
        json.open('{').field("id").str(context.getId())
                .field("projectDirectory").str(Path.of(System.getProperty("user.dir")).toRealPath().toString())
                .field("capturedAt").raw(Long.toString(System.currentTimeMillis()))
                .field("contextKey").str(contextKey(context))
                .field("parentContextKey").str(contextKey(context.getParent()))
                .field("fullAutoConfig").raw(String.valueOf(report != null && isFull(report, cl)))
                .field("profiles").strs(Arrays.asList(context.getEnvironment().getActiveProfiles()))
                .field("autoConfigs").open('[');
        if (report != null) {
            for (Map.Entry<String, ConditionEvaluationReport.ConditionAndOutcomes> e
                    : report.getConditionAndOutcomesBySource().entrySet()) {
                List<String> messages = new ArrayList<>();
                e.getValue().forEach(o -> {
                    if (!o.getOutcome().isMatch()) {
                        messages.add(ClassUtils.getShortName(o.getCondition().getClass()) + ": "
                                + (Boolean.getBoolean("dak.includeConditionMessages")
                                ? o.getOutcome().getMessage() : "condition message omitted"));
                    }
                });
                autoConfig(json, e.getKey(), e.getValue().isFullMatch(), messages, cl);
            }
            for (String name : report.getUnconditionalClasses()) {
                if (!report.getConditionAndOutcomesBySource().containsKey(name)) {
                    autoConfig(json, name, true, List.of(), cl);
                }
            }
            for (String excluded : report.getExclusions()) {
                autoConfig(json, excluded, false, List.of("excluded"), cl);
            }
        }
        json.close(']').field("beans").open('[');
        List<String> dataSources = null; // looked up once, and only when there is a migration bean
        for (String name : bf.getBeanDefinitionNames()) {
            Set<String> classes = new LinkedHashSet<>();
            String type = null;
            boolean sideEffect = false;
            boolean migration = false;
            try {
                Class<?> t = bf.getType(name, false);
                if (t != null && Proxy.isProxyClass(t)) {
                    // a JDK proxy class has no jar; the interfaces it implements do
                    Arrays.stream(t.getInterfaces()).map(Class::getName).forEach(classes::add);
                    type = classes.isEmpty() ? t.getName() : classes.iterator().next();
                } else if (t != null) {
                    type = ClassUtils.getUserClass(t).getName();
                    classes.add(type);
                }
                sideEffect = t != null && !ClassUtils.getUserClass(t).getName().startsWith("org.springframework.")
                        && sideEffectType(t);
                // no package filter: Boot's own SpringLiquibase subclass is a Spring class
                migration = t != null && migrationType(t);
            } catch (Exception | LinkageError ignored) {
                // ponytail: a type we cannot resolve contributes no evidence
            }
            BeanDefinition bd = bf.getMergedBeanDefinition(name);
            if (bd.getBeanClassName() != null) {
                classes.add(bd.getBeanClassName());
            }
            List<String> dependencies = new ArrayList<>(Arrays.asList(bf.getDependenciesForBean(name)));
            if (migration) {
                if (dataSources == null) {
                    dataSources = dataSourceNames(bf, cl);
                }
                for (String dataSource : dataSources) {
                    if (!dataSource.equals(name) && !dependencies.contains(dataSource)) {
                        dependencies.add(dataSource);
                    }
                }
            }
            json.open('{').field("name").str(name).field("type").str(type)
                    .field("locations").strs(locations(classes, cl))
                    .field("factoryBean").str(bd.getFactoryBeanName())
                    .field("dependencies").strs(dependencies);
            if (sideEffect) json.field("sideEffect").raw("true");
            if (migration) json.field("migration").raw("true");
            json.close('}');
        }
        json.close(']').close('}');
        write(json.toString());
    }

    /** Publishes one report atomically under a fresh name; never follows a linked output directory. */
    private static void write(String content) throws java.io.IOException {
        Path dir = Path.of(System.getProperty("dak.outputDirectory", "target/dependency-analyze-kit"));
        Path tempRoot = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize();
        for (Path p = dir.toAbsolutePath(); p != null; p = p.getParent()) {
            // Trust platform ancestors of the JVM temp root (macOS /var is a symlink).
            if (p.equals(tempRoot)) break;
            if (Files.isSymbolicLink(p)) throw new java.io.IOException("Symbolic probe directory");
        }
        Files.createDirectories(dir);
        Path temporary = Files.createTempFile(dir, ".dak-", ".tmp");
        try {
            Files.writeString(temporary, content);
            Files.move(temporary, dir.resolve("context-" + ProcessHandle.current().pid() + "-"
                    + COUNTER.incrementAndGet() + "-" + UUID.randomUUID() + ".json"), StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /** Match by name to avoid coupling the probe to runner/listener API versions. */
    private static boolean sideEffectType(Class<?> type) {
        if (type == null) return false;
        if (Set.of("org.springframework.boot.ApplicationRunner", "org.springframework.boot.CommandLineRunner",
                "org.springframework.context.ApplicationListener").contains(type.getName())) return true;
        for (Class<?> contract : type.getInterfaces()) {
            if (sideEffectType(contract)) return true;
        }
        return sideEffectType(type.getSuperclass());
    }

    private static final Set<String> MIGRATION_TYPES =
            Set.of("org.flywaydb.core.Flyway", "liquibase.integration.spring.SpringLiquibase");

    /** Flyway and Liquibase entry points and their subclasses, matched by name like {@link #sideEffectType}. */
    private static boolean migrationType(Class<?> type) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            if (MIGRATION_TYPES.contains(c.getName())) return true;
        }
        return false;
    }

    /**
     * Every {@code DataSource} bean, sorted. Boot hands Flyway and Liquibase their DataSource through an
     * {@code ObjectProvider}, which Spring does not record as a dependency, so a migration bean is linked to all of
     * them, including a parent context's. Matched by definition only: lazy beans are not created.
     */
    private static List<String> dataSourceNames(ConfigurableListableBeanFactory bf, ClassLoader cl) {
        try {
            Class<?> dataSource = ClassUtils.forName("javax.sql.DataSource", cl);
            return Arrays.stream(BeanFactoryUtils.beanNamesForTypeIncludingAncestors(bf, dataSource, true, false))
                    .sorted().toList();
        } catch (Exception | LinkageError e) {
            return List.of();
        }
    }

    /** Full auto-configuration (not a test slice): every registered auto-configuration was considered. */
    private static boolean isFull(ConditionEvaluationReport report, ClassLoader cl) {
        Set<String> considered = new HashSet<>(report.getConditionAndOutcomesBySource().keySet());
        considered.addAll(report.getUnconditionalClasses());
        considered.addAll(report.getExclusions());
        return considered.containsAll(ImportCandidates.load(AutoConfiguration.class, cl).getCandidates());
    }

    /**
     * An auto-configuration is attributed to its own jar and to the jars of its {@code @ConditionalOnClass} classes.
     * Boot 3.5.16 keeps every built-in auto-configuration in the shared spring-boot-autoconfigure jar, so the
     * classes it waits for are what tie it to a starter.
     */
    private static void autoConfig(Json json, String source, boolean matched, List<String> messages, ClassLoader cl) {
        String className = source.contains("#") ? source.substring(0, source.indexOf('#')) : source;
        Set<String> classes = new LinkedHashSet<>(List.of(className));
        try {
            MultiValueMap<String, Object> attrs = new SimpleMetadataReaderFactory(cl).getMetadataReader(className)
                    .getAnnotationMetadata().getAllAnnotationAttributes(ConditionalOnClass.class.getName(), true);
            if (attrs != null) {
                attrs.forEach((key, values) -> values.forEach(v -> classes.addAll(Arrays.asList((String[]) v))));
            }
        } catch (Exception ignored) {
            // ponytail: unreadable class keeps its own location only
        }
        json.open('{').field("name").str(source).field("matched").raw(String.valueOf(matched))
                .field("locations").strs(locations(classes, cl)).field("messages").strs(messages).close('}');
    }

    /** Jar file or classes directory each class was loaded from; JDK and unknown classes are skipped. */
    private static List<String> locations(Set<String> classes, ClassLoader cl) {
        Set<String> out = new LinkedHashSet<>();
        for (String c : classes) {
            String resource = c.replace('.', '/') + ".class";
            URL url = cl.getResource(resource);
            try {
                if (url == null) {
                    continue;
                }
                String s = url.toString();
                if (s.startsWith("jar:file:") && s.contains("!/")) {
                    out.add(new File(URI.create(s.substring(4, s.indexOf("!/")))).getCanonicalPath());
                } else if (s.startsWith("file:")) {
                    String file = new File(url.toURI()).getCanonicalPath();
                    out.add(file.substring(0, file.length() - resource.length() - 1));
                }
                // ponytail: jar:nested: (fat jar) and jrt: are skipped; the probe runs on the test classpath
            } catch (Exception ignored) {
                // unparseable location contributes nothing
            }
        }
        return new ArrayList<>(out);
    }

    /** Minimal JSON writer: keeps the probe free of dependencies on the user's test classpath. */
    private static final class Json {
        private final StringBuilder sb = new StringBuilder();
        private boolean first = true;

        Json open(char c) {
            comma();
            sb.append(c);
            first = true;
            return this;
        }

        Json close(char c) {
            sb.append(c);
            first = false;
            return this;
        }

        Json field(String name) {
            comma();
            quote(name);
            sb.append(':');
            first = true; // the value follows without a comma
            return this;
        }

        Json str(String s) {
            comma();
            if (s == null) {
                sb.append("null");
            } else {
                quote(s);
            }
            first = false;
            return this;
        }

        Json raw(String s) {
            comma();
            sb.append(s);
            first = false;
            return this;
        }

        Json strs(List<String> values) {
            open('[');
            values.forEach(this::str);
            return close(']');
        }

        private void comma() {
            if (!first) {
                sb.append(',');
            }
            first = false;
        }

        private void quote(String s) {
            sb.append('"');
            for (char ch : s.toCharArray()) {
                switch (ch) {
                    case '"' -> sb.append("\\\"");
                    case '\\' -> sb.append("\\\\");
                    case '\n' -> sb.append("\\n");
                    case '\r' -> sb.append("\\r");
                    case '\t' -> sb.append("\\t");
                    default -> {
                        if (ch < 0x20) {
                            sb.append(String.format("\\u%04x", (int) ch));
                        } else {
                            sb.append(ch);
                        }
                    }
                }
            }
            sb.append('"');
        }

        @Override
        public String toString() {
            return sb.toString();
        }
    }
}
