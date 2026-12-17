package com.wangzan101.mika.settings

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * 解析从手机里选到的 WorkBuddy 凭证文件，转成 workbuddy2api 能读的 auths/workbuddy-<uid>.json。
 * 支持三种形态：
 * 1. workbuddy2api 的嵌套形：`{"auth":{"accessToken":…},"account":{"uid":…}}`
 * 2. 扁平形：`{"accessToken":…,"uid":…}`（也认 `access_token` / `refresh_token` / `expires_at`）
 * 3. cockpit tools 导出的账号数组：`[{"uid":…,"access_token":…,"refresh_token":…,"expires_at":毫秒}]`
 * 也接受 `{"accounts":[…]}` / `{"auths":[…]}` 包装。
 *
 * 只做结构解析和字段校验；不打印、不记录任何令牌内容。
 */
object WorkBuddyAuthImport {
    data class Entry(val uid: String, val json: String)
    data class Result(val entries: List<Entry>, val errors: List<String>)

    private val UID = Regex("^[A-Za-z0-9_-]{1,64}$")

    fun parse(raw: ByteArray, fileName: String = ""): Result {
        val label = fileName.ifBlank { "文件" }
        val root = runCatching { Json.parseToJsonElement(raw.decodeToString()) }.getOrNull()
            ?: return Result(emptyList(), listOf("$label：不是有效的 JSON"))
        val elements: List<JsonElement> = when (root) {
            is JsonArray -> root.toList()
            is JsonObject -> {
                val accounts = root["accounts"] as? JsonArray
                val auths = root["auths"] as? JsonArray
                when {
                    accounts != null -> accounts.toList()
                    auths != null -> auths.toList()
                    root.containsKey("auth") || hasAny(root, "accessToken", "access_token") -> listOf(root)
                    else -> return Result(emptyList(), listOf("$label：不认识的凭证格式"))
                }
            }
            else -> return Result(emptyList(), listOf("$label：不认识的凭证格式"))
        }
        if (elements.isEmpty()) return Result(emptyList(), listOf("$label：没有账号"))
        val entries = mutableListOf<Entry>()
        val errors = mutableListOf<String>()
        elements.forEachIndexed { i, el ->
            when (val r = parseEntry(el)) {
                is EntryResult.Ok -> entries += r.entry
                is EntryResult.Bad -> errors += "$label 第 ${i + 1} 条：${r.reason}"
            }
        }
        return Result(entries, errors)
    }

    private sealed interface EntryResult {
        data class Ok(val entry: Entry) : EntryResult
        data class Bad(val reason: String) : EntryResult
    }

    private fun parseEntry(el: JsonElement): EntryResult {
        val o = el as? JsonObject ?: return EntryResult.Bad("不是对象")
        val auth = o["auth"] as? JsonObject
        val account = o["account"] as? JsonObject
        val accessToken = str(auth, "accessToken") ?: str(o, "accessToken", "access_token")
        val uid = str(account, "uid") ?: str(o, "uid")
        if (accessToken.isNullOrBlank()) return EntryResult.Bad("缺少 accessToken")
        if (uid.isNullOrBlank() || !UID.matches(uid)) return EntryResult.Bad("缺少或非法的 uid")
        val refreshToken = str(auth, "refreshToken") ?: str(o, "refreshToken", "refresh_token").orEmpty()
        val expiresAtRaw = num(auth, "expiresAt") ?: num(o, "expiresAt", "expires_at") ?: 0L
        // cockpit 导出的 expires_at 是毫秒；workbuddy2api 的 auth 文件用秒。
        val expiresAt = if (expiresAtRaw > 100_000_000_000L) expiresAtRaw / 1000 else expiresAtRaw
        val domain = str(auth, "domain") ?: str(o, "domain").orEmpty()
        val explicitRealm = str(auth, "realm") ?: str(o, "realm").orEmpty()
        if (credentialRealm(domain, explicitRealm) == "global") {
            return EntryResult.Bad("只支持国内版账号（不支持国际版）")
        }
        val realm = "cn"
        val enterpriseId = str(account, "enterpriseId") ?: str(o, "enterpriseId", "enterprise_id").orEmpty()
        val nickname = str(account, "nickname") ?: str(o, "nickname", "email", "name").orEmpty()
        val deviceToken = str(o, "device_token") ?: str(auth, "device_token").orEmpty()
        val json = buildJsonObject {
            putJsonObject("auth") {
                put("accessToken", accessToken)
                if (refreshToken.isNotEmpty()) put("refreshToken", refreshToken)
                put("expiresAt", expiresAt)
                if (domain.isNotEmpty()) put("domain", domain)
                put("realm", realm)
            }
            putJsonObject("account") {
                put("uid", uid)
                if (enterpriseId.isNotEmpty()) put("enterpriseId", enterpriseId)
                if (nickname.isNotEmpty()) put("nickname", nickname)
            }
            if (deviceToken.isNotEmpty()) put("device_token", deviceToken)
        }.toString()
        return EntryResult.Ok(Entry(uid, json))
    }

    // 只接受国内版：workbuddy.ai / 旧国际版 codebuddy.ai（含子域）以及显式 realm=global
    // 都判为国际版；国内版是 codebuddy.cn / workbuddy.cn，不要误判。
    private fun isGlobalDomain(domain: String): Boolean {
        val d = domain.trim().lowercase()
            .removePrefix("https://").removePrefix("http://")
            .substringBefore('/').removeSuffix(".")
        return d == "workbuddy.ai" || d.endsWith(".workbuddy.ai") ||
            d == "codebuddy.ai" || d.endsWith(".codebuddy.ai")
    }

    private fun credentialRealm(domain: String, explicitRealm: String): String {
        val r = explicitRealm.trim().lowercase()
        return if (r == "global" || isGlobalDomain(domain)) "global" else "cn"
    }

    /** 认证文件本身是否属于国际版账号；用于升级时清理旧的国际版凭证。 */
    fun isGlobalCredential(raw: ByteArray): Boolean = runCatching {
        val root = Json.parseToJsonElement(raw.decodeToString()) as? JsonObject ?: return false
        val auth = root["auth"] as? JsonObject
        val domain = str(auth, "domain") ?: str(root, "domain").orEmpty()
        val realm = str(auth, "realm") ?: str(root, "realm").orEmpty()
        credentialRealm(domain, realm) == "global"
    }.getOrDefault(false)

    private fun hasAny(o: JsonObject, vararg keys: String): Boolean = keys.any { o.containsKey(it) }

    private fun str(o: JsonObject?, vararg keys: String): String? {
        if (o == null) return null
        for (k in keys) {
            val v = o[k] as? JsonPrimitive ?: continue
            if (v.isString) return v.content
        }
        return null
    }

    private fun num(o: JsonObject?, vararg keys: String): Long? {
        if (o == null) return null
        for (k in keys) {
            val v = o[k] as? JsonPrimitive ?: continue
            if (!v.isString) return v.content.toLongOrNull()
            v.content.toLongOrNull()?.let { return it }
        }
        return null
    }
}
