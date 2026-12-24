package com.openchamber.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;
import org.junit.Test;

public class RuntimeDiagnosticsTest {
    @Test
    public void redactsBearerTokensPasswordsAndCredentialBearingUrls() {
        String source = "Authorization: Bearer bearer-secret\n"
            + "password=hunter2 token=api-secret\n"
            + "https://apt-user:apt-password@packages.example.test/repository\n"
            + "https://example.test/path?access_token=query-secret";
        String safe = RuntimeDiagnostics.sanitizeText(source);

        assertTrue(safe.contains("Authorization: Bearer [REDACTED]"));
        assertTrue(safe.contains("password=[REDACTED]"));
        assertTrue(safe.contains("token=[REDACTED]"));
        assertTrue(safe.contains("https://[REDACTED]@packages.example.test/repository"));
        assertTrue(safe.contains("access_token=[REDACTED]"));
        assertFalse(safe.contains("bearer-secret"));
        assertFalse(safe.contains("hunter2"));
        assertFalse(safe.contains("api-secret"));
        assertFalse(safe.contains("apt-password"));
        assertFalse(safe.contains("query-secret"));
    }

    @Test
    public void failureSummaryUsesTheUiRecognizedPrivateDiagnosticsContract() {
        RuntimeDiagnostics.ExportResult exported = new RuntimeDiagnostics.ExportResult(
            "runtime.zip",
            "app-private/runtime-diagnostics/runtime.zip",
            false,
            null,
            null
        );
        assertTrue(RuntimeDiagnostics.failureSummary("server_start_timeout", exported)
            .equals("server_start_timeout; diagnostics saved privately: app-private/runtime-diagnostics/runtime.zip"));

        RuntimeDiagnostics.ExportResult failed = new RuntimeDiagnostics.ExportResult(
            null, null, false, null, "private_archive_failed: Permission denied"
        );
        assertTrue(RuntimeDiagnostics.failureSummary("server_start_timeout", failed)
            .equals("server_start_timeout; diagnostic export failed"));
    }

    @Test
    public void nullOutputProducesAnEmptyDiagnosticString() {
        assertTrue(RuntimeDiagnostics.sanitizeText(null).isEmpty());
    }

    @Test
    public void prunesOnlyOldDiagnosticArchivesAndKeepsTheNewestTen() throws Exception {
        File directory = Files.createTempDirectory("oc-diagnostics-prune").toFile();
        try {
            for (int index = 0; index < 15; index++) {
                File archive = new File(directory,
                    "openchamber-runtime-diagnostics-20261224-000000-" + String.format("%03d", index) + ".zip");
                assertTrue(archive.createNewFile());
                // Same mtime on every fixture makes the tie-breaker (name descending) deterministic
            // across filesystems with coarse mtime granularity.
            assertTrue(archive.setLastModified(1_700_000_000_000L));
            }
            File unrelated = new File(directory, "keep-me.txt");
            assertTrue(unrelated.createNewFile());
            File unrelatedZip = new File(directory, "user-export.zip");
            assertTrue(unrelatedZip.createNewFile());

            int removed = RuntimeDiagnostics.pruneOldArchives(directory);
            assertEquals(5, removed);
            File[] remaining = directory.listFiles((dir, name) -> name.endsWith(".zip"));
            // 10 diagnostic archives plus the unrelated user-export.zip, which must stay.
            assertEquals(RuntimeDiagnostics.MAX_DIAGNOSTIC_ARCHIVES + 1, remaining.length);
            assertTrue(unrelated.isFile());
            assertTrue(unrelatedZip.isFile());
            // The 10 newest archives by lastModified survive; the 5 oldest are gone.
            for (int index = 0; index < 5; index++) {
                String name = "openchamber-runtime-diagnostics-20261224-000000-"
                    + String.format("%03d", index) + ".zip";
                assertFalse(new File(directory, name).isFile());
            }
            int survivingDiagnostics = 0;
            for (File file : remaining) {
                if (file.getName().startsWith("openchamber-runtime-diagnostics-")) survivingDiagnostics++;
            }
            assertEquals(RuntimeDiagnostics.MAX_DIAGNOSTIC_ARCHIVES, survivingDiagnostics);
            assertEquals(0, RuntimeDiagnostics.pruneOldArchives(directory));
        } finally {
            deleteRecursively(directory);
        }
    }

    @Test
    public void resolvesOnlyExistingDiagnosticArchivesInsidePrivateDirectory() throws Exception {
        // resolvePrivateArchive uses context.getFilesDir(); cover traversal/name validation here
        // and full FileProvider resolution in the instrumented test.
        assertNull(RuntimeDiagnostics.resolvePrivateArchive(null, "../runtime-errors.log"));
        assertNull(RuntimeDiagnostics.resolvePrivateArchive(null, "openchamber-runtime-diagnostics-1.zip/../x.zip"));
        assertNull(RuntimeDiagnostics.resolvePrivateArchive(null, "runtime-errors.log"));
    }

    private static void deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        file.delete();
    }
}
