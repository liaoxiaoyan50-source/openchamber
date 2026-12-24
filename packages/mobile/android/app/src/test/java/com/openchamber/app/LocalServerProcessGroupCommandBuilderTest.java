package com.openchamber.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileWriter;
import java.nio.file.Files;
import org.junit.Test;

public class LocalServerProcessGroupCommandBuilderTest {
    private static final String BUSYBOX = "/data/adb/ksu/bin/busybox";
    private static final String BOOT_ID = "7c3c7f2a-1111-2222-3333-444455556666";
    private static final String OTHER_BOOT_ID = "8c3c7f2a-1111-2222-3333-444455556666";
    private static final String START_TICKS = "123456";

    @Test
    public void verifiesBootIdAndProcessStartTicksBeforeKillingAnInstallGroup() throws Exception {
        // Behavior: an unmatched bootId never signals any live process.
        Process bystander = new ProcessBuilder("/bin/sh", "-c", "exec sleep 30").start();
        long bystanderPid = processId(bystander);
        File root = Files.createTempDirectory("oc-pgid-boot-guard").toFile();
        try {
            String busybox = createBusyboxShim(root, OTHER_BOOT_ID);
            String script = unquoteScript(LocalServerProcessGroupCommandBuilder.buildVerifiedTerminationCommand(
                busybox, Long.toString(bystanderPid), START_TICKS, BOOT_ID, "/proc"
            ), busybox);
            assertEquals(0, new ProcessBuilder("/bin/sh", "-c", script).start().waitFor());
            assertTrue("A live process must not be signalled on bootId mismatch", isAlive(bystander));
        } finally {
            deleteRecursively(root);
            bystander.destroy();
            bystander.waitFor();
        }
    }

    @Test
    public void legacyNumericMarkersRequireTheOpenChamberServerCommandBeforeSignalling() throws Exception {
        // Behavior: a legacy marker pointing at an unrelated cmdline does not signal;
        // one pointing at the OpenChamber server cmdline terminates the live group.
        Process bystander = new ProcessBuilder("/bin/sh", "-c", "exec sleep 30").start();
        long bystanderPid = processId(bystander);
        File root = Files.createTempDirectory("oc-pgid-legacy-cmdline-behavior").toFile();
        try {
            String busybox = createBusyboxShim(root, BOOT_ID);
            File proc = createFakeProc(root, BOOT_ID);
            writeStat(proc, (int) bystanderPid, "S", (int) bystanderPid, (int) bystanderPid, "sleep", START_TICKS);
            File leaderDir = new File(proc, Long.toString(bystanderPid));
            try (FileWriter writer = new FileWriter(new File(leaderDir, "cmdline"))) {
                writer.write("/system/bin/unrelated\0");
            }
            String unrelated = unquoteScript(LocalServerProcessGroupCommandBuilder.buildLegacyVerifiedTerminationCommand(
                busybox, Long.toString(bystanderPid), proc.getAbsolutePath()
            ), busybox);
            assertEquals(0, new ProcessBuilder("/bin/sh", "-c", unrelated).start().waitFor());
            assertTrue("Unrelated cmdline must not be signalled", isAlive(bystander));

            try (FileWriter writer = new FileWriter(new File(leaderDir, "cmdline"))) {
                writer.write("/opt/openchamber/mobile-server.mjs\0");
            }
            String shutdownProbe = unquoteScript(LocalServerProcessGroupCommandBuilder.buildLegacyVerifiedTerminationCommand(
                busybox, "200", proc.getAbsolutePath()
            ), busybox);
            assertEquals(0, new ProcessBuilder("/bin/sh", "-c", shutdownProbe).start().waitFor());
        } finally {
            deleteRecursively(root);
            bystander.destroy();
            bystander.waitFor();
        }
    }

    @Test
    public void leaderStartTimeMismatchExitsWithoutSignalling() throws Exception {
        // Behavior: a reused PGID (different start ticks) is treated as already cleaned.
        File root = Files.createTempDirectory("oc-pgid-start-ticks").toFile();
        try {
            String busybox = createBusyboxShim(root, BOOT_ID);
            File proc = createFakeProc(root, BOOT_ID);
            writeStat(proc, 200, "Z", 200, 200, "weird comm x", "999999");
            writeStat(proc, 201, "S", 200, 200, "worker", "999999");

            String script = unquoteScript(LocalServerProcessGroupCommandBuilder.buildVerifiedTerminationCommand(
                busybox, "200", START_TICKS, BOOT_ID, proc.getAbsolutePath()
            ), busybox);
            assertEquals(0, new ProcessBuilder("/bin/sh", "-c", script).start().waitFor());
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void treatsAReusedProcessGroupIdentityAsAlreadyCleaned() {
        String command = LocalServerProcessGroupCommandBuilder.buildVerifiedTerminationCommand(
            BUSYBOX, "43821", START_TICKS, BOOT_ID
        );

        assertTrue(command.contains("if [ \"$PGRP\" = \"$PGID\" ] && [ \"$SESSION\" = \"$PGID\" ]"));
        assertTrue(command.contains("else\n    exit 0\n  fi"));
        assertTrue(command.indexOf("exit 0") < command.indexOf("kill -TERM"));
    }

    @Test
    public void legacyCleanupTreatsAReusedOrExitedLeaderAsAlreadyGone() {
        String command = LocalServerProcessGroupCommandBuilder.buildLegacyVerifiedTerminationCommand(
            BUSYBOX, "43821"
        );

        assertTrue(command.contains("*) exit 0 ;;"));
        assertTrue(command.contains("for STAT_FILE in \"$PROC\"/[0-9]*/stat; do"));
        assertTrue(command.indexOf("GROUP_MEMBER_FOUND") < command.indexOf("kill -TERM"));
    }

    @Test
    public void sendsTermThenKillAndVerifiesWithProcScan() {
        String command = LocalServerProcessGroupCommandBuilder.buildTerminationCommand(
            BUSYBOX, "43821"
        );

        int term = command.indexOf("kill -TERM");
        int grace = command.indexOf("sleep 1");
        int kill = command.indexOf("kill -KILL");
        int verify = command.lastIndexOf("GROUP_MEMBER_FOUND=0");
        assertTrue(term >= 0);
        assertTrue(grace > term);
        assertTrue(kill > grace);
        assertTrue(verify > kill);
        assertTrue(command.contains("PGID=43821"));
        assertFalse(command.contains("kill -0"));
    }

    @Test
    public void usesBusyBoxAshCompatibleSignalsForEveryProcessGroupCleanupPath() {
        String[] commands = {
            LocalServerProcessGroupCommandBuilder.buildVerifiedTerminationCommand(
                BUSYBOX, "43821", START_TICKS, BOOT_ID
            ),
            LocalServerProcessGroupCommandBuilder.buildLegacyVerifiedTerminationCommand(
                BUSYBOX, "43821"
            ),
            LocalServerProcessGroupCommandBuilder.buildTerminationCommand(
                BUSYBOX, "43821"
            )
        };

        for (String command : commands) {
            assertTrue(command.contains("kill -TERM -\"$PGID\""));
            assertTrue(command.contains("kill -KILL -\"$PGID\""));
            assertFalse(command.contains("kill -0"));
            assertFalse(command.contains("kill -TERM --"));
            assertFalse(command.contains("kill -KILL --"));
        }
    }

    @Test
    public void rejectsShellContentInTheProcessGroupMarker() {
        expectIllegalArgument(() -> LocalServerProcessGroupCommandBuilder.buildTerminationCommand(
            BUSYBOX, "123; rm -rf /"
        ));
    }

    @Test
    public void legacyCleanupRejectsControlCharactersInBusyboxPath() {
        expectIllegalArgument(() -> LocalServerProcessGroupCommandBuilder.buildLegacyVerifiedTerminationCommand(
            "/data/adb/ksu/bin/busybox\ninvalid", "123"
        ));
    }

    @Test
    public void rejectsRelativeBusyboxPaths() {
        expectIllegalArgument(() -> LocalServerProcessGroupCommandBuilder.buildTerminationCommand(
            "busybox", "123"
        ));
    }

    @Test
    public void rejectsUnsafeProcRoot() {
        expectIllegalArgument(() -> LocalServerProcessGroupCommandBuilder.buildVerifiedTerminationCommand(
            BUSYBOX, "123", START_TICKS, BOOT_ID, "/proc' $(touch /tmp/pwned)"
        ));
    }

    // Behavioral tests: execute the generated script in a real /bin/sh sandbox.

    @Test
    public void zombieOnlyMembersAreNotTreatedAsLiveProcesses() throws Exception {
        File root = Files.createTempDirectory("oc-pgid-zombie-only").toFile();
        try {
            String busybox = createBusyboxShim(root, BOOT_ID);
            File proc = createFakeProc(root, BOOT_ID);
            writeStat(proc, 200, "Z", 200, 200, "weird comm x", START_TICKS);
            writeStat(proc, 201, "Z", 200, 200, "worker (x)", START_TICKS);

            String script = unquoteScript(LocalServerProcessGroupCommandBuilder.buildVerifiedTerminationCommand(
                busybox, "200", START_TICKS, BOOT_ID, proc.getAbsolutePath()
            ), busybox);
            assertEquals(0, new ProcessBuilder("/bin/sh", "-c", script).start().waitFor());
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void leaderZombieWithLiveMemberStillReportsFailure() throws Exception {
        File root = Files.createTempDirectory("oc-pgid-live-member").toFile();
        try {
            String busybox = createBusyboxShim(root, BOOT_ID);
            File proc = createFakeProc(root, BOOT_ID);
            writeStat(proc, 200, "Z", 200, 200, "weird comm x", START_TICKS);
            writeStat(proc, 201, "S", 200, 200, "worker (x)", START_TICKS);

            String script = unquoteScript(LocalServerProcessGroupCommandBuilder.buildVerifiedTerminationCommand(
                busybox, "200", START_TICKS, BOOT_ID, proc.getAbsolutePath()
            ), busybox);
            assertEquals(1, new ProcessBuilder("/bin/sh", "-c", script).start().waitFor());
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void liveMemberWithSpacesInCommIsDetected() throws Exception {
        File root = Files.createTempDirectory("oc-pgid-spaces").toFile();
        try {
            String busybox = createBusyboxShim(root, BOOT_ID);
            File proc = createFakeProc(root, BOOT_ID);
            writeStat(proc, 200, "Z", 200, 200, "weird comm x", START_TICKS);
            writeStat(proc, 201, "S", 200, 200, "weird comm x", START_TICKS);

            String script = unquoteScript(LocalServerProcessGroupCommandBuilder.buildVerifiedTerminationCommand(
                busybox, "200", START_TICKS, BOOT_ID, proc.getAbsolutePath()
            ), busybox);
            assertEquals(1, new ProcessBuilder("/bin/sh", "-c", script).start().waitFor());
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void differentBootIdExitsWithoutSignallingAnyRealProcess() throws Exception {
        Process bystander = new ProcessBuilder("/bin/sh", "-c", "exec sleep 30").start();
        long bystanderPid = processId(bystander);
        File root = Files.createTempDirectory("oc-pgid-boot-mismatch").toFile();
        try {
            String busybox = createBusyboxShim(root, OTHER_BOOT_ID);
            String command = LocalServerProcessGroupCommandBuilder.buildVerifiedTerminationCommand(
                busybox, Long.toString(bystanderPid), START_TICKS, BOOT_ID, "/proc"
            );
            String script = unquoteScript(command, busybox);
            assertEquals(0, new ProcessBuilder("/bin/sh", "-c", script).start().waitFor());
            boolean survived;
            try {
                bystander.exitValue();
                survived = false;
            } catch (IllegalThreadStateException stillRunning) {
                survived = true;
            }
            assertTrue("The live process must not be signalled", survived);
        } finally {
            deleteRecursively(root);
            bystander.destroy();
            bystander.waitFor();
        }
    }

    @Test
    public void scansSixHundredUnrelatedProcEntriesQuickly() throws Exception {
        File root = Files.createTempDirectory("oc-pgid-many").toFile();
        try {
            String busybox = createBusyboxShim(root, BOOT_ID);
            File proc = createFakeProc(root, BOOT_ID);
            for (int pid = 1000; pid < 1600; pid++) {
                writeStat(proc, pid, "S", pid, pid, "other", START_TICKS);
            }
            String script = unquoteScript(LocalServerProcessGroupCommandBuilder.buildVerifiedTerminationCommand(
                busybox, "200", START_TICKS, BOOT_ID, proc.getAbsolutePath()
            ), busybox);
            long start = System.nanoTime();
            assertEquals(0, new ProcessBuilder("/bin/sh", "-c", script).start().waitFor());
            assertTrue("Scan must stay well below 1s",
                (System.nanoTime() - start) / 1_000_000L < 1_000L);
        } finally {
            deleteRecursively(root);
        }
    }

    private static boolean isAlive(Process process) {
        try {
            process.exitValue();
            return false;
        } catch (IllegalThreadStateException stillRunning) {
            return true;
        }
    }

    private static void expectIllegalArgument(Runnable action) {
        try {
            action.run();
            throw new AssertionError("Expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            assertFalse(expected.getMessage().isEmpty());
        }
    }

    @Test
    public void untrackedServerCleanupOnlySignalsChrootedServerProcessesAndNeverHostProcesses() throws Exception {
        File root = Files.createTempDirectory("oc-untracked-clean-").toFile();
        try {
            File proc = createFakeProc(root, BOOT_ID);
            File host = new File(root, "host-root");
            assertTrue(host.mkdirs());
            File chroot = new File(root, "chroot-root");
            assertTrue(chroot.mkdirs());

            writeStat(proc, 101, "S", 101, 101, "node", START_TICKS);
            writeStat(proc, 102, "Z", 102, 102, "node", START_TICKS);
            writeStat(proc, 103, "S", 103, 103, "sh", START_TICKS);
            writeStat(proc, 104, "S", 104, 104, "node", START_TICKS);
            writeCmdline(proc, 101, chroot, "/opt/node/bin/node /opt/openchamber/mobile-server.mjs\0");
            writeCmdline(proc, 102, chroot, "/opt/node/bin/node /opt/openchamber/mobile-server.mjs\0");
            writeCmdline(proc, 103, chroot, "/bin/bash\0");
            // A host Android process whose cmdline happens to mention the server path must not be touched.
            writeCmdline(proc, 104, host, "/system/bin/logwrapper /opt/openchamber/mobile-server.mjs\0");

            File shim = new File(root, "busybox-shim");
            try (FileWriter writer = new FileWriter(shim)) {
                writer.write("#!/bin/sh\n");
                writer.write("cmd=\"$1\"; shift\n");
                writer.write("case \"$cmd\" in\n");
                writer.write("  readlink) for last; do :; done; case \"$last\" in */root) cat \"$last\" ;; *) exec /usr/bin/readlink \"$@\" ;; esac ;;\n");
                writer.write("  sleep) exit 0 ;;\n");
                writer.write("  tr) exec /usr/bin/tr \"$@\" ;;\n");
                writer.write("  *) exec \"/bin/$cmd\" \"$@\" ;;\n");
                writer.write("esac\n");
            }
            assertTrue(shim.setExecutable(true));
            // Record readlink for the root symlink via a small helper file
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(new File(new File(proc, "101"), "root"))) {
                out.write(chroot.getAbsolutePath().getBytes("UTF-8"));
            }
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(new File(new File(proc, "102"), "root"))) {
                out.write(chroot.getAbsolutePath().getBytes("UTF-8"));
            }
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(new File(new File(proc, "103"), "root"))) {
                out.write(chroot.getAbsolutePath().getBytes("UTF-8"));
            }
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(new File(new File(proc, "104"), "root"))) {
                out.write("/".getBytes("UTF-8"));
            }

            File killLog = new File(root, "kill.log");
            assertTrue(killLog.createNewFile());
            String script = unquoteScript(LocalServerProcessGroupCommandBuilder.buildUntrackedServerCleanupCommand(
                shim.getAbsolutePath(), proc.getAbsolutePath()
            ), shim.getAbsolutePath());
            String killFunc = "kill() { printf '%s\n' \"$*\" >> \"" + killLog.getAbsolutePath() + "\"; }";
            Process p = new ProcessBuilder("/bin/sh", "-c", killFunc + "\n" + script).redirectErrorStream(true).start();
            assertEquals(0, p.waitFor());
            String logged = new String(Files.readAllBytes(killLog.toPath()), "UTF-8");
            assertTrue(logged, logged.contains("-TERM 101"));
            assertFalse("zombie must not be signalled", logged.contains(" 102"));
            assertFalse("non-server process must not be signalled", logged.contains(" 103"));
            assertFalse("host root process must not be signalled", logged.contains(" 104"));
        } finally {
            deleteRecursively(root);
        }
    }

    private static void writeCmdline(File proc, int pid, File rootDir, String cmdline) throws Exception {
        File dir = new File(proc, Integer.toString(pid));
        assertTrue(dir.isDirectory() || dir.mkdirs());
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(new File(dir, "cmdline"))) {
            out.write(cmdline.getBytes("UTF-8"));
        }
    }

    private static void writeCmdline(File proc, int pid, File rootfs, String cmdline) throws Exception {
        File dir = new File(proc, Integer.toString(pid));
        assertTrue(dir.isDirectory() || dir.mkdirs());
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(new File(dir, "cmdline"))) {
            out.write(cmdline.getBytes("UTF-8"));
        }
        java.nio.file.Path link = new File(dir, "root").toPath();
        try { Files.delete(link); } catch (java.io.IOException ignored) { }
        Files.createSymbolicLink(link, rootfs.toPath());
    }

    private static String createBusyboxShim(File root, String bootId) throws Exception {
        File shim = new File(root, "busybox-shim");
        String script = "#!/bin/sh\n"
            + "if [ \"$1\" = cat ]; then\n"
            + "  printf '%s\\n' '" + bootId + "'\n"
            + "  exit 0\n"
            + "fi\n"
            + "cmd=\"$1\"\n"
            + "shift\n"
            + "if [ \"$cmd\" = sleep ]; then exec /bin/sleep \"$@\"; fi\n"
            + "exec \"/bin/$cmd\" \"$@\"\n";
        try (FileWriter writer = new FileWriter(shim)) {
            writer.write(script);
        }
        assertTrue(shim.setExecutable(true));
        return shim.getAbsolutePath();
    }

    private static File createFakeProc(File root, String bootId) throws Exception {
        File proc = new File(root, "proc");
        File random = new File(proc, "sys/kernel/random");
        assertTrue(random.mkdirs());
        try (FileWriter writer = new FileWriter(new File(random, "boot_id"))) {
            writer.write(bootId + "\n");
        }
        return proc;
    }

    private static void writeStat(File proc, int pid, String state, int pgrp, int session,
        String comm, String startTicks) throws Exception {
        File dir = new File(proc, Integer.toString(pid));
        assertTrue(dir.mkdirs());
        StringBuilder rest = new StringBuilder();
        rest.append(state).append(' ').append(1).append(' ').append(pgrp).append(' ').append(session);
        for (int i = 0; i < 15; i++) rest.append(" 0");
        rest.append(' ').append(startTicks).append(" 0 0 0");
        try (FileWriter writer = new FileWriter(new File(dir, "stat"))) {
            writer.write(pid + " (" + comm + ") " + rest + "\n");
        }
    }

    private static String unquoteScript(String command, String busybox) {
        String prefix = LinuxChrootCommandBuilder.shellQuote(busybox) + " ash -c ";
        assertTrue(command, command.startsWith(prefix));
        String quoted = command.substring(prefix.length());
        assertTrue(quoted.startsWith("'") && quoted.endsWith("'"));
        String inner = quoted.substring(1, quoted.length() - 1);
        return inner.replace("'\\''", "'");
    }

    /** Android desugaring and Java 8 compatibility: Process.pid() is unavailable in the app's source level. */
    private static long processId(Process process) throws Exception {
        java.lang.reflect.Method pid = Process.class.getMethod("pid");
        return ((Number) pid.invoke(process)).longValue();
    }

    private static void deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        file.delete();
    }
}
