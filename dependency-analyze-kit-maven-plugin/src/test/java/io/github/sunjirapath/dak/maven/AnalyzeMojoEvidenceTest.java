package io.github.sunjirapath.dak.maven;

import static org.junit.jupiter.api.Assertions.*;

import io.github.sunjirapath.dak.core.ArtifactId;
import io.github.sunjirapath.dak.core.ProbeReport;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.execution.DefaultMavenExecutionRequest;
import org.apache.maven.execution.DefaultMavenExecutionResult;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Dependency;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Regressions for how the mojo gathers evidence: classifier variants, scopes and probe failures. */
class AnalyzeMojoEvidenceTest {
    private static final ArtifactId MODULE = new ArtifactId("example", "module");
    private static final ArtifactId RUNTIME = new ArtifactId("example", "runtime-lib");
    private static final ArtifactId TEST_ONLY = new ArtifactId("example", "test-lib");
    @TempDir Path dir;

    @Test void everyClassifierVariantOfADependencyIsScanned() throws Exception {
        // Regression: only the first jar per groupId:artifactId was kept, so a module's test-jar was never scanned.
        Path main = Files.writeString(dir.resolve("module-1.0.jar"), "jar");
        Path tests = Files.writeString(dir.resolve("module-1.0-tests.jar"), "jar");
        AnalyzeMojo mojo = mojo(new Date(1));
        project(mojo).setArtifacts(new LinkedHashSet<>(List.of(
                artifact(null, "compile", main), artifact("tests", "test", tests))));
        assertEquals(Map.of(MODULE, List.of(main, tests)), invoke(mojo, "jars"));
    }

    @Test void aCompileDeclarationKeepsItsArtifactsWhenTheSameDependencyIsAlsoDeclaredForTests() {
        // Regression: a module declared both compile and test (its test-jar) counted as test-scoped, so an artifact
        // its compile declaration reaches gave way to a test-only claimant and had no owner at all.
        ArtifactId shared = new ArtifactId("shared", "lib");
        var owners = AnalyzeMojo.owners(
                List.of(dependency(MODULE, null), dependency(MODULE, "test"), dependency(TEST_ONLY, "test")),
                List.of(Set.of(MODULE, shared), Set.of(MODULE), Set.of(TEST_ONLY, shared)));
        assertEquals(MODULE, owners.get(shared));
    }

    @Test void anArtifactOnlyTheTestJarReachesStaysWithTheCompileDependencyThatBringsIt() {
        // Regression (review of this change): taking the module's broadest scope for everything any of its
        // declarations reaches made x a compile claim of the module, so x had no owner and the compile dependency
        // the main code gets x from lost its credit.
        ArtifactId x = new ArtifactId("shared", "x");
        ArtifactId wrapper = new ArtifactId("wrapper", "lib");
        var owners = AnalyzeMojo.owners(
                List.of(dependency(MODULE, null), dependency(MODULE, "test"), dependency(wrapper, null)),
                List.of(Set.of(MODULE), Set.of(MODULE, x), Set.of(wrapper, x)));
        assertEquals(wrapper, owners.get(x));
        assertEquals(MODULE, owners.get(MODULE));
    }

    @Test void anOwnerFoundWhenEveryClaimOfATestJarModuleCountedAsTestIsKept() {
        // Regression (second review of this change): the module's compile declaration and a compile wrapper both
        // reach x. Counting the module as test-scoped credited x to the wrapper; scoping claims per declaration made x
        // shared, so the wrapper lost that credit. Per-declaration scope now only fills in owners the old rule lacked.
        ArtifactId x = new ArtifactId("shared", "x");
        ArtifactId wrapper = new ArtifactId("wrapper", "lib");
        var owners = AnalyzeMojo.owners(
                List.of(dependency(MODULE, null), dependency(MODULE, "test"), dependency(wrapper, null)),
                List.of(Set.of(MODULE, x), Set.of(MODULE), Set.of(wrapper, x)));
        assertEquals(wrapper, owners.get(x));
    }

    @Test void aRuntimeClaimStillGivesWayToACompileClaim() {
        ArtifactId driver = new ArtifactId("example", "driver");
        ArtifactId compile = new ArtifactId("example", "compile-lib");
        var owners = AnalyzeMojo.owners(
                List.of(dependency(RUNTIME, "runtime"), dependency(RUNTIME, "test"), dependency(compile, null)),
                List.of(Set.of(RUNTIME, driver), Set.of(RUNTIME), Set.of(compile, driver)));
        assertEquals(compile, owners.get(driver));
    }

    @Test void probeFailureMarkerOfThisModuleMakesTheAnalysisIncomplete() throws Exception {
        // Regression: a context the probe failed to capture left no trace, so the other contexts read as complete.
        AnalyzeMojo mojo = mojo(new Date(1));
        String identity = ProbeReport.location(dir).replace("\\", "\\\\");
        Files.writeString(dir.resolve("context-1-1-a.json"),
                "{\"probeFailed\":true,\"projectDirectory\":\"" + identity + "\",\"capturedAt\":2}");
        assertTrue(readProbes(mojo).isEmpty());
        assertEquals(List.of("Probe capture failed; runtime evidence incomplete"), field(mojo, "analysisProblems"));
    }

    @Test void foreignOrEarlierProbeFailureMarkersAreSkipped() throws Exception {
        AnalyzeMojo mojo = mojo(new Date(10000));
        String identity = ProbeReport.location(dir).replace("\\", "\\\\");
        String foreign = ProbeReport.location(dir.resolve("other")).replace("\\", "\\\\");
        Files.writeString(dir.resolve("context-1-1-a.json"),
                "{\"probeFailed\":true,\"projectDirectory\":\"" + foreign + "\",\"capturedAt\":20000}");
        Files.writeString(dir.resolve("context-1-2-b.json"),
                "{\"probeFailed\":true,\"projectDirectory\":\"" + identity + "\",\"capturedAt\":2}");
        assertTrue(readProbes(mojo).isEmpty());
        assertEquals(List.of(), field(mojo, "analysisProblems"));
    }

    @Test void aProbeFailureMarkerCapturedInTheFutureStillMakesTheAnalysisIncomplete() throws Exception {
        // Regression: a future capture time disowned the marker, so the goal skipped it as foreign and the other
        // contexts could read COMPLETE although one context was never captured.
        AnalyzeMojo mojo = mojo(new Date(1));
        String identity = ProbeReport.location(dir).replace("\\", "\\\\");
        long future = System.currentTimeMillis() + 86_400_000L;
        Files.writeString(dir.resolve("context-1-1-a.json"),
                "{\"probeFailed\":true,\"projectDirectory\":\"" + identity + "\",\"capturedAt\":" + future + "}");
        assertTrue(readProbes(mojo).isEmpty());
        assertEquals(List.of("Probe capture failed; runtime evidence incomplete"), field(mojo, "analysisProblems"));
    }

    private AnalyzeMojo mojo(Date start) throws Exception {
        AnalyzeMojo mojo = new AnalyzeMojo(null, null);
        MavenProject project = new MavenProject();
        project.setFile(dir.resolve("pom.xml").toFile());
        var request = new DefaultMavenExecutionRequest();
        request.setStartTime(start);
        set(mojo, "project", project);
        set(mojo, "session", new MavenSession(null, null, request, new DefaultMavenExecutionResult()));
        set(mojo, "probeDirectory", dir.toFile());
        return mojo;
    }

    private static Artifact artifact(String classifier, String scope, Path file) {
        Artifact artifact = new DefaultArtifact(MODULE.groupId(), MODULE.artifactId(), "1.0", scope, "jar", classifier,
                new DefaultArtifactHandler("jar"));
        artifact.setFile(file.toFile());
        return artifact;
    }

    private static Dependency dependency(ArtifactId id, String scope) {
        Dependency dependency = new Dependency();
        dependency.setGroupId(id.groupId());
        dependency.setArtifactId(id.artifactId());
        dependency.setVersion("1.0");
        dependency.setScope(scope);
        return dependency;
    }

    private static MavenProject project(AnalyzeMojo mojo) throws Exception {
        return (MavenProject) field(mojo, "project");
    }

    @SuppressWarnings("unchecked")
    private static List<ProbeReport> readProbes(AnalyzeMojo mojo) throws Exception {
        var method = AnalyzeMojo.class.getDeclaredMethod("readProbes", Map.class);
        method.setAccessible(true);
        return (List<ProbeReport>) method.invoke(mojo, Map.of());
    }

    private static Object invoke(AnalyzeMojo mojo, String name, String... args) throws Exception {
        Class<?>[] types = new Class<?>[args.length];
        java.util.Arrays.fill(types, String.class);
        var method = AnalyzeMojo.class.getDeclaredMethod(name, types);
        method.setAccessible(true);
        return method.invoke(mojo, (Object[]) args);
    }

    private static Object field(Object target, String name) throws Exception {
        var field = AnalyzeMojo.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        var field = AnalyzeMojo.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
