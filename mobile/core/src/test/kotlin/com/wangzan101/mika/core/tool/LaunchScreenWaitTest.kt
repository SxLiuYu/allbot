package com.wangzan101.mika.core.tool

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.UiElement
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 启动 App 时窗口还读不到内容:动作结果里就地等一会儿重读,首屏可读就带回来(模型不用再 observe 一轮);
 * 等不到也按时停,照旧报 readable=false 和说明。
 */
class LaunchScreenWaitTest {
    /** 头 [unreadableReads] 次读屏是「App 在前台但窗口读不到」,之后读到首屏。 */
    private class Launching(private val unreadableReads: Int) : ScreenPort by FakeScreen() {
        var reads = 0
        private val home = UiElement("@e1", "text", "首页", 540, 400, listOf(0, 300, 999, 500), "x:id/home", false, false, false)
        override suspend fun snapshot(): ScreenSnapshot {
            reads++
            return if (reads <= unreadableReads) ScreenSnapshot("p$reads", null, emptyList(), 1080, 2400, unreadableApp = "com.x")
            else ScreenSnapshot("p$reads", "com.x", listOf(home), 1080, 2400)
        }
        override suspend fun peek() = snapshot()
        override suspend fun openApp(packageName: String, cold: Boolean): ActionResult = ActionResult.Ok()
    }

    private suspend fun launch(s: ScreenPort) = toolDispatcher(s, inlineScreen = true, inlineSettleMs = 0)
        .execute(Part.ToolCall("c", "phone_launch_app", """{"package":"com.x"}"""), ActionPass(), 1)
        .content

    @Test fun launchWaitsForTheFirstReadableScreen() = runTest {
        val s = Launching(unreadableReads = 2)
        val content = launch(s)
        val screen = content["screen"] as JsonObject
        assertNull("unreadable result should be replaced by the readable screen", screen["readable"])
        assertEquals(JsonPrimitive("com.x"), screen["currentApp"])
        assertTrue("read ${s.reads} times", s.reads >= 3)
    }

    @Test fun unreadableScreenKeepsTheHintAfterTheWaitBudget() = runTest {
        val s = Launching(unreadableReads = 100)
        val content = launch(s)
        val screen = content["screen"] as JsonObject
        assertEquals(JsonPrimitive(false), screen["readable"])
        assertTrue("read ${s.reads} times", s.reads in 2..8)
    }
}
