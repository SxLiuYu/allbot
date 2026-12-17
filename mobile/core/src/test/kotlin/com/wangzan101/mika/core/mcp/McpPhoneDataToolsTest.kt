package com.wangzan101.mika.core.mcp

import com.wangzan101.mika.core.phone.PhoneAppsResult
import com.wangzan101.mika.core.phone.PhoneDataException
import com.wangzan101.mika.core.phone.PhoneDataPort
import com.wangzan101.mika.core.phone.PhoneElementInfo
import com.wangzan101.mika.core.phone.PhoneNotificationInfo
import com.wangzan101.mika.core.phone.PhoneScreenData
import com.wangzan101.mika.core.phone.PhoneScreenOptions
import com.wangzan101.mika.core.remote.HttpRequest
import com.wangzan101.mika.core.remote.RemoteEndpoints
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetAddress

class McpPhoneDataToolsTest {
    private class FakePort : PhoneDataPort {
        var calls = 0
        var screenOptions: PhoneScreenOptions? = null
        var appsArgs: Pair<String?, Int>? = null
        var notifArgs: Pair<Int, Long?>? = null
        var screenData = PhoneScreenData(
            packageName = "com.example.app", appLabel = "Example", width = 1080, height = 2400,
            text = "hello", usedOcr = false, ocrStatus = "not_needed", protected = false,
            truncated = false, elements = null, capturedAtMs = 1_234L,
        )
        var appsResult = PhoneAppsResult(
            total = 3,
            apps = listOf(
                com.wangzan101.mika.core.phone.PhoneAppInfo("com.example.app", "Example"),
                com.wangzan101.mika.core.phone.PhoneAppInfo("com.example.mail", "Mail"),
            ),
        )
        var notificationList = listOf(PhoneNotificationInfo(5_000L, "com.example.app", "Title", "Body"))
        var failWith: String? = null

        override suspend fun screen(options: PhoneScreenOptions): PhoneScreenData {
            calls++
            screenOptions = options
            failWith?.let { throw PhoneDataException(it, "port is down") }
            return screenData
        }

        override suspend fun apps(query: String?, limit: Int): PhoneAppsResult {
            calls++
            appsArgs = query to limit
            failWith?.let { throw PhoneDataException(it, "port is down") }
            return appsResult.copy(apps = appsResult.apps.take(limit))
        }

        override suspend fun notifications(limit: Int, sinceMs: Long?): List<PhoneNotificationInfo> {
            calls++
            notifArgs = limit to sinceMs
            failWith?.let { throw PhoneDataException(it, "port is down") }
            return notificationList
        }
    }

    private val port = FakePort()
    private val tools = McpPhoneDataTools(port)

    private fun args(vararg pairs: Pair<String, Any?>) = buildJsonObject {
        pairs.forEach { (k, v) ->
            when (v) {
                is String -> put(k, v)
                is Int -> put(k, v)
                is Long -> put(k, v)
                is Boolean -> put(k, v)
                null -> put(k, JsonNull)
                else -> error("unsupported argument type")
            }
        }
    }

    private fun definition(name: String): JsonObject {
        val t = tools.tools.single { it.name == name }
        return buildJsonObject {
            put("name", t.name)
            put("description", t.description)
            put("inputSchema", t.schema)
            putJsonObject("annotations") { put("readOnlyHint", t.readOnly) }
        }
    }

    private suspend fun rejects(name: String, a: JsonObject, contains: String) {
        try {
            tools.call(name, a)
            fail("expected an error for $a")
        } catch (e: McpTaskTools.ToolError) {
            assertTrue("${e.message} should mention $contains", e.message!!.contains(contains))
        }
    }

    @Test fun threeReadOnlyToolsWithConstrainedSchemas() {
        val names = tools.tools.map { it.name }
        assertEquals(listOf(McpPhoneDataTools.SCREEN, McpPhoneDataTools.APPS, McpPhoneDataTools.NOTIFICATIONS), names)
        names.forEach { name ->
            val def = definition(name)
            assertTrue(def["annotations"]!!.jsonObject["readOnlyHint"]!!.jsonPrimitive.boolean)
            val schema = def["inputSchema"]!!.jsonObject
            assertEquals("object", schema["type"]!!.jsonPrimitive.content)
            assertTrue(schema["required"]!!.jsonArray.isEmpty())
            assertFalse(schema["additionalProperties"]!!.jsonPrimitive.boolean)
        }
        val screen = definition(McpPhoneDataTools.SCREEN)["inputSchema"]!!.jsonObject["properties"]!!.jsonObject
        assertTrue(screen["ocr"]!!.jsonObject["default"]!!.jsonPrimitive.boolean)
        assertFalse(screen["elements"]!!.jsonObject["default"]!!.jsonPrimitive.boolean)
        assertEquals(8000, screen["max_chars"]!!.jsonObject["default"]!!.jsonPrimitive.int)
        assertEquals(200, screen["max_chars"]!!.jsonObject["minimum"]!!.jsonPrimitive.int)
        assertEquals(20000, screen["max_chars"]!!.jsonObject["maximum"]!!.jsonPrimitive.int)
        val apps = definition(McpPhoneDataTools.APPS)["inputSchema"]!!.jsonObject["properties"]!!.jsonObject
        assertEquals(100, apps["query"]!!.jsonObject["maxLength"]!!.jsonPrimitive.int)
        assertEquals(200, apps["limit"]!!.jsonObject["default"]!!.jsonPrimitive.int)
        assertEquals(500, apps["limit"]!!.jsonObject["maximum"]!!.jsonPrimitive.int)
        val notifications = definition(McpPhoneDataTools.NOTIFICATIONS)["inputSchema"]!!.jsonObject["properties"]!!.jsonObject
        assertEquals(20, notifications["limit"]!!.jsonObject["default"]!!.jsonPrimitive.int)
        assertEquals(50, notifications["limit"]!!.jsonObject["maximum"]!!.jsonPrimitive.int)
        assertEquals(0, notifications["since_ms"]!!.jsonObject["minimum"]!!.jsonPrimitive.int)
    }

    @Test fun screenUsesDefaultsAndReturnsTheContract() = runTest {
        val r = tools.call(McpPhoneDataTools.SCREEN, JsonObject(emptyMap()))
        assertEquals(PhoneScreenOptions(true, false, 8000), port.screenOptions)
        assertTrue(r["ok"]!!.jsonPrimitive.boolean)
        assertEquals("com.example.app", r["package"]!!.jsonPrimitive.content)
        assertEquals("Example", r["app"]!!.jsonPrimitive.content)
        assertEquals(1080, r["width"]!!.jsonPrimitive.int)
        assertEquals(2400, r["height"]!!.jsonPrimitive.int)
        assertEquals("hello", r["text"]!!.jsonPrimitive.content)
        assertFalse(r["used_ocr"]!!.jsonPrimitive.boolean)
        assertEquals("not_needed", r["ocr_status"]!!.jsonPrimitive.content)
        assertFalse(r["protected"]!!.jsonPrimitive.boolean)
        assertFalse(r["truncated"]!!.jsonPrimitive.boolean)
        assertEquals(1_234L, r["captured_at_ms"]!!.jsonPrimitive.long)
        assertFalse(r.containsKey("elements"))

        port.screenData = port.screenData.copy(
            usedOcr = true, ocrStatus = "ok", protected = true, truncated = true,
            elements = listOf(PhoneElementInfo("button", "Send", listOf(1, 2, 3, 4), true, false, false)),
        )
        val full = tools.call(McpPhoneDataTools.SCREEN, args("ocr" to false, "elements" to true, "max_chars" to 200))
        assertEquals(PhoneScreenOptions(false, true, 200), port.screenOptions)
        assertTrue(full["used_ocr"]!!.jsonPrimitive.boolean)
        assertTrue(full["protected"]!!.jsonPrimitive.boolean)
        assertTrue(full["truncated"]!!.jsonPrimitive.boolean)
        val element = full["elements"]!!.jsonArray.single().jsonObject
        assertEquals("button", element["role"]!!.jsonPrimitive.content)
        assertEquals("Send", element["name"]!!.jsonPrimitive.content)
        assertEquals(listOf(1, 2, 3, 4), element["bounds"]!!.jsonArray.map { it.jsonPrimitive.int })
        assertTrue(element["clickable"]!!.jsonPrimitive.boolean)
        assertFalse(element["editable"]!!.jsonPrimitive.boolean)
        assertFalse(element["secret"]!!.jsonPrimitive.boolean)
    }

    @Test fun appsAndNotificationsUseDefaultsAndReturnTheContract() = runTest {
        val apps = tools.call(McpPhoneDataTools.APPS, JsonObject(emptyMap()))
        assertEquals(null to 200, port.appsArgs)
        assertTrue(apps["ok"]!!.jsonPrimitive.boolean)
        assertEquals(2, apps["count"]!!.jsonPrimitive.int)
        assertEquals(3, apps["total"]!!.jsonPrimitive.int)
        assertEquals("com.example.app", apps["apps"]!!.jsonArray[0].jsonObject["package"]!!.jsonPrimitive.content)
        assertEquals("Mail", apps["apps"]!!.jsonArray[1].jsonObject["label"]!!.jsonPrimitive.content)

        val filtered = tools.call(McpPhoneDataTools.APPS, args("query" to "mail", "limit" to 1))
        assertEquals("mail" to 1, port.appsArgs)
        assertEquals("mail", filtered["query"]!!.jsonPrimitive.content)
        assertEquals(1, filtered["apps"]!!.jsonArray.size)

        // maxLength 按字符（码点）算，不能把 100 个 emoji 当成 200 个字符拒掉
        val emoji = "😀".repeat(100)
        val emojiResult = tools.call(McpPhoneDataTools.APPS, args("query" to emoji, "limit" to 1))
        assertEquals(emoji to 1, port.appsArgs)
        assertTrue(emojiResult["ok"]!!.jsonPrimitive.boolean)

        val notifications = tools.call(McpPhoneDataTools.NOTIFICATIONS, JsonObject(emptyMap()))
        assertEquals(20 to null, port.notifArgs)
        assertTrue(notifications["ok"]!!.jsonPrimitive.boolean)
        assertEquals(1, notifications["count"]!!.jsonPrimitive.int)
        val n = notifications["notifications"]!!.jsonArray.single().jsonObject
        assertEquals(5_000L, n["at_ms"]!!.jsonPrimitive.long)
        assertEquals("com.example.app", n["package"]!!.jsonPrimitive.content)
        assertEquals("Title", n["title"]!!.jsonPrimitive.content)
        assertEquals("Body", n["text"]!!.jsonPrimitive.content)

        tools.call(McpPhoneDataTools.NOTIFICATIONS, args("limit" to 5, "since_ms" to 1L))
        assertEquals(5 to 1L, port.notifArgs)
    }

    @Test fun unknownKeysAndWrongTypesNeverReachThePort() = runTest {
        val empty = JsonObject(emptyMap())
        rejects(McpPhoneDataTools.SCREEN, args("nope" to 1), "Unexpected argument")
        rejects(McpPhoneDataTools.APPS, args("nope" to 1), "Unexpected argument")
        rejects(McpPhoneDataTools.NOTIFICATIONS, args("nope" to 1), "Unexpected argument")
        rejects(McpPhoneDataTools.SCREEN, args("ocr" to "true"), "ocr must be a boolean")
        rejects(McpPhoneDataTools.SCREEN, args("elements" to 1), "elements must be a boolean")
        rejects(McpPhoneDataTools.SCREEN, args("max_chars" to "8000"), "max_chars must be an integer")
        rejects(McpPhoneDataTools.SCREEN, args("max_chars" to 199), "max_chars must be between")
        rejects(McpPhoneDataTools.SCREEN, args("max_chars" to 20001), "max_chars must be between")
        rejects(McpPhoneDataTools.APPS, args("query" to 5), "query must be a string")
        rejects(McpPhoneDataTools.APPS, args("query" to "x".repeat(101)), "at most 100")
        rejects(McpPhoneDataTools.APPS, args("limit" to "10"), "limit must be an integer")
        rejects(McpPhoneDataTools.APPS, args("limit" to 0), "limit must be between")
        rejects(McpPhoneDataTools.APPS, args("limit" to 501), "limit must be between")
        rejects(McpPhoneDataTools.NOTIFICATIONS, args("limit" to 51), "limit must be between")
        rejects(McpPhoneDataTools.NOTIFICATIONS, args("since_ms" to "0"), "since_ms must be an integer")
        rejects(McpPhoneDataTools.NOTIFICATIONS, args("since_ms" to -1), "since_ms must be at least")
        assertEquals(0, port.calls)
        // 显式 null 按没传处理
        tools.call(McpPhoneDataTools.SCREEN, args("ocr" to null))
        assertEquals(PhoneScreenOptions(true, false, 8000), port.screenOptions)
    }

    @Test fun phoneDataErrorsBecomeToolErrors() = runTest {
        port.failWith = "accessibility_unavailable"
        rejects(McpPhoneDataTools.SCREEN, JsonObject(emptyMap()), "accessibility_unavailable: port is down")
        rejects(McpPhoneDataTools.APPS, JsonObject(emptyMap()), "accessibility_unavailable: port is down")
        rejects(McpPhoneDataTools.NOTIFICATIONS, JsonObject(emptyMap()), "accessibility_unavailable: port is down")
    }

    @Test fun taskToolsExposePhoneToolsOnlyWhenAPortIsGiven() = runTest {
        assertEquals(7, McpTaskTools(FakeRemoteTasks()).tools.size)
        val withPhone = McpTaskTools(FakeRemoteTasks(), phoneData = port)
        assertEquals(10, withPhone.tools.size)
        listOf(McpPhoneDataTools.SCREEN, McpPhoneDataTools.APPS, McpPhoneDataTools.NOTIFICATIONS)
            .forEach { assertTrue(withPhone.has(it)) }
        assertTrue(withPhone.call(McpPhoneDataTools.SCREEN, JsonObject(emptyMap()))["ok"]!!.jsonPrimitive.boolean)
    }

    @Test fun relayRequestsWithoutDeviceAccessCannotSeeOrCallPhoneTools() {
        val endpoints = RemoteEndpoints(FakeRemoteTasks(), "test", phoneData = port)
        val remote = InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0))
        fun post(json: String, deviceAccess: Boolean) = endpoints.handle(
            HttpRequest("POST", "/mcp", mapOf("content-type" to "application/json"), json.toByteArray(Charsets.UTF_8), remote),
            deviceAccess,
        ).body.toString(Charsets.UTF_8)
        val list = """{"jsonrpc":"2.0","id":1,"method":"tools/list"}"""
        val visible = post(list, true)
        val hidden = post(list, false)
        assertTrue(hidden.contains("mika_run_task"))
        for (name in listOf(McpPhoneDataTools.SCREEN, McpPhoneDataTools.APPS, McpPhoneDataTools.NOTIFICATIONS)) {
            assertTrue(visible.contains(name))
            assertFalse(hidden.contains(name))
        }
        val call = """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"mika_phone_apps","arguments":{}}}"""
        assertFalse(post(call, false).contains("\"count\""))
        assertEquals(0, port.calls)
    }
}
