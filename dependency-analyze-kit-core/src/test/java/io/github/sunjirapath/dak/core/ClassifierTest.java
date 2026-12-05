package io.github.sunjirapath.dak.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.sunjirapath.dak.core.Classifier.Declared;
import io.github.sunjirapath.dak.core.Classifier.Result;
import io.github.sunjirapath.dak.core.Evidence.Kind;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClassifierTest {

    static final ArtifactId WEB = id("org.springframework.boot:spring-boot-starter-web");
    static final ArtifactId REDIS = id("org.springframework.boot:spring-boot-starter-data-redis");
    static final ArtifactId LANG3 = id("org.apache.commons:commons-lang3");
    static final ArtifactId H2 = id("com.h2database:h2");
    static final ArtifactId ACTUATOR = id("org.springframework.boot:spring-boot-starter-actuator");
    static final ArtifactId SPRING_WEB = id("org.springframework:spring-web");
    static final ArtifactId DATA_REDIS = id("org.springframework.data:spring-data-redis");
    static final ArtifactId ACTUATOR_AC = id("org.springframework.boot:spring-boot-actuator-autoconfigure");
    static final ArtifactId BOOT = id("org.springframework.boot:spring-boot");
    static final ArtifactId AUTOCONFIGURE = id("org.springframework.boot:spring-boot-autoconfigure");

    // web and redis both bring spring-boot + spring-boot-autoconfigure: those are shared
    static final Map<ArtifactId, ArtifactId> OWNERS = Classifier.owners(Map.of(
            WEB, Set.of(SPRING_WEB, BOOT, AUTOCONFIGURE),
            REDIS, Set.of(DATA_REDIS, BOOT, AUTOCONFIGURE),
            LANG3, Set.of(),
            H2, Set.of(),
            ACTUATOR, Set.of(ACTUATOR_AC, BOOT, AUTOCONFIGURE)), Set.of());

    static final List<Declared> DECLARED = List.of(
            new Declared(WEB, "compile"), new Declared(REDIS, "compile"), new Declared(LANG3, "compile"),
            new Declared(H2, "runtime"), new Declared(ACTUATOR, "compile"));

    final Classifier classifier = new Classifier(List.of(), List.of());

    @Test
    void ownersCreditExclusiveTransitivesAndNeverSharedOnes() {
        assertEquals(WEB, OWNERS.get(SPRING_WEB));
        assertEquals(REDIS, OWNERS.get(DATA_REDIS));
        assertNull(OWNERS.get(BOOT));
        assertEquals(LANG3, OWNERS.get(LANG3));
    }

    @Test
    void declaredDependencyOwnsItsJarEvenWhenAlsoTransitive() {
        Map<ArtifactId, ArtifactId> owners = Classifier.owners(Map.of(WEB, Set.of(LANG3), LANG3, Set.of()), Set.of());
        assertEquals(LANG3, owners.get(LANG3));
    }

    @Test
    void testScopeClaimsDoNotShareMainScopeJars() {
        ArtifactId starter = id("org.springframework.boot:spring-boot-starter");
        ArtifactId starterTest = id("org.springframework.boot:spring-boot-starter-test");
        ArtifactId springTest = id("org.springframework:spring-test");
        Map<ArtifactId, ArtifactId> owners = Classifier.owners(Map.of(
                starter, Set.of(BOOT, AUTOCONFIGURE),
                starterTest, Set.of(starter, BOOT, AUTOCONFIGURE, springTest)), Set.of(starterTest));
        assertEquals(starter, owners.get(BOOT));
        assertEquals(starterTest, owners.get(springTest));
    }

    @Test
    void webRedisApp() {
        // redis auto-config matches on class presence and creates beans nobody injects
        ProbeReport probe = new ProbeReport("app", true, List.of(), List.of(
                ac("o.s.b.a.data.redis.RedisAutoConfiguration", true, AUTOCONFIGURE, DATA_REDIS),
                ac("o.s.b.a.data.redis.RedisAutoConfiguration#redisTemplate", true, AUTOCONFIGURE, DATA_REDIS)),
                List.of(bean("app", "demo.App", null, List.of(), ArtifactId.PROJECT),
                        bean("helloController", "demo.HelloController", null, List.of(), ArtifactId.PROJECT),
                        bean("redisTemplate", "o.s.d.r.c.RedisTemplate", null, List.of("redisConnectionFactory"), DATA_REDIS)));
        Map<ArtifactId, Result> r = run(Map.of(SPRING_WEB, Set.of("org.springframework.web.bind.annotation.RestController"),
                BOOT, Set.of("org.springframework.boot.SpringApplication")), probe);

        assertEquals(Verdict.USED_BYTECODE, r.get(WEB).verdict());
        assertTrue(r.get(WEB).summary().contains("RestController"));
        assertEquals(Verdict.UNUSED_CANDIDATE, r.get(REDIS).verdict());
        assertEquals("RedisAutoConfiguration matched, but no project class or bean uses it", r.get(REDIS).summary());
        assertEquals(1, r.get(REDIS).evidence().size(), "bean-method outcomes are skipped");
        assertEquals(Verdict.UNUSED_CANDIDATE, r.get(LANG3).verdict());
        assertEquals(Verdict.IGNORED, r.get(H2).verdict());
    }

    @Test
    void unusedSummaryNamesTheAutoConfigsThatBelongToTheDependencyFirst() {
        ProbeReport probe = new ProbeReport("app", true, List.of(), List.of(
                ac("o.s.b.a.data.web.DataWebAutoConfiguration", true, DATA_REDIS),
                ac("o.s.b.a.cache.CacheAutoConfiguration", true, DATA_REDIS),
                ac("o.s.b.a.data.redis.RedisAnnotationDrivenConfiguration$EnableRedisRepositories", true, DATA_REDIS),
                ac("o.s.b.a.data.redis.RedisAutoConfiguration", true, DATA_REDIS)), List.of());
        assertEquals("4 auto-configurations matched (RedisAutoConfiguration, RedisAnnotationDrivenConfiguration, ...), "
                + "but no project class or bean uses them", run(Map.of(), probe).get(REDIS).summary());
    }

    @Test
    void beanReachableFromProjectBeanIsUsed() {
        ProbeReport probe = new ProbeReport("app", true, List.of(), List.of(), List.of(
                bean("service", "demo.Service", null, List.of("redisTemplate"), ArtifactId.PROJECT),
                bean("redisTemplate", "o.s.d.r.c.RedisTemplate", null, List.of("redisConnectionFactory"), DATA_REDIS)));
        Result redis = run(Map.of(), probe).get(REDIS);
        assertEquals(Verdict.USED_BEAN, redis.verdict());
        assertEquals("bean 'redisTemplate' (o.s.d.r.c.RedisTemplate) used by project bean 'service'", redis.summary());
    }

    @Test
    void beanDeclaredByProjectConfigurationIsARoot() {
        ProbeReport probe = new ProbeReport("app", true, List.of(), List.of(), List.of(
                bean("config", "demo.Config", null, List.of(), ArtifactId.PROJECT),
                bean("myClient", "o.s.web.client.RestClient", "config", List.of("redisTemplate"), SPRING_WEB),
                bean("redisTemplate", "o.s.d.r.c.RedisTemplate", null, List.of(), DATA_REDIS)));
        Map<ArtifactId, Result> r = run(Map.of(), probe);
        assertEquals(Verdict.USED_BEAN, r.get(REDIS).verdict());
        assertEquals(Verdict.UNUSED_CANDIDATE, r.get(WEB).verdict(), "a root bean is not evidence for its own jar");
    }

    @Test
    void nestedFactoryRootsDoNotDependOnBeanOrder() {
        var config = bean("config", "demo.Config", null, List.of(), ArtifactId.PROJECT);
        var factory = bean("factory", "demo.Factory", "config", List.of("config"), SPRING_WEB);
        var product = bean("client", "demo.Client", "factory", List.of("redisTemplate", "factory"), SPRING_WEB);
        var dependency = bean("redisTemplate", "x.RedisTemplate", null, List.of(), DATA_REDIS);
        for (var beans : List.of(List.of(config, factory, product, dependency),
                List.of(product, factory, config, dependency), List.of(dependency, factory, product, config))) {
            var probe = new ProbeReport("app", true, List.of(), List.of(), beans);
            var results = run(Map.of(), probe);
            assertEquals(Verdict.USED_BEAN, results.get(REDIS).verdict());
            assertEquals(Verdict.UNUSED_CANDIDATE, results.get(WEB).verdict(), "factory products remain roots");
        }
    }

    @Test
    void childBeanCanReachAncestorDependenciesEvenWhenContextIdsAreEqual() {
        var parent = context("parent-key", null, List.of(bean("redisTemplate", "x.RedisTemplate", null,
                List.of("connection"), DATA_REDIS), bean("connection", "x.Connection", null, List.of(), SPRING_WEB)));
        var child = context("child-key", "parent-key", List.of(bean("service", "demo.Service", null,
                List.of("redisTemplate"), ArtifactId.PROJECT),
                bean("connection", "demo.Replacement", null, List.of(), ArtifactId.PROJECT)));
        var results = run(Map.of(), child, parent);
        assertEquals(Verdict.USED_BEAN, results.get(REDIS).verdict());
        assertEquals(Verdict.USED_BEAN, results.get(WEB).verdict(), "continue traversing the parent bean's dependencies");
    }

    @Test
    void aChildBeanShadowsTheSameNamedAncestorBean() {
        var parent = context("parent-key", null, List.of(bean("redisTemplate", "x.RedisTemplate", null,
                List.of(), DATA_REDIS)));
        var child = context("child-key", "parent-key", List.of(
                bean("service", "demo.Service", null, List.of("redisTemplate"), ArtifactId.PROJECT),
                bean("redisTemplate", "demo.Replacement", null, List.of(), ArtifactId.PROJECT)));
        assertEquals(Verdict.UNUSED_CANDIDATE, run(Map.of(), parent, child).get(REDIS).verdict());
    }

    @Test
    void independentContextsNeverShareSameNamedBeansOrDisplayIds() {
        var library = context("first-key", null, List.of(bean("redisTemplate", "x.RedisTemplate", null,
                List.of(), DATA_REDIS)));
        var application = context("second-key", null, List.of(bean("service", "demo.Service", null,
                List.of("redisTemplate"), ArtifactId.PROJECT)));
        assertEquals(Verdict.UNUSED_CANDIDATE, run(Map.of(), library, application).get(REDIS).verdict());
    }

    @Test
    void missingParentAndCyclicHierarchyDoNotResolveUnrelatedBeans() {
        var missing = context("child", "missing", List.of(bean("service", "demo.Service", null,
                List.of("redisTemplate"), ArtifactId.PROJECT)));
        var cycle = context("loop", "loop", List.of(bean("anotherService", "demo.Service", null,
                List.of("redisTemplate"), ArtifactId.PROJECT)));
        assertEquals(Verdict.UNUSED_CANDIDATE, run(Map.of(), missing, cycle).get(REDIS).verdict());
    }

    @Test
    void repeatedRefreshSnapshotsPreserveEvidenceInEitherOrder() {
        var used = context("same-context", null, List.of(
                bean("service", "demo.Service", null, List.of("redisTemplate"), ArtifactId.PROJECT),
                bean("redisTemplate", "x.RedisTemplate", null, List.of(), DATA_REDIS)));
        var unused = context("same-context", null, List.of(
                bean("service", "demo.Service", null, List.of(), ArtifactId.PROJECT),
                bean("redisTemplate", "x.RedisTemplate", null, List.of(), DATA_REDIS)));
        assertEquals(Verdict.USED_BEAN, run(Map.of(), used, unused).get(REDIS).verdict());
        assertEquals(Verdict.USED_BEAN, run(Map.of(), unused, used).get(REDIS).verdict());
    }

    @Test
    void aLocalBeanOnlyShadowsItsOwnRefreshSnapshot() {
        var parent = context("parent", null, List.of(
                bean("redisTemplate", "x.RedisTemplate", null, List.of(), DATA_REDIS)));
        var shadowed = context("child", "parent", List.of(
                bean("service", "demo.Service", null, List.of("redisTemplate"), ArtifactId.PROJECT),
                bean("redisTemplate", "demo.Replacement", null, List.of(), ArtifactId.PROJECT)));
        var inherited = context("child", "parent", List.of(
                bean("service", "demo.Service", null, List.of("redisTemplate"), ArtifactId.PROJECT)));
        assertEquals(Verdict.USED_BEAN, run(Map.of(), parent, shadowed, inherited).get(REDIS).verdict());
        assertEquals(Verdict.USED_BEAN, run(Map.of(), inherited, shadowed, parent).get(REDIS).verdict());
    }

    @Test
    void separateRefreshSnapshotsNeverCreateSyntheticLocalPaths() {
        var first = context("same-context", null, List.of(
                bean("service", "demo.Service", null, List.of("client"), ArtifactId.PROJECT),
                bean("client", "x.Client", null, List.of(), SPRING_WEB),
                bean("redisTemplate", "x.RedisTemplate", null, List.of(), DATA_REDIS)));
        var second = context("same-context", null, List.of(
                bean("service", "demo.Service", null, List.of(), ArtifactId.PROJECT),
                bean("client", "x.Client", null, List.of("redisTemplate"), SPRING_WEB),
                bean("redisTemplate", "x.RedisTemplate", null, List.of(), DATA_REDIS)));
        assertEquals(Verdict.UNUSED_CANDIDATE, run(Map.of(), first, second).get(REDIS).verdict());
        assertEquals(Verdict.UNUSED_CANDIDATE, run(Map.of(), second, first).get(REDIS).verdict());
    }

    private static ProbeReport context(String key, String parentKey, List<ProbeReport.Bean> beans) {
        return new ProbeReport("application", true, List.of(), List.of(), beans, key, parentKey);
    }

    @Test
    void sharedArtifactsCountForNobody() {
        ProbeReport probe = new ProbeReport("app", true, List.of(), List.of(), List.of());
        Map<ArtifactId, Result> r = run(Map.of(BOOT, Set.of("org.springframework.boot.SpringApplication")), probe);
        assertEquals(Verdict.UNUSED_CANDIDATE, r.get(WEB).verdict());
        assertEquals(Verdict.UNUSED_CANDIDATE, r.get(REDIS).verdict());
    }

    @Test
    void starterAlsoPulledInByALibraryOwnsWhatItBrings() {
        ArtifactId helper = id("com.example:data-lib");
        ArtifactId mongoStarter = id("org.springframework.boot:spring-boot-starter-data-mongodb");
        ArtifactId dataMongo = id("org.springframework.data:spring-data-mongodb");
        Map<ArtifactId, ArtifactId> owners = Classifier.owners(Map.of(
                helper, Set.of(helper, mongoStarter, dataMongo, BOOT),
                mongoStarter, Set.of(mongoStarter, dataMongo, BOOT),
                WEB, Set.of(WEB, SPRING_WEB, BOOT)), Set.of());
        assertEquals(mongoStarter, owners.get(dataMongo));
        assertNull(owners.get(BOOT), "web does not bring the mongo starter, so spring-boot stays shared");

        Map<ArtifactId, Result> r = byId(classifier.classify(
                List.of(new Declared(helper, "compile"), new Declared(mongoStarter, "compile")), owners,
                Map.of(dataMongo, Set.of("org.springframework.data.mongodb.core.MongoTemplate")), List.of()));
        assertEquals(Verdict.USED_BYTECODE, r.get(mongoStarter).verdict());
    }

    @Test
    void starterOwnsTheBootModuleItIsNamedAfterEvenWhenALibraryPullsItIn() {
        ArtifactId springdoc = id("org.springdoc:springdoc-openapi-starter-webmvc-ui");
        ArtifactId validationStarter = id("org.springframework.boot:spring-boot-starter-validation");
        ArtifactId validation = id("org.springframework.boot:spring-boot-validation");
        ArtifactId webmvc = id("org.springframework.boot:spring-boot-webmvc");
        ArtifactId webmvcStarter = id("org.springframework.boot:spring-boot-starter-webmvc");
        Map<ArtifactId, ArtifactId> owners = Classifier.owners(Map.of(
                springdoc, Set.of(springdoc, validation, webmvc, BOOT),
                validationStarter, Set.of(validationStarter, validation, BOOT, AUTOCONFIGURE),
                webmvcStarter, Set.of(webmvcStarter, webmvc, BOOT, AUTOCONFIGURE)), Set.of());
        assertEquals(validationStarter, owners.get(validation));
        assertEquals(webmvcStarter, owners.get(webmvc));
        assertNull(owners.get(BOOT), "no starter is named after spring-boot itself");

        ProbeReport probe = new ProbeReport("app", true, List.of(),
                List.of(ac("o.s.b.validation.autoconfigure.ValidationAutoConfiguration", true, validation)), List.of());
        Map<ArtifactId, Result> r = byId(classifier.classify(List.of(new Declared(validationStarter, "compile")),
                owners, Map.of(), List.of(probe)));
        assertEquals(Verdict.USED_AUTOCONFIG, r.get(validationStarter).verdict());
    }

    @Test
    void starterOwnsWhatLibrariesReachThroughTheBootModuleItIsNamedAfter() {
        ArtifactId springdoc = id("org.springdoc:springdoc-openapi-starter-webmvc-ui");
        ArtifactId webmvc = id("org.springframework.boot:spring-boot-webmvc");
        ArtifactId webmvcStarter = id("org.springframework.boot:spring-boot-starter-webmvc");
        ArtifactId tomcat = id("org.springframework.boot:spring-boot-starter-tomcat");
        Map<ArtifactId, ArtifactId> owners = Classifier.owners(Map.of(
                springdoc, Set.of(springdoc, webmvc, SPRING_WEB, BOOT, id("org.webjars:swagger-ui")),
                webmvcStarter, Set.of(webmvcStarter, webmvc, SPRING_WEB, tomcat, BOOT)), Set.of());
        assertEquals(webmvcStarter, owners.get(SPRING_WEB));
        assertEquals(webmvcStarter, owners.get(BOOT));
    }

    @Test
    void starterWhoseJarsAnotherStarterAlsoBringsOwnsThem() {
        ArtifactId aspectjStarter = id("org.springframework.boot:spring-boot-starter-aspectj");
        ArtifactId jpaStarter = id("org.springframework.boot:spring-boot-starter-data-jpa");
        ArtifactId weaver = id("org.aspectj:aspectjweaver");
        ArtifactId aop = id("org.springframework:spring-aop");
        Map<ArtifactId, ArtifactId> owners = Classifier.owners(Map.of(
                aspectjStarter, Set.of(aspectjStarter, aop, weaver, BOOT),
                jpaStarter, Set.of(jpaStarter, aop, weaver, BOOT, id("org.hibernate.orm:hibernate-core"))), Set.of());
        assertEquals(aspectjStarter, owners.get(weaver));
        assertEquals(aspectjStarter, owners.get(BOOT));
    }

    @Test
    void libraryWhoseJarsAStarterAlsoBringsDoesNotOwnThem() {
        ArtifactId starter = id("org.springframework.boot:spring-boot-starter");
        ArtifactId library = id("com.example:feature-starter");
        ArtifactId autoconfigure = id("org.springframework.boot:spring-boot-autoconfigure");
        Map<ArtifactId, ArtifactId> owners = Classifier.owners(Map.of(
                starter, Set.of(starter, autoconfigure, BOOT, id("org.yaml:snakeyaml")),
                library, Set.of(library, autoconfigure, BOOT)), Set.of());
        assertNotEquals(library, owners.get(autoconfigure));
    }

    @Test
    void dependencyThatEveryOtherClaimantPullsInOwnsWhatTheyShare() {
        ArtifactId sibling = id("com.example:core");
        ArtifactId feature = id("org.example:feature-starter-jdbc");
        ArtifactId featureCore = id("org.example:feature-core");
        Map<ArtifactId, ArtifactId> owners = Classifier.owners(Map.of(
                sibling, Set.of(sibling, feature, featureCore, BOOT, SPRING_WEB),
                feature, Set.of(feature, featureCore, BOOT)), Set.of());
        assertEquals(feature, owners.get(featureCore));
        assertEquals(feature, owners.get(BOOT));
        assertEquals(sibling, owners.get(SPRING_WEB));
    }

    @Test
    void runtimeScopeClaimGivesWayToCompileScopeOwner() {
        ArtifactId starter = id("org.example:feature-starter-core");
        ArtifactId jpa = id("org.example:feature-starter-jpa");
        ArtifactId actuator = id("org.example:feature-actuator");
        ArtifactId api = id("org.example:feature-api");
        ArtifactId runtime = id("org.example:feature-runtime");
        Map<ArtifactId, Set<ArtifactId>> closures = Map.of(
                starter, Set.of(starter, api, BOOT),
                jpa, Set.of(jpa, starter, api, BOOT),
                actuator, Set.of(actuator, runtime, api));
        assertNull(Classifier.owners(closures, Set.of()).get(api), "actuator reaches api past the starter");
        Map<ArtifactId, ArtifactId> owners = Classifier.owners(closures, Set.of(), Set.of(actuator));
        assertEquals(starter, owners.get(api));

        Map<ArtifactId, Result> r = byId(classifier.classify(List.of(new Declared(starter, "compile"),
                new Declared(jpa, "compile"), new Declared(actuator, "runtime")), owners,
                Map.of(api, Set.of("org.example.feature.Annotated")), List.of()));
        assertEquals(Verdict.USED_BYTECODE, r.get(starter).verdict());
    }

    @Test
    void annotationDrivenStartersAreSideEffect() {
        ArtifactId cache = id("org.springframework.boot:spring-boot-starter-cache");
        ArtifactId cacheAc = id("org.springframework.boot:spring-boot-cache");
        ProbeReport probe = new ProbeReport("app", true, List.of(),
                List.of(ac("o.s.b.cache.autoconfigure.CacheAutoConfiguration", true, cacheAc)), List.of());
        Map<ArtifactId, Result> r = byId(classifier.classify(List.of(new Declared(cache, "compile")),
                Classifier.owners(Map.of(cache, Set.of(cache, cacheAc)), Set.of()), Map.of(), List.of(probe)));
        assertEquals(Verdict.USED_AUTOCONFIG, r.get(cache).verdict());
    }

    @Test
    void wildcardSideEffectAndPoolIgnore() {
        ArtifactId r4j = id("io.github.resilience4j:resilience4j-spring-boot4");
        ArtifactId pool = id("org.apache.commons:commons-pool2");
        ProbeReport probe = new ProbeReport("app", true, List.of(),
                List.of(ac("io.github.resilience4j.springboot.circuitbreaker.CircuitBreakerAutoConfiguration", true, r4j)),
                List.of());
        Map<ArtifactId, Result> r = byId(classifier.classify(
                List.of(new Declared(r4j, "compile"), new Declared(pool, "compile")),
                Classifier.owners(Map.of(r4j, Set.of(r4j), pool, Set.of(pool)), Set.of()), Map.of(), List.of(probe)));
        assertEquals(Verdict.USED_AUTOCONFIG, r.get(r4j).verdict());
        assertEquals(Verdict.IGNORED, r.get(pool).verdict());
    }

    @Test
    void migrationDependenciesWithoutBeanConsumersAreNeverUnusedCandidates() {
        for (String coordinate : List.of("org.flywaydb:flyway-core", "org.liquibase:liquibase-core",
                "org.springframework.boot:spring-boot-starter-flyway", "org.springframework.boot:spring-boot-starter-liquibase")) {
            ArtifactId migration = id(coordinate);
            ProbeReport probe = new ProbeReport("app", true, List.of(),
                    List.of(ac("demo.MigrationAutoConfiguration", true, migration)), List.of());
            Result result = classifier.classify(List.of(new Declared(migration, "runtime")),
                    Map.of(migration, migration), Map.of(), List.of(probe)).get(0);
            assertEquals(Verdict.IGNORED, result.verdict(), coordinate);
            assertTrue(result.summary().contains("startup migrations"), result.summary());
        }
    }

    @Test
    void serviceLoaderProvidersAndWebjarsAreIgnored() {
        ArtifactId jjwt = id("io.jsonwebtoken:jjwt-impl");
        ArtifactId flyway = id("org.flywaydb:flyway-database-postgresql");
        ArtifactId webjar = id("org.webjars:bootstrap");
        ArtifactId console = id("org.springframework.boot:spring-boot-h2console");
        ArtifactId ktor = id("io.ktor:ktor-client-okhttp-jvm");
        ProbeReport probe = new ProbeReport("app", true, List.of(),
                List.of(ac("o.s.b.h2console.autoconfigure.H2ConsoleAutoConfiguration", true, console)), List.of());
        Map<ArtifactId, Result> r = byId(classifier.classify(
                List.of(new Declared(jjwt, "runtime"), new Declared(flyway, "compile"),
                        new Declared(webjar, "compile"), new Declared(console, "compile"),
                        new Declared(ktor, "compile")),
                Classifier.owners(Map.of(jjwt, Set.of(jjwt), flyway, Set.of(flyway), webjar, Set.of(webjar),
                        console, Set.of(console), ktor, Set.of(ktor)), Set.of()), Map.of(), List.of(probe)));
        assertEquals(Verdict.IGNORED, r.get(ktor).verdict());
        assertEquals(Verdict.IGNORED, r.get(jjwt).verdict());
        assertEquals(Verdict.IGNORED, r.get(flyway).verdict());
        assertEquals(Verdict.IGNORED, r.get(webjar).verdict());
        assertEquals(Verdict.USED_AUTOCONFIG, r.get(console).verdict());
    }

    @Test
    void reflectivelyLoadedSdkPartsAreIgnored() {
        ArtifactId sts = id("software.amazon.awssdk:sts");
        ArtifactId mcp = id("io.modelcontextprotocol.sdk:mcp");
        ArtifactId mcpJson = id("io.modelcontextprotocol.sdk:mcp-json-jackson3");
        ArtifactId migrator = id("org.springframework.boot:spring-boot-properties-migrator");
        ProbeReport probe = new ProbeReport("app", true, List.of(),
                List.of(ac("o.s.b.SomeAutoConfiguration", true, migrator)), List.of());
        Map<ArtifactId, Result> r = byId(classifier.classify(
                List.of(new Declared(sts, "runtime"), new Declared(mcp, "compile"),
                        new Declared(mcpJson, "compile"), new Declared(migrator, "runtime")),
                Classifier.owners(Map.of(sts, Set.of(sts), mcp, Set.of(mcp), mcpJson, Set.of(mcpJson),
                        migrator, Set.of(migrator)), Set.of()), Map.of(), List.of(probe)));
        assertEquals(Verdict.IGNORED, r.get(sts).verdict());
        assertEquals(Verdict.IGNORED, r.get(mcp).verdict());
        assertEquals(Verdict.IGNORED, r.get(mcpJson).verdict());
        assertEquals(Verdict.IGNORED, r.get(migrator).verdict());
    }

    @Test
    void siblingModuleBeansAreProjectBeans() {
        ArtifactId module = id("com.example:feature");
        ArtifactId lib = id("com.example:lib");
        ProbeReport probe = new ProbeReport("app", true, List.of(), List.of(), List.of(
                bean("featureService", "com.example.FeatureService", null, List.of("client"), module),
                bean("client", "com.example.Client", null, List.of(), lib)));
        List<Declared> declared = List.of(new Declared(module, "compile"), new Declared(lib, "compile"));
        Map<ArtifactId, Set<ArtifactId>> closures = Map.of(module, Set.of(module), lib, Set.of(lib));

        Map<ArtifactId, Result> r = byId(new Classifier(List.of(), List.of(), Set.of(module)).classify(
                declared, Classifier.owners(closures, Set.of()), Map.of(), List.of(probe)));
        assertEquals(Verdict.USED_BEAN, r.get(module).verdict());
        assertEquals(Verdict.USED_BEAN, r.get(lib).verdict());

        Map<ArtifactId, Result> without = byId(classifier.classify(
                declared, Classifier.owners(closures, Set.of()), Map.of(), List.of(probe)));
        assertEquals(Verdict.UNUSED_CANDIDATE, without.get(module).verdict());
    }

    @Test
    void embeddedServerAndKotlinSupportAreNotUnused() {
        ArtifactId jetty = id("org.springframework.boot:spring-boot-starter-jetty");
        ArtifactId http2 = id("org.eclipse.jetty.http2:jetty-http2-server");
        ArtifactId reflect = id("org.jetbrains.kotlin:kotlin-reflect");
        ArtifactId jdk8 = id("org.jetbrains.kotlin:kotlin-stdlib-jdk8");
        ArtifactId stdlib = id("org.jetbrains.kotlin:kotlin-stdlib");
        ProbeReport probe = new ProbeReport("app", true, List.of(),
                List.of(ac("o.s.b.jetty.autoconfigure.JettyServletWebServerAutoConfiguration", true, jetty)), List.of());
        Map<ArtifactId, Result> r = byId(classifier.classify(
                List.of(new Declared(jetty, "compile"), new Declared(http2, "compile"), new Declared(reflect, "compile"),
                        new Declared(jdk8, "compile")),
                Classifier.owners(Map.of(jetty, Set.of(jetty), http2, Set.of(http2), reflect, Set.of(reflect, stdlib),
                        jdk8, Set.of(jdk8, stdlib)), Set.of()),
                Map.of(stdlib, Set.of("kotlin.Unit")), List.of(probe)));
        assertEquals(Verdict.USED_AUTOCONFIG, r.get(jetty).verdict());
        assertEquals(Verdict.IGNORED, r.get(http2).verdict());
        assertEquals(Verdict.IGNORED, r.get(reflect).verdict());
        assertEquals(Verdict.IGNORED, r.get(jdk8).verdict());
    }

    @Test
    void webStarterAndPresenceProvidersAreUsedByMatchedAutoConfig() {
        ArtifactId webmvc = id("org.springframework.boot:spring-boot-starter-webmvc");
        ArtifactId modulith = id("org.springframework.modulith:spring-modulith-actuator");
        ArtifactId redis = id("cn.dev33:sa-token-redis-template");
        ProbeReport probe = new ProbeReport("app", true, List.of(), List.of(
                ac("o.s.b.webmvc.autoconfigure.WebMvcAutoConfiguration", true, webmvc),
                ac("o.s.modulith.actuator.autoconfigure.ApplicationModulesEndpointConfiguration", true, modulith),
                ac("cn.dev33.satoken.dao.SaTokenDaoForRedisTemplate", true, redis)), List.of());
        Map<ArtifactId, Result> r = byId(classifier.classify(
                List.of(new Declared(webmvc, "compile"), new Declared(modulith, "runtime"), new Declared(redis, "compile")),
                Classifier.owners(Map.of(webmvc, Set.of(webmvc), modulith, Set.of(modulith), redis, Set.of(redis)), Set.of()),
                Map.of(), List.of(probe)));
        assertEquals(Verdict.USED_AUTOCONFIG, r.get(webmvc).verdict());
        assertEquals(Verdict.USED_AUTOCONFIG, r.get(modulith).verdict());
        assertEquals(Verdict.USED_AUTOCONFIG, r.get(redis).verdict());
    }

    @Test
    void cloudClientsTracingAndTypeContributorsAreNotUnused() {
        ArtifactId eureka = id("org.springframework.cloud:spring-cloud-starter-netflix-eureka-client");
        ArtifactId eurekaJar = id("org.springframework.cloud:spring-cloud-netflix-eureka-client");
        ArtifactId config = id("org.springframework.cloud:spring-cloud-starter-config");
        ArtifactId configJar = id("org.springframework.cloud:spring-cloud-config-client");
        ArtifactId breaker = id("org.springframework.cloud:spring-cloud-starter-circuitbreaker-reactor-resilience4j");
        ArtifactId brave = id("org.springframework.boot:spring-boot-micrometer-tracing-brave");
        ArtifactId zipkin = id("io.zipkin.reporter2:zipkin-reporter-brave");
        ArtifactId vector = id("org.hibernate.orm:hibernate-vector");
        ArtifactId logstash = id("net.logstash.logback:logstash-logback-encoder");
        ProbeReport probe = new ProbeReport("app", true, List.of(), List.of(
                ac("o.s.c.netflix.eureka.EurekaClientAutoConfiguration", true, eurekaJar),
                ac("o.s.c.config.client.ConfigClientAutoConfiguration", true, configJar),
                ac("o.s.c.circuitbreaker.resilience4j.ReactiveResilience4JAutoConfiguration", true, breaker),
                ac("o.s.b.micrometer.tracing.brave.autoconfigure.BraveAutoConfiguration", true, brave),
                ac("o.s.b.zipkin.autoconfigure.ZipkinWithBraveTracingAutoConfiguration", true, zipkin)), List.of());
        Map<ArtifactId, Result> r = byId(classifier.classify(
                List.of(new Declared(eureka, "compile"), new Declared(config, "compile"), new Declared(breaker, "compile"),
                        new Declared(brave, "compile"), new Declared(zipkin, "compile"), new Declared(vector, "compile"),
                        new Declared(logstash, "compile")),
                Classifier.owners(Map.of(eureka, Set.of(eureka, eurekaJar), config, Set.of(config, configJar),
                        breaker, Set.of(breaker), brave, Set.of(brave), zipkin, Set.of(zipkin), vector, Set.of(vector),
                        logstash, Set.of(logstash)), Set.of()),
                Map.of(), List.of(probe)));
        for (ArtifactId a : List.of(eureka, config, breaker, brave, zipkin)) {
            assertEquals(Verdict.USED_AUTOCONFIG, r.get(a).verdict(), a.toString());
        }
        assertEquals(Verdict.IGNORED, r.get(vector).verdict());
        assertEquals(Verdict.IGNORED, r.get(logstash).verdict());
    }

    @Test
    void sideEffectStarterIsUsedByMatchedAutoConfig() {
        ProbeReport probe = new ProbeReport("app", true, List.of(),
                List.of(ac("o.s.b.actuate.autoconfigure.health.HealthEndpointAutoConfiguration", true, ACTUATOR_AC)),
                List.of());
        assertEquals(Verdict.USED_AUTOCONFIG, run(Map.of(), probe).get(ACTUATOR).verdict());
    }

    @Test
    void unmatchedConditionIsNamed() {
        ProbeReport probe = new ProbeReport("app", true, List.of(), List.of(ac("demo.FeatureAutoConfiguration", false,
                List.of("OnPropertyCondition: @ConditionalOnProperty (feature.enabled=true) did not find property 'feature.enabled'"),
                LANG3)), List.of());
        Result lang3 = run(Map.of(), probe).get(LANG3);
        assertEquals(Verdict.UNUSED_CANDIDATE, lang3.verdict());
        assertTrue(lang3.summary().contains("did not find property 'feature.enabled'"), lang3.summary());
        assertEquals(Kind.AUTOCONFIG_UNMATCHED, lang3.evidence().get(0).kind());
    }

    @Test
    void noProbeMeansUnknownExceptBytecode() {
        Map<ArtifactId, Result> r = run(Map.of(SPRING_WEB, Set.of("x.Y")));
        assertEquals(Verdict.USED_BYTECODE, r.get(WEB).verdict());
        assertEquals(Verdict.UNKNOWN, r.get(REDIS).verdict());
        assertEquals(Verdict.UNKNOWN, r.get(LANG3).verdict());
    }

    @Test
    void sliceOnlyContextsAreNotEnoughForUnused() {
        ProbeReport slice = new ProbeReport("slice", false, List.of(), List.of(), List.of());
        Result lang3 = run(Map.of(), slice).get(LANG3);
        assertEquals(Verdict.UNKNOWN, lang3.verdict());
        assertTrue(lang3.summary().contains("slice"));
    }

    @Test
    void userIgnorePatternsApplyOnlyToUnusedOrUnknown() {
        Classifier c = new Classifier(List.of("org.apache.commons:*", "org.springframework.boot:*-web"), List.of());
        ProbeReport probe = new ProbeReport("app", true, List.of(), List.of(), List.of());
        List<Result> results = c.classify(DECLARED, OWNERS, Map.of(SPRING_WEB, Set.of("x.Y")), List.of(probe));
        Map<ArtifactId, Result> r = byId(results);
        assertEquals(Verdict.IGNORED, r.get(LANG3).verdict());
        assertEquals("ignored by configuration (org.apache.commons:*)", r.get(LANG3).summary());
        assertEquals(Verdict.USED_BYTECODE, r.get(WEB).verdict());
    }

    @Test
    void probeArtifactIsIgnoredByDefault() {
        ArtifactId probeArtifact = id("io.github.sunjirapath:dependency-analyze-kit-spring-probe");
        List<Declared> declared = List.of(new Declared(probeArtifact, "test"));
        Map<ArtifactId, ArtifactId> owner = Classifier.owners(Map.of(probeArtifact, Set.of()), Set.of());
        ProbeReport probe = new ProbeReport("app", true, List.of(), List.of(), List.of());
        List<Result> results = classifier.classify(declared, owner, Map.of(), List.of(probe));
        assertEquals(Verdict.IGNORED, results.get(0).verdict());
    }

    @Test
    void bareArtifactNameInConfigFailsFastInsteadOfSilentlyMatchingNothing() {
        assertThrows(IllegalArgumentException.class, () -> new Classifier(List.of("mapstruct-processor"), List.of()));
        assertThrows(IllegalArgumentException.class, () -> new Classifier(List.of(), List.of("spring-boot-starter-web")));
    }

    @Test
    void emptyGroupEmptyArtifactExtraColonBlankAndNullPatternsFailFast() {
        for (String pattern : java.util.Arrays.asList(":artifact", "group:", "group:artifact:extra", "", " ",
                " :artifact", "group: ", null)) {
            assertThrows(IllegalArgumentException.class,
                    () -> new Classifier(java.util.Collections.singletonList(pattern), List.of()), String.valueOf(pattern));
            assertThrows(IllegalArgumentException.class,
                    () -> new Classifier(List.of(), java.util.Collections.singletonList(pattern)), String.valueOf(pattern));
        }
    }

    @Test
    void allTestScopeClaimsRetainExclusiveOwnershipButNotSharedJars() {
        ArtifactId a = id("test:a");
        ArtifactId b = id("test:b");
        ArtifactId exclusive = id("test:exclusive");
        ArtifactId shared = id("test:shared");
        Map<ArtifactId, Set<ArtifactId>> closures = Map.of(a, Set.of(a, exclusive, shared), b, Set.of(b, shared));
        Map<ArtifactId, ArtifactId> owners = Classifier.owners(closures, Set.of(a, b));
        assertEquals(a, owners.get(a));
        assertEquals(b, owners.get(b));
        assertEquals(a, owners.get(exclusive));
        assertNull(owners.get(shared));
        assertEquals(Verdict.USED_BYTECODE, classifier.classify(List.of(new Declared(a, "test")), owners,
                Map.of(exclusive, Set.of("test.Exclusive")), List.of()).get(0).verdict());
    }

    @Test
    void allRuntimeScopeClaimsRetainExclusiveOwnershipButNotSharedJars() {
        ArtifactId a = id("runtime:a");
        ArtifactId b = id("runtime:b");
        ArtifactId exclusive = id("runtime:exclusive");
        ArtifactId shared = id("runtime:shared");
        Map<ArtifactId, Set<ArtifactId>> closures = Map.of(a, Set.of(a, exclusive, shared), b, Set.of(b, shared));
        Map<ArtifactId, ArtifactId> owners = Classifier.owners(closures, Set.of(), Set.of(a, b));
        assertEquals(a, owners.get(a));
        assertEquals(b, owners.get(b));
        assertEquals(a, owners.get(exclusive));
        assertNull(owners.get(shared));
        assertEquals(Verdict.USED_BYTECODE, classifier.classify(List.of(new Declared(a, "runtime")), owners,
                Map.of(exclusive, Set.of("runtime.Exclusive")), List.of()).get(0).verdict());
    }

    @Test
    void artifactPatternMatching() {
        assertTrue(LANG3.matches("org.apache.commons:commons-lang3"));
        assertTrue(LANG3.matches("org.apache.*:commons-*"));
        assertFalse(LANG3.matches("org.apache.commons:commons-lang"));
        assertTrue(id("a.b:c").matches("a.b:c")); // '.' is literal
        assertFalse(id("aXb:c").matches("a.b:c"));
    }

    @Test
    void readsProbeJsonAndWritesReport(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("context-1-1.json");
        Files.writeString(file, """
                {"id":"application","contextKey":"child-key","parentContextKey":"parent-key",
                 "fullAutoConfig":true,"profiles":["test"],
                 "autoConfigs":[{"name":"x.RedisAutoConfiguration","matched":true,
                                 "locations":["/r/autoconfigure.jar","/r/data-redis.jar"],"messages":[]}],
                 "beans":[{"name":"svc","type":"demo.Svc","locations":["/p/target/classes"],
                           "factoryBean":null,"dependencies":["redisTemplate"]},
                          {"name":"redisTemplate","type":"x.RedisTemplate","locations":["/r/data-redis.jar","/jdk"],
                           "dependencies":[]}]}
                """);
        Map<String, ArtifactId> locations = Map.of("/r/autoconfigure.jar", AUTOCONFIGURE,
                "/r/data-redis.jar", DATA_REDIS, "/p/target/classes", ArtifactId.PROJECT);
        ProbeReport probe = ProbeReport.read(file, locations::get);
        assertEquals("child-key", probe.contextKey());
        assertEquals("parent-key", probe.parentContextKey());
        assertEquals(List.of("test"), probe.profiles());
        assertEquals(Set.of(DATA_REDIS), probe.beans().get(1).artifacts());

        List<Result> results = classifier.classify(DECLARED, OWNERS, Map.of(), List.of(probe));
        assertEquals(Verdict.USED_BEAN, byId(results).get(REDIS).verdict());
        String json = Reports.json(results, 1);
        assertTrue(json.contains("\"verdict\" : \"USED_BEAN\""), json);
        assertTrue(Reports.table(results).startsWith("DEPENDENCY"));
    }

    private Map<ArtifactId, Result> run(Map<ArtifactId, Set<String>> bytecode, ProbeReport... probes) {
        return byId(classifier.classify(DECLARED, OWNERS, bytecode, List.of(probes)));
    }

    @Test
    void evaluatedSpringRegistrationsKeepUnusedButServicesAndUnreadableJarsRetain() {
        for (boolean matched : List.of(true, false)) {
            var probe = new ProbeReport("app", true, List.of(), List.of(ac("example.Config", matched, LANG3)), List.of());
            for (String reason : List.of("spring.factories", "spring/*.imports", "META-INF/services", "jar unreadable")) {
                Result result = classifier.classify(DECLARED, OWNERS, Map.of(), List.of(probe), List.of(),
                        Map.of(LANG3, reason)).stream().filter(r -> r.dependency().equals(LANG3)).findFirst().orElseThrow();
                assertEquals(reason.startsWith("spring") ? Verdict.UNUSED_CANDIDATE : Verdict.UNKNOWN,
                        result.verdict(), reason + " matched=" + matched);
            }
        }
    }

    @Test
    void dynamicRegistrationsDoNotCreditOwnersAndIgnoreStillWins() {
        var probe = new ProbeReport("app", true, List.of(), List.of(), List.of());
        var results = byId(classifier.classify(DECLARED, OWNERS, Map.of(), List.of(probe), List.of(),
                Map.of(DATA_REDIS, "META-INF/services", H2, "META-INF/services")));
        assertEquals(Verdict.UNUSED_CANDIDATE, results.get(REDIS).verdict());
        assertEquals(Verdict.IGNORED, results.get(H2).verdict());
        Result retained = byId(classifier.classify(DECLARED, OWNERS, Map.of(), List.of(probe), List.of(),
                Map.of(LANG3, "META-INF/services"))).get(LANG3);
        assertEquals(Verdict.UNKNOWN, retained.verdict());
        assertEquals("ships dynamic-loading registrations (META-INF/services); retain dependency", retained.summary());
    }

    @Test
    void testAndProvidedScopesRetainButRuntimeStaysReportableAndUsageStillWins() {
        var probe = new ProbeReport("app", true, List.of(), List.of(), List.of());
        for (String scope : List.of("test", "provided", "runtime")) {
            var declared = List.of(new Declared(LANG3, scope));
            Result result = classifier.classify(declared, OWNERS, Map.of(), List.of(probe)).get(0);
            assertEquals(scope.equals("runtime") ? Verdict.UNUSED_CANDIDATE : Verdict.UNKNOWN, result.verdict());
            if (!scope.equals("runtime")) assertEquals(scope
                    + " scope: probe evidence cannot show it is unused; retain dependency", result.summary());
            assertEquals(Verdict.USED_BYTECODE, classifier.classify(declared, OWNERS,
                    Map.of(LANG3, Set.of("example.Used")), List.of(probe)).get(0).verdict());
            assertEquals(Verdict.IGNORED, new Classifier(List.of(LANG3.toString()), List.of())
                    .classify(declared, OWNERS, Map.of(), List.of(probe)).get(0).verdict());
        }
    }

    @Test
    void sideEffectBeanCreditsItsOwnerWithoutAProjectConsumer() {
        var probe = new ProbeReport("app", true, List.of(), List.of(), List.of(
                new ProbeReport.Bean("listener", "example.Listener", Set.of(DATA_REDIS), null, List.of(), true)));
        Result result = run(Map.of(), probe).get(REDIS);
        assertEquals(Verdict.USED_BEAN, result.verdict());
        assertEquals("side-effect bean 'listener' (example.Listener) runs at startup", result.summary());
    }

    @Test
    void unreachedUnmappedBeanDoesNotDowngrade() {
        var probe = context("app", null, List.of(bean("app", "demo.App", null, List.of(), ArtifactId.PROJECT),
                new ProbeReport.Bean("foreign", "example.Foreign", Set.of(), null, List.of(), Set.of("/foreign.jar"), false)));
        assertEquals(Verdict.UNUSED_CANDIDATE, run(Map.of(), probe).get(LANG3).verdict());
    }

    @Test
    void reachedUnmappedBeanDowngradesWithoutMutatingCallerProblems() {
        var probe = context("app", null, List.of(bean("app", "demo.App", null, List.of("foreign"), ArtifactId.PROJECT),
                new ProbeReport.Bean("foreign", "example.Foreign", Set.of(), null, List.of(), Set.of("/foreign.jar"), false)));
        List<String> problems = new java.util.ArrayList<>();
        Result result = byId(classifier.classify(DECLARED, OWNERS, Map.of(), List.of(probe), problems)).get(LANG3);
        assertEquals(Verdict.UNKNOWN, result.verdict());
        assertEquals("incomplete dependency analysis; retain dependency", result.summary());
        assertTrue(problems.isEmpty());
    }

    @Test
    void mappedProjectRootDoesNotDowngrade() {
        var probe = context("app", null, List.of(bean("app", "demo.App", null, List.of(), ArtifactId.PROJECT)));
        assertEquals(Verdict.UNUSED_CANDIDATE, run(Map.of(), probe).get(LANG3).verdict());
    }

    @Test
    void unresolvedModuleAndFactoryRootsDowngrade() {
        var moduleRoot = new ProbeReport.Bean("module", "example.Module", Set.of(DATA_REDIS), null, List.of(),
                Set.of("/foreign.jar"), false);
        var moduleProbe = context("module", null, List.of(moduleRoot));
        Result moduleResult = byId(new Classifier(List.of(), List.of(), Set.of(DATA_REDIS))
                .classify(DECLARED, OWNERS, Map.of(), List.of(moduleProbe))).get(LANG3);
        assertEquals(Verdict.UNKNOWN, moduleResult.verdict());
        var factoryProbe = context("factory", null, List.of(bean("config", "demo.Config", null, List.of(), ArtifactId.PROJECT),
                new ProbeReport.Bean("product", "example.Product", Set.of(), "config", List.of(), Set.of("/foreign.jar"), false)));
        assertEquals(Verdict.UNKNOWN, run(Map.of(), factoryProbe).get(LANG3).verdict());
    }

    @Test
    void startupBeanCreditsTheBeansItInjects() {
        // a library runner nobody injects still runs at startup, and so do the beans it injects
        var probe = context("app", null, List.of(
                new ProbeReport.Bean("runner", "example.Runner", Set.of(LANG3), null, List.of("redisTemplate"), true),
                bean("redisTemplate", "example.RedisTemplate", null, List.of(), DATA_REDIS)));
        Map<ArtifactId, Result> results = run(Map.of(), probe);
        assertEquals(Verdict.USED_BEAN, results.get(LANG3).verdict());
        assertEquals(Verdict.USED_BEAN, results.get(REDIS).verdict());
        assertEquals("bean 'redisTemplate' (example.RedisTemplate) used by startup bean 'runner'",
                results.get(REDIS).summary());
    }

    @Test
    void startupWitnessDoesNotDependOnBeanOrder() {
        var a = new ProbeReport.Bean("a-runner", "example.A", Set.of(LANG3), null, List.of("redisTemplate"), true);
        var b = new ProbeReport.Bean("b-runner", "example.B", Set.of(LANG3), null, List.of("redisTemplate"), true);
        var redis = bean("redisTemplate", "example.RedisTemplate", null, List.of(), DATA_REDIS);
        for (var beans : List.of(List.of(a, b, redis), List.of(redis, b, a))) {
            assertEquals("bean 'redisTemplate' (example.RedisTemplate) used by startup bean 'a-runner'",
                    run(Map.of(), context("app", null, beans)).get(REDIS).summary());
        }
    }

    @Test
    void projectConsumerStaysTheWitnessWhenAStartupBeanAlsoInjects() {
        var probe = context("app", null, List.of(
                new ProbeReport.Bean("runner", "example.Runner", Set.of(LANG3), null, List.of("redisTemplate"), true),
                bean("redisTemplate", "example.RedisTemplate", null, List.of(), DATA_REDIS),
                bean("zApp", "demo.App", null, List.of("redisTemplate"), ArtifactId.PROJECT)));
        assertEquals("bean 'redisTemplate' (example.RedisTemplate) used by project bean 'zApp'",
                run(Map.of(), probe).get(REDIS).summary());
    }

    @Test
    void unmappedBeanReachedAtStartupDowngrades() {
        var probe = context("app", null, List.of(
                new ProbeReport.Bean("runner", "example.Runner", Set.of(LANG3), null, List.of("foreign"), true),
                new ProbeReport.Bean("foreign", "example.Foreign", Set.of(), null, List.of(), Set.of("/foreign.jar"), false)));
        Result result = run(Map.of(), probe).get(REDIS);
        assertEquals(Verdict.UNKNOWN, result.verdict());
        assertEquals("incomplete dependency analysis; retain dependency", result.summary());
    }

    @Test
    void jdbcStarterThatNothingUsesIsStillReportedUnused() {
        // a DataSource and a JdbcTemplate built by auto-configuration, with no project, startup or migration consumer
        ArtifactId jdbc = id("org.springframework.boot:spring-boot-starter-jdbc");
        ArtifactId hikari = id("com.zaxxer:HikariCP");
        ArtifactId springJdbc = id("org.springframework:spring-jdbc");
        var owners = Classifier.owners(Map.of(jdbc, Set.of(hikari, springJdbc)), Set.of());
        var probe = context("app", null, List.of(
                bean("app", "demo.App", null, List.of(), ArtifactId.PROJECT),
                bean("dataSource", "com.zaxxer.hikari.HikariDataSource", null, List.of(), hikari),
                bean("jdbcTemplate", "org.springframework.jdbc.core.JdbcTemplate", null, List.of("dataSource"),
                        springJdbc)));
        Result result = classifier.classify(List.of(new Declared(jdbc, "compile")), owners, Map.of(), List.of(probe))
                .get(0);
        assertEquals(Verdict.UNUSED_CANDIDATE, result.verdict());
    }

    @Test
    void migrationKeepsTheJdbcStarterItsDataSourceComesFrom() {
        ArtifactId jdbc = id("org.springframework.boot:spring-boot-starter-jdbc");
        ArtifactId hikari = id("com.zaxxer:HikariCP");
        ArtifactId flyway = id("org.flywaydb:flyway-core");
        var owners = Classifier.owners(Map.of(jdbc, Set.of(hikari), flyway, Set.of()), Set.of());
        var declared = List.of(new Declared(jdbc, "compile"), new Declared(flyway, "compile"));
        for (boolean migration : List.of(true, false)) {
            // the probe links a migration bean to every DataSource, so the edge is there either way
            var probe = context("app", null, List.of(
                    bean("app", "demo.App", null, List.of(), ArtifactId.PROJECT),
                    new ProbeReport.Bean("flyway", "org.flywaydb.core.Flyway", Set.of(flyway), null,
                            List.of("dataSource"), Set.of(), false, migration),
                    bean("dataSource", "com.zaxxer.hikari.HikariDataSource", null, List.of(), hikari)));
            Map<ArtifactId, Result> results = byId(classifier.classify(declared, owners, Map.of(), List.of(probe)));
            if (migration) {
                assertEquals(Verdict.USED_BEAN, results.get(jdbc).verdict());
                assertEquals("bean 'dataSource' (com.zaxxer.hikari.HikariDataSource) used by startup bean 'flyway'",
                        results.get(jdbc).summary());
            } else {
                assertEquals(Verdict.UNUSED_CANDIDATE, results.get(jdbc).verdict());
            }
            // the migration bean itself is not credited: flyway-core keeps its built-in review note
            assertEquals(Verdict.IGNORED, results.get(flyway).verdict());
            assertTrue(results.get(flyway).summary().contains("startup migrations"), results.get(flyway).summary());
        }
    }

    @Test
    void migrationReachedByAProjectBeanKeepsTheProjectWitness() {
        ArtifactId jdbc = id("org.springframework.boot:spring-boot-starter-jdbc");
        ArtifactId hikari = id("com.zaxxer:HikariCP");
        ArtifactId liquibase = id("org.liquibase:liquibase-core");
        var owners = Classifier.owners(Map.of(jdbc, Set.of(hikari), liquibase, Set.of()), Set.of());
        var probe = context("app", null, List.of(
                bean("app", "demo.App", null, List.of("liquibase"), ArtifactId.PROJECT),
                new ProbeReport.Bean("liquibase", "liquibase.integration.spring.SpringLiquibase", Set.of(liquibase),
                        null, List.of("dataSource"), Set.of(), false, true),
                bean("dataSource", "com.zaxxer.hikari.HikariDataSource", null, List.of(), hikari)));
        Map<ArtifactId, Result> results = byId(classifier.classify(
                List.of(new Declared(jdbc, "compile"), new Declared(liquibase, "compile")), owners, Map.of(),
                List.of(probe)));
        assertEquals("bean 'dataSource' (com.zaxxer.hikari.HikariDataSource) used by project bean 'app'",
                results.get(jdbc).summary());
        assertEquals(Verdict.USED_BEAN, results.get(liquibase).verdict());
    }

    private static Map<ArtifactId, Result> byId(List<Result> results) {
        return results.stream().collect(java.util.stream.Collectors.toMap(Result::dependency, r -> r));
    }

    private static ArtifactId id(String ga) {
        return ArtifactId.parse(ga);
    }

    private static ProbeReport.AutoConfig ac(String name, boolean matched, ArtifactId... artifacts) {
        return ac(name, matched, List.of(), artifacts);
    }

    private static ProbeReport.AutoConfig ac(String name, boolean matched, List<String> messages, ArtifactId... artifacts) {
        return new ProbeReport.AutoConfig(name, matched, Set.of(artifacts), messages);
    }

    private static ProbeReport.Bean bean(String name, String type, String factoryBean, List<String> deps,
                                         ArtifactId... artifacts) {
        return new ProbeReport.Bean(name, type, Set.of(artifacts), factoryBean, deps);
    }
}
