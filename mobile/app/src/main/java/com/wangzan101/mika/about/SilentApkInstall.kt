package com.wangzan101.mika.about

import kotlinx.coroutines.delay
import java.io.File

/**
 * 用已配对的内置助手(shell 身份)静默安装更新包:
 * 先把安装包复制到 /data/local/tmp(系统安装服务读不到 /sdcard 的 FUSE 路径),再后台跑 `pm install -r`,
 * 轮询退出码文件;命令本身很快返回,安装耗时不受助手 10 秒命令超时限制。
 * 只负责执行已经由 [ApkUpdater] 校验过的安装包;助手不在或命令失败时由调用方退回系统安装器。
 */
class SilentApkInstall(
    private val runner: ShellRunner,
    private val tag: String = "mika-update-${System.currentTimeMillis()}",
    private val pollMs: Long = 500,
    private val attempts: Int = 360,
) {
    data class ShellResult(val exitCode: Int, val output: String)

    fun interface ShellRunner {
        fun run(command: String): ShellResult?
    }

    sealed interface Outcome {
        data class Installed(val log: String) : Outcome
        data class Failed(val reason: String, val log: String = "") : Outcome
        data object Unavailable : Outcome
    }

    suspend fun install(apk: File): Outcome {
        if (!apk.isFile) return Outcome.Failed("missing_apk")
        val remote = "/data/local/tmp/$tag.apk"
        val log = "/data/local/tmp/$tag.log"
        val rc = "/data/local/tmp/$tag.rc"
        // 装好后重新打开言出的主界面:界面一起来远程通道(和配对助手)就会跟着恢复,不用用户再手动点一次
        val script = "cp ${quote(apk.path)} $remote && pm install -r $remote >$log 2>&1; code=\$?; echo \$code >$rc; rm -f $remote; " +
            "[ \$code -eq 0 ] && { sleep 1; am start -n com.suoshou.yide/com.wangzan101.mika.ui.MainActivity >/dev/null 2>&1; }"
        val started = runner.run("rm -f $rc $log; (nohup sh -c ${doubleQuote(script)} >/dev/null 2>&1 &)")
            ?: return Outcome.Unavailable
        if (started.exitCode != 0) return Outcome.Failed("start_failed", started.output)
        repeat(attempts) {
            val poll = runner.run("cat $rc 2>/dev/null") ?: return Outcome.Unavailable
            val code = poll.output.trim().toIntOrNull()
            if (code != null) {
                val output = runner.run("tail -c 4000 $log 2>/dev/null")?.output.orEmpty()
                return if (code == 0) Outcome.Installed(output) else Outcome.Failed("pm_install_failed", output)
            }
            if (pollMs > 0) delay(pollMs)
        }
        val output = runner.run("tail -c 4000 $log 2>/dev/null")?.output.orEmpty()
        return Outcome.Failed("timeout", output)
    }

    private fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"

    private fun doubleQuote(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$").replace("`", "\\`") + "\""
}
