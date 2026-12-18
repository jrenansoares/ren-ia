package me.rerere.workspace

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class ManagedEnvironmentOperationsTest {
    private class Fixture {
        var linux = false
        var tools = false
        var failRefresh = false
        var failTools = false
        var truncateToolLog = false
        var downloads = 0
        val commands = mutableListOf<String>()
        val snapshots = mutableListOf<ManagedEnvironmentSnapshot>()
        var linuxReady = false
        val operations = ManagedEnvironmentOperations(
            hasLinux = { linux }, installLinux = { linux = true; downloads++ },
            execute = { command, _, _ ->
                commands += command
                when (command) {
                    ManagedEnvironment.toolsCheckCommand -> WorkspaceCommandResult(if (tools) 0 else 1, if (tools) "PROJETO_IA_ENVIRONMENT_OK\n" else "", "")
                    ProgrammingEnvironment.installCommand ->
                        if (failTools) WorkspaceCommandResult(42, "", "package failed")
                        else { tools = true; WorkspaceCommandResult(0, "", "", truncated = truncateToolLog) }
                    ProgrammingEnvironment.smokeTestCommand -> WorkspaceCommandResult(0, "PROJETO_IA_SMOKE_TEST_OK\n", "")
                    ManagedEnvironment.refreshPackagesCommand -> WorkspaceCommandResult(if (failRefresh) 37 else 0, "", "")
                    ManagedEnvironment.upgradeCommand -> WorkspaceCommandResult(0, "", "")
                    else -> {
                        val updates = command == ManagedEnvironment.inspectCommand(true)
                        WorkspaceCommandResult(0, ManagedEnvironment.SNAPSHOT_PREFIX + Json.encodeToString(ManagedEnvironmentSnapshot(
                            linuxVersion = "Ubuntu 24.04.5 LTS",
                            updatesChecked = updates, linuxPackageUpdates = if (updates) 3 else null,
                        )), "")
                    }
                }
            }, onSnapshot = snapshots::add, onLinuxReady = { linuxReady = it },
        )
    }

    @Test fun preparationInstallsLinuxAndToolsOnceAndNeverAgentPackages() {
        val f = Fixture()
        assertEquals("Ubuntu 24.04.5 LTS", f.operations.prepare().linuxVersion)
        f.operations.prepare()
        assertEquals(1, f.downloads)
        assertEquals(1, f.commands.count { it == ProgrammingEnvironment.installCommand })
        assertTrue(f.linuxReady)
        // alpha16: no step installs Claude Code; OpenCode installs itself, pinned, on first use.
        assertFalse(f.commands.any { it.contains("claude", ignoreCase = true) })
        assertFalse(f.commands.contains(ManagedEnvironment.installOpenCodeCommand))
    }

    @Test fun localChecksNeverDownloadOrRefreshIndexes() {
        val f = Fixture().apply { linux = true; tools = true }
        assertNotNull(f.operations.checkLocal())
        assertEquals(0, f.downloads)
        assertEquals(listOf(ManagedEnvironment.toolsCheckCommand, ManagedEnvironment.inspectCommand()), f.commands)
    }

    @Test fun failedToolInstallRetriesWithoutDownloadingLinuxAgain() {
        val f = Fixture().apply { failTools = true }
        assertThrows(ManagedCommandFailure::class.java) { f.operations.prepare() }
        f.failTools = false
        f.operations.prepare()
        assertTrue(f.linuxReady)
        assertEquals(1, f.downloads)
    }

    @Test fun checkingUpdatesOnlyRefreshesIndexesAndReadsThePlan() {
        val f = Fixture().apply { linux = true; tools = true }
        val result = f.operations.checkUpdates()
        assertTrue(result.hasUpdates)
        assertEquals(3, result.linuxPackageUpdates)
        assertEquals(listOf(ManagedEnvironment.refreshPackagesCommand, ManagedEnvironment.inspectCommand(true)), f.commands)
    }

    @Test fun failedIndexRefreshCannotReportEverythingUpToDate() {
        val f = Fixture().apply { linux = true; failRefresh = true }
        assertThrows(ManagedCommandFailure::class.java) { f.operations.checkUpdates() }
        assertTrue(f.snapshots.isEmpty())
    }

    @Test fun successfulPackageInstallationIsNotRejectedJustBecauseItsLogWasLong() {
        val f = Fixture().apply { truncateToolLog = true }
        f.operations.prepare()
        assertTrue(f.linuxReady)
    }

    @Test fun applyingUpdatesKeepsTheExistingLinuxAndRechecksPrograms() {
        val f = Fixture().apply { linux = true; tools = true }
        f.operations.upgrade()
        assertEquals(0, f.downloads)
        assertEquals(ManagedEnvironment.upgradeCommand, f.commands.first())
        assertTrue(f.linuxReady)
        assertTrue(f.snapshots.last().updatesChecked)
    }

    @Test fun incompleteOrNegativeStatusRecordsAreRejected() {
        val record = ManagedEnvironment.SNAPSHOT_PREFIX + "{\"linuxVersion\":\"Ubuntu\"}"
        val result = WorkspaceCommandResult(0, record, "")
        assertNotNull(ManagedEnvironment.snapshot(result))
        for (invalid in listOf(result.copy(exitCode = 1), result.copy(timedOut = true), result.copy(truncated = true),
            result.copy(stdout = ""), result.copy(stdout = "$record\n$record"),
            result.copy(stdout = ManagedEnvironment.SNAPSHOT_PREFIX + "{\"linuxVersion\":\"\"}"),
            result.copy(stdout = ManagedEnvironment.SNAPSHOT_PREFIX + "{\"linuxVersion\":\"Ubuntu\",\"updatesChecked\":true,\"linuxPackageUpdates\":-1}"))) {
            assertThrows(Exception::class.java) { ManagedEnvironment.snapshot(invalid) }
        }
    }
}
