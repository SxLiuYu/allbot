package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.action.ActionExecutor
import com.wangzan101.mika.core.action.ActionRecorder
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.gate.ConfirmationGate
import com.wangzan101.mika.core.guard.OperationGuards
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.record.RunEvent
import com.wangzan101.mika.core.record.RunSink
import com.wangzan101.mika.core.tool.FakeScreen
import com.wangzan101.mika.core.tool.ToolDispatcher
import com.wangzan101.mika.core.tool.execute
import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.UiElement
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 一屏只有给定的几个按钮;可设为防截屏保护;记下点过什么。 */
private class TextScreen(private val names: List<String>, private val protected: Boolean = false) : ScreenPort by FakeScreen() {
    val taps = mutableListOf<String>()
    override suspend fun snapshot(): ScreenSnapshot = ScreenSnapshot(
        "s1", "com.x",
        names.mapIndexed { i, n -> UiElement("@e${i + 1}", "button", n, 540, 120, listOf(0, 0, 999, 100), null, true, false, false) },
        1080, 2400, protected = protected,
    )
    override suspend fun peek(): ScreenSnapshot = snapshot()
    override suspend fun tapRef(ref: String, snapshotId: String): ActionResult { taps += "tapRef $ref $snapshotId"; return ActionResult.Ok() }
}

/** 本地快捷命令:只认窄短句;成功走执行入口并给回答,失败/认不出交还模型。 */
class LocalCommandsTest {
    private val installed = listOf(
        "com.tencent.mm" to "微信",
        "com.android.chrome" to "Chrome",
        "com.example.calc" to "计算器",
        "com.android.settings" to "设置",
    )

    private fun parse(task: String) = LocalCommands.parse(task, installed)

    @Test fun parsesOnlyNarrowCommands() {
        assertEquals(LocalCommands.Plan.Open("com.tencent.mm", "微信"), parse("打开微信"))
        assertEquals(LocalCommands.Plan.Open("com.tencent.mm", "微信"), parse(" 帮我打开 微信。"))
        assertEquals(LocalCommands.Plan.Open("com.example.calc", "计算器"), parse("open 计算器"))
        assertEquals(LocalCommands.Plan.Open("com.tencent.mm", "微信"), parse("打开 com.tencent.mm"))
        assertEquals(LocalCommands.Plan.Open("com.android.settings", "设置"), parse("打开设置"))
        assertEquals(LocalCommands.Plan.Open("com.android.settings", "设置"), parse("打开系统设置页面"))
        assertEquals(LocalCommands.Plan.Open("com.android.settings", "设置"), parse("打开设置页面"))
        assertEquals(LocalCommands.Plan.Open("com.android.settings", "设置"), parse("打开设置App"))
        assertEquals(LocalCommands.Plan.Open("com.android.settings", "设置"), parse("打开手机设置"))
        assertEquals(LocalCommands.Plan.Open("com.android.settings", "设置"), parse("打开手机上的设置"))
        assertEquals(LocalCommands.Plan.Open("com.android.settings", "设置"), parse("打开这手机上的设置"))
        assertEquals(LocalCommands.Plan.Open("com.android.settings", "设置"), parse("打开这台手机上的设置"))
        assertEquals(LocalCommands.Plan.Open("com.android.settings", "设置"), parse("打开系统设置"))
        assertEquals(LocalCommands.Plan.Back, parse("返回"))
        assertEquals(LocalCommands.Plan.Back, parse("请返回上一页！"))
        assertEquals(LocalCommands.Plan.Scroll("down"), parse("向下滚动"))
        assertEquals(LocalCommands.Plan.Scroll("up"), parse("scroll up"))
        assertEquals(LocalCommands.Plan.TapText("搜索"), parse("点击 搜索"))
        assertEquals(LocalCommands.Plan.TapText("确定"), parse("点一下「确定」"))
    }

    @Test fun rejectsLongOrAmbiguousOrUnknownCommands() {
        assertNull(parse("打开微信并给张三发消息"))
        assertNull(parse("不要打开微信"))
        assertNull(parse("打开不存在的应用"))
        assertNull(parse("点击"))
        assertNull(parse("返回然后打开微信"))
        assertNull(parse(""))
        assertNull(parse("随便说点什么"))
        // 不靠包含关系猜 App：只装了微信时「打开微信读书」不能当成微信
        assertNull(parse("打开微信读书"))
        // 同名 App 不猜
        val dup = listOf("com.a.mail" to "邮件", "com.b.mail" to "邮件")
        assertNull(LocalCommands.parse("打开邮件", dup))
        val dupSettings = listOf("com.a.settings" to "设置", "com.b.settings" to "设置")
        assertNull(LocalCommands.parse("打开系统设置页面", dupSettings))
        assertNull(LocalCommands.parse("打开手机设置", dupSettings))
        // 精确同名优先于别名：已装「系统设置」时不再指向「设置」
        val exactWins = listOf("com.vendor.system" to "系统设置", "com.android.settings" to "设置")
        assertEquals(LocalCommands.Plan.Open("com.vendor.system", "系统设置"), LocalCommands.parse("打开系统设置", exactWins))
    }

    private inner class Setup {
        val screen = FakeScreen()
        val events = mutableListOf<RunEvent>()
        val sink = object : RunSink { override fun event(e: RunEvent) { events += e } }
        val dispatcher: ToolDispatcher = toolDispatcher(screen)
        val executor = ActionExecutor(dispatcher, OperationGuards(), ConfirmationGate(), gate = {}, recorder = ActionRecorder(sink))
        val local = LocalCommands(dispatcher, executor, installed, { events += it }, { 0L })
    }

    private suspend fun Setup.prime() {
        dispatcher.execute(Part.ToolCall("o", "phone_observe", "{}"))
    }

    @Test fun runsOpenBackScrollAndTapTextThroughExecutor() = runTest {
        val s = Setup().also { it.prime() }
        val opened = s.local.run("打开微信")
        assertEquals("已打开「微信」。", opened?.answer)
        assertTrue(s.screen.calls.any { it.startsWith("open com.tencent.mm") })

        val back = s.local.run("返回")
        assertEquals("已返回上一页。", back?.answer)
        assertTrue("back" in s.screen.calls)

        val scroll = s.local.run("向下滚动")
        assertEquals("已向下滚动。", scroll?.answer)
        assertTrue("scroll" in s.screen.calls)

        val tapped = s.local.run("点击 搜索")
        assertEquals("已点击「搜索」。", tapped?.answer)
        assertTrue(s.screen.calls.any { it.startsWith("tapRef @e1 ") })
        // 走的是同一执行入口，运行记录里来源是 local_command
        assertTrue(s.events.filterIsInstance<RunEvent.State>().any { it.name == "local_command" })
        val results = s.events.filterIsInstance<RunEvent.ToolResult>()
        assertEquals(4, results.size)
        assertTrue(results.all { it.source == "local_command" })
    }

    private inner class Harness(val screen: ScreenPort) {
        val events = mutableListOf<RunEvent>()
        val sink = object : RunSink { override fun event(e: RunEvent) { events += e } }
        val dispatcher: ToolDispatcher = toolDispatcher(screen)
        val executor = ActionExecutor(dispatcher, OperationGuards(), ConfirmationGate(), gate = {}, recorder = ActionRecorder(sink))
        val local = LocalCommands(dispatcher, executor, installed, { events += it }, { 0L })
        suspend fun prime() { dispatcher.execute(Part.ToolCall("o", "phone_observe", "{}")) }
    }

    @Test fun protectedOrDuplicateTextFallsBackToModel() = runTest {
        val guarded = Harness(TextScreen(listOf("搜索"), protected = true)).also { it.prime() }
        assertNull(guarded.local.run("点击 搜索"))
        assertTrue((guarded.screen as TextScreen).taps.isEmpty())

        val duplicate = Harness(TextScreen(listOf("搜索", "搜索"))).also { it.prime() }
        assertNull(duplicate.local.run("点击 搜索"))
        assertTrue((duplicate.screen as TextScreen).taps.isEmpty())
    }

    @Test fun irreversibleTapIsRefusedAndFallsBackToModel() = runTest {
        val s = Harness(TextScreen(listOf("提交订单"))).also { it.prime() }
        assertNull(s.local.run("点击 提交订单"))
        assertTrue((s.screen as TextScreen).taps.isEmpty())
        assertTrue(s.events.any { it is RunEvent.Confirmation })
        val refused = s.events.filterIsInstance<RunEvent.ToolResult>().single()
        assertEquals("local_command", refused.source)
        assertTrue("confirmation_required" in refused.resultJson)
    }

    @Test fun failedOrMissingTargetFallsBackToModel() = runTest {
        val s = Setup().also { it.prime() }
        s.screen.result = ActionResult.Failed("launch_failed")
        assertNull(s.local.run("打开微信"))
        s.screen.result = ActionResult.Ok()
        // 屏幕上没有叫这个名字的控件，交还模型
        assertNull(s.local.run("点击 不存在"))
        assertNull(s.local.run("随便说点什么"))
    }
}
