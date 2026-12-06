package io.github.sunjirapath.dak.maven;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class ReleaseWorkflowTest {
    /** A job key: two spaces of indentation under {@code jobs:}. */
    private static final Pattern JOB = Pattern.compile("(?m)^  [A-Za-z0-9_-]+:\\s*$");

    @Test
    void theSigningJobRestoresNoDependencyCache() throws IOException {
        // Regression: the release job used setup-java's maven cache, keyed only by OS and POM hash. It restored the
        // ~/.m2 the secret-free gradle-it jobs saved under that key, so whatever their fixture builds left in the
        // local repository ran with the imported signing key and the Central credentials.
        String workflow = Files.readString(Path.of("..", ".github", "workflows", "release.yml")).replace("\r\n", "\n");
        int start = workflow.indexOf("\n  release:\n");
        assertTrue(start >= 0, "release job not found");
        var next = JOB.matcher(workflow);
        String release = workflow.substring(start, next.find(start + 2) ? next.start() : workflow.length());
        assertTrue(release.contains("gpg-private-key:"), "release job body not found");
        assertFalse(release.lines().anyMatch(line -> line.trim().startsWith("cache:")),
                "the job that holds the signing key must not restore a dependency cache");
    }
}
