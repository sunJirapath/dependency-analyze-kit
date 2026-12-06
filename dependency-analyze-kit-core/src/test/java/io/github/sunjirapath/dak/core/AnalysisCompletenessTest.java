package io.github.sunjirapath.dak.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.jr.ob.JSON;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Every reason evidence is missing reaches report.json and the gate. */
class AnalysisCompletenessTest {
    private static final ArtifactId LIB = new ArtifactId("example", "lib");
    private static final String UNRESOLVED = "reached bean 'foreign' loaded from an unresolved location; retain dependencies";
    @TempDir Path dir;

    @Test void probeFailureMarkerIsNeverAContextAndCarriesItsIdentity() throws Exception {
        String identity = ProbeReport.location(dir).replace("\\", "\\\\");
        Path marker = Files.writeString(dir.resolve("context-1-1-x.json"),
                "{\"probeFailed\":true,\"projectDirectory\":\"" + identity + "\",\"capturedAt\":5,\"fullAutoConfig\":true}");
        List<String> problems = new ArrayList<>();
        var failed = assertThrows(ProbeReport.CaptureFailed.class, () -> ProbeReport.read(marker, l -> null, problems));
        assertEquals("Probe capture failed; runtime evidence incomplete", failed.getMessage());
        assertEquals(5L, failed.capturedAt());
        assertTrue(failed.belongsTo(dir));
        assertFalse(failed.belongsTo(dir.resolve("other-module")));
        assertTrue(problems.isEmpty(), "reported by the caller once identity and freshness are checked");
    }

    @Test void aMarkerCapturedInTheFutureStillBelongsToItsModule() throws Exception {
        // Regression: a future capture time disowned a marker as it does a forged report, so both plugins skipped it
        // as foreign and the analysis could read COMPLETE although one context was never captured.
        String identity = ProbeReport.location(dir).replace("\\", "\\\\");
        long future = System.currentTimeMillis() + 86_400_000L;
        Path marker = Files.writeString(dir.resolve("context-1-3-x.json"),
                "{\"probeFailed\":true,\"projectDirectory\":\"" + identity + "\",\"capturedAt\":" + future + "}");
        var failed = assertThrows(ProbeReport.CaptureFailed.class, () -> ProbeReport.read(marker, l -> null));
        assertTrue(failed.belongsTo(dir));
        assertFalse(failed.belongsTo(dir.resolve("other-module")));
    }

    @Test void aReportCapturedInTheFutureStillBelongsToNoModule() throws Exception {
        // Guard: only markers ignore a future capture time; a report must not pass for current evidence.
        String identity = ProbeReport.location(dir).replace("\\", "\\\\");
        long future = System.currentTimeMillis() + 86_400_000L;
        Path report = Files.writeString(dir.resolve("context-1-4-x.json"), "{\"id\":\"app\",\"projectDirectory\":\""
                + identity + "\",\"capturedAt\":" + future + ",\"fullAutoConfig\":true,\"profiles\":[],"
                + "\"autoConfigs\":[],\"beans\":[]}");
        List<String> problems = new ArrayList<>();
        ProbeReport probe = ProbeReport.read(report, l -> null, problems);
        assertFalse(probe.belongsTo(dir));
        assertEquals(List.of("Future probe capture timestamp"), problems);
    }

    @Test void markerWithoutIdentityBelongsToNoModule() throws Exception {
        Path marker = Files.writeString(dir.resolve("context-1-2-x.json"), "{\"probeFailed\":true}");
        var failed = assertThrows(ProbeReport.CaptureFailed.class, () -> ProbeReport.read(marker, l -> null));
        assertFalse(failed.belongsTo(dir));
    }

    @Test void problemsFoundInProbeEvidenceReachTheReportAndGateEvenWhenEveryDependencyIsUsed() throws Exception {
        // Regression: a reached bean from an unresolved location only downgraded UNUSED verdicts; with nothing to
        // downgrade the report said COMPLETE and failOnUnused passed on evidence known to be incomplete.
        var app = new ProbeReport.Bean("app", "demo.App", Set.of(ArtifactId.PROJECT), null, List.of("foreign"));
        var foreign = new ProbeReport.Bean("foreign", "example.Foreign", Set.of(), null, List.of(),
                Set.of("/foreign.jar"), false);
        var probe = new ProbeReport("app", true, List.of(), List.of(), List.of(app, foreign), "key", null);
        List<String> caller = new ArrayList<>(List.of("Partial dependency graph for example:other"));

        var analysis = new Classifier(List.of(), List.of()).analyze(List.of(new Classifier.Declared(LIB, "compile")),
                Map.of(LIB, LIB), Map.of(LIB, Set.of("example.Used")), List.of(probe), caller, Map.of());

        assertEquals(Verdict.USED_BYTECODE, analysis.results().get(0).verdict());
        assertEquals(List.of("Partial dependency graph for example:other", UNRESOLVED), analysis.problems());
        assertEquals(List.of("Partial dependency graph for example:other"), caller, "caller's list is not modified");
        assertEquals(analysis.results(), new Classifier(List.of(), List.of()).classify(
                List.of(new Classifier.Declared(LIB, "compile")), Map.of(LIB, LIB), Map.of(LIB, Set.of("example.Used")),
                List.of(probe), caller, Map.of()));

        Map<String, Object> report = JSON.std.mapFrom(Reports.json(analysis.results(), List.of(probe), analysis.problems()));
        Map<?, ?> status = (Map<?, ?>) report.get("analysis");
        assertEquals("INCOMPLETE", status.get("status"));
        assertTrue(((List<?>) status.get("reasons")).contains(UNRESOLVED), status.toString());
        assertTrue(Reports.incompleteReasons(analysis.results(), List.of(probe), analysis.problems()).contains(UNRESOLVED));
    }

    @Test void reportObjectsKeepTheirDocumentedKeyOrder() throws Exception {
        // Map.of iteration order is salted per JVM run, so this cannot fail reliably on the old code; it pins the order.
        var result = new Classifier.Result(LIB, "compile", Verdict.USED_BYTECODE, "x",
                List.of(new Evidence(Evidence.Kind.BYTECODE, "example.Used")));
        String json = Reports.json(List.of(result), List.of(), List.of());
        assertTrue(json.indexOf("\"name\"") < json.indexOf("\"version\""), json);
        assertTrue(json.indexOf("\"status\"") < json.indexOf("\"reasons\""), json);
        assertTrue(json.indexOf("\"kind\"") < json.indexOf("\"detail\""), json);
    }
}
