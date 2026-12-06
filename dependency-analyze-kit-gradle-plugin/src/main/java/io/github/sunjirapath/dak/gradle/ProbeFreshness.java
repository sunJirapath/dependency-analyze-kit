package io.github.sunjirapath.dak.gradle;

import io.github.sunjirapath.dak.core.ProbeReport;
import java.nio.file.Path;

final class ProbeFreshness {
    private ProbeFreshness() {}

    static boolean isFresh(long fileLastModified, long capturedAt, long buildStart) {
        return fileLastModified >= buildStart && capturedAt >= buildStart;
    }

    /** What a probe failure marker means for this analysis. */
    enum Marker { STALE, FOREIGN, CURRENT }

    /** Only a current marker of this module makes the analysis incomplete; stale and foreign ones are skipped. */
    static Marker marker(ProbeReport.CaptureFailed failed, long fileLastModified, long buildStart, Path projectDirectory) {
        if (!isFresh(fileLastModified, failed.capturedAt(), buildStart)) return Marker.STALE;
        return failed.belongsTo(projectDirectory) ? Marker.CURRENT : Marker.FOREIGN;
    }
}
