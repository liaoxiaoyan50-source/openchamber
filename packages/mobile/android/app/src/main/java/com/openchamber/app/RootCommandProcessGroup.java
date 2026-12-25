package com.openchamber.app;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;

/** Owns shared, identity-checked PGID markers for privileged install and server commands. */
final class RootCommandProcessGroup {
    private static final long MARKER_START_TIMEOUT_MS = 2_000L;
    private static final long TERMINATION_TIMEOUT_MS = 10_000L;
    private static final String DEFAULT_PROC_ROOT = "/proc";
    private static final Object MARKER_LOCK = new Object();

    private RootCommandProcessGroup() {}

    static File markerFile(Context context, String name) {
        if (name == null || !name.matches("[a-z0-9-]+\\.pgid")) {
            throw new IllegalArgumentException("Invalid process-group marker name");
        }
        return new File(sharedProcessGroupDirectory(context), name);
    }

    /**
     * Root and the app must both see and remove process-group markers. KernelSU's su
     * mount namespace may hide /data/data, while /data/local/tmp is shared. Sticky
     * 01777 lets both sides delete markers without letting other apps remove ours.
     */
    static File sharedProcessGroupDirectory(Context context) {
        if (context == null) throw new IllegalArgumentException("context must not be null");
        return new File("/data/local/tmp/openchamber-local-linux-" + AndroidAppIdentity.uid());
    }

    static boolean prepareSharedProcessGroupDirectory(File directory) {
        return prepareSharedProcessGroupDirectory(directory, (file, mode) ->
            new ProcessBuilder("chmod", mode, file.getAbsolutePath()).redirectErrorStream(true).start()
        );
    }

    static boolean prepareSharedProcessGroupDirectory(File directory, ChmodLauncher launcher) {
        if (directory == null || !directory.isAbsolute() || launcher == null) return false;
        if (!directory.isDirectory()) return false;
        Process process = null;
        boolean interrupted = Thread.interrupted();
        try {
            process = launcher.start(directory, "01777");
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (System.nanoTime() < deadline) {
                try {
                    return process.exitValue() == 0;
                } catch (IllegalThreadStateException stillRunning) {
                    if (Thread.interrupted()) {
                        interrupted = true;
                        break;
                    }
                    Thread.sleep(25L);
                }
            }
        } catch (InterruptedException interruption) {
            interrupted = true;
        } catch (IOException | RuntimeException failure) {
            return false;
        } finally {
            if (process != null && isRunning(process)) process.destroy();
            if (interrupted) Thread.currentThread().interrupt();
        }
        return false;
    }

    interface ChmodLauncher {
        Process start(File file, String mode) throws IOException;
    }

    static boolean prepareSharedProcessGroupDirectoryWithRoot(String suPath, File directory) {
        return prepareSharedProcessGroupDirectoryWithRoot(suPath, directory, (path, command) ->
            new ProcessBuilder(path, "-c", command).redirectErrorStream(true).start()
        );
    }

    static boolean prepareSharedProcessGroupDirectoryWithRoot(
        String suPath,
        File directory,
        ProcessLauncher launcher
    ) {
        if (suPath == null || suPath.isEmpty() || directory == null || !directory.isAbsolute()
            || launcher == null) {
            return false;
        }
        Process process = null;
        try {
            String command = prepareSharedProcessGroupDirectoryCommand(directory);
            process = launcher.start(suPath, command);
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (System.nanoTime() < deadline) {
                try {
                    return process.exitValue() == 0;
                } catch (IllegalThreadStateException stillRunning) {
                    Thread.sleep(25L);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException failure) {
            // Caller reports marker preparation failure.
        } finally {
            if (process != null && isRunning(process)) process.destroy();
        }
        return false;
    }

    static String prepareSharedProcessGroupDirectoryCommand(File directory) {
        if (directory == null || !directory.isAbsolute()) {
            throw new IllegalArgumentException("directory must be an absolute path");
        }
        String path = LinuxChrootCommandBuilder.shellQuote(directory.getAbsolutePath());
        return "mkdir -p " + path + " || true; chmod 01777 " + path;
    }

    static boolean prepareEmptyMarkerWithRoot(String suPath, File markerFile) {
        return prepareEmptyMarkerWithRoot(suPath, markerFile, (path, command) ->
            new ProcessBuilder(path, "-c", command).redirectErrorStream(true).start()
        );
    }

    static boolean prepareEmptyMarkerWithRoot(
        String suPath,
        File markerFile,
        ProcessLauncher launcher
    ) {
        if (suPath == null || suPath.isEmpty() || markerFile == null || launcher == null) return false;
        File parent = markerFile.getAbsoluteFile().getParentFile();
        if (parent == null) return false;
        Process process = null;
        try {
            String command = prepareSharedProcessGroupDirectoryCommand(parent)
                + " && : > " + LinuxChrootCommandBuilder.shellQuote(markerFile.getAbsolutePath())
                + " && chmod 0644 " + LinuxChrootCommandBuilder.shellQuote(markerFile.getAbsolutePath());
            process = launcher.start(suPath, command);
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (System.nanoTime() < deadline) {
                try {
                    return process.exitValue() == 0 && markerFile.exists();
                } catch (IllegalThreadStateException stillRunning) {
                    Thread.sleep(25L);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException failure) {
            // Caller retains no marker on failure.
        } finally {
            if (process != null && isRunning(process)) process.destroy();
        }
        return false;
    }

    private static boolean prepareMarkerDirectory(File parent, ChmodLauncher chmodLauncher) {
        return prepareSharedProcessGroupDirectory(parent, chmodLauncher);
    }

    /**
     * Removes a marker only after its process group has been proven gone. The app
     * delete is attempted first; a root rm is a fallback for files created by su.
     */
    static boolean deleteVerifiedMarker(String suPath, File markerFile, ProcessLauncher launcher) {
        if (markerFile == null || !markerFile.exists()) return true;
        if (markerFile.delete()) return true;
        if (suPath == null || suPath.isEmpty() || launcher == null) return false;
        Process process = null;
        try {
            File parent = markerFile.getAbsoluteFile().getParentFile();
            if (parent == null) return false;
            String command = "rm -f " + LinuxChrootCommandBuilder.shellQuote(markerFile.getAbsolutePath())
                + "; chmod 01777 " + LinuxChrootCommandBuilder.shellQuote(parent.getAbsolutePath())
                + " || true";
            process = launcher.start(suPath, command);
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (System.nanoTime() < deadline) {
                try {
                    if (process.exitValue() != 0) return false;
                    return !markerFile.exists();
                } catch (IllegalThreadStateException stillRunning) {
                    Thread.sleep(25L);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException failure) {
            // Fail closed: the caller retains the marker if the fallback cannot remove it.
        } finally {
            if (process != null && isRunning(process)) process.destroy();
        }
        return !markerFile.exists();
    }

    interface ProcessLauncher {
        Process start(String suPath, String command) throws IOException;
    }

    static boolean deleteVerifiedMarker(String suPath, File markerFile) {
        return deleteVerifiedMarker(suPath, markerFile, (path, command) ->
            new ProcessBuilder(path, "-c", command).redirectErrorStream(true).start()
        );
    }

    static String wrapCommand(String busyboxPath, String markerPath, String command) {
        requireSafeAbsolutePath("busyboxPath", busyboxPath);
        requireSafeAbsolutePath("markerPath", markerPath);
        if (command == null || command.trim().isEmpty()) {
            throw new IllegalArgumentException("command must not be empty");
        }

        String busybox = LinuxChrootCommandBuilder.shellQuote(busyboxPath);
        String marker = LinuxChrootCommandBuilder.shellQuote(markerPath);
        String launcher = ShellStrings.joinLines(
            "set -eu",
            "BB=" + busybox,
            "PID_FILE=" + marker,
            "STAT=\"$(\"$BB\" cat \"/proc/$$/stat\")\"",
            "set -- $STAT",
            "shift 21",
            "START_TICKS=$1",
            "BOOT_ID=\"$(\"$BB\" cat /proc/sys/kernel/random/boot_id)\"",
            "[ -n \"$START_TICKS\" ] && [ -n \"$BOOT_ID\" ]",
            "\"$BB\" mkdir -p \"${PID_FILE%/*}\"",
            "\"$BB\" chmod 01777 \"${PID_FILE%/*}\"",
            "printf '%s %s %s\\n' \"$$\" \"$START_TICKS\" \"$BOOT_ID\" > \"$PID_FILE\" || { echo OPENCHAMBER_PGID_MARKER_WRITE_FAILED >&2; exit 90; }",
            "\"$BB\" chmod 0644 \"$PID_FILE\"",
            "exec " + command
        );
        return busybox + " setsid " + busybox + " ash -c "
            + LinuxChrootCommandBuilder.shellQuote(launcher);
    }

    interface MarkerCleanup {
        boolean cleanup(String suPath, String busyboxPath, File markerFile, Process launcherProcess);
    }

    /**
     * Recover a stale marker only after the old group is proven gone. Malformed non-empty
     * markers remain in place and block launch rather than risking a signal to a reused PID.
     */
    static boolean prepareMarker(String suPath, String busyboxPath, File markerFile) {
        return prepareMarker(suPath, busyboxPath, markerFile, RootCommandProcessGroup::cleanup);
    }

    static boolean prepareMarker(
        String suPath,
        String busyboxPath,
        File markerFile,
        MarkerCleanup cleanup
    ) {
        return prepareMarker(suPath, busyboxPath, markerFile, cleanup,
            (file, mode) -> new ProcessBuilder("chmod", mode, file.getAbsolutePath())
                .redirectErrorStream(true).start()
        );
    }

    static boolean prepareMarker(
        String suPath,
        String busyboxPath,
        File markerFile,
        MarkerCleanup cleanup,
        ChmodLauncher chmodLauncher
    ) {
        return prepareMarker(suPath, busyboxPath, markerFile, cleanup, chmodLauncher,
            RootCommandProcessGroup::prepareEmptyMarkerWithRoot);
    }

    interface RootMarkerCreator {
        boolean create(String suPath, File markerFile);
    }

    static boolean prepareMarker(
        String suPath,
        String busyboxPath,
        File markerFile,
        MarkerCleanup cleanup,
        ChmodLauncher chmodLauncher,
        RootMarkerCreator rootMarkerCreator
    ) {
        if (suPath == null || suPath.isEmpty() || busyboxPath == null || busyboxPath.isEmpty()
            || !new File(busyboxPath).isAbsolute()
            || busyboxPath.indexOf('\0') >= 0
            || busyboxPath.indexOf('\n') >= 0
            || busyboxPath.indexOf('\r') >= 0
            || markerFile == null || cleanup == null || chmodLauncher == null
            || rootMarkerCreator == null) return false;
        File parent = markerFile.getParentFile();
        boolean appPrepared = prepareMarkerDirectory(parent, chmodLauncher);

        synchronized (MARKER_LOCK) {
            if (markerFile.exists()) {
                if (!cleanup.cleanup(suPath, busyboxPath, markerFile, null) || markerFile.exists()) {
                    return false;
                }
            }
            if (appPrepared) {
                try {
                    if (markerFile.createNewFile()) return true;
                } catch (IOException failure) {
                    // Fall through to root. App storage may be inaccessible under KernelSU.
                }
            }
            return rootMarkerCreator.create(suPath, markerFile);
        }
    }

    /**
     * Waits for setsid to publish a complete identity record, verifies that the same
     * boot/PID instance still owns the group, then terminates the group. The marker is
     * removed only after the verified cleanup command succeeds.
     */
    static boolean cleanup(
        String suPath,
        String busyboxPath,
        File markerFile,
        Process launcherProcess
    ) {
        return cleanup(suPath, busyboxPath, markerFile, launcherProcess, DEFAULT_PROC_ROOT);
    }

    static boolean cleanup(
        String suPath,
        String busyboxPath,
        File markerFile,
        Process launcherProcess,
        String procRoot
    ) {
        if (markerFile == null || procRoot == null) return false;
        Marker marker = readMarker(markerFile);
        long deadline = System.nanoTime() + MARKER_START_TIMEOUT_MS * 1_000_000L;
        while (marker == null
            && markerFile.exists()
            && launcherProcess != null
            && isRunning(launcherProcess)
            && System.nanoTime() < deadline) {
            try {
                Thread.sleep(25L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
            marker = readMarker(markerFile);
        }

        if (marker == null) {
            if (markerFile.exists() && markerFile.length() != 0) return false;
            if (launcherProcess != null && isRunning(launcherProcess)) return false;
            return deleteVerifiedMarker(suPath, markerFile);
        }

        if (!terminateProcessGroup(suPath, busyboxPath, marker, procRoot)) return false;
        return deleteVerifiedMarker(suPath, markerFile);
    }

    static Marker readMarker(File markerFile) {
        if (markerFile == null || !markerFile.isFile()) return null;
        try (BufferedReader reader = new BufferedReader(new FileReader(markerFile))) {
            String line = reader.readLine();
            if (line == null || markerFile.length() != line.length() + 1L || reader.readLine() != null) {
                return null;
            }
            String[] fields = line.split(" ", -1);
            if (fields.length != 3
                || !fields[0].matches("[1-9][0-9]{0,8}")
                || !fields[1].matches("[0-9]{1,20}")
                || !fields[2].matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")) {
                return null;
            }
            return new Marker(fields[0], fields[1], fields[2]);
        } catch (IOException unavailable) {
            return null;
        }
    }

    private static boolean terminateProcessGroup(
        String suPath,
        String busyboxPath,
        Marker marker,
        String procRoot
    ) {
        if (suPath == null || suPath.isEmpty()) return false;
        Process killer = null;
        boolean interrupted = Thread.interrupted();
        try {
            String command = LocalServerProcessGroupCommandBuilder.buildVerifiedTerminationCommand(
                busyboxPath,
                marker.processGroup,
                marker.startTicks,
                marker.bootId,
                procRoot
            );
            killer = new ProcessBuilder(suPath, "-c", command).redirectErrorStream(true).start();
            long deadline = System.nanoTime() + TERMINATION_TIMEOUT_MS * 1_000_000L;
            while (System.nanoTime() < deadline) {
                try {
                    return killer.exitValue() == 0;
                } catch (IllegalThreadStateException stillRunning) {
                    if (Thread.interrupted()) {
                        interrupted = true;
                        break;
                    }
                    Thread.sleep(25L);
                }
            }
            return false;
        } catch (IOException failure) {
            return false;
        } catch (InterruptedException interruption) {
            interrupted = true;
            return false;
        } catch (RuntimeException failure) {
            return false;
        } finally {
            if (killer != null && isRunning(killer)) {
                killer.destroy();
                try {
                    java.lang.reflect.Method destroyForcibly = Process.class.getMethod("destroyForcibly");
                    destroyForcibly.invoke(killer);
                } catch (ReflectiveOperationException | RuntimeException unavailable) {
                    // API 24-25 do not expose destroyForcibly; keep the graceful destroy fallback.
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    static final class Marker {
        final String processGroup;
        final String startTicks;
        final String bootId;

        Marker(String processGroup, String startTicks, String bootId) {
            this.processGroup = processGroup;
            this.startTicks = startTicks;
            this.bootId = bootId;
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

    private static void requireSafeAbsolutePath(String name, String value) {
        if (value == null || value.isEmpty() || !new File(value).isAbsolute()
            || value.indexOf('\0') >= 0 || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            throw new IllegalArgumentException(name + " must be an absolute safe path");
        }
    }
}
