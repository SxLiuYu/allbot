package com.wangzan101.mika.settings

import com.wangzan101.mika.core.model.ListedModel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkBuddyConfigTest {
    @Test fun configDisablesBackgroundJobsAndKeepsListenLocal() {
        val text = WorkBuddyConfig.json(
            WorkBuddyConfig.Input(
                apiKey = "sk-test",
                listen = "127.0.0.1:7863",
                authDir = "/data/user/0/app/files/workbuddy2api/auths",
                stateFile = "/data/user/0/app/files/workbuddy2api/data/state.json",
                dns = listOf("10.0.2.3", "223.5.5.5"),
            ),
        )
        val root = Json.parseToJsonElement(text).jsonObject
        assertEquals("127.0.0.1:7863", root.getValue("listen").jsonPrimitive.content)
        assertEquals("sk-test", root.getValue("api_key").jsonPrimitive.content)
        assertEquals(
            listOf("10.0.2.3", "223.5.5.5"),
            root.getValue("dns_servers").jsonArray.map { it.jsonPrimitive.content },
        )
        val schedule = root.getValue("schedule").jsonObject
        WorkBuddyConfig.SCHEDULE_FLAGS.forEach { key -> assertFalse(key, schedule.getValue(key).jsonPrimitive.boolean) }
        val logging = root.getValue("logging").jsonObject
        assertFalse(logging.getValue("request_archive_enabled").jsonPrimitive.boolean)
        assertFalse(logging.getValue("request_client_info").jsonPrimitive.boolean)
        // 只走国内版：关闭 global 路由，不探测/不列出国际版模型。
        assertFalse(root.getValue("global").jsonObject.getValue("enabled").jsonPrimitive.boolean)
    }

    @Test fun panelInjectionWritesKeyBeforeAppScriptAndHandlesMissingHead() {
        val html = "<html><head><meta charset=\"utf-8\"><script src=\"app.js\"></script></head><body></body></html>"
        val injected = WorkBuddyConfig.injectPanelKey(html, "sk-a\"b")
        val keyAt = injected.indexOf("wb2api.key")
        assertTrue(keyAt >= 0)
        assertTrue(injected.indexOf("app.js") > keyAt)
        assertTrue(injected.contains("localStorage.setItem('wb2api.key',\"sk-a\\\"b\")"))
        assertTrue(injected.contains("window.open=function"))
        assertTrue(injected.contains("--app-vh:8px"))
        // 面板里隐藏国际版选项，强制国内版。
        assertTrue(injected.contains("addRealm"))
        assertTrue(injected.contains("'global'"))
        assertTrue(injected.contains("国际版"))
        // 没有 <head> 的页面也能用
        val bare = WorkBuddyConfig.injectPanelKey("<html><body>ok</body></html>", "sk-1")
        assertTrue(bare.startsWith("<style>"))
        assertTrue(bare.contains("localStorage.setItem"))
        assertTrue(bare.endsWith("<html><body>ok</body></html>"))
    }

    @Test fun preferredMainModelPrefersNewestDeepSeek() {
        val models = listOf(
            ListedModel("cn:glm-5.3", toolCalls = true),
            ListedModel("cn:deepseek-v4-flash", toolCalls = true),
            ListedModel("cn:deepseek-v4.1-flash", toolCalls = true),
        )
        val options = ModelOptions.merge(models, WorkBuddyConfig.defaultCapabilities())
        assertEquals("cn:deepseek-v4.1-flash", WorkBuddyConfig.pickMainModel(options))
        // 没有 deepseek 时取第一个可当主模型的
        val other = ModelOptions.merge(listOf(ListedModel("cn:glm-5.3", toolCalls = true)), WorkBuddyConfig.defaultCapabilities())
        assertEquals("cn:glm-5.3", WorkBuddyConfig.pickMainModel(other))
        // 不支持工具调用的模型不会被选为主模型
        val noTools = ModelOptions.merge(listOf(ListedModel("cn:embed", toolCalls = false)), WorkBuddyConfig.defaultCapabilities())
        assertEquals(null, WorkBuddyConfig.pickMainModel(noTools))
    }
}
