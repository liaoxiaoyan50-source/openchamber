package com.openchamber.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.Arrays;
import java.util.Locale;
import org.junit.Assume;
import org.junit.Test;

public class RootfsHomeMigrationTest {
    @Test
    public void whitelistsEveryPersistentHomeEntry() {
        assertEquals(
            Arrays.asList(".openchamber", ".local", ".config", ".bun", ".npm", ".cache"),
            Arrays.asList(RootfsHomeMigration.PRESERVED_ENTRIES)
        );
        assertEquals(".openchamber .local .config .bun .npm .cache",
            RootfsHomeMigration.preservedEntries());
        assertEquals(
            Arrays.asList("home/openchamber", "root"),
            Arrays.asList(RootfsHomeMigration.PERSISTENT_HOME_DIRECTORIES)
        );
        assertEquals("home/openchamber root",
            RootfsHomeMigration.persistentHomeDirectories());
    }

    @Test
    public void generatedMigrationFunctionIsValidPosixShell() throws Exception {
        Assume.assumeTrue(new File("/bin/sh").canExecute());
        Assume.assumeTrue(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux"));
        String function = RootfsHomeMigration.migrationFunction("$BB", "MIGRATE_HOME_ENTRIES");
        Process check = new ProcessBuilder("/bin/sh", "-n", "-c", function)
            .redirectErrorStream(true).start();
        assertEquals("shell syntax check failed", 0, check.waitFor());
        assertTrue(function.contains("cp -a"));
        assertTrue(function.contains("[ ! -L \"${MIGRATE_SRC_HOME%/*}\" ] || return 1"));
        assertTrue(function.contains("[ ! -L \"$MIGRATE_SRC_HOME\" ] || return 1"));
        assertTrue(function.contains("[ ! -L \"$MIGRATE_DST_HOME\" ] || return 1"));
    }
}
