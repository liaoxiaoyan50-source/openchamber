package com.openchamber.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertFalse;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Properties;
import java.util.Locale;
import org.junit.Assume;
import org.junit.Test;

public class UbuntuRootfsInstallerTest {
    private static final byte[] MOBILE_SERVER_FIXTURE =
        "console.log('single-source-entry');\n".getBytes(StandardCharsets.UTF_8);

    @Test
    public void pinsTheOfficialUbuntuBaseArm64ArtifactAndDigest() {
        assertEquals("24.04.5", UbuntuRootfsInstaller.VERSION);
        assertEquals("arm64-v8a", UbuntuRootfsInstaller.ABI);
        assertTrue(UbuntuRootfsInstaller.ARCHIVE_URL.startsWith("https://cdimages.ubuntu.com/"));
        assertEquals(64, UbuntuRootfsInstaller.SHA256.length());
        assertTrue(UbuntuRootfsInstaller.ARCHIVE_URL.endsWith("ubuntu-base-24.04.5-base-arm64.tar.gz"));
    }

    @Test
    public void installScriptUsesTemporaryDirectoryAndWritesReadyMarkerAfterExtraction() {
        String script = UbuntuRootfsInstaller.buildInstallScript(
            "/data/adb/ksu/bin/busybox",
            "/data/user/0/com.openchamber.app/cache/ubuntu-base.tar.gz",
            "/data/user/0/com.openchamber.app/files/local-linux/ubuntu-24.04.5/chroot/rootfs",
            "/data/user/0/com.openchamber.app/cache/mobile-server.mjs"
        );

        assertTrue(script.contains("unshare -m --propagation private"));
        assertTrue(RootCommandProcessGroup.wrapCommand(
            "/data/adb/ksu/bin/busybox",
            "/data/user/0/com.openchamber.app/no_backup/local-linux/ubuntu-rootfs-install.pgid",
            script
        ).contains("setsid"));
        assertTrue(script.contains("tar -xzpf"));
        assertTrue(script.contains("rootfs.installing"));
        assertTrue(script.contains("if [ ! -e \"$ROOTFS\" ] && [ -e \"$BACKUP_ROOTFS\" ]"));
        assertTrue(script.contains(UbuntuRootfsInstaller.READY_MARKER));
        assertTrue(script.contains("offline_bundle=1"));
        assertTrue(script.contains("runtime_revision=6"));
        assertTrue(script.indexOf("tar -xzpf") < script.indexOf("version=24.04.5"));
        assertTrue(script.contains("storage/emulated/0"));
        assertTrue(script.contains("/workspace"));
        assertTrue(script.contains("MIGRATE_HOME_DIRS="));
        assertTrue(script.contains("home/openchamber root"));
        assertTrue(script.contains("for MIGRATE_HOME_DIR in $MIGRATE_HOME_DIRS"));
    }

    @Test
    public void installScriptPreservesRootHomeOpenChamberAndOpenCodeDataOnUpgrade() throws Exception {
        assumePosixShellSandbox();
        File sandbox = Files.createTempDirectory("openchamber-upgrade-root-home").toFile();
        try {
            File busybox = createBusyboxShim(sandbox);
            File archive = createNewRootfsArchive(sandbox);
            File rootfs = new File(sandbox, "rootfs");
            writeOldRootfs(rootfs);

            assertEquals(0, runInstallScript(busybox, archive, rootfs, null));
            assertRootHomeFilesPreserved(rootfs);
            assertMigratedRootfs(rootfs);
            assertFalse(new File(sandbox, "rootfs.previous").exists());
        } finally {
            deleteRecursively(sandbox);
        }
    }

    @Test
    public void installScriptRestoresThePreviousRootfsWhenRootHomeMigrationFails() throws Exception {
        assumePosixShellSandbox();
        File sandbox = Files.createTempDirectory("openchamber-upgrade-root-rollback").toFile();
        try {
            File busybox = createBusyboxShim(sandbox);
            File archive = createNewRootfsArchive(sandbox);
            File rootfs = new File(sandbox, "rootfs");
            writeOldRootfs(rootfs);

            assertEquals(83, runInstallScript(busybox, archive, rootfs, "root/.config"));
            assertOldRootfsIntact(rootfs);
            assertFalse(new File(sandbox, "rootfs.previous").exists());
        } finally {
            deleteRecursively(sandbox);
        }
    }

    @Test
    public void installScriptRefusesSymlinkedRootHomeAndKeepsThePreviousRootfs() throws Exception {
        assumePosixShellSandbox();
        File sandbox = Files.createTempDirectory("openchamber-upgrade-root-symlink").toFile();
        try {
            File busybox = createBusyboxShim(sandbox);
            File archive = createNewRootfsArchive(sandbox);
            File rootfs = new File(sandbox, "rootfs");
            File outside = new File(sandbox, "outside-root");
            assertTrue(outside.mkdirs());
            writeFile(new File(outside, "secret.txt"), "outside".getBytes(StandardCharsets.UTF_8));
            assertTrue(rootfs.mkdirs());
            Files.createSymbolicLink(new File(rootfs, "root").toPath(), outside.toPath());
            writeFile(new File(rootfs, "old-rootfs-marker"), "old".getBytes(StandardCharsets.UTF_8));

            assertEquals(83, runInstallScript(busybox, archive, rootfs, null));

            assertSameBytes(new File(rootfs, "old-rootfs-marker"), "old".getBytes(StandardCharsets.UTF_8));
            assertTrue(Files.isSymbolicLink(new File(rootfs, "root").toPath()));
            assertSameBytes(new File(outside, "secret.txt"), "outside".getBytes(StandardCharsets.UTF_8));
            assertFalse(new File(sandbox, "rootfs.previous").exists());
        } finally {
            deleteRecursively(sandbox);
        }
    }

    @Test
    public void installScriptPreservesPersistentOpenChamberDataWhenReplacingAnOlderRootfs() throws Exception {
        assumePosixShellSandbox();
        File sandbox = Files.createTempDirectory("openchamber-upgrade-sandbox").toFile();
        try {
            File busybox = createBusyboxShim(sandbox);
            File archive = createNewRootfsArchive(sandbox);
            File rootfs = new File(sandbox, "rootfs");
            writeOldRootfs(rootfs);

            assertEquals(0, runInstallScript(busybox, archive, rootfs, null));
            assertMigratedRootfs(rootfs);
            assertFalse(new File(sandbox, "rootfs.previous").exists());
        } finally {
            deleteRecursively(sandbox);
        }
    }

    @Test
    public void installScriptKeepsMigratingLegacyHomeDataWhenRootHomeIsAbsent() throws Exception {
        assumePosixShellSandbox();
        File sandbox = Files.createTempDirectory("openchamber-upgrade-legacy-home").toFile();
        try {
            File busybox = createBusyboxShim(sandbox);
            File archive = createNewRootfsArchive(sandbox);
            File rootfs = new File(sandbox, "rootfs");
            writeOldRootfs(rootfs);
            assertTrue(new File(rootfs, "root").delete() || deleteRecursivelyAndReport(rootfs, "root"));

            assertEquals(0, runInstallScript(busybox, archive, rootfs, null));
            for (java.util.Map.Entry<String, byte[]> entry : oldRootfsFiles().entrySet()) {
                if (!entry.getKey().startsWith("home/openchamber/")) continue;
                if (entry.getKey().contains("session-store")) continue;
                assertSameBytes(new File(rootfs, entry.getKey()), entry.getValue());
            }
            assertFalse(new File(rootfs, "home/openchamber/session-store/private.txt").exists());
            assertTrue(new File(rootfs, "root").isDirectory());
            assertFalse(new File(sandbox, "rootfs.previous").exists());
        } finally {
            deleteRecursively(sandbox);
        }
    }

    @Test
    public void installScriptRestoresThePreviousRootfsWhenHomeMigrationFails() throws Exception {
        assumePosixShellSandbox();
        File sandbox = Files.createTempDirectory("openchamber-upgrade-rollback").toFile();
        try {
            File busybox = createBusyboxShim(sandbox);
            File archive = createNewRootfsArchive(sandbox);
            File rootfs = new File(sandbox, "rootfs");
            writeOldRootfs(rootfs);

            assertEquals(83, runInstallScript(busybox, archive, rootfs, ".local"));
            assertOldRootfsIntact(rootfs);
            assertFalse(new File(sandbox, "rootfs.previous").exists());
        } finally {
            deleteRecursively(sandbox);
        }
    }

    @Test
    public void installScriptRefusesSymlinkedHomeAndKeepsThePreviousRootfs() throws Exception {
        assumePosixShellSandbox();
        File sandbox = Files.createTempDirectory("openchamber-upgrade-symlink").toFile();
        try {
            File busybox = createBusyboxShim(sandbox);
            File archive = createNewRootfsArchive(sandbox);
            File rootfs = new File(sandbox, "rootfs");
            File outside = new File(sandbox, "outside-home");
            assertTrue(outside.mkdirs());
            writeFile(new File(outside, "secret.txt"), "outside".getBytes(StandardCharsets.UTF_8));
            assertTrue(new File(rootfs, "home").mkdirs());
            Files.createSymbolicLink(new File(rootfs, "home/openchamber").toPath(), outside.toPath());
            writeFile(new File(rootfs, "old-rootfs-marker"), "old".getBytes(StandardCharsets.UTF_8));

            assertEquals(83, runInstallScript(busybox, archive, rootfs, null));

            assertSameBytes(new File(rootfs, "old-rootfs-marker"), "old".getBytes(StandardCharsets.UTF_8));
            assertTrue(Files.isSymbolicLink(new File(rootfs, "home/openchamber").toPath()));
            assertSameBytes(new File(outside, "secret.txt"), "outside".getBytes(StandardCharsets.UTF_8));
            assertFalse(new File(sandbox, "rootfs.previous").exists());
        } finally {
            deleteRecursively(sandbox);
        }
    }

    @Test
    public void installScriptRestoresThePreviousRootfsWhenPublishFails() throws Exception {
        assumePosixShellSandbox();
        File sandbox = Files.createTempDirectory("openchamber-upgrade-publish").toFile();
        try {
            File busybox = createBusyboxShim(sandbox);
            File archive = createNewRootfsArchive(sandbox);
            File rootfs = new File(sandbox, "rootfs");
            writeOldRootfs(rootfs);

            assertEquals(82, runInstallScript(busybox, archive, rootfs, null, true));
            assertOldRootfsIntact(rootfs);
            assertFalse(new File(sandbox, "rootfs.previous").exists());
        } finally {
            deleteRecursively(sandbox);
        }
    }

    private static void assertMigratedRootfs(File rootfs) throws Exception {
        for (java.util.Map.Entry<String, byte[]> entry : oldRootfsFiles().entrySet()) {
            if (entry.getKey().contains("session-store")) continue;
            assertSameBytes(new File(rootfs, entry.getKey()), entry.getValue());
        }
        assertRootHomeFilesPreserved(rootfs);
        assertFalse(new File(rootfs, "home/openchamber/.openchamber/default.txt").exists());
        assertFalse(new File(rootfs, "home/openchamber/session-store/private.txt").exists());
        assertFalse(new File(rootfs, "root/session-store/private.txt").exists());
        assertSameBytes(new File(rootfs, "workspace/keep.txt"), "workspace".getBytes(StandardCharsets.UTF_8));
        assertSameBytes(new File(rootfs, "storage/emulated/0/existing.txt"),
            "sdcard".getBytes(StandardCharsets.UTF_8));
        assertTrue(new File(rootfs, UbuntuRootfsInstaller.READY_MARKER).isFile());
        assertSameBytes(new File(rootfs, "opt/openchamber/mobile-server.mjs"), MOBILE_SERVER_FIXTURE);
    }

    private static void assertRootHomeFilesPreserved(File rootfs) throws Exception {
        for (java.util.Map.Entry<String, byte[]> entry : oldRootfsFiles().entrySet()) {
            if (!entry.getKey().startsWith("root/")) continue;
            if (entry.getKey().contains("session-store")) continue;
            assertSameBytes(new File(rootfs, entry.getKey()), entry.getValue());
        }
    }

    private static void assertOldRootfsIntact(File rootfs) throws Exception {
        for (java.util.Map.Entry<String, byte[]> entry : oldRootfsFiles().entrySet()) {
            assertSameBytes(new File(rootfs, entry.getKey()), entry.getValue());
        }
    }

    private static void assumePosixShellSandbox() {
        Assume.assumeTrue(new File("/bin/sh").canExecute());
        Assume.assumeTrue(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux"));
    }

    /** Minimal BusyBox shim so the generated script runs against real coreutils on a Linux host. */
    private static File createBusyboxShim(File sandbox) throws Exception {
        File shimDir = new File(sandbox, "shim");
        assertTrue(shimDir.mkdirs());
        File busybox = new File(shimDir, "busybox");
        writeFile(busybox, ("#!/bin/sh\n"
            + "if [ \"$1\" = unshare ]; then shift 4; exec \"$@\"; fi\n"
            + "if [ \"$1\" = ash ] && [ \"$2\" = -c ]; then shift 2; exec /bin/sh -c \"$@\"; fi\n"
            + "if [ \"$1\" = cp ] && [ -n \"${OPENCHAMBER_TEST_FAIL_CP:-}\" ]; then\n"
            + "  case \"$*\" in *\"$OPENCHAMBER_TEST_FAIL_CP\"*) exit 1 ;; esac\n"
            + "fi\n"
            + "if [ \"$1\" = mv ] && [ -n \"${OPENCHAMBER_TEST_FAIL_PUBLISH:-}\" ]; then\n"
            + "  case \"$*\" in *rootfs.installing*) exit 1 ;; esac\n"
            + "fi\n"
            + "cmd=\"$1\"; shift\n"
            + "exec \"$cmd\" \"$@\"\n").getBytes(StandardCharsets.UTF_8));
        assertTrue(busybox.setExecutable(true));
        File id = new File(shimDir, "id");
        writeFile(id, "#!/bin/sh\necho 0\n".getBytes(StandardCharsets.UTF_8));
        assertTrue(id.setExecutable(true));
        return busybox;
    }

    private static File createNewRootfsArchive(File sandbox) throws Exception {
        File source = new File(sandbox, "new-rootfs");
        assertTrue(new File(source, "bin").mkdirs());
        File sh = new File(source, "bin/sh");
        writeFile(sh, "#!/bin/sh\nexit 0\n".getBytes(StandardCharsets.UTF_8));
        assertTrue(sh.setExecutable(true));
        writeFile(new File(source, "opt/openchamber/.keep"), "runtime".getBytes(StandardCharsets.UTF_8));
        writeFile(new File(source, "home/openchamber/.openchamber/default.txt"),
            "default".getBytes(StandardCharsets.UTF_8));
        writeFile(new File(source, "root/.openchamber/default.txt"),
            "default-root".getBytes(StandardCharsets.UTF_8));
        writeFile(new File(source, "workspace/keep.txt"), "workspace".getBytes(StandardCharsets.UTF_8));
        writeFile(new File(source, "storage/emulated/0/existing.txt"), "sdcard".getBytes(StandardCharsets.UTF_8));
        File archive = new File(sandbox, "archive.tar.gz");
        Process tar = new ProcessBuilder(
            "tar", "-czpf", archive.getAbsolutePath(), "-C", source.getAbsolutePath(), "."
        ).redirectErrorStream(true).start();
        String output = readAll(tar.getInputStream());
        assertEquals("tar fixture failed: " + output, 0, tar.waitFor());
        return archive;
    }

    private static java.util.Map<String, byte[]> oldRootfsFiles() {
        java.util.Map<String, byte[]> files = new java.util.LinkedHashMap<String, byte[]>();
        files.put("home/openchamber/.openchamber/data.txt",
            "openchamber-state".getBytes(StandardCharsets.UTF_8));
        files.put("home/openchamber/.local/share/opencode/opencode.db",
            new byte[] {0, 1, 2, (byte) 0xff, 42});
        files.put("home/openchamber/.config/opencode/opencode.json",
            "{\"a\":1}".getBytes(StandardCharsets.UTF_8));
        files.put("home/openchamber/.bun/install/cache/pkg",
            "bun".getBytes(StandardCharsets.UTF_8));
        files.put("home/openchamber/.npm/_cacache/index",
            "npm".getBytes(StandardCharsets.UTF_8));
        files.put("home/openchamber/.cache/item",
            "cache".getBytes(StandardCharsets.UTF_8));
        files.put("home/openchamber/session-store/private.txt",
            "not-whitelisted".getBytes(StandardCharsets.UTF_8));
        files.put("root/.openchamber/settings.json",
            "{\"theme\":\"dark\"}".getBytes(StandardCharsets.UTF_8));
        files.put("root/.config/opencode/opencode.json",
            "{\"model\":\"fixture\"}".getBytes(StandardCharsets.UTF_8));
        files.put("root/.local/share/opencode/opencode.db",
            new byte[] {9, 8, 7, (byte) 0xfe, 42});
        files.put("root/.bun/install/cache/pkg",
            "root-bun".getBytes(StandardCharsets.UTF_8));
        files.put("root/.npm/_cacache/index",
            "root-npm".getBytes(StandardCharsets.UTF_8));
        files.put("root/.cache/item",
            "root-cache".getBytes(StandardCharsets.UTF_8));
        files.put("root/session-store/private.txt",
            "not-whitelisted-root".getBytes(StandardCharsets.UTF_8));
        return files;
    }

    private static void writeOldRootfs(File rootfs) throws Exception {
        for (java.util.Map.Entry<String, byte[]> entry : oldRootfsFiles().entrySet()) {
            writeFile(new File(rootfs, entry.getKey()), entry.getValue());
        }
    }

    private static int runInstallScript(File busybox, File archive, File rootfs, String failCp) throws Exception {
        return runInstallScript(busybox, archive, rootfs, failCp, false);
    }

    private static int runInstallScript(
        File busybox, File archive, File rootfs, String failCp, boolean failPublish
    ) throws Exception {
        File mobileServer = new File(busybox.getParentFile().getParentFile(), "mobile-server.mjs");
        writeFile(mobileServer, MOBILE_SERVER_FIXTURE);
        String script = UbuntuRootfsInstaller.buildInstallScript(
            busybox.getAbsolutePath(), archive.getAbsolutePath(), rootfs.getAbsolutePath(),
            mobileServer.getAbsolutePath()
        );
        ProcessBuilder builder = new ProcessBuilder("/bin/sh", "-c", script);
        builder.redirectErrorStream(true);
        String currentPath = System.getenv("PATH");
        builder.environment().put("PATH", busybox.getParent()
            + (currentPath == null ? "" : File.pathSeparator + currentPath));
        if (failCp == null) builder.environment().remove("OPENCHAMBER_TEST_FAIL_CP");
        else builder.environment().put("OPENCHAMBER_TEST_FAIL_CP", failCp);
        if (failPublish) builder.environment().put("OPENCHAMBER_TEST_FAIL_PUBLISH", "1");
        else builder.environment().remove("OPENCHAMBER_TEST_FAIL_PUBLISH");
        Process process = builder.start();
        String output = readAll(process.getInputStream());
        int exitCode = process.waitFor();
        if (exitCode != 0) System.err.println("install script output: " + output);
        return exitCode;
    }

    private static void assertSameBytes(File file, byte[] expected) throws Exception {
        assertTrue("missing " + file, file.isFile());
        assertTrue("content mismatch in " + file,
            java.util.Arrays.equals(expected, Files.readAllBytes(file.toPath())));
    }

    private static void writeFile(File file, byte[] bytes) throws Exception {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory()) assertTrue(parent.mkdirs());
        Files.write(file.toPath(), bytes);
    }

    private static String readAll(InputStream input) throws Exception {
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int count;
        while ((count = input.read(buffer)) >= 0) output.write(buffer, 0, count);
        return new String(output.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        file.delete();
    }

    private static boolean deleteRecursivelyAndReport(File root, String relativePath) {
        deleteRecursively(new File(root, relativePath));
        return !new File(root, relativePath).exists();
    }

    @Test
    public void quotesArchivePathsAndDoesNotInterpolateTheirShellContents() {
        String script = UbuntuRootfsInstaller.buildInstallScript(
            "/data/adb/busybox",
            "/data/user/0/app/cache/archive'$(touch /tmp/pwned).tar.gz",
            "/data/user/0/app/files/rootfs",
            "/data/user/0/app/cache/mobile-server.mjs"
        );

        assertTrue(script.contains("'\\''"));
        assertFalse(script.contains("ARCHIVE=/data/user/0/app/cache/archive'$(touch"));
    }


    @Test
    public void acceptsOnlyThePinnedCompleteOfflineRuntimeManifest() {
        Properties manifest = new Properties();
        manifest.setProperty("schema_version", "1");
        manifest.setProperty("ubuntu_version", "24.04.5");
        manifest.setProperty("node_version", "26.15.1");
        manifest.setProperty("bun_version", "1.4.5");
        manifest.setProperty("openchamber_version", "2.12.0");
        manifest.setProperty("runtime_revision", "6");
        manifest.setProperty("health_route_overlay", "1");
        manifest.setProperty("archive_sha256", "a".repeat(64));
        manifest.setProperty("archive_size_bytes", "100");
        manifest.setProperty("expanded_size_bytes", "1000");

        assertTrue(UbuntuRootfsInstaller.isCompatibleBundleManifest(manifest));
        manifest.setProperty("runtime_revision", "3");
        assertFalse(UbuntuRootfsInstaller.isCompatibleBundleManifest(manifest));
        manifest.setProperty("runtime_revision", "6");
        manifest.remove("health_route_overlay");
        assertFalse(UbuntuRootfsInstaller.isCompatibleBundleManifest(manifest));
        manifest.setProperty("health_route_overlay", "1");
        manifest.setProperty("archive_sha256", "not-a-digest");
        assertFalse(UbuntuRootfsInstaller.isCompatibleBundleManifest(manifest));
    }

    @Test
    public void refusesToReuseAnExistingRootfsBuiltWithoutTheCurrentRuntimeRevision() throws Exception {
        File rootfs = Files.createTempDirectory("openchamber-rootfs-revision").toFile();
        File marker = new File(rootfs, UbuntuRootfsInstaller.READY_MARKER);
        String base = "version=24.04.5\n"
            + "distribution=ubuntu\n"
            + "sha256=" + UbuntuRootfsInstaller.SHA256 + "\n"
            + "offline_bundle=1\n";
        try {
            Files.write(marker.toPath(), (base + "runtime_revision=3\n").getBytes(StandardCharsets.UTF_8));
            assertFalse(UbuntuRootfsInstaller.isReady(rootfs));
            Files.write(marker.toPath(), (base + "runtime_revision=6\n").getBytes(StandardCharsets.UTF_8));
            assertTrue(UbuntuRootfsInstaller.isReady(rootfs));
        } finally {
            marker.delete();
            rootfs.delete();
        }
    }

    @Test
    public void copiesBundledArchiveOnlyAfterSizeAndSha256Validation() throws Exception {
        byte[] payload = "offline-rootfs-fixture".getBytes(StandardCharsets.UTF_8);
        File directory = Files.createTempDirectory("openchamber-offline-runtime").toFile();
        File archive = new File(directory, "runtime.tar.gz");
        long copied = UbuntuRootfsInstaller.copyBundledArchive(
            new ByteArrayInputStream(payload), archive,
            UbuntuRootfsInstaller.sha256Hex(payload), 1024L
        );

        assertEquals(payload.length, copied);
        assertTrue(archive.isFile());
        assertEquals(payload.length, archive.length());
        assertFalse(new File(directory, "runtime.tar.gz.part").exists());
        archive.delete();
        directory.delete();
    }

    @Test
    public void rejectsCorruptedBundledArchiveAndRemovesPartialFile() throws Exception {
        byte[] payload = "tampered-rootfs-fixture".getBytes(StandardCharsets.UTF_8);
        File directory = Files.createTempDirectory("openchamber-offline-runtime-bad").toFile();
        File archive = new File(directory, "runtime.tar.gz");
        boolean rejected = false;
        try {
            UbuntuRootfsInstaller.copyBundledArchive(
                new ByteArrayInputStream(payload), archive, "0".repeat(64), 1024L
            );
        } catch (java.io.IOException expected) {
            rejected = true;
        }

        assertTrue(rejected);
        assertFalse(archive.exists());
        assertFalse(new File(directory, "runtime.tar.gz.part").exists());
        directory.delete();
    }

    @Test
    public void rejectsBundledArchiveLargerThanConfiguredLimit() throws Exception {
        byte[] payload = "too-large".getBytes(StandardCharsets.UTF_8);
        File directory = Files.createTempDirectory("openchamber-offline-runtime-size").toFile();
        File archive = new File(directory, "runtime.tar.gz");
        boolean rejected = false;
        try {
            UbuntuRootfsInstaller.copyBundledArchive(
                new ByteArrayInputStream(payload), archive,
                UbuntuRootfsInstaller.sha256Hex(payload), 2L
            );
        } catch (java.io.IOException expected) {
            rejected = true;
        }

        assertTrue(rejected);
        assertFalse(archive.exists());
        assertFalse(new File(directory, "runtime.tar.gz.part").exists());
        directory.delete();
    }

    @Test
    public void publishesSingleSourceMobileServerAssetWithinSizeLimit() throws Exception {
        File directory = Files.createTempDirectory("openchamber-server-asset").toFile();
        try {
            File target = new File(directory, "mobile-server.mjs");
            UbuntuRootfsInstaller.copyAssetToTempFile(
                new ByteArrayInputStream(MOBILE_SERVER_FIXTURE), target, 1024L
            );
            assertEquals(new String(MOBILE_SERVER_FIXTURE, StandardCharsets.UTF_8),
                UbuntuRootfsInstaller.readAsset(new FileInputStream(target), 1024L));
            assertFalse(new File(directory, "mobile-server.mjs.part").exists());
            boolean rejected = false;
            try {
                UbuntuRootfsInstaller.copyAssetToTempFile(
                    new ByteArrayInputStream(MOBILE_SERVER_FIXTURE), target, 4L
                );
            } catch (java.io.IOException expected) {
                rejected = true;
            }
            assertTrue(rejected);
            assertSameBytes(target, MOBILE_SERVER_FIXTURE);
            assertFalse(new File(directory, "mobile-server.mjs.part").exists());
        } finally {
            deleteRecursively(directory);
        }
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsRelativeBusyboxPath() {
        UbuntuRootfsInstaller.buildInstallScript(
            "busybox", "/cache/rootfs.tar.gz", "/data/rootfs", "/cache/mobile-server.mjs"
        );
    }
}
