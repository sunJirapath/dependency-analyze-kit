package io.github.sunjirapath.dak.gradle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.sunjirapath.dak.core.ProbeReport;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** How the Gradle task treats a probe failure marker (DakAnalyzeTask.probes). */
class ProbeFailureMarkerTest {
    private static final long BUILD_START = 1_000L;
    @TempDir Path dir;

    private ProbeReport.CaptureFailed marker(Path module, long capturedAt) throws Exception {
        String identity = ProbeReport.location(module).replace("\\", "\\\\");
        Path file = Files.writeString(dir.resolve("context-1-1-x.json"),
                "{\"probeFailed\":true,\"projectDirectory\":\"" + identity + "\",\"capturedAt\":" + capturedAt + "}");
        return assertThrows(ProbeReport.CaptureFailed.class, () -> ProbeReport.read(file, l -> null));
    }

    @Test void aCurrentMarkerOfThisModuleMakesTheAnalysisIncomplete() throws Exception {
        assertEquals(ProbeFreshness.Marker.CURRENT, ProbeFreshness.marker(marker(dir, 2_000L), 2_000L, BUILD_START, dir));
    }

    @Test void aMarkerCapturedInTheFutureStillMakesTheAnalysisIncomplete() throws Exception {
        // Regression: a future capture time disowned the marker like a forged report, so the task skipped it as
        // foreign and the other contexts could read COMPLETE although one context was never captured.
        long future = System.currentTimeMillis() + 86_400_000L;
        assertEquals(ProbeFreshness.Marker.CURRENT, ProbeFreshness.marker(marker(dir, future), 2_000L, BUILD_START, dir));
    }

    @Test void markersFromAnEarlierBuildAreStale() throws Exception {
        assertEquals(ProbeFreshness.Marker.STALE, ProbeFreshness.marker(marker(dir, 500L), 2_000L, BUILD_START, dir));
        assertEquals(ProbeFreshness.Marker.STALE, ProbeFreshness.marker(marker(dir, 2_000L), 500L, BUILD_START, dir));
    }

    @Test void markersOfAnotherModuleAreForeign() throws Exception {
        assertEquals(ProbeFreshness.Marker.FOREIGN,
                ProbeFreshness.marker(marker(dir.resolve("other-module"), 2_000L), 2_000L, BUILD_START, dir));
    }
}
