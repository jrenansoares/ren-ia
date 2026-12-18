package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class OpenCodeRecipeTest {
    @get:Rule val temporary = TemporaryFolder()

    private class Run(val result: WorkspaceCommandResult, val calls: String, val root: File, val bin: File)

    private fun run(prepare: (root: File) -> Unit = {}): Run {
        val folder = temporary.newFolder()
        val fakes = File(folder, "fakes").apply { mkdir() }
        val log = File(folder, "calls")
        val root = File(folder, "opt-opencode")
        val bin = File(folder, "usr-local-bin")
        File(fakes, "curl").apply {
            writeText(
                "#!/usr/bin/python3\nimport os,sys\nfrom pathlib import Path\n" +
                    "Path(sys.argv[sys.argv.index('-o')+1]).write_bytes(b'tampered archive')\n" +
                    "Path(os.environ['OPENCODE_TEST_LOG']).write_text('downloaded\\n')\n"
            )
            setExecutable(true)
        }
        prepare(root)
        val process = ProcessBuilder("/bin/sh", "-c", ManagedEnvironment.installOpenCodeCommand).directory(folder).apply {
            environment()["PATH"] = fakes.absolutePath + ":/usr/bin:/bin"
            environment()["OPENCODE_TEST_LOG"] = log.absolutePath
            environment()["REN_OPENCODE_ROOT"] = root.absolutePath
            environment()["REN_OPENCODE_BIN_DIR"] = bin.absolutePath
        }.start()
        val result = process.readResult(30_000)
        return Run(result, if (log.exists()) log.readText() else "", root, bin)
    }

    @Test fun recipePinsTheOfficialPackageAndItsIntegrity() {
        val recipe = ManagedEnvironment.installOpenCodeCommand
        assertTrue(recipe.contains("https://registry.npmjs.org/opencode-linux-arm64/-/opencode-linux-arm64-"))
        assertTrue(recipe.contains("version='${ManagedEnvironment.OPENCODE_VERSION}'"))
        assertTrue(recipe.contains("integrity='${ManagedEnvironment.OPENCODE_INTEGRITY}'"))
        assertTrue(recipe.contains("--proto '=https'"))
        assertFalse(Regex("""\|\s*(ba)?sh\b""").containsMatchIn(recipe))
    }

    @Test fun tamperedDownloadIsRejectedBeforeAnythingIsInstalled() {
        val run = run()
        assertNotEquals(0, run.result.exitCode)
        assertTrue(run.result.stderr, run.result.stderr.contains("integrity mismatch"))
        assertEquals("downloaded\n", run.calls)
        assertFalse(File(run.root, ManagedEnvironment.OPENCODE_VERSION).exists())
        assertFalse(File(run.bin, "opencode").exists())
    }

    @Test fun aBinaryThatPrintsAnErrorContainingThePathIsNotTreatedAsInstalled() {
        val run = run { root ->
            File(root, ManagedEnvironment.OPENCODE_VERSION).mkdirs()
            File(root, "${ManagedEnvironment.OPENCODE_VERSION}/opencode").apply {
                writeText("#!/bin/sh\necho \"$0: 1: Syntax error\" >&2\nexit 2\n")
                setExecutable(true)
            }
        }
        // Falls through to the download, whose tampered archive is then rejected.
        assertEquals("downloaded\n", run.calls)
        assertNotEquals(0, run.result.exitCode)
    }

    @Test fun installedPinnedVersionIsRelinkedWithoutDownloading() {
        val run = run { root ->
            File(root, ManagedEnvironment.OPENCODE_VERSION).mkdirs()
            File(root, "${ManagedEnvironment.OPENCODE_VERSION}/opencode").apply {
                writeText("#!/bin/sh\necho ${ManagedEnvironment.OPENCODE_VERSION}\n")
                setExecutable(true)
            }
        }
        assertEquals(run.result.stderr, 0, run.result.exitCode)
        assertEquals("", run.calls)
        assertTrue(File(run.bin, "opencode").exists())
    }
}

class OpenCodeVersionCheckTest {
    @Test fun versionMustBeTheWholeOutputNotPartOfAnErrorPath() {
        fun result(stdout: String, exit: Int = 0) = WorkspaceCommandResult(exitCode = exit, stdout = stdout, stderr = "")
        assertTrue(ManagedEnvironment.isPinnedOpenCode(result("${ManagedEnvironment.OPENCODE_VERSION}\n")))
        assertFalse(
            ManagedEnvironment.isPinnedOpenCode(
                result("/opt/opencode/${ManagedEnvironment.OPENCODE_VERSION}/opencode: 1: Syntax error")
            )
        )
        assertFalse(ManagedEnvironment.isPinnedOpenCode(result(ManagedEnvironment.OPENCODE_VERSION, exit = 1)))
    }
}
