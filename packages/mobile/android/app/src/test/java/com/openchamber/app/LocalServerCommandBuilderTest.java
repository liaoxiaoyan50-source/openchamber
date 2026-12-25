package com.openchamber.app;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import org.junit.Test;

public class LocalServerCommandBuilderTest {
    private static final String BUSYBOX = "/data/adb/ksu/bin/busybox";
    private static final String ROOTFS = "/data/user/0/com.openchamber.app/files/local-linux/ubuntu-24.04.5/chroot/rootfs";
    private static final String WORKSPACE = "/data/user/0/com.openchamber.app/files/openchamber-workspace";
    private static final String PASSWORD_FILE = "/data/user/0/com.openchamber.app/no_backup/local-linux/ui-password";
    private static final String PROCESS_GROUP_FILE = "/data/user/0/com.openchamber.app/no_backup/local-linux/server.pgid";
    private static final int APP_UID = 10234;
    private static final int APP_GID = 10234;

    @Test
    public void launchesTheServerInsidePrivateRootChrootAsRoot() {
        String command = LocalServerCommandBuilder.build(
            BUSYBOX, ROOTFS, WORKSPACE, PASSWORD_FILE, PROCESS_GROUP_FILE,
            APP_UID, APP_GID, Arrays.asList(1015, 1028), LocalServerCommandBuilder.PORT
        );

        assertTrue(command.contains("unshare -m --propagation private"));
        assertTrue(command.contains("chroot \"$ROOTFS\""));
        assertTrue(command.contains("OPENCHAMBER_HOST=127.0.0.1"));
        assertTrue(command.contains("OPENCHAMBER_OPENCODE_CWD=/workspace"));
        assertTrue(command.contains("OPENCODE_BINARY=/usr/local/bin/opencode"));
        assertTrue(command.contains("\"$ROOTFS/root/.openchamber/.ui-password\""));
        assertTrue(command.contains("\"$BB\" mkdir -p \"$ROOTFS/root/.openchamber\""));
        assertTrue(command.contains("\"$BB\" chmod 0700 \"$ROOTFS/root\" \"$ROOTFS/root/.openchamber\""));
        assertFalse(command.contains("chmod 0777"));
        assertTrue(command.contains("chmod 0600"));
        assertFalse(command.contains("OPENCHAMBER_UI_PASSWORD="));
        assertTrue(command.contains("HEALTH_CHALLENGE=0000000000000000000000000000000000000000000000000000000000000000"));
        assertTrue(command.contains("OPENCHAMBER_DATA_DIR=/root/.openchamber"));
        assertTrue(command.contains("OPENCHAMBER_RELAY_HOST=off"));
        assertTrue(command.contains("PORT=43821"));
        assertTrue(command.contains("OPENCHAMBER_PORT=\"$PORT\""));
        assertTrue(command.contains("/opt/node/bin/node /opt/openchamber/mobile-server.mjs"));
        assertTrue(command.contains("/storage/emulated/0"));
        assertTrue(command.contains("/sdcard"));
        assertTrue(command.contains("/workspace"));
        assertTrue(command.contains("mount -o bind"));
        // Eta parity: Android's shared tmp directory is bind-mounted inside the chroot.
        assertTrue(command.contains("\"$BB\" mkdir -p \"$ROOTFS/proc\" \"$ROOTFS/dev\" \"$ROOTFS/sys\" \"$ROOTFS/storage/emulated/0\" \"$ROOTFS/workspace\" \"$ROOTFS/data/local/tmp\""));
        assertTrue(command.contains("[ ! -L \"$ROOTFS/data\" ] && [ ! -L \"$ROOTFS/data/local\" ] && [ ! -L \"$ROOTFS/data/local/tmp\" ] || { echo OPENCHAMBER_MOUNT_LOCAL_TMP_FAILED >&2; exit 98; }"));
        assertTrue(command.contains("\"$BB\" mount -o bind /data/local/tmp \"$ROOTFS/data/local/tmp\" || { echo OPENCHAMBER_MOUNT_LOCAL_TMP_FAILED >&2; exit 98; }"));
        assertTrue(command.contains("setsid"));
        assertTrue(command.contains("server.pgid"));
        assertTrue(command.contains("PID_FILE"));
        assertTrue(command.contains("$$"));
        assertTrue(command.contains("/proc/$$/stat"));
        assertTrue(command.contains("/proc/sys/kernel/random/boot_id"));
        assertTrue(command.contains("START_TICKS"));
        // Eta-style Root chroot: chroot preserves uid 0; no setpriv / no 0777 home workaround.
        assertTrue(command.contains("chroot \"$ROOTFS\" /usr/bin/env -i HOME=/root USER=root LOGNAME=root"));
        assertFalse(command.contains("setpriv"));
        assertFalse(command.contains("--no-new-privs"));
        assertFalse(command.contains("chmod 0777"));
        assertFalse(command.contains("OPENCHAMBER_UI_PASSWORD="));
        // The challenge travels as a per-process env var so a concurrent failed launch
        // cannot overwrite the challenge of a live server.
        assertTrue(command.contains("OPENCHAMBER_HEALTH_CHALLENGE=\"$HEALTH_CHALLENGE\""));
        assertFalse(command.contains(".health-challenge"));
    }

    @Test
    public void checksRuntimeReadyMarkerInsideInstalledOpenChamberDirectory() {
        String command = LocalServerCommandBuilder.build(
            BUSYBOX, ROOTFS, WORKSPACE, PASSWORD_FILE, PROCESS_GROUP_FILE,
            APP_UID, APP_GID, Arrays.asList(1015, 1028), LocalServerCommandBuilder.PORT
        );

        String installedMarker = "[ -f \"$ROOTFS/opt/openchamber/"
            + UbuntuRuntimeProvisioner.READY_MARKER + "\" ]";
        String incorrectRootMarker = "[ -f \"$ROOTFS/"
            + UbuntuRuntimeProvisioner.READY_MARKER + "\" ]";
        assertTrue(command.contains(installedMarker));
        assertFalse(command.contains(incorrectRootMarker));
    }

    @Test
    public void keepsPasswordContentsOutOfTheRootCommandLine() {
        String command = LocalServerCommandBuilder.build(
            BUSYBOX, ROOTFS, WORKSPACE, PASSWORD_FILE, PROCESS_GROUP_FILE,
            APP_UID, APP_GID, Arrays.asList(1015, 1028), LocalServerCommandBuilder.PORT
        );

        assertTrue(command.contains("PASSWORD_FILE="));
        assertTrue(command.contains("\"$BB\" cat \"$PASSWORD_FILE\" > \"$ROOTFS/root/.openchamber/.ui-password\""));
        assertFalse(command.contains("super-secret"));
        assertFalse(command.contains("OPENCHAMBER_UI_PASSWORD="));
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsInvalidAppIdentityArguments() {
        LocalServerCommandBuilder.build(
            BUSYBOX, ROOTFS, WORKSPACE, PASSWORD_FILE, PROCESS_GROUP_FILE,
            0, 0, Arrays.asList(1015, 1028), LocalServerCommandBuilder.PORT
        );
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsBrowserUnsafeOrOutOfRangePorts() {
        LocalServerCommandBuilder.build(
            BUSYBOX, ROOTFS, WORKSPACE, PASSWORD_FILE, PROCESS_GROUP_FILE,
            APP_UID, APP_GID, Arrays.asList(1015, 1028), 22
        );
    }

    @Test
    public void writesOnlyValidatedActiveAndroidDnsServersToTheChrootResolver() {
        assertTrue(LocalServerCommandBuilder.resolverFileContent(
            Arrays.asList("192.0.2.53", "2001:db8::53")
        ).equals("nameserver 192.0.2.53\nnameserver 2001:db8::53\n"));
        assertTrue(LocalServerCommandBuilder.resolverFileContent(
            Arrays.asList("invalid-address")
        ).isEmpty());
        assertTrue(LocalServerCommandBuilder.resolverFileContent(null).isEmpty());

        String command = LocalServerCommandBuilder.build(
            BUSYBOX, ROOTFS, WORKSPACE, PASSWORD_FILE, PROCESS_GROUP_FILE,
            APP_UID, APP_GID, Arrays.asList(1015, 1028), LocalServerCommandBuilder.PORT,
            "0".repeat(64), Arrays.asList("192.0.2.53")
        );
        assertTrue(command.contains("DNS_CONTENT="));
        assertTrue(command.contains("/etc/resolv.conf"));
        assertTrue(command.contains("nameserver 192.0.2.53"));
    }

    @Test
    public void singleSourceServerEntryReadsTheStagedPasswordFileAndBindsLoopback() throws Exception {
        java.io.File asset = new java.io.File("src/main/assets/local-runtime/mobile-server.mjs");
        assertTrue("single-source mobile-server.mjs asset is missing", asset.isFile());
        String entry = new String(java.nio.file.Files.readAllBytes(asset.toPath()),
            java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(entry.contains("readFileSync(passwordPath, 'utf8')"));
        assertTrue(entry.contains("unlinkSync(passwordPath)"));
        assertTrue(entry.contains("host: '127.0.0.1'"));
        assertTrue(entry.contains("uiPassword: password"));
        assertTrue(entry.contains("startWebUiServer"));
        assertTrue(entry.contains("handle.stop({ exitProcess: false })"));
        assertTrue(entry.contains("OPENCHAMBER_SERVER_STAGE:node_entry"));
        assertTrue(entry.contains("OPENCHAMBER_SERVER_STAGE:module_loaded"));
        assertTrue(entry.contains("OPENCHAMBER_SERVER_STAGE:server_started"));
        assertTrue(entry.contains("process.stdout.on('error'"));
        assertTrue(entry.contains("process.stderr.on('error'"));
        assertFalse(entry.contains("process.env.OPENCHAMBER_UI_PASSWORD"));
        assertFalse(entry.contains("0.0.0.0"));
    }
}
