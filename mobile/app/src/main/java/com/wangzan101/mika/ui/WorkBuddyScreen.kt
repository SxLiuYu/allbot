package com.wangzan101.mika.ui

import android.annotation.SuppressLint
import android.graphics.Color
import android.net.Uri
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.settings.WorkBuddyConfig
import com.wangzan101.mika.settings.WorkBuddyLocal
import com.wangzan101.mika.ui.components.BarIconButton
import com.wangzan101.mika.ui.components.FooterNote
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.GroupLabel
import com.wangzan101.mika.ui.components.PageBackground
import com.wangzan101.mika.ui.components.PageScaffold
import com.wangzan101.mika.ui.components.TopBar
import com.wangzan101.mika.ui.theme.MikaIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL

/** WorkBuddy 设置页的状态。 */
private sealed interface WbUiState {
    data object Loading : WbUiState
    data class Ready(val accounts: Int) : WbUiState
    data class Failed(val message: String) : WbUiState
}

/**
 * 设置 › WorkBuddy 模型：本机 WorkBuddy 反代的入口。
 * 进入时拉起内置服务；已经登录过账号就自动把模型同步成言出的服务商。
 * 登录和账号管理都在 [WorkBuddyPanelScreen] 里，用 workbuddy2api 自己的面板完成。
 */
@Composable
fun WorkBuddyScreen(app: MikaApp, onBack: () -> Unit, onOpenPanel: () -> Unit, onOpenModels: () -> Unit = {}) {
    val wb = app.workBuddy
    val providers by app.providers.providers.collectAsState()
    val roles by app.providers.roles.collectAsState()
    val configs by app.providers.configs.collectAsState()
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<WbUiState>(WbUiState.Loading) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    suspend fun refresh(sync: Boolean, forceMain: Boolean = false) {
        busy = true
        message = null
        state = WbUiState.Loading
        try {
            val started = withContext(Dispatchers.IO) { wb.ensureStarted() }
            if (started.isFailure) {
                state = WbUiState.Failed(started.exceptionOrNull()?.message ?: "本机 WorkBuddy 服务启动失败")
                return
            }
            val accounts = withContext(Dispatchers.IO) { wb.accountCount() }
            if (accounts == 0) {
                // 没有国内版账号了：旧的 WorkBuddy 服务商（可能残留国际版模型）一并清掉，避免主模型指向不可用的服务。
                val stale = app.providers.providers.value.firstOrNull { it.name == WorkBuddyConfig.PROVIDER_NAME }
                if (stale != null) withContext(Dispatchers.IO) { app.providers.removeProvider(stale.id) }
            }
            if (sync && accounts > 0) {
                val r = wb.sync(app.providers, forceMain)
                r.onSuccess { s ->
                    message = if (s.mainSet) {
                        "已接入 ${s.modelCount} 个模型，并把 ${s.preferredModel ?: "首选模型"} 设为主模型"
                    } else {
                        "已接入 ${s.modelCount} 个模型"
                    }
                }
                r.onFailure { message = it.message ?: "同步模型失败" }
            }
            state = WbUiState.Ready(accounts)
        } finally {
            busy = false
        }
    }

    LaunchedEffect(Unit) { refresh(sync = true) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            val r = wb.importCredentials(uris)
            val summary = r.fold(onSuccess = { it.summary() }, onFailure = { it.message ?: "导入失败" })
            val ok = r.getOrNull()
            if (ok != null && ok.imported + ok.updated > 0) {
                refresh(sync = true)
                message = listOfNotNull(summary, message).joinToString("；")
            } else {
                message = summary
                busy = false
            }
        }
    }

    val wbProvider = providers.firstOrNull { it.name == WorkBuddyConfig.PROVIDER_NAME }
    val mainCfg = roles.main?.let { id -> configs.firstOrNull { it.id == id } }
    val mainIsWb = wbProvider != null && mainCfg?.providerId == wbProvider.id

    PageScaffold("WorkBuddy 模型", onBack) {
        Column(Modifier.fillMaxWidth()) {
            when (val s = state) {
                WbUiState.Loading -> {
                    GroupLabel("本机模型服务")
                    GroupCard {
                        Text("正在启动本机 WorkBuddy 服务…", Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
                    }
                }
                is WbUiState.Failed -> {
                    GroupLabel("本机模型服务")
                    GroupCard {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("启动失败", style = MaterialTheme.typography.titleSmall)
                            Text(s.message, style = MaterialTheme.typography.bodySmall)
                            Text(
                                "这台设备可能缺少对应架构的内置程序，或者本机端口被占用。",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
                is WbUiState.Ready -> {
                    GroupLabel("本机模型服务")
                    GroupCard {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("运行中（只监听本机 127.0.0.1:${wb.port}）", style = MaterialTheme.typography.titleSmall)
                            Text("已登录账号：${s.accounts} 个", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                when {
                                    wbProvider == null -> "模型：还没有接入（登录账号后会自动同步）"
                                    else -> "模型：${wbProvider.models?.size ?: 0} 个"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                if (mainIsWb) "当前主模型：${mainCfg?.model.orEmpty()}" else "当前主模型：未使用 WorkBuddy",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                }
            }

            GroupLabel("登录与同步")
            GroupCard {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "1. 打开面板，点右上角「添加账号」，选国内版（CN）。\n" +
                            "2. 点「打开」跳到浏览器完成 WorkBuddy 登录，登录成功后面板会自动把账号加入池中。\n" +
                            "3. 回到这一页，模型会自动同步成言出的服务商；也可以手动点「同步模型」。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Button(
                        onClick = onOpenPanel,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy && state is WbUiState.Ready,
                    ) { Text("打开 WorkBuddy 面板（登录 / 管理账号）") }
                    OutlinedButton(
                        onClick = { picker.launch(arrayOf("*/*")) },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy && state is WbUiState.Ready,
                    ) { Text("导入已有凭证文件") }
                    Text(
                        "只支持国内版账号。可导入 workbuddy2api 的 auths/*.json（可多选）或 cockpit 导出的 JSON；国际版凭证会被拒绝，导入后会重启本机服务并同步模型。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(
                        onClick = { scope.launch { refresh(sync = true) } },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy,
                    ) { Text("同步模型") }
                    if (wbProvider != null && !mainIsWb) {
                        OutlinedButton(
                            onClick = { scope.launch { refresh(sync = true, forceMain = true) } },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !busy,
                        ) { Text("把 WorkBuddy 设为默认模型") }
                    }
                    if (wbProvider != null) {
                        OutlinedButton(
                            onClick = onOpenModels,
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !busy,
                        ) { Text("查看 / 切换 WorkBuddy 模型") }
                    }
                }
            }
            FooterNote(
                "WorkBuddy 账号和令牌只保存在手机 App 私有目录；本机模型服务只监听 127.0.0.1，不对局域网或公网开放。",
            )
            FooterNote(
                "本机服务使用 workbuddy2api（MIT 许可），源码与许可证见「关于 › 开源许可」。",
            )
        }
    }
}

/**
 * WorkBuddy 管理面板：在 WebView 里打开 workbuddy2api 自带的 /panel/。
 * 面板要求把访问密钥存在 localStorage 的 wb2api.key；这里在首页 HTML 加载时注入脚本写进去，
 * 用户不用知道也不需要手输密钥。登录链接跳到系统浏览器，登录完成后面板自己轮询把账号加入池中。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WorkBuddyPanelScreen(workBuddy: WorkBuddyLocal, onBack: () -> Unit) {
    val context = LocalContext.current
    var ready by remember { mutableStateOf(false) }
    var startError by remember { mutableStateOf<String?>(null) }
    var webView by remember { mutableStateOf<WebView?>(null) }

    LaunchedEffect(Unit) {
        val r = withContext(Dispatchers.IO) { workBuddy.ensureStarted() }
        if (r.isSuccess) ready = true else startError = r.exceptionOrNull()?.message ?: "本机 WorkBuddy 服务启动失败"
    }

    PageBackground(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            TopBar(
                title = "WorkBuddy 面板",
                left = MikaIcons.Back,
                onLeft = onBack,
                leftLabel = stringResource(R.string.back),
                subtitle = "登录账号、查看模型和余额",
                right = { BarIconButton(MikaIcons.Refresh, "重新加载", onClick = { webView?.reload() }) },
            )
            when {
                startError != null -> FooterNote(startError.orEmpty())
                !ready -> FooterNote("正在启动本机 WorkBuddy 服务…")
                else -> {
                    val target = workBuddy.panelUrl
                    AndroidView(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                val ws = settings
                                ws.javaScriptEnabled = true
                                ws.domStorageEnabled = true
                                ws.databaseEnabled = true
                                ws.cacheMode = WebSettings.LOAD_NO_CACHE
                                ws.mediaPlaybackRequiresUserGesture = false
                                ws.setSupportZoom(true)
                                ws.builtInZoomControls = true
                                ws.displayZoomControls = false
                                ws.useWideViewPort = true
                                ws.loadWithOverviewMode = true
                                ws.javaScriptCanOpenWindowsAutomatically = false
                                setBackgroundColor(Color.TRANSPARENT)
                                webView = this
                                this.webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                        val uri = request?.url ?: return false
                                        if (uri.host == "127.0.0.1" && uri.port == workBuddy.port) return false
                                        if (uri.scheme == "http" || uri.scheme == "https") {
                                            openInBrowser(context, uri.toString())
                                            return true
                                        }
                                        return false
                                    }

                                    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                                        val uri = request?.url ?: return null
                                        if (request.method != "GET" || uri.host != "127.0.0.1" || uri.port != workBuddy.port) return null
                                        if (uri.path != "/panel/" && uri.path != "/panel/index.html") return null
                                        return runCatching {
                                            val conn = URL(target).openConnection() as HttpURLConnection
                                            conn.connectTimeout = 3000
                                            conn.readTimeout = 5000
                                            val code = conn.responseCode
                                            val html = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                                            conn.disconnect()
                                            if (code !in 200..299) return@runCatching null
                                            val injected = WorkBuddyConfig.injectPanelKey(html, workBuddy.apiKey())
                                            WebResourceResponse(
                                                "text/html", "utf-8", 200, "OK",
                                                mapOf("Cache-Control" to "no-store"),
                                                ByteArrayInputStream(injected.toByteArray(Charsets.UTF_8)),
                                            )
                                        }.getOrNull()
                                    }
                                }
                                this.webChromeClient = object : WebChromeClient() {}
                                loadUrl(target)
                            }
                        },
                        update = { view -> if (view.url == null) view.loadUrl(target) },
                        onRelease = { view ->
                            webView = null
                            view.destroy()
                        },
                    )
                }
            }
        }
    }
}
