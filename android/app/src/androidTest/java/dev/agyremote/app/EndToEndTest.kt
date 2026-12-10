package dev.agyremote.app

import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * 端到端：平板上的真实界面连真实的桥接（开发机上的 `agy acp`）。
 * 仅在传入连接参数时运行：
 *   -Pandroid.testInstrumentationRunnerArguments.agyHost=localhost
 *   -Pandroid.testInstrumentationRunnerArguments.agyPort=18766
 *   -Pandroid.testInstrumentationRunnerArguments.agyToken=<token>
 */
class EndToEndTest {
    @get:Rule
    val rule = createEmptyComposeRule()

    private fun tagStartsWith(prefix: String) = SemanticsMatcher("tag starts with $prefix") {
        SemanticsProperties.TestTag in it.config && it.config[SemanticsProperties.TestTag].startsWith(prefix)
    }

    @Test
    fun connectOpenNewSessionPromptApproveAndFinish() {
        val args = InstrumentationRegistry.getArguments()
        val host = args.getString("agyHost")
        val port = args.getString("agyPort")
        val token = args.getString("agyToken")
        assumeTrue("未提供 agyHost/agyPort/agyToken，跳过端到端", host != null && port != null && token != null)

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.getSharedPreferences("agy_remote", Context.MODE_PRIVATE).edit().clear().commit()
        ActivityScenario.launch(MainActivity::class.java).use {
            // 1. 填连接信息
            rule.onNodeWithTag("host").performTextInput(host!!)
            rule.onNodeWithTag("port").performTextReplacement(port!!)
            rule.onNodeWithTag("token").performTextInput(token!!)
            rule.onNodeWithTag("save").assertIsEnabled().performClick()

            // 2. 连上并列出会话
            rule.waitUntil(30_000) { rule.onAllNodes(tagStartsWith("session:")).fetchSemanticsNodes().isNotEmpty() }

            // 3. 新建会话
            rule.onNodeWithTag("new_session").performClick()
            rule.onNodeWithTag("new_session_cwd").performTextReplacement("/tmp/agy-m0")
            rule.onNodeWithTag("new_session_confirm").performClick()
            rule.waitUntil(15_000) { rule.onAllNodes(hasTestTag("chat_input")).fetchSemanticsNodes().isNotEmpty() }

            // 4. 发提示词
            rule.onNodeWithTag("chat_input").performTextInput(
                "Create a file named e2e_instrumented.txt in the current directory containing the single word android. Then reply done.",
            )
            rule.onNodeWithTag("send_button").assertIsEnabled().performClick()

            // 5. 等权限请求出现，确认带 diff，批准
            rule.waitUntil(120_000) { rule.onAllNodes(hasTestTag("permission_card")).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("diff").assertExists()
            rule.onNodeWithTag("permission_allow").performClick()

            // 6. 一轮结束：权限卡片消失，发送按钮回来
            rule.waitUntil(120_000) { rule.onAllNodes(hasTestTag("send_button")).fetchSemanticsNodes().isNotEmpty() }
            rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("permission_card")).fetchSemanticsNodes().isEmpty() }
            rule.onAllNodes(tagStartsWith("tool:")).fetchSemanticsNodes().let { check(it.isNotEmpty()) { "应当有工具调用卡片" } }
        }
    }
}
