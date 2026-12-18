package com.wangzan101.mika.settings

import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.ListedModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.ModelRole
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import javax.crypto.KeyGenerator

/** 手机任务默认不思考:模型声明会思考、用户没设档位时发 reasoning_effort=none;用户设了就用用户的。 */
class NoThinkingProviderTest {
    @get:Rule val tmp = TemporaryFolder()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private class Captured { val setups = mutableListOf<ClientSetup>() }

    private fun store(c: Captured): ProviderStore = ProviderStore(tmp.root, AesGcmKeyCipher { key }) { cfg, _, _, setup ->
        c.setups += setup
        object : ChatModel {
            override val capabilities = cfg.capabilities
            override val name = cfg.model
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply =
                ModelReply(listOf(Part.Text("ok")), StopReason.EndTurn, null)
        }
    }

    private fun caps(reasoning: Boolean) = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = reasoning)

    private fun connected(s: ProviderStore, reasoning: Boolean = true, efforts: List<String>? = null): Provider {
        val p = s.connect("WorkBuddy", ProviderConfig.Kind.OpenAiCompat, "http://127.0.0.1:7863/v1", null,
            listOf(ListedModel("cn:m", reasoning = reasoning, reasoningEfforts = efforts)))
        assertTrue(s.use(ModelRole.Main, p.id, "cn:m", caps(reasoning)))
        return p
    }

    @Test fun noThinkingSendsNoneForReasoningModel() {
        val c = Captured(); val s = store(c); connected(s)
        s.modelFor(ModelRole.Main, noThinking = true)
        assertEquals("none", c.setups.last().reasoningEffort)
    }

    @Test fun defaultLeavesReasoningUnset() {
        val c = Captured(); val s = store(c); connected(s)
        s.modelFor(ModelRole.Main)
        assertNull(c.setups.last().reasoningEffort)
    }

    @Test fun nonReasoningModelIgnoresNoThinking() {
        val c = Captured(); val s = store(c); connected(s, reasoning = false)
        s.modelFor(ModelRole.Main, noThinking = true)
        assertNull(c.setups.last().reasoningEffort)
    }

    @Test fun userEffortWinsOverNoThinking() {
        val c = Captured(); val s = store(c); connected(s, efforts = listOf("none", "low", "high"))
        assertTrue(s.setReasoningEffort(ModelRole.Main, "high"))
        s.modelFor(ModelRole.Main, noThinking = true)
        assertEquals("high", c.setups.last().reasoningEffort)
    }

    @Test fun nonOpenAiCompatKindDoesNotGetNone() {
        val c = Captured(); val s = store(c)
        val p = s.connect("Anthropic", ProviderConfig.Kind.Anthropic, "https://api.anthropic.test", null, listOf(ListedModel("claude")))
        assertTrue(s.use(ModelRole.Main, p.id, "claude", caps(true)))
        s.modelFor(ModelRole.Main, noThinking = true)
        assertNull(c.setups.last().reasoningEffort)
    }
}
