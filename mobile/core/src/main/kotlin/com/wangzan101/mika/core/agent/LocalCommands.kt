package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.action.ActionExecutor
import com.wangzan101.mika.core.action.ActionOutcome
import com.wangzan101.mika.core.action.Origin
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.record.RunEvent
import com.wangzan101.mika.core.tool.ToolDispatcher
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.core.uistate.interfaces
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * 本地快捷命令:任务开始时、第一次问模型之前,只对能确定无疑的短句直接做,不调模型。
 * 只认窄模式:打开某个已装 App(名字唯一)、返回、向上/向下滚动、点击屏幕上唯一叫这个名字的控件。
 * 执行仍走同一个 [ActionExecutor](守卫、锁屏闸门、不可逆确认、账本照旧);认不出、找不到、被拦下或失败就返回 null,
 * 交还正常模型循环,不偷偷做也不假装做成。
 */
internal class LocalCommands(
    private val tools: ToolDispatcher,
    private val executor: ActionExecutor,
    private val installed: List<Pair<String, String>>,
    private val emit: (RunEvent) -> Unit,
    private val clock: () -> Long,
) {
    sealed interface Plan {
        data class Open(val packageName: String, val label: String) : Plan
        data object Back : Plan
        data class Scroll(val direction: String) : Plan
        data class TapText(val text: String) : Plan
    }

    private var seq = 0

    /** 跑一次本地快捷命令;成功返回最终回答,其余一律 null 交还模型。 */
    suspend fun run(task: String): TaskState.Succeeded? {
        if (tools.surface != "phone") return null
        val plan = parse(task, installed) ?: return null
        return try {
            when (plan) {
                is Plan.Open -> {
                    val tool = phoneTool(Verb.LaunchApp) ?: return null
                    val ok = perform(tool, buildJsonObject { put("package", plan.packageName) })
                    if (ok) TaskState.Succeeded("已打开「${plan.label}」。", verified = false, reviewed = false) else null
                }
                Plan.Back -> {
                    val tool = phoneTool(Verb.Back) ?: return null
                    val ok = perform(tool, JsonObject(emptyMap()))
                    if (ok) TaskState.Succeeded("已返回上一页。", verified = false, reviewed = false) else null
                }
                is Plan.Scroll -> {
                    val tool = phoneTool(Verb.Scroll) ?: return null
                    val ok = perform(tool, buildJsonObject { put("direction", plan.direction) })
                    if (ok) TaskState.Succeeded(
                        if (plan.direction == "down") "已向下滚动。" else "已向上滚动。", verified = false, reviewed = false,
                    ) else null
                }
                is Plan.TapText -> tapText(plan.text)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private fun phoneTool(verb: Verb): String? = tools.index.nameOf(verb, "phone")

    private suspend fun perform(tool: String, args: JsonObject): Boolean {
        val id = "local-${++seq}"
        emit(RunEvent.State(clock(), Origin.Local.policy.source, tool))
        val outcome = executor.run(Part.ToolCall(id, tool, args.toString()), Origin.Local)
        val exec = (outcome as? ActionOutcome.Ran)?.exec ?: return false
        return exec.content["ok"] == JsonPrimitive(true)
    }

    private suspend fun tapText(text: String): TaskState.Succeeded? {
        val dump = phoneTool(Verb.ListElements) ?: return null
        val tap = phoneTool(Verb.Tap) ?: return null
        val read = try {
            tools.executeRead(Part.ToolCall("local-read-${++seq}", dump, "{}"), 0)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        }
        val snapshotId = (read.content["snapshotId"] as? JsonPrimitive)?.contentOrNull ?: return null
        val snapshot = tools.interfaces.snapshotFor(
            tools.declared(dump),
            JsonObject(mapOf("snapshotId" to JsonPrimitive(snapshotId))),
        ) ?: return null
        if (snapshot.protected) return null
        val hits = snapshot.elements.filter { it.name.trim() == text && it.meaningful }
        if (hits.size != 1) return null
        val target = hits.single()
        val args = buildJsonObject {
            put("ref", target.ref)
            put("snapshotId", snapshot.snapshotId)
            put("target", text)
        }
        return if (perform(tap, args)) TaskState.Succeeded("已点击「$text」。", verified = false, reviewed = false) else null
    }

    companion object {
        private val BACK = Regex("""^(?:请|帮我|麻烦)?\s*(?:返回|返回上一页|后退|back)$""", RegexOption.IGNORE_CASE)
        private val SCROLL_DOWN = Regex("""^(?:请|帮我|麻烦)?\s*(?:向下滚动|往下滚|scroll\s+down)$""", RegexOption.IGNORE_CASE)
        private val SCROLL_UP = Regex("""^(?:请|帮我|麻烦)?\s*(?:向上滚动|往上滚|scroll\s+up)$""", RegexOption.IGNORE_CASE)
        private val OPEN = Regex("""^(?:请|帮我|麻烦)?\s*(?:打开|启动|开启|open)\s*(.+)$""", RegexOption.IGNORE_CASE)
        private val TAP = Regex("""^(?:请|帮我|麻烦)?\s*(?:点击|点一下|tap)\s*[「“"']?([^「」“”"']+?)[」”"']?$""", RegexOption.IGNORE_CASE)
        private val APP_SUFFIX = Regex("""(?:页面|界面|应用|软件|app|页)$""", RegexOption.IGNORE_CASE)
        private val PHONE_PREFIX = Regex("""^(?:这台?)?手机(?:上的?)?\s*""")
        private val APP_ALIASES = mapOf(
            "系统设置" to "设置",
            "手机设置" to "设置",
            "安卓设置" to "设置",
        )
        private val EDGE = charArrayOf('。', '.', '!', '！', '?', '？', ' ', '\n', '\t', '\r')

        /** 解析本地快捷命令;只认短句,认不出或 App 不唯一为 null。 */
        fun parse(task: String, installed: List<Pair<String, String>>): Plan? {
            val raw = task.trim().trimEnd(*EDGE)
            if (raw.isEmpty() || raw.length > 40 || raw.contains('\n')) return null
            if (BACK.matches(raw)) return Plan.Back
            if (SCROLL_DOWN.matches(raw)) return Plan.Scroll("down")
            if (SCROLL_UP.matches(raw)) return Plan.Scroll("up")
            TAP.matchEntire(raw)?.let { m ->
                val text = m.groupValues[1].trim()
                if (text.isNotEmpty() && text.length <= 30) return Plan.TapText(text)
            }
            OPEN.matchEntire(raw)?.let { m ->
                val name = m.groupValues[1].trim().trim('「', '」', '“', '”', '"', '\'')
                if (name.isEmpty() || name.length > 30) return null
                val app = resolveApp(name, installed) ?: return null
                return Plan.Open(app.first, app.second)
            }
            return null
        }

        /** 去掉口语后缀/前缀：设置页面→设置、手机上的设置→设置。只用于精确匹配前的规范化，不做包含匹配。 */
        private fun cleanAppQuery(name: String): String {
            var s = name.trim()
            while (true) {
                val before = s
                s = APP_SUFFIX.replace(s, "").trim()
                s = PHONE_PREFIX.replace(s, "").trim()
                if (s == before) break
            }
            return s
        }

        /** App 名字/包名/包名末段唯一命中才算;同名或多个都像时返回 null(交给模型看候选)。 */
        private fun resolveApp(asked: String, installed: List<Pair<String, String>>): Pair<String, String>? {
            if (installed.isEmpty()) return null
            fun norm(s: String) = s.trim().lowercase().replace(" ", "")
            val want = norm(asked)
            if (want.isEmpty()) return null
            val cleaned = cleanAppQuery(asked)
            val queries = buildList {
                add(want)
                val cleanNorm = norm(cleaned)
                if (cleanNorm.isNotEmpty() && cleanNorm != want) add(cleanNorm)
                val aliasNorm = APP_ALIASES[cleaned]?.let(::norm)
                if (aliasNorm != null && aliasNorm != cleanNorm && aliasNorm != want) add(aliasNorm)
            }
            for (query in queries) {
                val exactLabel = installed.filter { norm(it.second) == query }
                if (exactLabel.size == 1) return exactLabel.single()
                if (exactLabel.size > 1) return null
                val exactPackage = installed.filter { norm(it.first) == query }
                if (exactPackage.size == 1) return exactPackage.single()
                if (exactPackage.size > 1) return null
                val byTail = installed.filter { norm(it.first.substringAfterLast('.')) == query }
                if (byTail.size == 1) return byTail.single()
                if (byTail.size > 1) return null
            }
            return null
        }
    }
}
