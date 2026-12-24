package com.openchamber.app;

/**
 * Builds a bounded TERM/KILL command for a tracked local-server process group.
 * BusyBox ash requires a negative PGID directly; its kill builtin rejects GNU-style --.
 */
final class LocalServerProcessGroupCommandBuilder {
    private static final String DEFAULT_PROC_ROOT = "/proc";

    private LocalServerProcessGroupCommandBuilder() {}

    static String buildVerifiedTerminationCommand(
        String busyboxPath,
        String processGroup,
        String startTicks,
        String bootId
    ) {
        return buildVerifiedTerminationCommand(
            busyboxPath, processGroup, startTicks, bootId, DEFAULT_PROC_ROOT
        );
    }

    static String buildVerifiedTerminationCommand(
        String busyboxPath,
        String processGroup,
        String startTicks,
        String bootId,
        String procRoot
    ) {
        requireBusyboxPath(busyboxPath);
        requireProcessGroup(processGroup);
        if (startTicks == null || !startTicks.matches("[0-9]{1,20}")) {
            throw new IllegalArgumentException("startTicks must be a numeric process start time");
        }
        if (bootId == null || !bootId.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")) {
            throw new IllegalArgumentException("bootId must be a Linux boot UUID");
        }
        requireProcRoot(procRoot);

        String busybox = LinuxChrootCommandBuilder.shellQuote(busyboxPath);
        String expectedBootId = LinuxChrootCommandBuilder.shellQuote(bootId);
        String script = ShellStrings.joinLines(
            "set -eu",
            "BB=" + busybox,
            "PROC=" + LinuxChrootCommandBuilder.shellQuote(procRoot),
            "PGID=" + processGroup,
            "EXPECTED_START_TICKS=" + startTicks,
            "EXPECTED_BOOT_ID=" + expectedBootId,
            "CURRENT_BOOT_ID=\"$(\"$BB\" cat \"$PROC/sys/kernel/random/boot_id\")\"",
            "if [ \"$CURRENT_BOOT_ID\" != \"$EXPECTED_BOOT_ID\" ]; then exit 0; fi",
            "GROUP_MEMBER_FOUND=0",
            liveGroupCheckLoop(),
            // Linux never reassigns this PID/PGID while a member of the tracked group is
            // alive, so a different identity proves the recorded group is already gone.
            // Report success instead of leaving a stale marker that blocks every launch.
            "if [ \"$GROUP_MEMBER_FOUND\" = 1 ]; then",
            "  if [ -r \"$PROC/$PGID/stat\" ]; then",
            "    read -r LEADER_LINE < \"$PROC/$PGID/stat\" || exit 0",
            leaderIdentityCheck(),
            "  fi",
            terminateGroupAndVerify(),
            "fi"
        );
        return busybox + " ash -c " + LinuxChrootCommandBuilder.shellQuote(script);
    }

    static String buildLegacyVerifiedTerminationCommand(String busyboxPath, String processGroup) {
        return buildLegacyVerifiedTerminationCommand(busyboxPath, processGroup, DEFAULT_PROC_ROOT);
    }

    static String buildLegacyVerifiedTerminationCommand(
        String busyboxPath,
        String processGroup,
        String procRoot
    ) {
        requireBusyboxPath(busyboxPath);
        requireProcessGroup(processGroup);
        requireProcRoot(procRoot);

        String busybox = LinuxChrootCommandBuilder.shellQuote(busyboxPath);
        String script = ShellStrings.joinLines(
            "set -eu",
            "BB=BUSYBOX_PLACEHOLDER",
            "PROC=PROC_ROOT_PLACEHOLDER",
            "PGID=PGID_PLACEHOLDER",
            "GROUP_MEMBER_FOUND=0",
            liveGroupCheckLoop(),
            "if [ \"$GROUP_MEMBER_FOUND\" = 0 ]; then exit 0; fi",
            // A legacy marker carries only a PGID and the kernel recycles PGIDs, so the
            // cmdline is the only proof this group is ours. When it cannot be read the group
            // may belong to an unrelated process: refuse instead of skipping verification.
            "[ -r \"$PROC/$PGID/cmdline\" ] || exit 0",
            "  CMDLINE=\"$(\"$BB\" tr '\\000' ' ' < \"$PROC/$PGID/cmdline\" 2>/dev/null || true)\"",
            "  case \"$CMDLINE\" in *\"/opt/openchamber/mobile-server.mjs\"*) ;; *) exit 0 ;; esac",
            "  read -r LEADER_LINE < \"$PROC/$PGID/stat\" || exit 0",
            "  REST=\"${LEADER_LINE##*) }\"",
            "  set -- $REST",
            "  [ \"$#\" -ge 4 ] || exit 0",
            "  [ \"${3:-}\" = \"$PGID\" ] && [ \"${4:-}\" = \"$PGID\" ] || exit 0",
            terminateGroupAndVerify()
        );
        script = script.replace("BUSYBOX_PLACEHOLDER", busybox)
            .replace("PROC_ROOT_PLACEHOLDER", LinuxChrootCommandBuilder.shellQuote(procRoot))
            .replace("PGID_PLACEHOLDER", processGroup);
        return busybox + " ash -c " + LinuxChrootCommandBuilder.shellQuote(script);
    }

    static String buildTerminationCommand(String busyboxPath, String processGroup) {
        return buildTerminationCommand(busyboxPath, processGroup, DEFAULT_PROC_ROOT);
    }

    static String buildTerminationCommand(String busyboxPath, String processGroup, String procRoot) {
        requireBusyboxPath(busyboxPath);
        requireProcessGroup(processGroup);
        requireProcRoot(procRoot);

        String busybox = LinuxChrootCommandBuilder.shellQuote(busyboxPath);
        String script = ShellStrings.joinLines(
            "set -eu",
            "BB=" + busybox,
            "PROC=" + LinuxChrootCommandBuilder.shellQuote(procRoot),
            "PGID=" + processGroup,
            "GROUP_MEMBER_FOUND=0",
            liveGroupCheckLoop(),
            "if [ \"$GROUP_MEMBER_FOUND\" = 1 ]; then",
            terminateGroupAndVerify(),
            "fi"
        );
        return busybox + " ash -c " + LinuxChrootCommandBuilder.shellQuote(script);
    }

    /**
     * Parses the leader's start time without relying on shell positional parameters
     * above $9 (BusyBox ash and dash differ on ${20:-}). Fields after `${LINE##*) }`:
     * 1=state, 3=pgrp, 4=session, 20=start_ticks.
     */
    private static String leaderIdentityCheck() {
        return ShellStrings.joinLines(
            "  REST=\"${LEADER_LINE##*) }\"",
            "  set -- $REST",
            "  [ \"$#\" -ge 20 ] || exit 0",
            "  PGRP=${3:-}",
            "  SESSION=${4:-}",
            "  shift 19",
            "  START_TICKS=${1:-}",
            "  if [ \"$PGRP\" = \"$PGID\" ] && [ \"$SESSION\" = \"$PGID\" ] && [ \"$START_TICKS\" = \"$EXPECTED_START_TICKS\" ]; then",
            "    :",
            "  else",
            "    exit 0",
            "  fi"
        );
    }

    /**
     * Single-pass /proc scan with no per-PID fork. Unreaped zombies (Z) and dead (X)
     * tasks cannot be signalled and must not be treated as live group members.
     * Uses `${LINE##*) }` because comm may contain spaces or parentheses.
     */
    private static String liveGroupCheckLoop() {
        return ShellStrings.joinLines(
            "for STAT_FILE in \"$PROC\"/[0-9]*/stat; do",
            "  [ -r \"$STAT_FILE\" ] || continue",
            "  read -r STAT_LINE < \"$STAT_FILE\" || continue",
            "  REST=\"${STAT_LINE##*) }\"",
            "  set -- $REST",
            "  PGRP=${3:-}",
            "  [ \"$PGRP\" = \"$PGID\" ] || continue",
            "  case \"${1:-}\" in Z|X) continue;; esac",
            "  GROUP_MEMBER_FOUND=1",
            "  break",
            "done"
        );
    }

    /**
     * Sends TERM to the verified PGID and gives mobile-server.mjs's SIGTERM handler
     * (and its cascading OpenCode shutdown) two seconds to exit before KILL.
     * Verification uses a /proc liveness scan, so unreaped zombies never block cleanup.
     */
    private static String terminateGroupAndVerify() {
        return ShellStrings.joinLines(
            "kill -TERM -\"$PGID\" 2>/dev/null || true",
            "GRACE=2",
            "while [ \"$GRACE\" -gt 0 ]; do",
            "  \"$BB\" sleep 1",
            "  GROUP_MEMBER_FOUND=0",
            liveGroupCheckLoop(),
            "  [ \"$GROUP_MEMBER_FOUND\" = 0 ] && break",
            "  GRACE=$((GRACE - 1))",
            "done",
            "if [ \"$GROUP_MEMBER_FOUND\" != 0 ]; then",
            "  kill -KILL -\"$PGID\" 2>/dev/null || true",
            "  \"$BB\" sleep 1",
            "  GROUP_MEMBER_FOUND=0",
            liveGroupCheckLoop(),
            "  [ \"$GROUP_MEMBER_FOUND\" = 0 ] || exit 1",
            "fi"
        );
    }

    /**
     * Cleans up server processes left behind without a marker (for example from an
     * older build whose marker write failed inside a Root mount namespace, or an
     * instance still running from a deleted rootfs inode after an upgrade).
     *
     * A process qualifies only when its root is not "/" (it is chrooted, not an Android
     * host process), its cmdline runs /opt/openchamber/mobile-server.mjs, and its
     * executable is /opt/node/bin/node. Anything else is left untouched.
     */
    static String buildUntrackedServerCleanupCommand(String busyboxPath) {
        return buildUntrackedServerCleanupCommand(busyboxPath, DEFAULT_PROC_ROOT);
    }

    static String buildUntrackedServerCleanupCommand(String busyboxPath, String procRoot) {
        requireBusyboxPath(busyboxPath);
        requireProcRoot(procRoot);
        String busybox = LinuxChrootCommandBuilder.shellQuote(busyboxPath);
        String script = ShellStrings.joinLines(
            "set -eu",
            "BB=" + busybox,
            "PROC=" + LinuxChrootCommandBuilder.shellQuote(procRoot),
            "PIDS=\"\"",
            "for STAT_FILE in \"$PROC\"/[0-9]*/stat; do",
            "  [ -r \"$STAT_FILE\" ] || continue",
            "  PID_DIR=${STAT_FILE%/stat}",
            "  PID=${PID_DIR##*/}",
            "  read -r STAT_LINE < \"$STAT_FILE\" || continue",
            "  REST=\"${STAT_LINE##*) }\"",
            "  set -- $REST",
            "  case \"${1:-}\" in Z|X|\"\") continue;; esac",
            "  PROC_ROOT=\"$(\"$BB\" readlink \"$PID_DIR/root\" 2>/dev/null || true)\"",
            "  [ \"$PROC_ROOT\" != \"/\" ] || continue",
            "  CMDLINE=\"$(\"$BB\" tr '\\000' ' ' < \"$PID_DIR/cmdline\" 2>/dev/null || true)\"",
            "  case \"$CMDLINE\" in *\"/opt/openchamber/mobile-server.mjs\"*) ;; *) continue ;; esac",
            "  PIDS=\"$PIDS $PID\"",
            "done",
            // Signal only the verified individual PIDs (never a whole process group).
            "for PID in $PIDS; do kill -TERM \"$PID\" 2>/dev/null || true; done",
            "if [ -n \"$PIDS\" ]; then \"$BB\" sleep 1; fi",
            "for PID in $PIDS; do",
            "  if [ -r \"$PROC/$PID/stat\" ]; then",
            "    read -r STAT_LINE < \"$PROC/$PID/stat\" || continue",
            "    REST=\"${STAT_LINE##*) }\"",
            "    set -- $REST",
            "    case \"${1:-}\" in Z|X) continue;; esac",
            "    kill -KILL \"$PID\" 2>/dev/null || true",
            "  fi",
            "done",
            "exit 0"
        );
        return busybox + " ash -c " + LinuxChrootCommandBuilder.shellQuote(script);
    }

    private static void requireBusyboxPath(String busyboxPath) {
        if (busyboxPath == null || busyboxPath.isEmpty() || !busyboxPath.startsWith("/")
            || busyboxPath.indexOf('\0') >= 0 || busyboxPath.indexOf('\n') >= 0
            || busyboxPath.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("busyboxPath must be an absolute safe path");
        }
    }

    private static void requireProcessGroup(String processGroup) {
        if (processGroup == null || !processGroup.matches("[1-9][0-9]{0,8}")) {
            throw new IllegalArgumentException("processGroup must be a positive numeric PGID");
        }
    }

    private static void requireProcRoot(String procRoot) {
        if (procRoot == null || !procRoot.startsWith("/")
            || procRoot.indexOf('\0') >= 0 || procRoot.indexOf('\n') >= 0
            || procRoot.indexOf('\r') >= 0 || procRoot.indexOf('\'') >= 0) {
            throw new IllegalArgumentException("procRoot must be an absolute safe path");
        }
    }
}
