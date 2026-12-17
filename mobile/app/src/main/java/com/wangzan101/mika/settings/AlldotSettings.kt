package com.wangzan101.mika.settings

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 远程控制电脑（alldot）的连接设置。
 *
 * alldot 的桥在电脑上跑，提供 /chat 页面。手机上用一个 WebView 打开同一个页面，
 * 于是手机端和电脑端看到的就是同一套界面、同一份任务账本——功能天然一致。
 *
 * 地址和桥令牌分开存：地址是普通 JSON（明文），令牌像服务商 Key 一样经 [KeyCipher] 加密。
 * 默认地址用域名（公网固定入口）；局域网可改成 http://<电脑IP>:8799。
 */
class AlldotSettings(private val dir: File, private val cipher: KeyCipher) {
    private val file = File(dir, "alldot.json")
    private val tokenFile = File(dir, "alldot-token.bin")

    private val _url: MutableStateFlow<String>
    val url: StateFlow<String>

    /** 任务交给电脑执行（原生聊天接 alldot），而不是在手机上本机跑。默认关：老行为不变。 */
    private val _engine: MutableStateFlow<Boolean>
    val engine: StateFlow<Boolean>

    init {
        val o = runCatching { Json.parseToJsonElement(file.readText()) as? JsonObject }.getOrNull()
        val stored = (o?.get("url") as? JsonPrimitive)?.content?.trim().orEmpty()
        _url = MutableStateFlow(stored.ifEmpty { DEFAULT_URL })
        url = _url.asStateFlow()
        _engine = MutableStateFlow((o?.get("engine") as? JsonPrimitive)?.content == "alldot")
        engine = _engine.asStateFlow()
    }

    @Synchronized
    fun setUrl(value: String) {
        val v = normalize(value)
        _url.value = v
        save()
    }

    /** 打开后原生聊天把任务交给电脑；关着就是原来的本机 agent。 */
    fun engineOn(): Boolean = _engine.value

    @Synchronized
    fun setEngine(on: Boolean) {
        _engine.value = on
        save()
    }

    /** 已经绑好电脑（有令牌）：首页直接进 alldot，手机上不再要求自己配模型。 */
    fun isConfigured(): Boolean = token().isNotEmpty()

    /** 桥令牌；没有就空串（页面会提示去电脑上取）。 */
    @Synchronized
    fun token(): String = runCatching {
        if (tokenFile.isFile) String(cipher.decrypt(tokenFile.readBytes()), Charsets.UTF_8) else ""
    }.getOrDefault("")

    @Synchronized
    fun setToken(value: String) {
        dir.mkdirs()
        val tmp = File(dir, tokenFile.name + ".tmp")
        tmp.writeBytes(cipher.encrypt(value.trim().toByteArray(Charsets.UTF_8)))
        Files.move(tmp.toPath(), tokenFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    @Synchronized
    private fun save() {
        dir.mkdirs()
        val tmp = File(dir, file.name + ".tmp")
        tmp.writeText(
            buildJsonObject {
                put("url", _url.value)
                put("engine", if (_engine.value) "alldot" else "local")
            }.toString(),
        )
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    /** 完整聊天地址：?token= 让服务端种 Cookie，之后 WebView 内跳转都带着登录态。 */
    fun chatUrl(): String {
        val base = _url.value.trimEnd('/')
        if (base.isEmpty()) return ""
        val sep = if (base.contains('?')) '&' else '?'
        return "$base/chat${sep}token=${token()}"
    }

    companion object {
        /** 公网固定入口：经 relay 域名下的 /dot 子路径反代到电脑桥。局域网可改成 http://<电脑IP>:8799。 */
        const val DEFAULT_URL = "https://relay.sxliuyu.bond/dot"

        /** 补全协议、去掉结尾斜杠；只接受 http/https。 */
        fun normalize(value: String): String {
            var v = value.trim().trimEnd('/')
            if (v.isEmpty()) return DEFAULT_URL
            if (!v.contains("://")) v = "https://$v"
            return if (v.startsWith("http://") || v.startsWith("https://")) v else DEFAULT_URL
        }
    }
}
