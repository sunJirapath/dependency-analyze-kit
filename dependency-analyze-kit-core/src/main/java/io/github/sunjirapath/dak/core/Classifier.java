package io.github.sunjirapath.dak.core;

import io.github.sunjirapath.dak.core.Evidence.Kind;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiPredicate;

/**
 * Joins bytecode references and probe reports into one verdict per declared dependency.
 *
 * <p>Evidence found on any artifact is credited to that artifact's <em>owner</em>: the declared dependency itself,
 * or the single declared dependency whose transitive closure contains it. Artifacts reachable from more than one
 * declared dependency have no owner and count for nobody (the starter rule), unless one of them is itself brought in
 * whole by all the others, or the artifact is the Boot module a declared starter is named after.
 */
public final class Classifier {

    public record Declared(ArtifactId id, String scope) {}

    public record Result(ArtifactId dependency, String scope, Verdict verdict, String summary, List<Evidence> evidence) {}

    /** Usage these dependencies have is invisible to bytecode and beans: SPI, logging, build-time tools. */
    static final Map<String, String> BUILT_IN_IGNORES = new LinkedHashMap<>();

    /** Starters whose matched auto-configuration is itself the usage (endpoints, filters, view resolvers). */
    static final List<String> BUILT_IN_SIDE_EFFECT = List.of(
            "org.springframework.boot:spring-boot-starter-actuator",
            "org.springframework.boot:spring-boot-starter-security",
            "org.springframework.boot:spring-boot-starter-oauth2-resource-server",
            "org.springframework.boot:spring-boot-starter-security-oauth2-resource-server",
            "org.springframework.boot:spring-boot-starter-thymeleaf",
            "org.springframework.boot:spring-boot-starter-freemarker",
            "org.springframework.boot:spring-boot-starter-mustache",
            "org.springframework.boot:spring-boot-starter-groovy-templates",
            "org.springframework.boot:spring-boot-starter-web-services",
            // annotation-driven: work through post-processors and advisors, which nothing injects
            "org.springframework.boot:spring-boot-starter-cache",
            "org.springframework.boot:spring-boot-starter-validation",
            "org.springframework.boot:spring-boot-starter-aop",
            "org.springframework.boot:spring-boot-starter-aspectj",
            "org.aspectj:aspectjweaver",
            "io.github.resilience4j:resilience4j-spring-boot*",
            // the framework calls the project's functions, so no edge points from project beans to it
            "org.springframework.cloud:spring-cloud-starter-stream-*",
            "org.springframework.cloud:spring-cloud-stream-binder-*",
            // providers that an auto-configuration picks up by class presence
            "io.micrometer:micrometer-registry-*",
            "com.github.ben-manes.caffeine:caffeine",
            "io.github.openfeign:feign-okhttp",
            "io.github.openfeign:feign-hc5",
            "cn.dev33:sa-token-redis*",
            // switched on by presence or configuration alone: UIs, exporters, codecs, protocols
            "org.springframework.boot:spring-boot-starter-opentelemetry",
            "org.springframework.boot:spring-boot-starter-h2console",
            "org.springframework.boot:spring-boot-h2console",
            "io.micrometer:micrometer-tracing-bridge-*",
            "org.springframework.boot:spring-boot-micrometer-tracing-*",
            "io.zipkin.reporter2:zipkin-reporter-*",
            "org.springframework.cloud:spring-cloud-starter-netflix-eureka-*",
            "org.springframework.cloud:spring-cloud-starter-config",
            "org.springframework.cloud:spring-cloud-starter-circuitbreaker-*",
            "org.springdoc:springdoc-openapi-starter-*",
            "org.springframework.modulith:spring-modulith-actuator",
            "com.fasterxml.jackson.dataformat:jackson-dataformat-xml",
            "tools.jackson.dataformat:jackson-dataformat-xml",
            // embedded server and web framework: they run the app, nothing injects them
            "org.springframework.boot:spring-boot-starter-web",
            "org.springframework.boot:spring-boot-starter-webmvc",
            "org.springframework.boot:spring-boot-starter-webflux",
            "org.springframework.boot:spring-boot-starter-jetty",
            "org.springframework.boot:spring-boot-starter-tomcat",
            "org.springframework.boot:spring-boot-starter-reactor-netty",
            "org.springframework.boot:spring-boot-starter-undertow");

    /** artifactId words that say nothing about which auto-configuration belongs to a dependency. */
    private static final Set<String> GENERIC_WORDS = Set.of("spring", "boot", "starter", "data", "autoconfigure");

    static {
        String jdbc = "JDBC driver, loaded through ServiceLoader";
        for (String p : List.of("com.h2database:h2", "org.hsqldb:hsqldb", "org.apache.derby:derby*",
                "org.postgresql:postgresql", "com.mysql:mysql-connector-j", "mysql:mysql-connector-java",
                "org.mariadb.jdbc:mariadb-java-client", "com.oracle.database.jdbc:ojdbc*",
                "com.microsoft.sqlserver:mssql-jdbc")) {
            BUILT_IN_IGNORES.put(p, jdbc);
        }
        String logging = "logging backend or bridge, bound at runtime";
        for (String p : List.of("ch.qos.logback:*", "org.apache.logging.log4j:log4j-slf4j2-impl",
                "org.slf4j:jul-to-slf4j", "org.slf4j:jcl-over-slf4j", "org.slf4j:log4j-over-slf4j",
                "org.springframework.boot:spring-boot-starter-logging",
                "org.springframework.boot:spring-boot-starter-log4j2", "net.logstash.logback:logstash-logback-encoder")) {
            BUILT_IN_IGNORES.put(p, logging);
        }
        BUILT_IN_IGNORES.put("org.ehcache:ehcache", "JCache provider, loaded through ServiceLoader");
        BUILT_IN_IGNORES.put("org.apache.commons:commons-pool2", "connection pool, switched on by class presence");
        for (String p : List.of("io.jsonwebtoken:jjwt-impl", "io.jsonwebtoken:jjwt-jackson", "io.jsonwebtoken:jjwt-gson")) {
            BUILT_IN_IGNORES.put(p, "implementation loaded through ServiceLoader");
        }
        BUILT_IN_IGNORES.put("org.flywaydb:flyway-database-*", "Flyway database support, loaded through ServiceLoader");
        BUILT_IN_IGNORES.put("org.flywaydb:flyway-mysql", "Flyway database support, loaded through ServiceLoader");
        for (String p : List.of("org.flywaydb:flyway-core", "org.liquibase:liquibase-core",
                "org.springframework.boot:spring-boot-starter-flyway", "org.springframework.boot:spring-boot-starter-liquibase")) {
            BUILT_IN_IGNORES.put(p, "startup migrations can run without an application bean consumer; review migrations manually");
        }
        BUILT_IN_IGNORES.put("org.thymeleaf.extras:thymeleaf-extras-springsecurity*",
                "Thymeleaf dialect, registered by auto-configuration on class presence");
        BUILT_IN_IGNORES.put("org.webjars:*", "static web resources, served from the classpath");
        BUILT_IN_IGNORES.put("org.webjars.npm:*", "static web resources, served from the classpath");
        // no auto-configuration of their own, so a side-effect entry would never apply
        for (String p : List.of("com.fasterxml.jackson.module:jackson-module-kotlin",
                "tools.jackson.module:jackson-module-kotlin", "org.jetbrains.kotlin:kotlin-reflect")) {
            BUILT_IN_IGNORES.put(p, "Kotlin support, found reflectively by Spring and Jackson");
        }
        // shortcut: kotlin-stdlib, shared with every other Kotlin library, has no single owner, so its evidence never
        // reaches these; credit a lone re-export claimant if more such jars turn up
        BUILT_IN_IGNORES.put("org.jetbrains.kotlin:kotlin-stdlib-jdk*",
                "merged into kotlin-stdlib since Kotlin 1.8, kept as the route to it");
        BUILT_IN_IGNORES.put("org.eclipse.jetty.http2:*", "Jetty protocol module, enabled by server configuration");
        BUILT_IN_IGNORES.put("org.eclipse.jetty:jetty-alpn-*", "Jetty protocol module, enabled by server configuration");
        BUILT_IN_IGNORES.put("com.twelvemonkeys.imageio:*", "ImageIO plugin, loaded through ServiceLoader");
        BUILT_IN_IGNORES.put("org.apache.pdfbox:jbig2-imageio", "ImageIO plugin, loaded through ServiceLoader");
        BUILT_IN_IGNORES.put("io.grpc:grpc-netty*", "gRPC transport, loaded through ServiceLoader");
        BUILT_IN_IGNORES.put("org.hibernate.orm:hibernate-vector", "Hibernate type contributor, loaded through ServiceLoader");
        for (String engine : List.of("okhttp", "cio", "apache", "java", "jetty")) {
            BUILT_IN_IGNORES.put("io.ktor:ktor-client-" + engine + "*", "Ktor client engine, loaded through ServiceLoader");
        }
        BUILT_IN_IGNORES.put("software.amazon.awssdk:sts",
                "STS credentials provider, loaded reflectively by the AWS SDK default credentials chain");
        // shortcut: mcp-core, shared with mcp-spring-*, has no single owner, so the bundle never gets its evidence;
        // credit a lone re-export claimant if more such bundles turn up
        BUILT_IN_IGNORES.put("io.modelcontextprotocol.sdk:mcp", "MCP SDK bundle, kept as the route to mcp-core");
        BUILT_IN_IGNORES.put("io.modelcontextprotocol.sdk:mcp-json-jackson*", "MCP JSON mapper, loaded through ServiceLoader");
        BUILT_IN_IGNORES.put("org.springframework.boot:spring-boot-properties-migrator",
                "ApplicationListener registered through spring.factories, reports renamed properties at startup");
        BUILT_IN_IGNORES.put("io.github.openfeign:feign-micrometer",
                "Feign capability, applied in per-client contexts the probe does not see");
        BUILT_IN_IGNORES.put("org.springframework.boot:spring-boot-configuration-processor", "annotation processor");
        BUILT_IN_IGNORES.put("org.projectlombok:lombok", "annotation processor");
        BUILT_IN_IGNORES.put("org.mapstruct:mapstruct-processor", "annotation processor");
        BUILT_IN_IGNORES.put("org.projectlombok:lombok-mapstruct-binding", "annotation processor");
        BUILT_IN_IGNORES.put("io.soabase.record-builder:record-builder-core", "annotation processor");
        BUILT_IN_IGNORES.put("org.springframework.boot:spring-boot-devtools", "development-time tooling");
        BUILT_IN_IGNORES.put("org.springframework.boot:spring-boot-docker-compose", "development-time tooling");
        BUILT_IN_IGNORES.put("io.github.sunjirapath:dependency-analyze-kit-spring-probe",
                "DAK's own probe, declared on the test classpath to produce evidence");
    }

    private final List<String> ignored;
    private final List<String> sideEffect;
    private final Set<ArtifactId> modules;

    /** Patterns are {@code groupId:artifactId} with {@code *} wildcards; they extend the built-in lists. */
    public Classifier(Collection<String> ignored, Collection<String> sideEffect) {
        this(ignored, sideEffect, Set.of());
    }

    /**
     * @param modules sibling modules of the same build: their beans are project code, picked up by component scan,
     *                so they count as project beans and credit the module
     */
    public Classifier(Collection<String> ignored, Collection<String> sideEffect, Set<ArtifactId> modules) {
        ignored.forEach(Classifier::requireGroupArtifact);
        sideEffect.forEach(Classifier::requireGroupArtifact);
        this.ignored = List.copyOf(ignored);
        this.sideEffect = new ArrayList<>(BUILT_IN_SIDE_EFFECT);
        this.sideEffect.addAll(sideEffect);
        this.modules = Set.copyOf(modules);
    }

    /** A bare artifact name never matches {@link ArtifactId#matches}; fail loudly instead of ignoring nothing. */
    private static void requireGroupArtifact(String pattern) {
        String trimmed = pattern == null ? "" : pattern.trim();
        int colon = trimmed.indexOf(':');
        if (colon <= 0 || colon != trimmed.lastIndexOf(':') || colon == trimmed.length() - 1
                || trimmed.substring(0, colon).isBlank() || trimmed.substring(colon + 1).isBlank()) {
            throw new IllegalArgumentException(
                    "Invalid groupId:artifactId pattern; bare artifact names never match");
        }
    }

    /**
     * Maps every artifact to its owning declared dependency.
     *
     * <p>A test-scope dependency cannot replace a main-scope one, so its claim on an artifact only counts when no
     * main-scope dependency claims it too. Otherwise {@code spring-boot-starter-test}, which pulls in
     * {@code spring-boot-starter}, would make every Boot jar shared.
     *
     * <p>When one Boot starter's whole closure, the starter itself aside, is inside every other claimant's (a starter
     * that a declared library also pulls in, or one whose jars another starter also brings), that starter owns
     * the artifact: it is how the project gets it directly.
     *
     * <p>Otherwise the artifact belongs to a claimant {@code spring-boot-starter-X} when every claimant pulls in the
     * Boot module {@code spring-boot-X}: Boot 4 splits each starter into a module that libraries (springdoc, other
     * starters) often pull in as well, and those reach the artifact through it.
     *
     * @param closures   each declared dependency to its transitive closure
     * @param testScoped the declared dependencies with test scope
     */
    public static Map<ArtifactId, ArtifactId> owners(Map<ArtifactId, ? extends Collection<ArtifactId>> closures,
                                                     Set<ArtifactId> testScoped) {
        return owners(closures, testScoped, Set.of());
    }

    /**
     * As {@link #owners(Map, Set)}, and claims from runtime-scope dependencies give way to compile-scope ones the
     * same way: code compiles against an artifact through a compile-scope dependency, never a runtime-only one.
     *
     * @param runtimeScoped the declared dependencies with runtime scope
     */
    public static Map<ArtifactId, ArtifactId> owners(Map<ArtifactId, ? extends Collection<ArtifactId>> closures,
                                                     Set<ArtifactId> testScoped, Set<ArtifactId> runtimeScoped) {
        return owners(closures, (d, a) -> testScoped.contains(d), (d, a) -> runtimeScoped.contains(d));
    }

    /**
     * As {@link #owners(Map, Set, Set)}, with the scope decided per claim rather than per dependency: a dependency
     * declared more than once (a module and its test-jar) claims each artifact with the broadest of its declarations
     * that reaches it, so the test-jar's artifacts stay test claims and the main jar's stay compile claims.
     *
     * @param testClaim    whether declared dependency {@code d} claims artifact {@code a} for tests only
     * @param runtimeClaim whether {@code d} claims {@code a} for runtime only (asked only for claims that are not test)
     */
    public static Map<ArtifactId, ArtifactId> owners(Map<ArtifactId, ? extends Collection<ArtifactId>> closures,
                                                     BiPredicate<ArtifactId, ArtifactId> testClaim,
                                                     BiPredicate<ArtifactId, ArtifactId> runtimeClaim) {
        Map<ArtifactId, Set<ArtifactId>> claimedBy = new HashMap<>();
        closures.forEach((d, c) -> c.forEach(a -> claimedBy.computeIfAbsent(a, k -> new HashSet<>()).add(d)));
        Map<ArtifactId, ArtifactId> owner = new HashMap<>();
        claimedBy.forEach((a, ds) -> {
            Set<ArtifactId> main = new HashSet<>(ds);
            main.removeIf(d -> testClaim.test(d, a));
            Set<ArtifactId> compile = new HashSet<>(main);
            compile.removeIf(d -> runtimeClaim.test(d, a));
            Set<ArtifactId> claims = !compile.isEmpty() ? compile : main.isEmpty() ? ds : main;
            // the direct route to the artifact: a claimant every other claimant depends on, or a starter that every
            // other claimant brings in whole (itself aside); only starters for the latter: a library is declared for
            // its own classes, not for the jars it shares with a starter
            List<ArtifactId> direct = claims.size() == 1 ? List.copyOf(claims) : claims.stream().filter(d ->
                    claims.stream().allMatch(o -> o.equals(d) || closures.get(o).contains(d))
                    || starter(d) && claims.stream().allMatch(o -> o.equals(d)
                    || closures.get(d).stream().allMatch(x -> x.equals(d)
                            || !x.equals(o) && closures.get(o).contains(x)))).toList();
            if (direct.size() == 1) {
                owner.put(a, direct.get(0));
                return;
            }
            List<ArtifactId> starters = claims.stream().filter(s -> bootModule(s) != null
                    && claims.stream().allMatch(o -> closures.get(o).contains(bootModule(s)))).toList();
            if (starters.size() == 1) {
                owner.put(a, starters.get(0));
            }
        });
        closures.keySet().forEach(d -> owner.put(d, d)); // a declared dependency always owns its own jar
        return owner;
    }

    private static boolean starter(ArtifactId d) {
        return d.groupId().equals("org.springframework.boot") && d.artifactId().startsWith("spring-boot-starter");
    }

    /** {@code spring-boot-X} for the Boot starter {@code spring-boot-starter-X}, otherwise null. */
    private static ArtifactId bootModule(ArtifactId starter) {
        String prefix = "spring-boot-starter-";
        return starter.groupId().equals("org.springframework.boot") && starter.artifactId().startsWith(prefix)
                ? new ArtifactId(starter.groupId(), "spring-boot-" + starter.artifactId().substring(prefix.length()))
                : null;
    }

    /**
     * @param declared dependencies to report on
     * @param owner    artifact to owning declared dependency, see {@link #owners}
     * @param bytecode artifacts referenced by project classes, with the referenced class names
     * @param probes   probe reports; empty means no runtime evidence, so nothing can be UNUSED
     */
    public List<Result> classify(List<Declared> declared, Map<ArtifactId, ArtifactId> owner,
                                 Map<ArtifactId, ? extends Collection<String>> bytecode, List<ProbeReport> probes) {
        return classify(declared, owner, bytecode, probes, List.of());
    }

    /** Incomplete scans or probe sets cannot establish absence of usage. */
    public List<Result> classify(List<Declared> declared, Map<ArtifactId, ArtifactId> owner,
                                 Map<ArtifactId, ? extends Collection<String>> bytecode, List<ProbeReport> probes,
                                 List<String> problems) {
        return classify(declared, owner, bytecode, probes, problems, Map.of());
    }

    /** Dynamic registrations belong to the declared jar itself, never its transitive closure. */
    public List<Result> classify(List<Declared> declared, Map<ArtifactId, ArtifactId> owner,
                                 Map<ArtifactId, ? extends Collection<String>> bytecode, List<ProbeReport> probes,
                                 List<String> problems, Map<ArtifactId, String> dynamicRegistrations) {
        return analyze(declared, owner, bytecode, probes, problems, dynamicRegistrations).results();
    }

    /**
     * The verdicts and every reason the analysis is incomplete.
     *
     * @param results  as {@link #classify}
     * @param problems the caller's problems followed by those found in the probe evidence itself, such as a reached
     *                 bean whose class location could not be resolved; report and gate on these, not the caller's list
     */
    public record Analysis(List<Result> results, List<String> problems) {}

    /** As {@link #classify}, also returning the problems found in the evidence; the caller's list is not modified. */
    public Analysis analyze(List<Declared> declared, Map<ArtifactId, ArtifactId> owner,
                            Map<ArtifactId, ? extends Collection<String>> bytecode, List<ProbeReport> probes,
                            List<String> problems, Map<ArtifactId, String> dynamicRegistrations) {
        Set<String> analysisProblems = new LinkedHashSet<>(problems);
        Map<ArtifactId, Set<Evidence>> found = new HashMap<>();
        bytecode.forEach((a, classes) -> credit(found, owner, Set.of(a), new Evidence(Kind.BYTECODE,
                a + ": " + classes.stream().sorted().findFirst().orElse("?")
                        + (classes.size() > 1 ? " (+" + (classes.size() - 1) + " more)" : ""))));
        for (ProbeReport probe : probes) {
            for (ProbeReport.AutoConfig ac : probe.autoConfigs()) {
                if (ac.name().contains("#")) {
                    continue; // ponytail: @Bean-method outcomes are noise next to their class's outcome
                }
                credit(found, owner, ac.artifacts(), ac.matched()
                        ? new Evidence(Kind.AUTOCONFIG_MATCHED, ac.name() + " matched")
                        : new Evidence(Kind.AUTOCONFIG_UNMATCHED,
                                ac.name() + " did not match: " + String.join("; ", ac.messages())));
            }
        }
        analysisProblems.addAll(beanEvidence(probes, found, owner, modules));

        boolean full = probes.stream().anyMatch(ProbeReport::fullAutoConfig);
        List<Result> results = new ArrayList<>();
        for (Declared d : declared) {
            // Canonical order: the summary picks the first evidence of a kind, so it must not depend on input order.
            List<Evidence> ev = new ArrayList<>(found.getOrDefault(d.id(), Set.of()));
            ev.sort(Comparator.comparing((Evidence e) -> e.kind().name()).thenComparing(Evidence::detail));
            Evidence bytecodeEv = first(ev, Kind.BYTECODE);
            Evidence beanEv = first(ev, Kind.BEAN);
            Evidence matched = first(ev, Kind.AUTOCONFIG_MATCHED);
            Evidence unmatched = first(ev, Kind.AUTOCONFIG_UNMATCHED);
            Verdict verdict;
            String summary;
            if (bytecodeEv != null) {
                verdict = Verdict.USED_BYTECODE;
                summary = bytecodeEv.detail();
            } else if (beanEv != null) {
                verdict = Verdict.USED_BEAN;
                summary = beanEv.detail();
            } else if (matched != null && sideEffect.stream().anyMatch(d.id()::matches)) {
                verdict = Verdict.USED_AUTOCONFIG;
                summary = matched.detail();
            } else if (probes.isEmpty()) {
                verdict = Verdict.UNKNOWN;
                summary = "no probe report: no Spring context started in the tests, or the probe is not wired"
                        + " (run with -Ddak.enabled=true and the spring-probe on the test classpath)";
            } else if (!full) {
                verdict = Verdict.UNKNOWN;
                summary = "only slice-test contexts observed; add a @SpringBootTest";
            } else {
                verdict = Verdict.UNUSED_CANDIDATE;
                summary = matched != null ? matchedButUnused(ev, d.id())
                        : unmatched != null ? unmatched.detail()
                        : "no bytecode reference, bean or auto-configuration";
            }
            if (verdict == Verdict.UNUSED_CANDIDATE && !analysisProblems.isEmpty()) {
                verdict = Verdict.UNKNOWN;
                summary = "incomplete dependency analysis; retain dependency";
            }
            String registration = dynamicRegistrations.get(d.id());
            boolean springOnly = DynamicRegistrations.FACTORIES.equals(registration)
                    || DynamicRegistrations.IMPORTS.equals(registration);
            if (verdict == Verdict.UNUSED_CANDIDATE && registration != null
                    && !(springOnly && (matched != null || unmatched != null))) {
                verdict = Verdict.UNKNOWN;
                summary = "ships dynamic-loading registrations (" + registration + "); retain dependency";
            }
            if (verdict == Verdict.UNUSED_CANDIDATE && ("test".equals(d.scope()) || "provided".equals(d.scope()))) {
                verdict = Verdict.UNKNOWN;
                summary = d.scope() + " scope: probe evidence cannot show it is unused; retain dependency";
            }
            if (verdict == Verdict.UNUSED_CANDIDATE || verdict == Verdict.UNKNOWN) {
                String reason = ignoreReason(d.id());
                if (reason != null) {
                    verdict = Verdict.IGNORED;
                    summary = reason;
                    ev.add(0, new Evidence(Kind.IGNORED, reason));
                }
            }
            results.add(new Result(d.id(), d.scope(), verdict, summary, ev));
        }
        return new Analysis(results, List.copyOf(analysisProblems));
    }

    /** Credits beans reachable from a project bean through injection / depends-on edges. */
    private static List<String> beanEvidence(List<ProbeReport> probes, Map<ArtifactId, Set<Evidence>> found,
                                     Map<ArtifactId, ArtifactId> owner, Set<ArtifactId> modules) {
        Set<String> problems = new LinkedHashSet<>();
        Map<String, List<Integer>> contextsByKey = new HashMap<>();
        Map<BeanKey, ProbeReport.Bean> beans = new LinkedHashMap<>();
        for (int i = 0; i < probes.size(); i++) {
            ProbeReport probe = probes.get(i);
            if (probe.contextKey() != null) {
                contextsByKey.computeIfAbsent(probe.contextKey(), k -> new ArrayList<>()).add(i);
            }
            int snapshot = i;
            probe.beans().forEach(b -> beans.put(new BeanKey(snapshot, b.name()), b));
        }
        Set<BeanKey> roots = new LinkedHashSet<>();
        Map<BeanKey, List<BeanKey>> products = new HashMap<>();
        beans.forEach((key, bean) -> {
            if (bean.sideEffect()) {
                credit(found, owner, bean.artifacts(), new Evidence(Kind.BEAN,
                        "side-effect bean '" + bean.name() + "' (" + bean.type() + ") runs at startup"));
            }
            if (bean.artifacts().contains(ArtifactId.PROJECT)) {
                roots.add(key);
            } else if (bean.artifacts().stream().anyMatch(modules::contains)) {
                roots.add(key);
                credit(found, owner, bean.artifacts(), new Evidence(Kind.BEAN,
                        "bean '" + key.name() + "' (" + bean.type() + ") of a project module"));
            }
            if (bean.factoryBean() != null) {
                for (BeanKey factory : resolveBeans(key.context(), bean.factoryBean(), probes, contextsByKey, beans)) {
                    products.computeIfAbsent(factory, k -> new ArrayList<>()).add(key);
                }
            }
        });
        // Expand all factory levels before traversal, regardless of bean definition order.
        Deque<BeanKey> factories = new ArrayDeque<>(roots);
        while (!factories.isEmpty()) {
            for (BeanKey product : products.getOrDefault(factories.poll(), List.of())) {
                if (roots.add(product)) {
                    factories.add(product);
                }
            }
        }

        Comparator<BeanKey> rootOrder = Comparator.comparing(BeanKey::name)
                .thenComparing(r -> beans.get(r).type(), Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(r -> probes.get(r.context()).contextKey(),
                        Comparator.nullsFirst(Comparator.naturalOrder()));
        Map<BeanKey, BeanKey> reachedFrom = new LinkedHashMap<>();
        Deque<BeanKey> queue = new ArrayDeque<>();
        roots.forEach(r -> { reachedFrom.put(r, r); queue.add(r); });
        while (!queue.isEmpty()) {
            BeanKey key = queue.poll();
            ProbeReport.Bean bean = beans.get(key);
            for (String dep : bean.dependencies()) {
                for (BeanKey dependency : resolveBeans(key.context(), dep, probes, contextsByKey, beans)) {
                    BeanKey root = reachedFrom.get(key);
                    BeanKey previous = reachedFrom.get(dependency);
                    // Propagate a smaller witness even if a shorter path reached this bean first.
                    if (previous == null || rootOrder.compare(root, previous) < 0) {
                        reachedFrom.put(dependency, root);
                        queue.add(dependency);
                    }
                }
            }
        }
        Map<BeanGroup, BeanKey> witnesses = new HashMap<>();
        reachedFrom.forEach((key, root) -> {
            if (!roots.contains(key)) {
                BeanGroup group = new BeanGroup(key.name(), beans.get(key).type());
                witnesses.merge(group, root, (a, b) -> rootOrder.compare(a, b) <= 0 ? a : b);
            }
        });
        reachedFrom.forEach((key, root) -> {
            ProbeReport.Bean bean = beans.get(key);
            if (!bean.unmappedLocations().isEmpty() && (!roots.contains(key)
                    || bean.artifacts().stream().anyMatch(modules::contains) || bean.factoryBean() != null)) {
                problems.add("reached bean '" + bean.name() + "' loaded from an unresolved location; retain dependencies");
            }
            if (!roots.contains(key)) {
                BeanGroup group = new BeanGroup(key.name(), bean.type());
                BeanKey witness = witnesses.get(group);
                credit(found, owner, bean.artifacts(), new Evidence(Kind.BEAN,
                        "bean '" + group.name() + "' (" + bean.type() + ") used by project bean '" + witness.name() + "'"));
            }
        });
        startupEvidence(probes, found, owner, contextsByKey, beans, reachedFrom.keySet(), rootOrder, problems);
        return List.copyOf(problems);
    }

    /**
     * Startup beans (runners, listeners, migrations) run although nothing injects them, so the beans they inject are
     * used too: a Flyway- or Liquibase-only service still needs its {@code DataSource}. Beans a project bean already
     * reaches keep that witness. The startup beans themselves are not credited here: runners and listeners credit
     * their own artifact above, and migration libraries keep their review note.
     */
    private static void startupEvidence(List<ProbeReport> probes, Map<ArtifactId, Set<Evidence>> found,
                                        Map<ArtifactId, ArtifactId> owner, Map<String, List<Integer>> contextsByKey,
                                        Map<BeanKey, ProbeReport.Bean> beans, Set<BeanKey> projectReached,
                                        Comparator<BeanKey> order, Set<String> problems) {
        Set<BeanKey> seeds = new LinkedHashSet<>();
        beans.forEach((key, bean) -> {
            if ((bean.sideEffect() || bean.migration()) && !projectReached.contains(key)) {
                seeds.add(key);
            }
        });
        Map<BeanKey, BeanKey> reachedFrom = new LinkedHashMap<>();
        Deque<BeanKey> queue = new ArrayDeque<>();
        seeds.forEach(s -> { reachedFrom.put(s, s); queue.add(s); });
        while (!queue.isEmpty()) {
            BeanKey key = queue.poll();
            for (String dep : beans.get(key).dependencies()) {
                for (BeanKey dependency : resolveBeans(key.context(), dep, probes, contextsByKey, beans)) {
                    if (projectReached.contains(dependency) || seeds.contains(dependency)) {
                        continue;
                    }
                    BeanKey seed = reachedFrom.get(key);
                    BeanKey previous = reachedFrom.get(dependency);
                    if (previous == null || order.compare(seed, previous) < 0) {
                        reachedFrom.put(dependency, seed);
                        queue.add(dependency);
                    }
                }
            }
        }
        Map<BeanGroup, BeanKey> witnesses = new HashMap<>();
        reachedFrom.forEach((key, seed) -> {
            if (!seeds.contains(key)) {
                witnesses.merge(new BeanGroup(key.name(), beans.get(key).type()), seed,
                        (a, b) -> order.compare(a, b) <= 0 ? a : b);
            }
        });
        reachedFrom.forEach((key, seed) -> {
            if (seeds.contains(key)) {
                return;
            }
            ProbeReport.Bean bean = beans.get(key);
            if (!bean.unmappedLocations().isEmpty()) {
                problems.add("reached bean '" + bean.name() + "' loaded from an unresolved location; retain dependencies");
            }
            BeanGroup group = new BeanGroup(key.name(), bean.type());
            credit(found, owner, bean.artifacts(), new Evidence(Kind.BEAN, "bean '" + group.name() + "' ("
                    + bean.type() + ") used by startup bean '" + witnesses.get(group).name() + "'"));
        });
    }

    private record BeanKey(int context, String name) {}

    private record BeanGroup(String name, String type) {
        private BeanGroup {
            name = name.replaceFirst("#[0-9]+$", "");
        }
    }

    /** Spring resolves a local bean before looking in its ancestors; unrelated contexts are never searched. */
    private static Set<BeanKey> resolveBeans(int context, String name, List<ProbeReport> probes,
                                             Map<String, List<Integer>> contextsByKey,
                                             Map<BeanKey, ProbeReport.Bean> beans) {
        Set<BeanKey> resolved = new LinkedHashSet<>();
        Set<Integer> visited = new HashSet<>();
        Deque<Integer> queue = new ArrayDeque<>();
        queue.add(context);
        while (!queue.isEmpty()) {
            int snapshot = queue.poll();
            if (!visited.add(snapshot)) {
                continue;
            }
            BeanKey key = new BeanKey(snapshot, name);
            if (beans.containsKey(key)) {
                resolved.add(key);
            } else {
                queue.addAll(contextsByKey.getOrDefault(probes.get(snapshot).parentContextKey(), List.of()));
            }
        }
        return resolved;
    }

    private static void credit(Map<ArtifactId, Set<Evidence>> found, Map<ArtifactId, ArtifactId> owner,
                               Set<ArtifactId> artifacts, Evidence evidence) {
        artifacts.stream().map(owner::get).filter(Objects::nonNull).distinct()
                .forEach(o -> found.computeIfAbsent(o, k -> new LinkedHashSet<>()).add(evidence));
    }

    /**
     * "RedisAutoConfiguration matched, but ..." — names the auto-configurations that look like they belong to the
     * dependency first (simple name contains a word of its artifactId), so the line isn't an arbitrary pick.
     */
    private static String matchedButUnused(List<Evidence> ev, ArtifactId id) {
        List<String> words = Arrays.stream(id.artifactId().toLowerCase(Locale.ROOT).split("-"))
                .filter(w -> w.length() > 2 && !GENERIC_WORDS.contains(w)).toList();
        List<String> names = ev.stream().filter(e -> e.kind() == Kind.AUTOCONFIG_MATCHED)
                .map(e -> e.detail().substring(e.detail().lastIndexOf('.', e.detail().indexOf(' ')) + 1,
                        e.detail().length() - " matched".length()))
                .map(n -> n.contains("$") ? n.substring(0, n.indexOf('$')) : n) // nested -> top-level class
                .distinct()
                .sorted(Comparator.comparing((String n) -> words.stream()
                                .noneMatch(n.toLowerCase(Locale.ROOT)::contains))
                        .thenComparingInt(String::length)
                        .thenComparing(n -> n))
                .toList();
        String shown = String.join(", ", names.subList(0, Math.min(2, names.size())))
                + (names.size() > 2 ? ", ..." : "");
        return names.size() == 1 ? shown + " matched, but no project class or bean uses it"
                : names.size() + " auto-configurations matched (" + shown + "), but no project class or bean uses them";
    }

    private static Evidence first(List<Evidence> ev, Kind kind) {
        return ev.stream().filter(e -> e.kind() == kind).findFirst().orElse(null);
    }

    private String ignoreReason(ArtifactId id) {
        for (String p : ignored) {
            if (id.matches(p)) {
                return "ignored by configuration (" + p + ")";
            }
        }
        for (Map.Entry<String, String> e : BUILT_IN_IGNORES.entrySet()) {
            if (id.matches(e.getKey())) {
                return "ignored: " + e.getValue();
            }
        }
        return null;
    }
}
