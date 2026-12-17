package com.wangzan101.mika.core.mcp

import com.wangzan101.mika.core.phone.PhoneDataException
import com.wangzan101.mika.core.phone.PhoneDataPort
import com.wangzan101.mika.core.phone.PhoneScreenOptions
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** 只读手机数据工具：只向 [port] 读，不提供任何改动手机的入口。 */
internal class McpPhoneDataTools(private val port: PhoneDataPort) {
    val tools = listOf(
        McpTaskTools.Tool(SCREEN,
            "Read the phone's current main screen: the foreground app and the text visible on it. " +
                "On-device OCR is used only when the accessibility tree does not have enough text. " +
                "Read-only; this never taps, types, opens or changes anything on the phone.",
            schema {
                putJsonObject("ocr") { put("type", "boolean"); put("default", true) }
                putJsonObject("elements") { put("type", "boolean"); put("default", false) }
                putJsonObject("max_chars") {
                    put("type", "integer"); put("minimum", MIN_CHARS); put("maximum", MAX_CHARS)
                    put("default", DEFAULT_MAX_CHARS)
                }
            }, readOnly = true),
        McpTaskTools.Tool(APPS,
            "List apps installed on the phone that can be launched, optionally filtered by a case-insensitive " +
                "substring of the app label or package name. Read-only; nothing is opened.",
            schema {
                putJsonObject("query") { put("type", "string"); put("maxLength", MAX_QUERY) }
                putJsonObject("limit") {
                    put("type", "integer"); put("minimum", 1); put("maximum", MAX_APPS)
                    put("default", DEFAULT_APPS)
                }
            }, readOnly = true),
        McpTaskTools.Tool(NOTIFICATIONS,
            "Read recent notifications collected on the phone, oldest to newest, optionally only those at or " +
                "after since_ms. Read-only; no notification is sent, dismissed or changed.",
            schema {
                putJsonObject("limit") {
                    put("type", "integer"); put("minimum", 1); put("maximum", MAX_NOTIFICATIONS)
                    put("default", DEFAULT_NOTIFICATIONS)
                }
                putJsonObject("since_ms") { put("type", "integer"); put("minimum", 0) }
            }, readOnly = true),
    )

    suspend fun call(name: String, args: JsonObject): JsonObject = try {
        when (name) {
            SCREEN -> {
                checkKeys(args, setOf("ocr", "elements", "max_chars"))
                val options = PhoneScreenOptions(
                    ocr = boolArg(args, "ocr", true),
                    elements = boolArg(args, "elements", false),
                    maxChars = intArg(args, "max_chars", DEFAULT_MAX_CHARS, MIN_CHARS, MAX_CHARS),
                )
                val d = port.screen(options)
                buildJsonObject {
                    put("ok", true)
                    putNullable("package", d.packageName)
                    putNullable("app", d.appLabel)
                    put("width", d.width)
                    put("height", d.height)
                    put("text", d.text)
                    put("used_ocr", d.usedOcr)
                    put("ocr_status", d.ocrStatus)
                    put("protected", d.protected)
                    put("truncated", d.truncated)
                    put("captured_at_ms", d.capturedAtMs)
                    d.elements?.let { elements ->
                        putJsonArray("elements") {
                            elements.forEach { e ->
                                add(buildJsonObject {
                                    put("role", e.role)
                                    put("name", e.name)
                                    putJsonArray("bounds") { e.bounds.forEach(::add) }
                                    put("clickable", e.clickable)
                                    put("editable", e.editable)
                                    put("secret", e.secret)
                                })
                            }
                        }
                    }
                }
            }
            APPS -> {
                checkKeys(args, setOf("query", "limit"))
                val query = stringArg(args, "query")
                val limit = intArg(args, "limit", DEFAULT_APPS, 1, MAX_APPS)
                val result = port.apps(query, limit)
                buildJsonObject {
                    put("ok", true)
                    query?.let { put("query", it) }
                    putJsonArray("apps") {
                        result.apps.forEach { a ->
                            add(buildJsonObject { put("package", a.packageName); put("label", a.label) })
                        }
                    }
                    put("count", result.apps.size)
                    put("total", result.total)
                }
            }
            NOTIFICATIONS -> {
                checkKeys(args, setOf("limit", "since_ms"))
                val limit = intArg(args, "limit", DEFAULT_NOTIFICATIONS, 1, MAX_NOTIFICATIONS)
                val sinceMs = longArg(args, "since_ms", 0)
                val list = port.notifications(limit, sinceMs)
                buildJsonObject {
                    put("ok", true)
                    putJsonArray("notifications") {
                        list.forEach { n ->
                            add(buildJsonObject {
                                put("at_ms", n.atMs)
                                putNullable("package", n.packageName)
                                putNullable("title", n.title)
                                putNullable("text", n.text)
                            })
                        }
                    }
                    put("count", list.size)
                }
            }
            else -> throw McpTaskTools.ToolError("Unknown phone data tool: $name")
        }
    } catch (e: PhoneDataException) {
        throw McpTaskTools.ToolError("${e.code}: ${e.message}")
    }

    private fun schema(props: JsonObjectBuilder.() -> Unit) = buildJsonObject {
        put("type", "object")
        putJsonObject("properties", props)
        putJsonArray("required") { }
        put("additionalProperties", false)
    }

    private fun checkKeys(args: JsonObject, allowed: Set<String>) {
        val unknown = args.keys.firstOrNull { it !in allowed }
        if (unknown != null) throw McpTaskTools.ToolError("Unexpected argument: $unknown")
    }

    private fun boolArg(args: JsonObject, key: String, default: Boolean): Boolean = when (val v = args[key]) {
        null, JsonNull -> default
        is JsonPrimitive -> if (v.isString) throw McpTaskTools.ToolError("$key must be a boolean")
            else v.booleanOrNull ?: throw McpTaskTools.ToolError("$key must be a boolean")
        else -> throw McpTaskTools.ToolError("$key must be a boolean")
    }

    private fun intArg(args: JsonObject, key: String, default: Int, min: Int, max: Int): Int {
        val v = args[key] ?: return default
        if (v === JsonNull) return default
        if (v !is JsonPrimitive || v.isString) throw McpTaskTools.ToolError("$key must be an integer")
        val n = v.intOrNull ?: throw McpTaskTools.ToolError("$key must be an integer")
        if (n !in min..max) throw McpTaskTools.ToolError("$key must be between $min and $max")
        return n
    }

    private fun longArg(args: JsonObject, key: String, min: Long): Long? {
        val v = args[key] ?: return null
        if (v === JsonNull) return null
        if (v !is JsonPrimitive || v.isString) throw McpTaskTools.ToolError("$key must be an integer")
        val n = v.longOrNull ?: throw McpTaskTools.ToolError("$key must be an integer")
        if (n < min) throw McpTaskTools.ToolError("$key must be at least $min")
        return n
    }

    private fun stringArg(args: JsonObject, key: String): String? {
        val v = args[key] ?: return null
        if (v === JsonNull) return null
        if (v !is JsonPrimitive || !v.isString) throw McpTaskTools.ToolError("$key must be a string")
        if (v.content.codePointCount(0, v.content.length) > MAX_QUERY) throw McpTaskTools.ToolError("$key must be at most $MAX_QUERY characters")
        return v.content
    }

    private fun JsonObjectBuilder.putNullable(key: String, value: String?) =
        put(key, if (value == null) JsonNull else JsonPrimitive(value))

    companion object {
        const val SCREEN = "mika_phone_screen"
        const val APPS = "mika_phone_apps"
        const val NOTIFICATIONS = "mika_phone_notifications"

        private const val MIN_CHARS = 200
        const val MAX_CHARS = 20000
        const val DEFAULT_MAX_CHARS = 8000
        private const val MAX_QUERY = 100
        private const val MAX_APPS = 500
        const val DEFAULT_APPS = 200
        private const val MAX_NOTIFICATIONS = 50
        const val DEFAULT_NOTIFICATIONS = 20
    }
}
