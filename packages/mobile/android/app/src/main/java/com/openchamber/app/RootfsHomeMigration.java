package com.openchamber.app;

/**
 * Generates the POSIX shell helper that carries persistent user data from the
 * previous Ubuntu rootfs into a freshly extracted one during an offline upgrade.
 *
 * Only explicit dot-entries directly inside the migrated home directories are
 * copied; other mount points and directories in the new rootfs are never
 * traversed. Both the legacy home/openchamber directory and the current Root
 * chroot home (/root) are migrated so data written by the Root chroot server
 * survives an upgrade. Copying (rather than moving) leaves the backup rootfs
 * intact until the new rootfs has been published, so any failure can restore
 * the old rootfs verbatim.
 */
final class RootfsHomeMigration {
    static final String[] PRESERVED_ENTRIES = {
        ".openchamber", ".local", ".config", ".bun", ".npm", ".cache"
    };
    static final String[] PERSISTENT_HOME_DIRECTORIES = {
        "home/openchamber", "root"
    };

    private RootfsHomeMigration() {}

    static String preservedEntries() {
        return join(PRESERVED_ENTRIES);
    }

    static String persistentHomeDirectories() {
        return join(PERSISTENT_HOME_DIRECTORIES);
    }

    private static String join(String[] values) {
        StringBuilder result = new StringBuilder();
        for (String value : values) {
            if (result.length() > 0) result.append(' ');
            result.append(value);
        }
        return result.toString();
    }

    /**
     * Defines migrate_openchamber_home SOURCE_HOME DEST_HOME using the BusyBox
     * command in busyboxVariable and the whitelist in entriesVariable.
     * Returns 0 when all whitelisted entries were preserved, non-zero otherwise.
     */
    static String migrationFunction(String busyboxVariable, String entriesVariable) {
        return ShellStrings.joinLines(
            "migrate_openchamber_home() {",
            "  MIGRATE_SRC_HOME=\"$1\"",
            "  MIGRATE_DST_HOME=\"$2\"",
            "  [ -n \"$MIGRATE_SRC_HOME\" ] && [ -n \"$MIGRATE_DST_HOME\" ] || return 1",
            "  [ ! -L \"${MIGRATE_SRC_HOME%/*}\" ] || return 1",
            "  [ ! -L \"${MIGRATE_DST_HOME%/*}\" ] || return 1",
            "  [ ! -L \"$MIGRATE_SRC_HOME\" ] || return 1",
            "  [ ! -L \"$MIGRATE_DST_HOME\" ] || return 1",
            "  " + busyboxVariable + " mkdir -p \"$MIGRATE_DST_HOME\" || return 1",
            "  [ ! -L \"$MIGRATE_DST_HOME\" ] || return 1",
            "  for MIGRATE_ENTRY in $" + entriesVariable + "; do",
            "    if [ -e \"$MIGRATE_SRC_HOME/$MIGRATE_ENTRY\" ] || [ -L \"$MIGRATE_SRC_HOME/$MIGRATE_ENTRY\" ]; then",
            "      if [ -e \"$MIGRATE_DST_HOME/$MIGRATE_ENTRY\" ] || [ -L \"$MIGRATE_DST_HOME/$MIGRATE_ENTRY\" ]; then",
            "        " + busyboxVariable + " rm -rf \"$MIGRATE_DST_HOME/$MIGRATE_ENTRY\" || return 1",
            "      fi",
            "      " + busyboxVariable + " cp -a \"$MIGRATE_SRC_HOME/$MIGRATE_ENTRY\" \"$MIGRATE_DST_HOME/$MIGRATE_ENTRY\" || return 1",
            "    fi",
            "  done",
            "  return 0",
            "}"
        );
    }
}
