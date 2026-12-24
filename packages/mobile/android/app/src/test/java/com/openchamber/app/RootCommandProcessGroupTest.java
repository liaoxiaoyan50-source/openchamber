package com.openchamber.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileWriter;
import org.junit.Test;

public class RootCommandProcessGroupTest {
    @Test
    public void replacesAStaleMarkerOnlyAfterCleanupHasRemovedIt() throws Exception {
        File marker = File.createTempFile("openchamber-pgid", ".tmp");
        try {
            write(marker, "43821 1234 7c3c7f2a-1111-2222-3333-444455556666\n");
            assertTrue(RootCommandProcessGroup.prepareMarker(
                "/system/bin/su", "/bin/busybox", marker,
                (su, busybox, file, launcher) -> file.delete()
            ));
            assertEquals(0L, marker.length());
        } finally {
            marker.delete();
        }
    }

    @Test
    public void retainsAnUnrecognizedNonEmptyMarkerWhenCleanupCannotVerifyIt() throws Exception {
        File marker = File.createTempFile("openchamber-pgid", ".tmp");
        try {
            write(marker, "not-a-valid-process-identity\n");
            assertFalse(RootCommandProcessGroup.prepareMarker(
                "/system/bin/su", "/bin/busybox", marker,
                (su, busybox, file, launcher) -> false
            ));
            assertEquals("not-a-valid-process-identity", readFirstLine(marker));
        } finally {
            marker.delete();
        }
    }

    @Test
    public void wrapsCommandsInASetsidGroupAndWritesProcessIdentityBeforeExecution() {
        String command = RootCommandProcessGroup.wrapCommand(
            "/data/adb/ksu/bin/busybox",
            "/data/user/0/com.openchamber.app/no_backup/local-linux/runtime-install.pgid",
            "/data/adb/ksu/bin/busybox unshare -m --propagation private /data/adb/ksu/bin/busybox ash -c 'echo work'"
        );

        assertTrue(command.contains("setsid"));
        assertTrue(command.contains("PID_FILE="));
        assertTrue(command.contains("/proc/$$/stat"));
        assertTrue(command.contains("boot_id"));
        String escapedPrintf = "printf '%s %s %s\\n'".replace("'", "'\\''");
        assertTrue(command.contains(escapedPrintf));
        assertTrue(command.indexOf(escapedPrintf) < command.indexOf("exec /data/adb"));
        assertTrue(command.contains("chmod 0644"));
        assertTrue(command.indexOf("chmod 0644") < command.indexOf("exec /data/adb"));
    }

    @Test
    public void createsTheMarkerParentDirectoryAndFailsLoudlyWhenTheMarkerCannotBeWritten() throws Exception {
        File root = java.nio.file.Files.createTempDirectory("oc-pgid-marker-").toFile();
        File marker = new File(new File(root, "missing-parent"), "server.pgid");
        try {
            File shimDir = new File(root, "shim");
            assertTrue(shimDir.mkdirs());
            File busybox = new File(shimDir, "busybox");
            writeFile(busybox,
                "#!/bin/sh\n"
                + "if [ \"$1\" = mkdir ]; then shift; mkdir -p \"$@\"; exit $?; fi\n"
                + "if [ \"$1\" = chmod ]; then exit 0; fi\n"
                + "if [ \"$1\" = ash ] && [ \"$2\" = -c ]; then shift 2; exec /bin/sh -c \"$@\"; fi\n"
                + "cmd=\"$1\"; shift; exec \"$cmd\" \"$@\"\n");
            assertTrue(busybox.setExecutable(true));
            File id = new File(shimDir, "id");
            writeFile(id, "#!/bin/sh\necho 0\n");
            assertTrue(id.setExecutable(true));

            // Point PID_FILE at a directory so the redirection is guaranteed to fail;
            // the generated launcher must exit non-zero instead of silently continuing.
            File unwritable = new File(root, "missing-parent");
            assertTrue(unwritable.mkdirs());
            String wrapped = RootCommandProcessGroup.wrapCommand(
                busybox.getAbsolutePath(),
                unwritable.getAbsolutePath(),
                busybox.getAbsolutePath() + " ash -c 'echo SHOULD_NOT_RUN'"
            );
            // Extract the single-quoted launcher body between the last " ash -c " and the
            // command's end, then undo the shellQuote escaping to get the real shell script.
            String payload = wrapped.substring(wrapped.lastIndexOf(" ash -c ") + " ash -c ".length());
            String launcher = payload.substring(1, payload.length() - 1).replace("'\\''", "'");
            Process process = new ProcessBuilder("/bin/sh", "-c", launcher).redirectErrorStream(true).start();
            String output = readAll(process.getInputStream());
            assertEquals(90, process.waitFor());
            assertTrue("marker write failure must be reported", output.contains("OPENCHAMBER_PGID_MARKER_WRITE_FAILED"));
            assertFalse("command must not run when the marker is unwritable", output.contains("SHOULD_NOT_RUN"));
        } finally {
            deleteRecursively(root);
        }
    }

    private static void writeFile(File file, String content) throws Exception {
        try (FileWriter writer = new FileWriter(file)) { writer.write(content); }
    }

    private static String readAll(java.io.InputStream input) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[1024];
        int count;
        while ((count = input.read(buffer)) >= 0) out.write(buffer, 0, count);
        return out.toString("UTF-8");
    }

    private static void deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteRecursively(child);
        file.delete();
    }

    @Test
    public void readsOnlyACompletePidStartTimeAndBootIdRecord() throws Exception {
        File marker = File.createTempFile("openchamber-pgid", ".tmp");
        try {
            write(marker, "43821 1234 7c3c7f2a-1111-2222-3333-444455556666\n");
            RootCommandProcessGroup.Marker identity = RootCommandProcessGroup.readMarker(marker);
            assertEquals("43821", identity.processGroup);
            assertEquals("1234", identity.startTicks);
            assertEquals("7c3c7f2a-1111-2222-3333-444455556666", identity.bootId);

            write(marker, "43821 1234 7c3c7f2a-1111-2222-3333-444455556666");
            assertEquals(null, RootCommandProcessGroup.readMarker(marker));

            write(marker, "43821 1234 invalid-boot-id\n");
            assertEquals(null, RootCommandProcessGroup.readMarker(marker));

            write(marker, "43821 1234 7c3c7f2a-1111-2222-3333-444455556666\nextra\n");
            assertEquals(null, RootCommandProcessGroup.readMarker(marker));
        } finally {
            marker.delete();
        }
    }

    @Test
    public void rejectsUnsafeMarkerPathsAndEmptyCommands() {
        try {
            RootCommandProcessGroup.wrapCommand("busybox", "/tmp/pgid", "true");
            throw new AssertionError("Expected invalid BusyBox path to be rejected");
        } catch (IllegalArgumentException expected) {
            assertFalse(expected.getMessage().isEmpty());
        }

        try {
            RootCommandProcessGroup.wrapCommand("/bin/busybox", "/tmp/pgid\nx", "true");
            throw new AssertionError("Expected invalid marker path to be rejected");
        } catch (IllegalArgumentException expected) {
            assertFalse(expected.getMessage().isEmpty());
        }

        try {
            RootCommandProcessGroup.wrapCommand("/bin/busybox", "/tmp/pgid", " ");
            throw new AssertionError("Expected empty command to be rejected");
        } catch (IllegalArgumentException expected) {
            assertFalse(expected.getMessage().isEmpty());
        }
    }

    private static String readFirstLine(File file) throws Exception {
        try (java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.FileReader(file))) {
            return reader.readLine();
        }
    }

    private static void write(File file, String value) throws Exception {
        try (FileWriter writer = new FileWriter(file, false)) {
            writer.write(value);
        }
    }
}
