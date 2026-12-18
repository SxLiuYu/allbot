package com.wangzan101.mika.about

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SilentApkInstallTest {
    private class FakeRunner(private val replies: MutableList<SilentApkInstall.ShellResult?>) : SilentApkInstall.ShellRunner {
        val commands = mutableListOf<String>()
        override fun run(command: String): SilentApkInstall.ShellResult? {
            commands += command
            return replies.removeFirstOrNull()
        }
    }

    private fun apk() = File.createTempFile("mika-update", ".apk").apply { writeText("apk") }

    @Test fun startsBackgroundInstallAndPollsExitCode() = runTest {
        val file = apk()
        val runner = FakeRunner(mutableListOf(
            SilentApkInstall.ShellResult(0, ""),
            SilentApkInstall.ShellResult(1, ""), // rc 还没写出来
            SilentApkInstall.ShellResult(0, "0\n"),
            SilentApkInstall.ShellResult(0, "Success\n"),
        ))
        val outcome = SilentApkInstall(runner, tag = "test", pollMs = 0).install(file)
        assertTrue(outcome is SilentApkInstall.Outcome.Installed)
        assertTrue(runner.commands.first().contains("pm install -r /data/local/tmp/test.apk"))
        assertTrue(runner.commands.first().contains("cp '"))
        assertTrue(runner.commands.first().contains(file.name))
        assertTrue(runner.commands.first().contains("am start -n com.suoshou.yide/com.wangzan101.mika.ui.MainActivity"))
        assertEquals("Success", (outcome as SilentApkInstall.Outcome.Installed).log.trim())
    }

    @Test fun reportsPmInstallFailureWithLog() = runTest {
        val file = apk()
        val runner = FakeRunner(mutableListOf(
            SilentApkInstall.ShellResult(0, ""),
            SilentApkInstall.ShellResult(0, "1\n"),
            SilentApkInstall.ShellResult(0, "Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]\n"),
        ))
        val outcome = SilentApkInstall(runner, tag = "test", pollMs = 0).install(file)
        assertTrue(outcome is SilentApkInstall.Outcome.Failed)
        outcome as SilentApkInstall.Outcome.Failed
        assertEquals("pm_install_failed", outcome.reason)
        assertTrue(outcome.log.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE"))
    }

    @Test fun unavailableWhenHelperCannotRun() = runTest {
        val outcome = SilentApkInstall(FakeRunner(mutableListOf(null)), pollMs = 0).install(apk())
        assertEquals(SilentApkInstall.Outcome.Unavailable, outcome)
    }

    @Test fun timesOutWhenExitCodeNeverArrives() = runTest {
        val runner = FakeRunner(mutableListOf(
            SilentApkInstall.ShellResult(0, ""),
            SilentApkInstall.ShellResult(1, ""),
            SilentApkInstall.ShellResult(1, ""),
            SilentApkInstall.ShellResult(0, "still running\n"),
        ))
        val outcome = SilentApkInstall(runner, tag = "test", pollMs = 0, attempts = 2).install(apk())
        assertTrue(outcome is SilentApkInstall.Outcome.Failed)
        assertEquals("timeout", (outcome as SilentApkInstall.Outcome.Failed).reason)
    }
}
