package com.openchamber.app;

import android.content.Context;
import android.os.Build;
import android.os.StatFs;

import java.io.File;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Properties;


/** Installs the APK-embedded pinned Ubuntu ARM64 rootfs for the Root Chroot backend. */
final class UbuntuRootfsInstaller {
    static final String VERSION = "24.04.5";
    static final String ABI = "arm64-v8a";
    static final String ARCHIVE_NAME = "ubuntu-base-24.04.5-base-arm64.tar.gz";
    static final String ARCHIVE_URL =
        "https://cdimages.ubuntu.com/ubuntu-base/releases/24.04/release/" + ARCHIVE_NAME;
    static final String SHA256 = "a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2";
    static final String READY_MARKER = ".openchamber-rootfs-ready";
    static final String BUNDLED_ARCHIVE_ASSET = "offline-runtime/openchamber-ubuntu-24.04.5-arm64.ocbundle";
    static final String BUNDLED_MANIFEST_ASSET = "offline-runtime/runtime-manifest.properties";
    static final String MOBILE_SERVER_ASSET = "local-runtime/mobile-server.mjs";
    static final long MAX_MOBILE_SERVER_BYTES = 64L * 1024L;
    static final String BUNDLED_ARCHIVE_NAME = "openchamber-ubuntu-24.04.5-arm64.tar.gz";
    static final int OFFLINE_RUNTIME_REVISION = 5;
    static final long MAX_ARCHIVE_BYTES = 1_500L * 1024L * 1024L;
    static final long MINIMUM_FREE_BYTES = 256L * 1024L * 1024L;
    private static final long INSTALL_TIMEOUT_MS = 15L * 60L * 1000L;

    enum Status {
        READY,
        ALREADY_READY,
        UNSUPPORTED_ABI,
        INSUFFICIENT_STORAGE,
        WORKSPACE_UNAVAILABLE,
        SU_UNAVAILABLE,
        ROOT_DENIED,
        BUSYBOX_MISSING,
        DOWNLOAD_FAILED,
        CHECKSUM_FAILED,
        BUNDLED_ASSET_MISSING,
        BUNDLED_ASSET_INVALID,
        TIMEOUT,
        INSTALL_FAILED
    }

    static final class Result {
        final Status status;
        final String rootfsPath;
        final long downloadedBytes;
        final String error;

        Result(Status status, String rootfsPath, long downloadedBytes) {
            this(status, rootfsPath, downloadedBytes, null);
        }

        Result(Status status, String rootfsPath, long downloadedBytes, String error) {
            this.status = status;
            this.rootfsPath = rootfsPath;
            this.downloadedBytes = downloadedBytes;
            this.error = error;
        }
    }

    private UbuntuRootfsInstaller() {}

    static Result install(Context context, String busyboxPath) {
        return install(context, busyboxPath, null);
    }

    static Result install(Context context, String busyboxPath, RuntimeProgressListener progress) {
        if (!supportsArm64()) return new Result(Status.UNSUPPORTED_ABI, null, 0L);
        String suPath = RootRuntimeProbe.findSuExecutable();
        if (suPath == null) return new Result(Status.SU_UNAVAILABLE, null, 0L);
        if (!isAbsoluteSafePath(busyboxPath)) return new Result(Status.INSTALL_FAILED, null, 0L);

        if (!prepareWorkspaceDirectory(context)) {
            return new Result(Status.WORKSPACE_UNAVAILABLE, null, 0L);
        }
        File rootfs = rootfsDirectory(context);
        if (isReady(rootfs)) return new Result(Status.ALREADY_READY, rootfs.getAbsolutePath(), 0L);

        Properties manifest = new Properties();
        try (InputStream input = context.getAssets().open(BUNDLED_MANIFEST_ASSET)) {
            manifest.load(input);
        } catch (IOException missingBundle) {
            return new Result(Status.BUNDLED_ASSET_MISSING, null, 0L,
                "The APK does not contain the offline Ubuntu runtime manifest");
        }
        if (!isCompatibleBundleManifest(manifest)) {
            return new Result(Status.BUNDLED_ASSET_INVALID, null, 0L,
                "The bundled runtime manifest is invalid or incompatible");
        }

        long archiveSize = Long.parseLong(manifest.getProperty("archive_size_bytes"));
        long expandedSize = Long.parseLong(manifest.getProperty("expanded_size_bytes"));
        long requiredBytes;
        try {
            requiredBytes = Math.addExact(Math.addExact(archiveSize, expandedSize), MINIMUM_FREE_BYTES);
        } catch (ArithmeticException overflow) {
            return new Result(Status.BUNDLED_ASSET_INVALID, null, 0L,
                "The bundled runtime size exceeds supported limits");
        }
        long availableBytes;
        try {
            availableBytes = new StatFs(context.getFilesDir().getAbsolutePath()).getAvailableBytes();
        } catch (RuntimeException error) {
            return new Result(Status.INSUFFICIENT_STORAGE, null, 0L);
        }
        if (archiveSize <= 0L || archiveSize > MAX_ARCHIVE_BYTES || expandedSize <= 0L
            || availableBytes < requiredBytes) {
            return new Result(Status.INSUFFICIENT_STORAGE, null, 0L,
                "The device does not have enough free storage for the bundled runtime");
        }

        File artifactDirectory;
        try {
            artifactDirectory = RuntimeArtifactDownloader.cacheDirectory(context);
        } catch (IOException error) {
            return new Result(Status.INSTALL_FAILED, null, 0L, error.getMessage());
        }
        File archive = new File(artifactDirectory, BUNDLED_ARCHIVE_NAME);
        File mobileServer = new File(artifactDirectory, "mobile-server.mjs");
        try (InputStream bundledServer = context.getAssets().open(MOBILE_SERVER_ASSET)) {
            copyAssetToTempFile(bundledServer, mobileServer, MAX_MOBILE_SERVER_BYTES);
        } catch (IOException missingEntry) {
            return new Result(Status.BUNDLED_ASSET_MISSING, null, 0L,
                "The APK does not contain the local server entry asset");
        }
        long copiedBytes;
        try (InputStream bundledArchive = context.getAssets().open(BUNDLED_ARCHIVE_ASSET)) {
            reportProgress(progress, "copying_bundled_runtime", "Offline Ubuntu runtime", 0L, archiveSize, 0L);
            copiedBytes = copyBundledArchive(
                bundledArchive,
                archive,
                manifest.getProperty("archive_sha256"),
                MAX_ARCHIVE_BYTES
            );
            if (copiedBytes != archiveSize) {
                archive.delete();
                return new Result(Status.BUNDLED_ASSET_INVALID, null, 0L,
                    "The bundled runtime archive size does not match its manifest");
            }
            reportProgress(progress, "copying_bundled_runtime", "Offline Ubuntu runtime",
                copiedBytes, archiveSize, 0L);
        } catch (IOException invalidBundle) {
            archive.delete();
            return new Result(Status.BUNDLED_ASSET_INVALID, null, 0L,
                "Could not verify the bundled runtime archive: " + invalidBundle.getMessage());
        }

        long downloadedBytes = 0L;
        try {
            reportProgress(progress, "extracting_ubuntu", "Ubuntu 24.04.5", 0L, -1L, 0L);
            File processGroupFile = RootCommandProcessGroup.markerFile(context, "ubuntu-rootfs-install.pgid");
            CommandResult command = runAsRoot(
                suPath,
                busyboxPath,
                processGroupFile,
                buildInstallScript(
                    busyboxPath, archive.getAbsolutePath(), rootfs.getAbsolutePath(),
                    mobileServer.getAbsolutePath()
                ),
                INSTALL_TIMEOUT_MS
            );
            if (!command.cleanupVerified) {
                Status status = command.timedOut ? Status.TIMEOUT : Status.INSTALL_FAILED;
                return new Result(status, null, downloadedBytes,
                    "Ubuntu rootfs process-group cleanup could not be verified; retained " + processGroupFile.getName());
            }
            if (command.timedOut) {
                return new Result(Status.TIMEOUT, null, downloadedBytes, "Ubuntu rootfs extraction timed out");
            }
            if (command.exitCode == 77) {
                return new Result(Status.ROOT_DENIED, null, downloadedBytes, "Root permission was denied");
            }
            if (command.exitCode == 78) {
                return new Result(Status.BUSYBOX_MISSING, null, downloadedBytes, "Verified BusyBox executable is unavailable");
            }
            if (command.exitCode != 0 || !isReady(rootfs)) {
                return new Result(Status.INSTALL_FAILED, null, downloadedBytes,
                    "Ubuntu rootfs extraction failed (exit " + command.exitCode + ")");
            }
            archive.delete();
            reportProgress(progress, "ubuntu_ready", "Ubuntu 24.04.5", 1L, 1L, 0L);
            return new Result(Status.READY, rootfs.getAbsolutePath(), downloadedBytes);
        } catch (RuntimeException error) {
            return new Result(Status.INSTALL_FAILED, null, downloadedBytes,
                error.getClass().getSimpleName() + ": " + error.getMessage());
        }
    }

    private static void reportProgress(
        RuntimeProgressListener progress,
        String phase,
        String artifact,
        long downloadedBytes,
        long totalBytes,
        long bytesPerSecond
    ) {
        if (progress != null) progress.onProgress(phase, artifact, downloadedBytes, totalBytes, bytesPerSecond);
    }

    static File rootfsDirectory(Context context) {
        return new File(
            new File(new File(context.getFilesDir(), "local-linux"), "ubuntu-" + VERSION + "/chroot"),
            "rootfs"
        );
    }

    /** The host workspace stays app-owned; Root must not create this directory for the app. */
    static File workspaceDirectory(Context context) {
        return new File(context.getFilesDir(), "openchamber-workspace");
    }

    private static boolean prepareWorkspaceDirectory(Context context) {
        File workspace = workspaceDirectory(context);
        if (!workspace.isDirectory() && !workspace.mkdirs()) return false;
        return workspace.isDirectory() && workspace.canWrite();
    }

    static boolean isReady(File rootfs) {
        File marker = new File(rootfs, READY_MARKER);
        if (!marker.isFile()) return false;
        try (InputStream input = new FileInputStream(marker)) {
            byte[] bytes = new byte[256];
            int count = input.read(bytes);
            if (count <= 0) return false;
            String value = new String(bytes, 0, count, java.nio.charset.StandardCharsets.UTF_8);
            return value.contains("version=" + VERSION)
                && value.contains("sha256=" + SHA256)
                && value.contains("runtime_revision=" + OFFLINE_RUNTIME_REVISION)
                && value.contains("offline_bundle=1");
        } catch (IOException error) {
            return false;
        }
    }

    static boolean isCompatibleBundleManifest(Properties manifest) {
        if (manifest == null) return false;
        return "1".equals(manifest.getProperty("schema_version"))
            && VERSION.equals(manifest.getProperty("ubuntu_version"))
            && "26.15.1".equals(manifest.getProperty("node_version"))
            && "1.4.5".equals(manifest.getProperty("bun_version"))
            && "2.12.0".equals(manifest.getProperty("openchamber_version"))
            && String.valueOf(OFFLINE_RUNTIME_REVISION).equals(manifest.getProperty("runtime_revision"))
            && "1".equals(manifest.getProperty("health_route_overlay"))
            && isSha256(manifest.getProperty("archive_sha256"))
            && isPositiveLong(manifest.getProperty("archive_size_bytes"))
            && isPositiveLong(manifest.getProperty("expanded_size_bytes"));
    }

    /** Reads a small APK asset as UTF-8 without depending on Android runtime APIs in pure tests. */
    static String readAsset(InputStream input, long maximumBytes) throws IOException {
        if (input == null || maximumBytes <= 0L) throw new IOException("Invalid asset input");
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        long total = 0L;
        int count;
        while ((count = input.read(buffer)) != -1) {
            total += count;
            if (total > maximumBytes) throw new IOException("Asset exceeds the size limit");
            output.write(buffer, 0, count);
        }
        return new String(output.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
    }

    /** Publishes a small APK asset to an app-private file for the privileged install script. */
    static void copyAssetToTempFile(InputStream input, File target, long maximumBytes) throws IOException {
        if (input == null || target == null || maximumBytes <= 0L) {
            throw new IOException("Invalid asset copy parameters");
        }
        File parent = target.getParentFile();
        if (parent == null || (!parent.isDirectory() && !parent.mkdirs())) {
            throw new IOException("Could not create the asset cache directory");
        }
        File partial = new File(parent, target.getName() + ".part");
        try (InputStream source = new BufferedInputStream(input);
             FileOutputStream file = new FileOutputStream(partial)) {
            byte[] buffer = new byte[4096];
            long total = 0L;
            int count;
            while ((count = source.read(buffer)) != -1) {
                total += count;
                if (total > maximumBytes) throw new IOException("Asset exceeds the size limit");
                file.write(buffer, 0, count);
            }
            file.getFD().sync();
        } catch (IOException failure) {
            partial.delete();
            throw failure;
        }
        if (target.exists() && !target.delete()) {
            partial.delete();
            throw new IOException("Could not replace the cached asset");
        }
        if (!partial.renameTo(target)) {
            partial.delete();
            throw new IOException("Could not publish the cached asset");
        }
    }

    static long copyBundledArchive(
        InputStream input,
        File archive,
        String expectedSha256,
        long maximumBytes
    ) throws IOException {
        if (input == null || archive == null || !isSha256(expectedSha256) || maximumBytes <= 0L) {
            throw new IOException("Invalid bundled runtime archive parameters");
        }
        File parent = archive.getParentFile();
        if (parent == null || (!parent.isDirectory() && !parent.mkdirs())) {
            throw new IOException("Could not create the runtime cache directory");
        }
        File partial = new File(parent, archive.getName() + ".part");
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IOException("SHA-256 is unavailable", unavailable);
        }

        long total = 0L;
        byte[] buffer = new byte[64 * 1024];
        try (InputStream source = new BufferedInputStream(input);
             FileOutputStream file = new FileOutputStream(partial);
             BufferedOutputStream output = new BufferedOutputStream(file)) {
            int read;
            while ((read = source.read(buffer)) != -1) {
                if (read == 0) continue;
                total += read;
                if (total > maximumBytes) throw new IOException("Bundled runtime archive exceeds the size limit");
                digest.update(buffer, 0, read);
                output.write(buffer, 0, read);
            }
            output.flush();
            file.getFD().sync();
        } catch (IOException failure) {
            partial.delete();
            throw failure;
        }

        if (!expectedSha256.equals(toHex(digest.digest()))) {
            partial.delete();
            throw new IOException("Bundled runtime SHA-256 mismatch");
        }
        if (archive.exists() && !archive.delete()) {
            partial.delete();
            throw new IOException("Could not replace the cached runtime archive");
        }
        if (!partial.renameTo(archive)) {
            partial.delete();
            throw new IOException("Could not atomically publish the cached runtime archive");
        }
        return total;
    }

    static String sha256Hex(byte[] bytes) {
        try {
            return toHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable", unavailable);
        }
    }

    private static boolean isSha256(String value) {
        return value != null && value.matches("[0-9a-f]{64}");
    }

    private static boolean isPositiveLong(String value) {
        if (value == null || value.isEmpty()) return false;
        try {
            return Long.parseLong(value) > 0L;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder value = new StringBuilder(bytes.length * 2);
        for (byte item : bytes) value.append(String.format(java.util.Locale.ROOT, "%02x", item & 0xff));
        return value.toString();
    }

    static String buildInstallScript(
        String busyboxPath, String archivePath, String rootfsPath, String mobileServerPath
    ) {
        requireAbsoluteSafePath("busyboxPath", busyboxPath);
        requireAbsoluteSafePath("archivePath", archivePath);
        requireAbsoluteSafePath("rootfsPath", rootfsPath);
        requireAbsoluteSafePath("mobileServerPath", mobileServerPath);

        File rootfs = new File(rootfsPath);
        File parent = rootfs.getParentFile();
        if (parent == null) throw new IllegalArgumentException("rootfsPath has no parent");

        String bb = shellQuote(busyboxPath);
        String archive = shellQuote(archivePath);
        String target = shellQuote(rootfsPath);
        String parentPath = shellQuote(parent.getAbsolutePath());
        String temporary = shellQuote(new File(parent, "rootfs.installing").getAbsolutePath());
        String backup = shellQuote(new File(parent, "rootfs.previous").getAbsolutePath());
        String mobileServer = shellQuote(mobileServerPath);

        String inner = ShellStrings.joinLines(
            "set -eu",
            "BB=" + bb,
            "ARCHIVE=" + archive,
            "ROOTFS=" + target,
            "PARENT=" + parentPath,
            "TEMP_ROOTFS=" + temporary,
            "BACKUP_ROOTFS=" + backup,
            "MOBILE_SERVER=" + mobileServer,
            "MIGRATE_HOME_ENTRIES=" + shellQuote(RootfsHomeMigration.preservedEntries()),
            "MIGRATE_HOME_DIRS=" + shellQuote(RootfsHomeMigration.persistentHomeDirectories()),
            RootfsHomeMigration.migrationFunction("$BB", "MIGRATE_HOME_ENTRIES"),
            "[ \"$(id -u)\" = 0 ] || { echo OPENCHAMBER_ROOT_REQUIRED >&2; exit 77; }",
            "if [ ! -e \"$ROOTFS\" ] && [ -e \"$BACKUP_ROOTFS\" ]; then \"$BB\" mv \"$BACKUP_ROOTFS\" \"$ROOTFS\"; fi",
            "[ -x \"$BB\" ] || { echo OPENCHAMBER_BUSYBOX_MISSING >&2; exit 78; }",
            "[ -f \"$ARCHIVE\" ] || { echo OPENCHAMBER_ARCHIVE_MISSING >&2; exit 79; }",
            "\"$BB\" mkdir -p \"$PARENT\"",
            "\"$BB\" rm -rf \"$TEMP_ROOTFS\" \"$BACKUP_ROOTFS\"",
            "\"$BB\" mkdir -p \"$TEMP_ROOTFS\"",
            "\"$BB\" tar -xzpf \"$ARCHIVE\" -C \"$TEMP_ROOTFS\" || { echo OPENCHAMBER_ROOTFS_EXTRACT_FAILED >&2; exit 80; }",
            "[ -x \"$TEMP_ROOTFS/bin/sh\" ] || { echo OPENCHAMBER_ROOTFS_INVALID >&2; exit 81; }",
            "\"$BB\" mkdir -p \"$TEMP_ROOTFS/proc\" \"$TEMP_ROOTFS/dev\" \"$TEMP_ROOTFS/sys\" \"$TEMP_ROOTFS/workspace\" \"$TEMP_ROOTFS/storage/emulated/0\" \"$TEMP_ROOTFS/sdcard\" \"$TEMP_ROOTFS/tmp\"",
            "\"$BB\" chmod 1777 \"$TEMP_ROOTFS/tmp\"",
            "printf '%s\\n' 'version=" + VERSION + "' 'distribution=ubuntu' 'sha256=" + SHA256 + "' 'runtime_revision=" + OFFLINE_RUNTIME_REVISION + "' 'offline_bundle=1' > \"$TEMP_ROOTFS/" + READY_MARKER + "\"",
            "\"$BB\" chmod 0644 \"$TEMP_ROOTFS/" + READY_MARKER + "\"",
            "[ -s \"$MOBILE_SERVER\" ] || { echo OPENCHAMBER_SERVER_ENTRY_MISSING >&2; exit 86; }",
            "\"$BB\" cp \"$MOBILE_SERVER\" \"$TEMP_ROOTFS/opt/openchamber/mobile-server.mjs\" || { echo OPENCHAMBER_SERVER_ENTRY_COPY_FAILED >&2; exit 86; }",
            "\"$BB\" chmod 0644 \"$TEMP_ROOTFS/opt/openchamber/mobile-server.mjs\"",
            "if [ -e \"$ROOTFS\" ]; then \"$BB\" mv \"$ROOTFS\" \"$BACKUP_ROOTFS\"; fi",
            // Preserve persistent home data when replacing an older runtime image.
            // Both the legacy /home/openchamber tree and the current Root chroot
            // home (/root) are migrated; copying leaves $BACKUP_ROOTFS intact
            // until $TEMP_ROOTFS is published.
            "if [ -d \"$BACKUP_ROOTFS\" ]; then",
            "  [ ! -L \"$BACKUP_ROOTFS\" ] && [ ! -L \"$TEMP_ROOTFS\" ] || { echo OPENCHAMBER_HOME_MIGRATION_FAILED >&2; exit 83; }",
            "  for MIGRATE_HOME_DIR in $MIGRATE_HOME_DIRS; do",
            "    if ! migrate_openchamber_home \"$BACKUP_ROOTFS/$MIGRATE_HOME_DIR\" \"$TEMP_ROOTFS/$MIGRATE_HOME_DIR\"; then",
            "      echo OPENCHAMBER_HOME_MIGRATION_FAILED >&2",
            "      \"$BB\" mv \"$BACKUP_ROOTFS\" \"$ROOTFS\" || exit 84",
            "      exit 83",
            "    fi",
            "  done",
            "fi",
            "if \"$BB\" mv \"$TEMP_ROOTFS\" \"$ROOTFS\"; then",
            "  \"$BB\" rm -rf \"$BACKUP_ROOTFS\"",
            "else",
            "  \"$BB\" rm -rf \"$ROOTFS\" || true",
            "  if [ -e \"$BACKUP_ROOTFS\" ]; then \"$BB\" mv \"$BACKUP_ROOTFS\" \"$ROOTFS\" || exit 85; fi",
            "  exit 82",
            "fi"
        );
        return bb + " unshare -m --propagation private " + bb + " ash -c " + shellQuote(inner);
    }

    private static CommandResult runAsRoot(
        String suPath,
        String busyboxPath,
        File processGroupFile,
        String command,
        long timeoutMs
    ) {
        if (!RootCommandProcessGroup.prepareMarker(suPath, busyboxPath, processGroupFile)) {
            return new CommandResult(-1, false, false);
        }

        Process process = null;
        Thread reader = null;
        int exitCode = -1;
        boolean timedOut = false;
        boolean interrupted = false;
        boolean cleanupVerified = false;
        try {
            String groupedCommand = RootCommandProcessGroup.wrapCommand(
                busyboxPath,
                processGroupFile.getAbsolutePath(),
                command
            );
            process = new ProcessBuilder(suPath, "-c", groupedCommand).redirectErrorStream(true).start();
            Process running = process;
            reader = new Thread(() -> drainOutput(running.getInputStream()), "openchamber-rootfs-install-output");
            reader.setDaemon(true);
            reader.start();

            long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
            while (true) {
                try {
                    exitCode = process.exitValue();
                    reader.join(1_000L);
                    break;
                } catch (IllegalThreadStateException stillRunning) {
                    if (System.nanoTime() >= deadline) {
                        timedOut = true;
                        break;
                    }
                    Thread.sleep(100L);
                }
            }
        } catch (IOException error) {
            exitCode = -1;
        } catch (InterruptedException interruption) {
            interrupted = true;
            timedOut = true;
            exitCode = -1;
        } finally {
            cleanupVerified = RootCommandProcessGroup.cleanup(
                suPath, busyboxPath, processGroupFile, process
            );
            if (process != null && isRunning(process)) {
                process.destroy();
                cleanupVerified = waitForExit(process, 1_500L) && cleanupVerified;
            }
            if (reader != null && reader.isAlive()) reader.interrupt();
            if (interrupted) Thread.currentThread().interrupt();
        }
        return new CommandResult(exitCode, timedOut, cleanupVerified);
    }

    private static boolean waitForExit(Process process, long timeoutMs) {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (isRunning(process) && System.nanoTime() < deadline) {
            try {
                Thread.sleep(25L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return !isRunning(process);
    }

    private static void drainOutput(InputStream input) {
        byte[] buffer = new byte[1024];
        try (InputStream stream = input) {
            while (stream.read(buffer) >= 0) {
                // Drain output to prevent the su pipe from blocking; command output is not surfaced.
            }
        } catch (IOException ignored) {
            // Process termination closes the stream.
        }
    }

    private static boolean isRunning(Process process) {
        try {
            process.exitValue();
            return false;
        } catch (IllegalThreadStateException stillRunning) {
            return true;
        }
    }

    private static boolean supportsArm64() {
        for (String abi : Build.SUPPORTED_ABIS) {
            if (ABI.equals(abi)) return true;
        }
        return false;
    }

    private static boolean isAbsoluteSafePath(String value) {
        return value != null && !value.isEmpty() && new File(value).isAbsolute()
            && value.indexOf('\0') < 0 && value.indexOf('\n') < 0 && value.indexOf('\r') < 0;
    }

    private static void requireAbsoluteSafePath(String name, String value) {
        if (!isAbsoluteSafePath(value)) throw new IllegalArgumentException(name + " must be an absolute safe path");
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static final class CommandResult {
        final int exitCode;
        final boolean timedOut;
        final boolean cleanupVerified;
        CommandResult(int exitCode, boolean timedOut, boolean cleanupVerified) {
            this.exitCode = exitCode;
            this.timedOut = timedOut;
            this.cleanupVerified = cleanupVerified;
        }
    }
}
