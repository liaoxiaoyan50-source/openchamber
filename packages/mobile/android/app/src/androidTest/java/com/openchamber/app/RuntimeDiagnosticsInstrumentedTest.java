package com.openchamber.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import java.io.File;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class RuntimeDiagnosticsInstrumentedTest {
    @Test
    public void createsDiagnosticZipUnderAppOwnedFilesDirectory() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        RuntimeDiagnostics.ExportResult result = RuntimeDiagnostics.exportFailure(
            context,
            "runtime_provision",
            "apt_failed",
            91,
            false,
            "OPENCHAMBER_APT_UPDATE_FAILED\nE: temporary test output\n"
        );

        assertNotNull("A diagnostic export result must always be returned", result);
        assertNotNull("The private archive must exist even if Downloads is unavailable", result.privateArchive);
        assertTrue("The private diagnostic archive must be a regular file", result.privateArchive.isFile());
        assertFalse("Failure reporting must not silently publish to public Downloads", result.exported);
        assertTrue("Failure reporting should identify its private location",
            result.location != null && result.location.startsWith("app-private/runtime-diagnostics/"));

        File expectedDirectory = new File(context.getFilesDir(), "runtime-diagnostics");
        assertEquals(expectedDirectory.getCanonicalPath(),
            result.privateArchive.getParentFile().getCanonicalPath());

        try (ZipFile archive = new ZipFile(result.privateArchive)) {
            ZipEntry diagnostics = archive.getEntry("diagnostics.txt");
            ZipEntry processOutput = archive.getEntry("process-output.txt");
            assertNotNull(diagnostics);
            assertNotNull(processOutput);
            assertTrue(result.location != null && !result.location.isEmpty());
        }
    }

    @Test
    public void prunesRepeatedFailuresToKeepOnlyTheTenNewestArchives() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        File directory = RuntimeDiagnostics.diagnosticsDirectory(context);
        File[] previous = directory.listFiles();
        if (previous != null) {
            for (File entry : previous) entry.delete();
        }

        File lastArchive = null;
        for (int index = 0; index < 12; index++) {
            RuntimeDiagnostics.ExportResult result = RuntimeDiagnostics.exportFailure(
                context, "local_server", "server_start_timeout", -1, false, "test failure " + index
            );
            assertNotNull(result.privateArchive);
            assertTrue(result.privateArchive.isFile());
            lastArchive = result.privateArchive;
            Thread.sleep(5L);
        }

        File[] archives = directory.listFiles((dir, name) -> name.endsWith(".zip"));
        assertNotNull(archives);
        assertEquals(RuntimeDiagnostics.MAX_DIAGNOSTIC_ARCHIVES, archives.length);
        assertNotNull(lastArchive);
        assertTrue(lastArchive.isFile());
        assertEquals(lastArchive, RuntimeDiagnostics.resolvePrivateArchive(context, lastArchive.getName()));
        assertNull(RuntimeDiagnostics.resolvePrivateArchive(context, "../ui-password"));
        assertNull(RuntimeDiagnostics.resolvePrivateArchive(context, "runtime-errors.log"));
        assertNull(RuntimeDiagnostics.resolvePrivateArchive(context, "missing.zip"));
    }

    @Test
    public void fileProviderGrantsReadOnlyForASingleDiagnosticArchive() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        RuntimeDiagnostics.ExportResult result = RuntimeDiagnostics.exportFailure(
            context, "local_server", "test_share", 1, false, "share me"
        );
        assertNotNull(result.privateArchive);
        android.net.Uri uri = androidx.core.content.FileProvider.getUriForFile(
            context, context.getPackageName() + ".fileprovider", result.privateArchive
        );
        assertEquals("content", uri.getScheme());
        assertEquals(context.getPackageName() + ".fileprovider", uri.getAuthority());
        try (java.io.InputStream input = context.getContentResolver().openInputStream(uri)) {
            assertNotNull("FileProvider must grant read access to the selected archive", input);
        }
    }
}
