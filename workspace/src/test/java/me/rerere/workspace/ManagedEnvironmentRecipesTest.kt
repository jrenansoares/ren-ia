package me.rerere.workspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ManagedEnvironmentRecipesTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun execute(command: String, failure: String = "0"): Pair<WorkspaceCommandResult, String> {
        val folder = temporary.newFolder()
        val bin = File(folder, "bin").apply { mkdir() }
        val log = File(folder, "calls")
        fun fake(name: String, body: String) {
            File(bin, name).apply { writeText("#!/usr/bin/python3\nimport os,sys\nfrom pathlib import Path\n" + body + "\n"); setExecutable(true) }
        }
        fake("apt-get", "p=Path(os.environ['MANAGED_TEST_LOG']);p.write_text((p.read_text() if p.exists() else '')+'apt '+repr(sys.argv[1:])+'\\n')\nif '-s' in sys.argv:\n print('Inst libc6 [1.0] (1.1 Ubuntu)\\nInst libssl3 [3.0] (3.1 Ubuntu)')\nsys.exit(int(os.environ['MANAGED_TEST_FAILURE']))")
        val process = ProcessBuilder("/bin/sh", "-c", command).directory(folder).apply {
            environment()["PATH"] = bin.absolutePath + ":/usr/bin:/bin"
            environment()["MANAGED_TEST_FAILURE"] = failure
            environment()["MANAGED_TEST_LOG"] = log.absolutePath
        }.start()
        val result = process.readResult(15_000)
        return result to if (log.exists()) log.readText() else ""
    }

    @Test fun inspectionCountsUbuntuUpdatesWithoutRefreshingIndexes() {
        val (result, calls) = execute(ManagedEnvironment.inspectCommand(true))
        val status = ManagedEnvironment.snapshot(result)
        assertTrue(status.updatesChecked)
        assertEquals(2, status.linuxPackageUpdates)
        assertTrue(status.hasUpdates)
        assertTrue(calls.contains("'-s', '--with-new-pkgs', 'upgrade'"))
        assertFalse(calls.contains("update"))
    }
    @Test fun localInspectionRunsNoPackageCommands() {
        val (result, calls) = execute(ManagedEnvironment.inspectCommand())
        val status = ManagedEnvironment.snapshot(result)
        assertFalse(status.updatesChecked)
        assertNull(status.linuxPackageUpdates)
        assertEquals("", calls)
    }
    @Test fun noRecipeInstallsClaudeCode() {
        assertNull(ManagedEnvironment::class.java.getResourceAsStream("/projetoia-managed-environment/install-claude.sh"))
        assertFalse(ManagedEnvironment.inspectCommand(true).contains("claude"))
        assertFalse(ManagedEnvironment.upgradeCommand.contains("claude"))
    }
    @Test fun failedDryRunDoesNotEmitASuccessfulStatusRecord() {
        val (result, _) = execute(ManagedEnvironment.inspectCommand(true), failure = "42")
        assertNotEquals(0, result.exitCode)
        assertThrows(Exception::class.java) { ManagedEnvironment.snapshot(result) }
    }
    @Test fun applyingUpdatesUsesUpgradeWithoutReplacingTheLinuxImage() {
        val (result, calls) = execute(ManagedEnvironment.upgradeCommand)
        assertEquals(0, result.exitCode)
        assertTrue(calls.contains("'update'"))
        assertTrue(calls.contains("'upgrade'"))
        assertFalse(calls.contains("'install'"))
        assertFalse(calls.contains("dist-upgrade"))
    }
}
