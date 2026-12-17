package com.wangzan101.mika.ui

import com.wangzan101.mika.core.agent.FailKind
import com.wangzan101.mika.core.agent.GateReason
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.gate.ConfirmationRequest
import com.wangzan101.mika.core.risk.IrrevAction
import com.wangzan101.mika.settings.AlldotSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 把言出的原生聊天接到电脑上的 alldot：这里发出去的话不再在手机上跑，而是交给电脑执行；
 * 电脑的进度、审批、结果通过同一套聊天界面显示。
 *
 * 为什么这样接：电脑的上限比手机高（文件、浏览器、桌面程序、微信都能碰），而手机端
 * 没必要把这套工具再实现一遍。手机上留下的只有"开口说话"和"点同意"。
 *
 * 三条约定：
 * - 一次只跟一个电脑任务。电脑那边一次派一个活，手机上同时显示两个只会让人分不清。
 * - 状态来自电脑的进度卡（card 是电脑渲染好的几行字），不在这里猜任务内部细节。
 * - 轮询 2 秒一次，任务结束就停。
 */
class AlldotTaskEngine(
    private val scope: CoroutineScope,
    private val settings: AlldotSettings,
) {
    private val _state = MutableStateFlow<TaskState>(TaskState.Idle)
    val state: StateFlow<TaskState> = _state.asStateFlow()

    private val _shownTask = MutableStateFlow<Pair<String, TaskState>?>(null)
    val shownTask: StateFlow<Pair<String, TaskState>?> = _shownTask.asStateFlow()

    private val _activeConversations = MutableStateFlow<List<String>>(emptyList())
    val activeConversations: StateFlow<List<String>> = _activeConversations.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /** 对话编号 → 原话，切回旧对话时界面要显示"当时让它干的是什么"。 */
    private val goals = mutableMapOf<String, String>()

    private var taskId: String? = null
    private var conversation: String? = null
    private var pollJob: Job? = null

    /** 界面上的确认卡片用 Int 编号；电脑那边是字符串 id。这里维护对应关系。 */
    private val approvalIds = mutableMapOf<Int, String>()
    private var nextKey = 1

    fun runGoal(conversationId: String): String? = goals[conversationId]

    fun runState(conversationId: String): StateFlow<TaskState>? =
        if (conversationId == conversation) state else null

    val actions: TaskActions = object : TaskActions {
        override fun start(goal: String, conversationId: String) = submit(goal, conversationId)

        // 电脑侧没有"给正在跑的任务插话"的接口：把这句话当新任务交上去（电脑那边一次一个活，
        // 界面上是同一个对话，用户看到的是"我又交代了一句"）。
        override fun steer(conversationId: String, messageId: String, text: String) = submit(text, conversationId)

        override fun cancel() = cancelTask()
        override fun cancelIn(conversationId: String) = cancelTask()

        override fun resume() = resumeTask()
        override fun resumeIn(conversationId: String) = resumeTask()

        // 接管、交还、跳过、自己做完：这些是手机上本机 agent 的概念，电脑侧用审批代替。
        override fun takeOver() = Unit
        override fun handBack() = Unit
        override fun finishedMyself() = Unit
        override fun skip() = Unit

        override fun answer(text: String) = ask(text)

        override fun approve(key: Int) = decide(key, approved = true)
        override fun decline(key: Int) = decide(key, approved = false)

        override fun show(conversationId: String) {
            conversation?.let { if (it != conversationId && it.isNotEmpty()) Unit }
        }
    }

    // ── 动作 ────────────────────────────────────────────────────────────────

    private fun submit(goal: String, conversationId: String) {
        val text = goal.trim()
        if (text.isEmpty()) return
        goals[conversationId] = text
        conversation = conversationId
        _activeConversations.value = listOf(conversationId)
        _busy.value = true
        setState(TaskState.Running(step = 0, note = "已交给电脑，等它接活"))
        scope.launch(Dispatchers.IO) {
            val ws = workspaceOf(text)
            val body = buildJsonObject {
                put("intent", text)
                put("source", "mobile")
                // 电脑那边的 files 手要求任务声明里带工作区；原话里点名的盘符路径就当成工作区，
                // 不点名就留空（任务照建，工人会在 files 那一步说「没说往哪个文件夹做」）。
                if (ws !== null) putJsonObject("declared") { put("workspace", ws) }
            }.toString()
            val (code, raw) = http("POST", "/tasks", body)
            if (code in 200..299) {
                val id = jsonObject(raw)?.get("task_id")?.let { (it as? JsonPrimitive)?.content }
                if (id.isNullOrEmpty()) {
                    fail("电脑收下了任务但没给编号：${raw.take(160)}")
                    return@launch
                }
                taskId = id
                startPolling(id, conversationId)
            } else {
                fail(readError(raw) ?: "电脑没收下任务（HTTP $code）")
            }
        }
    }

    private fun cancelTask() {
        val id = taskId ?: return
        pollJob?.cancel()
        _busy.value = false
        scope.launch(Dispatchers.IO) {
            http("POST", "/tasks/$id/cancel", """{"reason":"手机上说取消"}""")
            setState(TaskState.Cancelled)
            clearActive()
        }
    }

    private fun resumeTask() {
        val id = taskId ?: return
        scope.launch(Dispatchers.IO) {
            val (code, raw) = http("POST", "/tasks/$id/resume", """{"reason":"手机上说继续"}""")
            if (code in 200..299) startPolling(id, conversation ?: "") else fail(readError(raw) ?: "继续失败（HTTP $code）")
        }
    }

    /** 纯提问：走电脑的对话通道，不建任务（和网页上问一句是一回事）。 */
    private fun ask(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        setState(TaskState.Running(step = 0, note = "问电脑…"))
        scope.launch(Dispatchers.IO) {
            val body = buildJsonObject {
                put("intent", t)
                put("via", "mobile")
            }.toString()
            val (code, raw) = http("POST", "/reply", body)
            val reply = jsonObject(raw)?.get("reply")?.let { (it as? JsonPrimitive)?.content }
            if (code in 200..299 && !reply.isNullOrBlank()) {
                setState(TaskState.Succeeded(answer = reply, reviewed = false))
            } else {
                fail(readError(raw) ?: "电脑没答上来（HTTP $code）")
            }
        }
    }

    private fun decide(key: Int, approved: Boolean) {
        val id = approvalIds[key] ?: return
        scope.launch(Dispatchers.IO) {
            val body = buildJsonObject { put("decision", if (approved) "approved" else "rejected") }.toString()
            val (code, raw) = http("POST", "/approvals/$id/decide", body)
            if (code !in 200..299) fail(readError(raw) ?: "答复没送到电脑（HTTP $code）")
        }
    }

    // ── 轮询 ────────────────────────────────────────────────────────────────

    private fun startPolling(id: String, conversationId: String) {
        pollJob?.cancel()
        pollJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val (code, raw) = http("GET", "/status?task_id=$id", null)
                if (code == 200) {
                    val finished = applyStatus(raw, conversationId)
                    if (finished) {
                        clearActive()
                        return@launch
                    }
                } else if (code == 404) {
                    fail(readError(raw) ?: "电脑上找不到这个任务了")
                    clearActive()
                    return@launch
                }
                delay(POLL_MS)
            }
        }
    }

    /** 把电脑的进度翻译成界面认识的状态；返回 true 表示任务已经结束。 */
    private fun applyStatus(raw: String, conversationId: String): Boolean {
        val root = jsonObject(raw) ?: return false
        val task = root["task"] as? JsonObject
        val stateName = (task?.get("state") as? JsonPrimitive)?.content
        val label = (task?.get("stateLabel") as? JsonPrimitive)?.content.orEmpty()
        val card = (task?.get("card") as? JsonPrimitive)?.content.orEmpty()
        val note = card.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.take(3).joinToString(" · ")
        val taskKey = taskId

        // 有待批的审批就先进"等你点"，别的状态都往后放。
        val approval = (root["approvals"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?.firstOrNull { (it["task_id"] as? JsonPrimitive)?.content == taskKey }
        if (approval != null) {
            val id = (approval["id"] as? JsonPrimitive)?.content.orEmpty()
            val title = (approval["title"] as? JsonPrimitive)?.content.orEmpty()
            val tier = (approval["tier"] as? JsonPrimitive)?.content.orEmpty()
            val key = approvalIds.entries.firstOrNull { it.value == id }?.key ?: nextKey++.also { approvalIds[it] = id }
            setState(
                TaskState.WaitingConfirmation(
                    ConfirmationRequest(
                        action = IrrevAction.other,
                        target = title.ifEmpty { "电脑上的一步操作" },
                        content = "第 $tier 档：$title",
                        amount = null,
                        app = "电脑",
                    ),
                ),
            )
            return false
        }

        return when (stateName) {
            "queued" -> {
                setState(TaskState.Held(GateReason.queued(label.ifEmpty { "电脑上排队中" })))
                false
            }
            "running" -> {
                setState(TaskState.Running(step = 0, note = note.ifEmpty { label.ifEmpty { "电脑上执行中" } }))
                false
            }
            "awaiting_approval" -> {
                setState(TaskState.Running(step = 0, note = note.ifEmpty { "等你批准" }))
                false
            }
            "paused" -> {
                setState(TaskState.Held(GateReason(code = "paused", why = note, resumable = true, needsYou = true)))
                false
            }
            "done" -> {
                setState(TaskState.Succeeded(answer = card.ifEmpty { "做完了" }, reviewed = false))
                true
            }
            "failed" -> {
                setState(TaskState.Failed(card.ifEmpty { "没做成" }, FailKind.GaveUp))
                true
            }
            "cancelled" -> {
                setState(TaskState.Cancelled)
                true
            }
            else -> false
        }
    }

    private fun clearActive() {
        _busy.value = false
        _activeConversations.value = emptyList()
        conversation?.let { c -> _shownTask.value = c to _state.value }
    }

    private fun setState(next: TaskState) {
        _state.value = next
        conversation?.let { _shownTask.value = it to next }
    }

    private fun fail(message: String) {
        _busy.value = false
        setState(TaskState.Failed(message, FailKind.Environment))
    }

    // ── HTTP ────────────────────────────────────────────────────────────────

    private fun http(method: String, path: String, body: String?): Pair<Int, String> {
        val base = settings.url.value.trimEnd('/')
        val token = settings.token()
        if (base.isEmpty() || token.isEmpty()) return 0 to """{"message":"还没配电脑地址或令牌"}"""
        var conn: HttpURLConnection? = null
        return try {
            // 走桥的 /bridge/*：它转给网关的 /dot/bridge/v1/*。手机只需要桥 token，
            // 不用再配网关那一层（relay 暴露的就是这台桥，见 build/dot-core/src/bridge/server.ts）。
            conn = (URL("$base/bridge$path").openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 8000
                readTimeout = 30000
                setRequestProperty("x-dot-bridge-token", token)
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }
            if (body != null) {
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            code to text
        } catch (e: Exception) {
            // 连不上、超时、证书问题都归到这里：界面要写人话，不要把异常类名丢给用户。
            -1 to """{"message":"${e.javaClass.simpleName}: ${e.message?.take(120) ?: ""}"}"""
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun jsonObject(text: String): JsonObject? =
        runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()

    /**
     * 从原话里认出路劲：`D:/tmp/x` 这种盘符绝对路径。
     * 有扩展名（`.../a.txt`）就取所在目录，没有就当目录。
     * 电脑那边的 files 手只认「工作区内的相对路径」，不给工作区它就直接拒。
     */
    private fun workspaceOf(text: String): String? {
        val hit = Regex("([A-Za-z]:[\\\\/][^\\s\"'，。；、]+)").find(text)?.groupValues?.get(1) ?: return null
        val looksLikeFile = Regex("\\.[A-Za-z0-9]{1,8}$").containsMatchIn(hit)
        return if (!looksLikeFile) hit else hit.replace(Regex("[\\\\/][^\\\\/]+$"), "")
    }

    private fun readError(raw: String): String? =
        (jsonObject(raw)?.get("message") as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }

    companion object {
        private const val POLL_MS = 2000L
    }
}
