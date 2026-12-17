package com.wangzan101.mika.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.R
import com.wangzan101.mika.settings.AlldotSettings
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.GroupLabel
import com.wangzan101.mika.ui.components.PageScaffold
import com.wangzan101.mika.ui.components.TopBar
import com.wangzan101.mika.ui.theme.MikaIcons

/**
 * 电脑 alldot 的连接设置：填桥地址和令牌，然后打开远程控制页。
 * 令牌加密存，跟服务商 Key 一个待遇。
 */
@Composable
fun AlldotSettingsScreen(settings: AlldotSettings, onBack: () -> Unit, onConnect: () -> Unit) {
    val currentUrl by settings.url.collectAsState()
    val engineOn by settings.engine.collectAsState()
    var url by remember { mutableStateOf(currentUrl) }
    var token by remember { mutableStateOf("") }
    var tokenLoaded by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { token = settings.token(); tokenLoaded = true }

    PageScaffold(title = "电脑 alldot", onBack = onBack) {
        GroupLabel("连接电脑")
        GroupCard {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    url, { url = it },
                    label = { Text("桥地址") },
                    supportingText = { Text("局域网填 http://电脑IP:8799，公网用域名") },
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                )
                OutlinedTextField(
                    token, { token = it },
                    label = { Text("桥令牌") },
                    supportingText = { Text("电脑上 C:/Users/1/.allbot/dot/bridge-token 里的那串") },
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                    enabled = tokenLoaded,
                )
                Button(
                    onClick = {
                        settings.setUrl(url)
                        settings.setToken(token)
                        onConnect()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = url.isNotBlank(),
                ) { Text("保存并连接") }
                Text(
                    "连接后手机看到的就是电脑端同一套聊天界面，可以派任务、看进度、回答请示、取消任务。",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        GroupLabel("任务在哪执行")
        GroupCard {
            Row(
                Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("任务交给电脑执行")
                    Text(
                        "开着：话还在这里发，活在电脑上干，手机只看进度、点同意。关着：老样子，本机 agent 跑。改完要重开 App 才生效。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Switch(checked = engineOn, onCheckedChange = { settings.setEngine(it) })
            }
        }
    }
}
