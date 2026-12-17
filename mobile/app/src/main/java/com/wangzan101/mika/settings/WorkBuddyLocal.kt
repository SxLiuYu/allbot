package com.wangzan101.mika.settings

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.util.Log
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ModelListResult
import com.wangzan101.mika.core.model.ModelRole
import com.wangzan101.mika.core.model.PromptCaching
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 本机 WorkBuddy 模型反代：把 workbuddy2api（MIT）编译成独立可执行文件随 APK 安装，
 * 以子进程跑在 127.0.0.1:7863，只监听本机。用户在 App 内的面板里登录 WorkBuddy 账号，
 * 服务把账号池里的模型按 OpenAI 兼容接口提供出来，言出把它当一个普通服务商接入。
 *
 * 账号令牌、配置和密钥都只放在 App 私有目录 `files/workbuddy2api/`；
 * 面板的访问密钥随机生成，不写进源码、日志或界面。
 */
class WorkBuddyLocal(private val context: Context) {
    private val dir = File(context.filesDir, "workbuddy2api")
    private val authDir = File(dir, "auths")
    private val dataDir = File(dir, "data")
    private val configFile = File(dir, "config.json")
    private val stateFile = File(dataDir, "state.json")
    private val logFile = File(dir, "server.log")
    private val binary = File(context.applicationInfo.nativeLibraryDir, BINARY_NAME)

    @Volatile
    private var process: Process? = null

    @Volatile
    private var starting = false

    private val networkWatched = AtomicBoolean(false)

    val port: Int get() = WorkBuddyConfig.PORT
    val baseUrl: String get() = "http://127.0.0.1:$port/v1"
    val panelUrl: String get() = "http://127.0.0.1:$port/panel/"

    /** 已保存的 WorkBuddy 账号数（auths 目录下的 JSON 文件）。 */
    fun accountCount(): Int = authDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.size ?: 0

    /** 至少登录过一个账号，App 启动时要顺手把本机服务拉起来。 */
    fun isConfigured(): Boolean = accountCount() > 0

    /**
     * 本机服务的访问密钥。已有配置就沿用；没有就随机生成一把并落盘。
     * 这把 Key 只在本机回环地址上用，不显示在界面和日志里。
     */
    @Synchronized
    fun apiKey(): String {
        readConfigKey()?.let { return it }
        val key = generateKey()
        writeConfig(key, dnsServers())
        return key
    }

    private fun readConfigKey(): String? = runCatching {
        val root = Json.parseToJsonElement(configFile.readText()).jsonObject
        (root["api_key"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun readConfigDns(): List<String>? = runCatching {
        val root = Json.parseToJsonElement(configFile.readText()).jsonObject
        (root["dns_servers"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }
    }.getOrNull()

    /** 停掉本 App 启动的旧服务；网络切换 DNS 变化、导入凭证后需要重启时用。 */
    private fun stopServer() {
        runCatching { process?.destroy() }
        val uid = android.os.Process.myUid()
        val pids = File("/proc").listFiles { f -> f.isDirectory && f.name.all(Char::isDigit) }?.mapNotNull { d ->
            val cmd = runCatching { File(d, "cmdline").readText() }.getOrNull() ?: return@mapNotNull null
            if (!cmd.contains(BINARY_NAME)) return@mapNotNull null
            val status = runCatching { File(d, "status").readText() }.getOrNull() ?: return@mapNotNull null
            val procUid = Regex("(?m)^Uid:\\s*(\\d+)").find(status)?.groupValues?.get(1)?.toIntOrNull()
            if (procUid == uid) d.name.toIntOrNull() else null
        }.orEmpty()
        pids.forEach { runCatching { android.os.Process.sendSignal(it, 15) } }
        val deadline = System.currentTimeMillis() + 3000
        while (System.currentTimeMillis() < deadline && pids.any { File("/proc/$it").exists() }) Thread.sleep(100)
        pids.filter { File("/proc/$it").exists() }.forEach { runCatching { android.os.Process.sendSignal(it, 9) } }
        process = null
    }

    private fun generateKey(): String {
        val raw = ByteArray(18).also { SecureRandom().nextBytes(it) }
        return "sk-" + Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
    }

    /** 当前网络的 DNS。Android 没有 /etc/resolv.conf，Go 的解析器不显式给 DNS 会去连本机 53 端口。 */
    private fun dnsServers(): List<String> {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val props = cm?.activeNetwork?.let { runCatching { cm.getLinkProperties(it) }.getOrNull() }
        val addresses = props?.dnsServers.orEmpty().mapNotNull { it.hostAddress }
        val v4 = addresses.filter { it.contains('.') && !it.contains(':') }
        val chosen = v4.ifEmpty { addresses }.ifEmpty { listOf("223.5.5.5", "119.29.29.29") }
        return chosen.distinct()
    }

    private fun writeConfig(apiKey: String, dns: List<String>) {
        dir.mkdirs()
        authDir.mkdirs()
        dataDir.mkdirs()
        val tmp = File(dir, configFile.name + ".tmp")
        tmp.writeText(
            WorkBuddyConfig.json(
                WorkBuddyConfig.Input(
                    apiKey = apiKey,
                    listen = "127.0.0.1:$port",
                    authDir = authDir.absolutePath,
                    stateFile = stateFile.absolutePath,
                    dns = dns,
                ),
            ),
        )
        Files.move(tmp.toPath(), configFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    /**
     * 升级清理：只保留国内版账号。国际版凭证（workbuddy.ai / codebuddy.ai 或 realm=global）
     * 移出 auths 目录到 blocked-auths 备份目录，服务不会再加载它们。
     */
    private fun pruneGlobalAuths(): Int {
        val files = authDir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return 0
        if (files.isEmpty()) return 0
        val backupDir = File(dir, "blocked-auths")
        var removed = 0
        files.forEach { f ->
            val raw = runCatching { readLimited(f.inputStream(), MAX_IMPORT_BYTES) }.getOrNull() ?: return@forEach
            if (!WorkBuddyAuthImport.isGlobalCredential(raw)) return@forEach
            backupDir.mkdirs()
            val target = File(backupDir, f.name)
            val moved = runCatching {
                Files.move(f.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }.isSuccess
            if (moved || runCatching { f.delete() }.getOrDefault(false)) removed++
        }
        return removed
    }

    /** 启动本机服务；已经在跑就直接返回。耗时操作，不要在主线程调。 */
    fun ensureStarted(): Result<Unit> = synchronized(this) {
        if (!binary.isFile) {
            return Result.failure(IllegalStateException("这台设备的架构不支持内置 WorkBuddy 服务"))
        }
        if (pruneGlobalAuths() > 0) {
            // 旧版本可能把国际版账号交给了服务；清掉后必须重启，避免池里还留着旧账号。
            stopServer()
            val waitUntil = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < waitUntil && healthy()) Thread.sleep(100)
            if (!isConfigured()) return Result.success(Unit)
        }
        val dns = dnsServers()
        if (healthy()) {
            if (!authorized()) {
                return Result.failure(IllegalStateException("本机 7863 端口被另一个 WorkBuddy 服务占用"))
            }
            if (readConfigDns() == dns) return Result.success(Unit)
            // 换过网络（Wi-Fi ↔ 流量）：旧进程还拿着上一个网络的 DNS，停掉后用新 DNS 重起。
            stopServer()
            val waitUntil = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < waitUntil && healthy()) Thread.sleep(100)
        }
        runCatching {
            writeConfig(apiKey(), dns)
            val pb = ProcessBuilder(binary.absolutePath, "-config", configFile.absolutePath)
                .directory(dir)
                .redirectErrorStream(true)
            pb.environment().apply {
                // Go 在 Android 上默认找不到系统 CA；把系统证书目录和 APEX 证书目录都给它。
                put("SSL_CERT_DIR", "/system/etc/security/cacerts:/apex/com.android.conscrypt/cacerts")
                put("HOME", dir.absolutePath)
                put("TMPDIR", dir.absolutePath)
                // 不让外部环境变量改掉监听地址或密钥。
                remove("WB2A_LISTEN")
                remove("WB2A_API_KEY")
                remove("WB2A_DNS")
            }
            val p = pb.start()
            process = p
            drainLogs(p)
            val deadline = System.currentTimeMillis() + START_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                if (healthy() && authorized()) return@runCatching
                if (!p.isAlive) break
                Thread.sleep(150)
            }
            if (!(healthy() && authorized())) {
                if (p.isAlive) p.destroy()
                val code = if (p.isAlive) null else runCatching { p.exitValue() }.getOrNull()
                val reason = if (code != null) "本机 WorkBuddy 服务启动失败（退出码 $code）" else "本机 WorkBuddy 服务启动超时"
                throw IllegalStateException(reason)
            }
        }.onFailure { Log.w(TAG, "cannot start workbuddy2api", it) }
    }

    /** 界面回到前台时在后台补一次启动，不阻塞主线程；正在启动时不重复拉起。 */
    fun ensureStartedAsync() {
        if (!isConfigured() || starting) return
        starting = true
        Thread({
            try {
                runCatching { ensureStarted() }
            } finally {
                starting = false
            }
        }, "wb2api-start").apply { isDaemon = true; start() }
    }

    /** 监听默认网络变化：Wi-Fi 与移动网络切换后重新检查 DNS，必要时重启本机服务。 */
    fun watchNetwork() {
        if (!networkWatched.compareAndSet(false, true)) return
        val cm = context.getSystemService(ConnectivityManager::class.java)
        if (cm == null) {
            networkWatched.set(false)
            return
        }
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    if (isConfigured()) ensureStartedAsync()
                }

                override fun onLinkPropertiesChanged(network: android.net.Network, linkProperties: android.net.LinkProperties) {
                    if (isConfigured()) ensureStartedAsync()
                }
            })
        }.onFailure {
            networkWatched.set(false)
            Log.w(TAG, "cannot watch network changes", it)
        }
    }

    /** 重启本机服务（导入凭证或账号变化后让服务重新加载 auths 目录）。 */
    @Synchronized
    fun restart(): Result<Unit> {
        if (healthy() && authorized()) {
            stopServer()
            val waitUntil = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < waitUntil && healthy()) Thread.sleep(100)
        }
        return ensureStarted()
    }

    /**
     * 从手机里选到的凭证文件导入账号：支持 workbuddy2api 的 auths 目录 .json（单个或数组）、
     * 扁平凭证和 cockpit 导出的 JSON 数组。导入后重启本机服务；不打印任何令牌。
     */
    suspend fun importCredentials(uris: List<Uri>): Result<WorkBuddyImport> = withContext(Dispatchers.IO) {
        runCatching {
            dir.mkdirs()
            authDir.mkdirs()
            val entries = LinkedHashMap<String, WorkBuddyAuthImport.Entry>()
            val skipped = mutableListOf<String>()
            uris.forEach { uri ->
                val name = uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { "文件" } ?: "文件"
                runCatching {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { readLimited(it, MAX_IMPORT_BYTES) }
                        ?: throw IllegalArgumentException("无法读取文件")
                    WorkBuddyAuthImport.parse(bytes, name)
                }.onSuccess { parsed ->
                    skipped += parsed.errors
                    parsed.entries.forEach { entries[it.uid] = it }
                }.onFailure { e ->
                    skipped += "$name：${e.message ?: "读取失败"}"
                }
            }
            if (entries.isEmpty()) {
                throw IllegalArgumentException(skipped.firstOrNull() ?: "没有可导入的凭证")
            }
            var imported = 0
            var updated = 0
            entries.values.forEach { e ->
                val target = File(authDir, "workbuddy-${e.uid}.json")
                val existed = target.isFile
                val tmp = File(authDir, target.name + ".tmp")
                tmp.writeText(e.json)
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                if (existed) updated++ else imported++
            }
            restart().getOrThrow()
            WorkBuddyImport(imported = imported, updated = updated, skipped = skipped)
        }
    }

    private fun readLimited(input: InputStream, max: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > max) throw IllegalArgumentException("文件过大")
        }
        return out.toByteArray()
    }

    /** 服务日志写到私有目录，方便排查；不往界面或聊天里贴。 */
    private fun drainLogs(p: Process) {
        Thread({
            runCatching {
                p.inputStream.bufferedReader().use { reader ->
                    logFile.outputStream().bufferedWriter().use { writer ->
                        reader.forEachLine { line ->
                            writer.write(line)
                            writer.newLine()
                            writer.flush()
                        }
                    }
                }
            }
        }, "wb2api-log").apply { isDaemon = true; start() }
    }

    /** 健康检查：/healthz 无论 200 还是 503 都带服务身份，认身份不认状态码。 */
    private fun healthy(): Boolean = runCatching {
        val conn = URL("http://127.0.0.1:$port/healthz").openConnection() as HttpURLConnection
        conn.connectTimeout = HEALTH_TIMEOUT_MS
        conn.readTimeout = HEALTH_TIMEOUT_MS
        val code = conn.responseCode
        val service = conn.getHeaderField("X-Service")
        val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.use { it.readText() }.orEmpty()
        conn.disconnect()
        service == SERVICE_NAME || body.contains("\"service\":\"$SERVICE_NAME\"")
    }.getOrDefault(false)

    /** 确认 7863 上跑的就是本 App 启动的那一个：用配置里的密钥调一次需要鉴权的接口。 */
    private fun authorized(): Boolean = runCatching {
        val key = readConfigKey() ?: return false
        val conn = URL("http://127.0.0.1:$port/panel/api/overview").openConnection() as HttpURLConnection
        conn.connectTimeout = HEALTH_TIMEOUT_MS
        conn.readTimeout = HEALTH_TIMEOUT_MS
        conn.setRequestProperty("Authorization", "Bearer $key")
        val code = conn.responseCode
        conn.disconnect()
        code in 200..299
    }.getOrDefault(false)

    /**
     * 把本机 WorkBuddy 服务接入言出的服务商列表：列出模型、保存为 OpenAI 兼容服务商。
     * 还没有账号或列不出模型时返回失败，不建空服务商。
     * [setMain] 为真时强制把这个服务商的首选模型设为主模型；否则仅在还没有主模型时自动设。
     */
    suspend fun sync(store: ProviderStore, setMain: Boolean = false): Result<WorkBuddySync> = withContext(Dispatchers.IO) {
        runCatching {
            ensureStarted().getOrThrow()
            val key = apiKey()
            val listed = when (val r = store.listModels(ProviderConfig.Kind.OpenAiCompat, baseUrl, key)) {
                is ModelListResult.Ok -> r.models
                is ModelListResult.Failed -> throw IllegalStateException("列模型失败：${r.message}")
            }.filter { !it.id.startsWith("global:") }
            if (listed.isEmpty()) throw IllegalStateException("还没有可用的国内版 WorkBuddy 账号，先在面板里登录")
            val caps = WorkBuddyConfig.defaultCapabilities()
            val provider = store.connect(
                name = WorkBuddyConfig.PROVIDER_NAME,
                kind = ProviderConfig.Kind.OpenAiCompat,
                baseUrl = baseUrl,
                apiKey = key,
                models = listed,
                capabilities = caps,
            )
            val options = ModelOptions.merge(listed, caps)
            val preferred = WorkBuddyConfig.pickMainModel(options)
            val mainId = store.roles.value.main
            val mainCfg = mainId?.let { id -> store.configs.value.firstOrNull { it.id == id } }
            // 升级前主模型可能是旧国际版模型（global:...）；同步到国内版模型后它已不存在，顺手换掉。
            val staleWorkBuddyMain = mainCfg != null && mainCfg.providerId == provider.id &&
                options.none { it.id == mainCfg.model }
            val shouldSet = setMain || mainCfg == null || staleWorkBuddyMain
            var mainSet = false
            if (shouldSet && preferred != null) {
                val option = options.firstOrNull { it.id == preferred }
                if (option != null) {
                    mainSet = store.use(ModelRole.Main, provider.id, preferred, option.capabilities)
                }
            }
            WorkBuddySync(provider = provider, modelCount = listed.size, preferredModel = preferred, mainSet = mainSet)
        }
    }

    companion object {
        private const val TAG = "MikaWorkBuddy"
        private const val BINARY_NAME = "libwb2api.so"
        private const val SERVICE_NAME = "workbuddy2api"
        private const val START_TIMEOUT_MS = 15_000L
        private const val HEALTH_TIMEOUT_MS = 800
        private const val MAX_IMPORT_BYTES = 5 * 1024 * 1024
    }
}

/** 一次凭证导入的结果；[skipped] 只放文件名/原因，不含任何令牌。 */
data class WorkBuddyImport(
    val imported: Int,
    val updated: Int,
    val skipped: List<String>,
) {
    fun summary(): String = buildString {
        append("已导入 $imported 个账号")
        if (updated > 0) append("，更新 $updated 个")
        if (skipped.isNotEmpty()) append("，跳过 ${skipped.size} 个（${skipped.first()}）")
    }
}

/** 一次同步的结果：服务商、模型数、首选模型，以及这次有没有把它设成主模型。 */
data class WorkBuddySync(
    val provider: Provider,
    val modelCount: Int,
    val preferredModel: String?,
    val mainSet: Boolean,
)

/** 纯函数部分，方便在 JVM 单测里验证配置和面板注入。 */
object WorkBuddyConfig {
    const val PORT = 7863
    const val PROVIDER_NAME = "WorkBuddy（本机）"

    /** 要显式关掉的定时任务开关（workbuddy2api 默认全开）。 */
    val SCHEDULE_FLAGS = listOf(
        "checkin_enabled", "growth_enabled", "travel_enabled", "activity_enabled",
        "blackcat_enabled", "keepalive_enabled", "balance_refresh_enabled", "task_sweep_enabled",
    )

    data class Input(
        val apiKey: String,
        val listen: String,
        val authDir: String,
        val stateFile: String,
        val dns: List<String>,
    )

    fun defaultCapabilities(): Capabilities = Capabilities(
        toolCalls = true,
        vision = false,
        contextTokens = 64_000,
        reasoning = false,
        promptCaching = PromptCaching.Implicit,
    )

    /** 首选主模型：优先 deepseek 家族里版本最新的，其次第一个可当主模型的。 */
    fun pickMainModel(options: List<ModelOption>): String? =
        ModelOptions.defaultMain(options, listOf("deepseek"))

    /** workbuddy2api 的配置：关掉所有定时任务和请求归档，避免在手机上后台耗电和落盘。 */
    fun json(input: Input): String =
        buildJsonObject {
            put("listen", input.listen)
            put("api_key", input.apiKey)
            put("auth_dir", input.authDir)
            put("state_file", input.stateFile)
            putJsonArray("dns_servers") { input.dns.forEach { add(JsonPrimitive(it)) } }
            putJsonObject("schedule") { SCHEDULE_FLAGS.forEach { put(it, false) } }
            putJsonObject("logging") {
                put("request_archive_enabled", false)
                put("request_client_info", false)
            }
            putJsonObject("global") { put("enabled", false) }
        }.toString()

    /**
     * 给面板首页注入一段脚本：先把访问密钥写进 localStorage，再把 window.open 改成当前页跳转。
     * 面板前端启动时读 wb2api.key；不改 window.open 的话，登录链接在 WebView 里点「打开」没反应。
     */
    fun injectPanelKey(html: String, apiKey: String): String {
        val quoted = JsonPrimitive(apiKey).toString()
        // WebView 里 vh 单位会算成 0（弹窗 max-height: 92vh 直接把弹窗压成一条线），
        // 这里用 innerHeight 算一个 --app-vh 像素值并覆盖用到 vh 的几条规则。
        val style = "<style>:root{--app-vh:8px}.dlg{max-height:calc(var(--app-vh) * 92) !important}" +
            ".shell{min-height:100% !important}.req-wrap{max-height:calc(var(--app-vh) * 70) !important}" +
            "#logBox{max-height:calc(var(--app-vh) * 60) !important}</style>"
        val script = "<script>(function(){try{localStorage.setItem('wb2api.key',$quoted);" +
            "window.open=function(u){if(u){location.href=u;}return null;};" +
            "function setVh(){var h=window.innerHeight||document.documentElement.clientHeight||800;" +
            "document.documentElement.style.setProperty('--app-vh',(h/100)+'px');}" +
            "setVh();addEventListener('resize',setVh);" +
            // 只要国内版账号：隐藏面板里的国际版选项和说明，强制选国内版。
            "function cnOnly(){try{" +
            "document.querySelectorAll('input[name=\"addRealm\"]').forEach(function(el){" +
            "if(el.value&&el.value.toLowerCase()==='global'){var lab=el.closest('label');if(lab){lab.remove();}else{el.remove();}}" +
            "else if(el.value==='cn'){el.checked=true;}});" +
            "document.querySelectorAll('.hint').forEach(function(el){" +
            "if(el.textContent&&el.textContent.indexOf('国际版')>=0){el.remove();}});" +
            "}catch(e){}}" +
            "if(document.readyState==='loading'){document.addEventListener('DOMContentLoaded',cnOnly);}else{cnOnly();}" +
            "}catch(e){}})();</script>"
        val head = style + script
        return if (html.contains("<head>")) html.replaceFirst("<head>", "<head>$head") else head + html
    }
}
