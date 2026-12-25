package com.openchamber.app;

import java.io.File;
import java.util.Objects;

/** Builds the privileged mount + Root chroot local OpenChamber server launch command. */
final class LocalServerCommandBuilder {
    static final int PORT = 43821;

    private LocalServerCommandBuilder() {}

    static String build(
        String busyboxPath,
        String rootfsPath,
        String workspacePath,
        String passwordFilePath,
        String processGroupFilePath,
        int appUid,
        int appGid,
        java.util.List<Integer> supplementaryGroups,
        int port
    ) {
        return build(
            busyboxPath, rootfsPath, workspacePath, passwordFilePath, processGroupFilePath,
            appUid, appGid, supplementaryGroups, port,
            "0000000000000000000000000000000000000000000000000000000000000000"
        );
    }

    static String build(
        String busyboxPath,
        String rootfsPath,
        String workspacePath,
        String passwordFilePath,
        String processGroupFilePath,
        int appUid,
        int appGid,
        java.util.List<Integer> supplementaryGroups,
        int port,
        String healthChallenge
    ) {
        return build(
            busyboxPath, rootfsPath, workspacePath, passwordFilePath, processGroupFilePath,
            appUid, appGid, supplementaryGroups, port, healthChallenge,
            java.util.Collections.emptyList()
        );
    }

    static String build(
        String busyboxPath,
        String rootfsPath,
        String workspacePath,
        String passwordFilePath,
        String processGroupFilePath,
        int appUid,
        int appGid,
        java.util.List<Integer> supplementaryGroups,
        int port,
        String healthChallenge,
        java.util.List<String> dnsServers
    ) {
        requirePath("busyboxPath", busyboxPath);
        requirePath("rootfsPath", rootfsPath);
        requirePath("workspacePath", workspacePath);
        requirePath("passwordFilePath", passwordFilePath);
        requirePath("processGroupFilePath", processGroupFilePath);
        if (appUid < 10_000 || appGid < 10_000) {
            throw new IllegalArgumentException("Invalid Android app UID/GID for local runtime staging");
        }
        if (port < 1024 || port > 65_535 || port == 2049 || port == 4045 || port == 5060 || port == 5061 || port == 6000) {
            throw new IllegalArgumentException("The local server port is not allowed");
        }
        if (healthChallenge == null || !healthChallenge.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("healthChallenge must be a 256-bit lowercase hex token");
        }

        String busybox = LinuxChrootCommandBuilder.shellQuote(busyboxPath);
        String rootfs = LinuxChrootCommandBuilder.shellQuote(rootfsPath);
        String workspace = LinuxChrootCommandBuilder.shellQuote(workspacePath);
        String passwordFile = LinuxChrootCommandBuilder.shellQuote(passwordFilePath);
        String processGroupFile = LinuxChrootCommandBuilder.shellQuote(processGroupFilePath);
        String dnsContent = LinuxChrootCommandBuilder.shellQuote(resolverFileContent(dnsServers));

        String inner = ShellStrings.joinLines(
            "set -eu",
            "BB=" + busybox,
            "ROOTFS=" + rootfs,
            "WORKSPACE=" + workspace,
            "ANDROID_STORAGE='/storage/emulated/0'",
            "PASSWORD_FILE=" + passwordFile,
            "PORT=" + port,
            "HEALTH_CHALLENGE=" + healthChallenge,
            "DNS_CONTENT=" + dnsContent,

            "[ \"$(id -u)\" = 0 ] || { echo OPENCHAMBER_ROOT_REQUIRED >&2; exit 77; }",
            "[ -x \"$BB\" ] || { echo OPENCHAMBER_BUSYBOX_MISSING >&2; exit 78; }",
            "echo OPENCHAMBER_SERVER_STAGE:check_runtime_marker >&2",
            "[ -f \"$ROOTFS/opt/openchamber/" + UbuntuRuntimeProvisioner.READY_MARKER + "\" ] || { echo OPENCHAMBER_RUNTIME_NOT_READY >&2; exit 79; }",
            "[ -f \"$ROOTFS/etc/passwd\" ] || { echo OPENCHAMBER_PASSWD_MISSING >&2; exit 89; }",
            "[ -f \"$ROOTFS/etc/group\" ] || { echo OPENCHAMBER_GROUP_MISSING >&2; exit 89; }",
            "if [ -n \"$DNS_CONTENT\" ]; then \"$BB\" rm -f \"$ROOTFS/etc/resolv.conf\"; printf \"%s\" \"$DNS_CONTENT\" > \"$ROOTFS/etc/resolv.conf\"; fi",
            "[ -f \"$PASSWORD_FILE\" ] || { echo OPENCHAMBER_PASSWORD_FILE_MISSING >&2; exit 80; }",
            "[ -d \"$ANDROID_STORAGE\" ] || { echo OPENCHAMBER_SHARED_STORAGE_UNAVAILABLE >&2; exit 81; }",
            "[ -d \"$WORKSPACE\" ] || { echo OPENCHAMBER_WORKSPACE_UNAVAILABLE >&2; exit 82; }",
            "[ -s \"$PASSWORD_FILE\" ] || { echo OPENCHAMBER_PASSWORD_EMPTY >&2; exit 83; }",
            "[ ! -L \"$ROOTFS/root\" ] && [ ! -L \"$ROOTFS/root/.openchamber\" ] || { echo OPENCHAMBER_ROOT_HOME_UNSAFE >&2; exit 83; }",
            "\"$BB\" mkdir -p \"$ROOTFS/root/.openchamber\"",
            "\"$BB\" chmod 0700 \"$ROOTFS/root\" \"$ROOTFS/root/.openchamber\"",
            "\"$BB\" cat \"$PASSWORD_FILE\" > \"$ROOTFS/root/.openchamber/.ui-password\" || { echo OPENCHAMBER_PASSWORD_STAGE_FAILED >&2; exit 83; }",
            "\"$BB\" chmod 0600 \"$ROOTFS/root/.openchamber/.ui-password\"",
            "\"$BB\" mkdir -p \"$ROOTFS/proc\" \"$ROOTFS/dev\" \"$ROOTFS/sys\" \"$ROOTFS/storage/emulated/0\" \"$ROOTFS/workspace\" \"$ROOTFS/data/local/tmp\"",
            "[ ! -L \"$ROOTFS/data\" ] && [ ! -L \"$ROOTFS/data/local\" ] && [ ! -L \"$ROOTFS/data/local/tmp\" ] || { echo OPENCHAMBER_MOUNT_LOCAL_TMP_FAILED >&2; exit 98; }",
            "[ ! -L \"$ROOTFS/sdcard\" ] || \"$BB\" rm -f \"$ROOTFS/sdcard\"",
            "\"$BB\" mkdir -p \"$ROOTFS/sdcard\"",
            "\"$BB\" mount -t proc proc \"$ROOTFS/proc\" || { echo OPENCHAMBER_MOUNT_PROC_FAILED >&2; exit 84; }",
            "\"$BB\" mount -o rbind /dev \"$ROOTFS/dev\" || { echo OPENCHAMBER_MOUNT_DEV_FAILED >&2; exit 85; }",
            "\"$BB\" mount -o rbind /sys \"$ROOTFS/sys\" 2>/dev/null || true",
            "\"$BB\" mount -o bind \"$ANDROID_STORAGE\" \"$ROOTFS/storage/emulated/0\" || { echo OPENCHAMBER_MOUNT_STORAGE_FAILED >&2; exit 86; }",
            "\"$BB\" mount -o bind \"$ANDROID_STORAGE\" \"$ROOTFS/sdcard\" || { echo OPENCHAMBER_MOUNT_SDCARD_FAILED >&2; exit 87; }",
            "\"$BB\" mount -o bind \"$WORKSPACE\" \"$ROOTFS/workspace\" || { echo OPENCHAMBER_MOUNT_WORKSPACE_FAILED >&2; exit 88; }",
            // Eta parity: expose Android's shared tmp directory inside the chroot userland.
            "\"$BB\" mount -o bind /data/local/tmp \"$ROOTFS/data/local/tmp\" || { echo OPENCHAMBER_MOUNT_LOCAL_TMP_FAILED >&2; exit 98; }",
            "echo OPENCHAMBER_SERVER_STAGE:launch_chroot >&2",
            "exec \"$BB\" chroot \"$ROOTFS\" /usr/bin/env -i HOME=/root USER=root LOGNAME=root SHELL=/bin/bash TERM=xterm-256color LANG=C.UTF-8 LC_ALL=C.UTF-8 PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin OPENCHAMBER_HOST=127.0.0.1 OPENCHAMBER_RELAY_HOST=off OPENCHAMBER_OPENCODE_CWD=/workspace OPENCODE_BINARY=/usr/local/bin/opencode OPENCHAMBER_PORT=\"$PORT\" OPENCHAMBER_HEALTH_CHALLENGE=\"$HEALTH_CHALLENGE\" OPENCHAMBER_DATA_DIR=/root/.openchamber /opt/node/bin/node /opt/openchamber/mobile-server.mjs"
        );
        String serverCommand = busybox + " unshare -m --propagation private "
            + busybox + " ash -c " + LinuxChrootCommandBuilder.shellQuote(inner);
        return RootCommandProcessGroup.wrapCommand(busyboxPath, processGroupFilePath, serverCommand);
    }

    static String resolverFileContent(java.util.List<String> dnsServers) {
        if (!UbuntuRuntimeProvisioner.hasValidDnsServers(dnsServers)) return "";
        StringBuilder content = new StringBuilder();
        for (String server : dnsServers) {
            content.append("nameserver ").append(server).append("\n");
        }
        return content.toString();
    }

    private static void requirePath(String name, String path) {
        Objects.requireNonNull(path, name);
        if (path.isEmpty() || !new File(path).isAbsolute()
            || path.indexOf('\0') >= 0 || path.indexOf('\n') >= 0 || path.indexOf('\r') >= 0) {
            throw new IllegalArgumentException(name + " must be an absolute safe path");
        }
    }
}
