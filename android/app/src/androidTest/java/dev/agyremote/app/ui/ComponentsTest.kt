package dev.agyremote.app.ui

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import dev.agyremote.app.client.ConnectionConfig
import dev.agyremote.app.protocol.PermissionOption
import dev.agyremote.app.protocol.PermissionRequest
import dev.agyremote.app.protocol.SessionUpdate
import dev.agyremote.app.protocol.ToolContent
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Rule
import org.junit.Test

class ComponentsTest {
    @get:Rule
    val rule = createComposeRule()

    private val editRequest = PermissionRequest(
        rpcId = JsonPrimitive("1"),
        sessionId = "s",
        toolCall = SessionUpdate.ToolCall(
            id = "c1",
            title = "File notes.txt",
            kind = "edit",
            status = "pending",
            content = listOf(ToolContent.Diff("/tmp/notes.txt", "beta", "BETA")),
        ),
        options = listOf(PermissionOption("allow", "Allow", "allow_once"), PermissionOption("deny", "Deny", "reject_once")),
    )

    @Test
    fun permissionCardShowsTheDiffAndReportsTheChosenOption() {
        var picked: String? = null
        rule.setContent { AgyTheme { PermissionCard(editRequest, { _, option -> picked = option.id }) } }

        rule.onNodeWithTag("permission_card").assertExists()
        rule.onNodeWithTag("diff").assertExists()
        rule.onNodeWithText("需要批准 · 编辑").assertExists()

        rule.onNodeWithTag("permission_deny").performClick()
        assertEquals("deny", picked)
        rule.onNodeWithTag("permission_allow").performClick()
        assertEquals("allow", picked)
    }

    @Test
    fun settingsRejectsHostsOutsideThePolicyAndEnablesSaveForValidInput() {
        var saved: ConnectionConfig? = null
        rule.setContent { AgyTheme { SettingsScreen(initial = null, onSave = { saved = it }, onCancel = null, onForget = null) } }

        rule.onNodeWithTag("save").assertIsNotEnabled()
        rule.onNodeWithTag("host").performTextInput("example.com")
        rule.onNodeWithTag("token").performTextInput("secret")
        rule.onNodeWithText("只允许 100.64.0.0/10、*.ts.net 或 localhost").assertExists()
        rule.onNodeWithTag("save").assertIsNotEnabled()
        assertNull(saved)
    }

    @Test
    fun permissionButtonsAreDisabledWhileNotConnected() {
        var picked: String? = null
        rule.setContent { AgyTheme { PermissionCard(editRequest, { _, option -> picked = option.id }, enabled = false) } }
        rule.onNodeWithTag("permission_allow").assertIsNotEnabled()
        rule.onNodeWithTag("permission_deny").assertIsNotEnabled()
        assertNull(picked)
    }

    @Test
    fun settingsShowsWhyTheTokenCouldNotBeSaved() {
        rule.setContent {
            AgyTheme {
                SettingsScreen(initial = null, onSave = {}, onCancel = null, onForget = null, error = "无法安全保存 token：Keystore 不可用")
            }
        }
        rule.onNodeWithTag("save_error").assertExists()
        rule.onNodeWithText("无法安全保存 token：Keystore 不可用").assertExists()
    }

    @Test
    fun settingsAcceptsATailnetHostAndReturnsTheConfig() {
        var saved: ConnectionConfig? = null
        rule.setContent { AgyTheme { SettingsScreen(initial = null, onSave = { saved = it }, onCancel = null, onForget = null) } }

        rule.onNodeWithTag("host").performTextInput("100.100.34.127")
        rule.onNodeWithTag("token").performTextInput("secret")
        rule.onNodeWithTag("save").assertIsEnabled().performClick()
        assertEquals(ConnectionConfig("100.100.34.127", 8765, "secret"), saved)
    }
}
