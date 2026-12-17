package com.wangzan101.mika.ui

import android.annotation.SuppressLint
import android.graphics.Color
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.wangzan101.mika.R
import com.wangzan101.mika.settings.AlldotSettings
import com.wangzan101.mika.ui.components.BarIconButton
import com.wangzan101.mika.ui.components.FooterNote
import com.wangzan101.mika.ui.components.PageBackground
import com.wangzan101.mika.ui.components.TopBar
import com.wangzan101.mika.ui.theme.MikaIcons

/**
 * 远程控制电脑：在 WebView 里打开电脑上 alldot 桥的聊天页。
 *
 * 这样做的好处是手机端和电脑端用的是同一套界面、同一份任务账本，
 * 派任务、看进度、回答请示、取消任务的功能天然一致，不用在手机上重做一遍。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun AlldotScreen(alldot: AlldotSettings, onBack: () -> Unit) {
    val url by alldot.url.collectAsState()
    // 页面自己能刷新：断网回来自动重连靠不上，手动一键重载最省事。
    var webView by remember { mutableStateOf<WebView?>(null) }

    PageBackground(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            TopBar(
                title = "电脑 alldot",
                left = MikaIcons.Back,
                onLeft = onBack,
                leftLabel = stringResource(R.string.back),
                subtitle = "远程派任务给电脑执行",
                right = {
                    BarIconButton(MikaIcons.Refresh, "重新加载", onClick = { webView?.reload() })
                },
            )
            val target = remember(url) { alldot.chatUrl() }
            if (target.isEmpty()) {
                FooterNote("还没配电脑地址。到「设置 → 电脑 alldot」填地址和桥令牌。")
                return@PageBackground
            }
            androidx.compose.ui.viewinterop.AndroidView(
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
                        setBackgroundColor(Color.TRANSPARENT)
                        webView = this
                        this.webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = false
                        }
                        this.webChromeClient = object : WebChromeClient() {}
                        loadUrl(target)
                    }
                },
                update = { view ->
                    if (view.url != target) view.loadUrl(target)
                },
                onRelease = { view ->
                    webView = null
                    view.destroy()
                },
            )
        }
    }
}
