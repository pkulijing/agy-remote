package dev.agyremote.app.session

import dev.agyremote.app.Fixtures
import dev.agyremote.app.protocol.Acp
import dev.agyremote.app.protocol.RpcMessage
import dev.agyremote.app.protocol.SessionUpdate
import dev.agyremote.app.protocol.ToolContent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonPrimitive

/** 把抓到的真实流量逐帧喂给 reducer，核对界面状态。 */
class SessionReducerTest {
    private fun replay(
        name: String,
        until: (RpcMessage) -> Boolean = { false },
        from: SessionState = SessionState(),
    ): SessionState {
        var s = from
        for (rec in Fixtures.incoming(name)) {
            val m = RpcMessage.classify(rec.msg!!)
            s = apply(s, m)
            if (until(m)) break
        }
        return s
    }

    private fun apply(s: SessionState, m: RpcMessage): SessionState = when (m) {
        is RpcMessage.Notification ->
            if (m.method == "session/update") {
                Acp.parseUpdate(m.params)?.let { SessionReducer.onUpdate(s, it.second) } ?: s
            } else {
                s
            }
        is RpcMessage.Request ->
            Acp.parsePermissionRequest(m)?.let { SessionReducer.onPermissionRequest(s, it) } ?: s
        is RpcMessage.Response -> Acp.stopReason(m)?.let { SessionReducer.onPromptFinished(s, it) } ?: s
    }

    @Test
    fun streamsAgentTextByCoalescingChunks() {
        val s = replay("read_file")
        val texts = s.items.filterIsInstance<ChatItem.AgentMessage>()
        assertTrue(texts.isNotEmpty())
        assertTrue(texts.last().text.isNotBlank())
        // 连续的文本分片合并成一条，不是一片一条
        val consecutive = s.items.zipWithNext().count { (a, b) -> a is ChatItem.AgentMessage && b is ChatItem.AgentMessage }
        assertEquals(0, consecutive)
    }

    @Test
    fun editFixtureShowsPendingPermissionWithDiffThenClearsIt() {
        val atRequest = replay("edit_existing_file", until = { it is RpcMessage.Request })
        assertEquals(1, atRequest.pendingPermissions.size)
        val pending = atRequest.pendingPermissions.single()
        assertEquals(listOf(ToolContent.Diff("/tmp/agy-m0/notes.txt", "beta", "BETA")), pending.toolCall.content)

        val end = replay("edit_existing_file")
        assertTrue(end.pendingPermissions.isEmpty(), "工具状态离开 pending 后，权限卡片应消失")
        val edit = end.items.filterIsInstance<ChatItem.Tool>().single { it.call.kind == "edit" }
        assertEquals("completed", edit.call.status)
        // 完成后的 diff 是整份文件的前后对比
        assertEquals(
            listOf(ToolContent.Diff("/tmp/agy-m0/notes.txt", "alpha\nbeta\ngamma\n", "alpha\nBETA\ngamma\n")),
            edit.call.content,
        )
    }

    @Test
    fun toolCallUpdatesMergeIntoOneItemById() {
        val s = replay("edit_existing_file")
        val tools = s.items.filterIsInstance<ChatItem.Tool>()
        assertEquals(tools.map { it.call.id }.distinct().size, tools.size)
        // 读文件与改文件是两个不同的工具调用
        assertEquals(setOf("read", "edit"), tools.map { it.call.kind }.toSet())
    }

    @Test
    fun shellCommandKeepsRawOutput() {
        val s = replay("run_shell_command")
        val exec = s.items.filterIsInstance<ChatItem.Tool>().single { it.call.kind == "execute" }
        assertEquals("completed", exec.call.status)
        assertEquals("ls -la", exec.call.title)
        assertNotNull(exec.call.rawOutput)
        assertTrue(exec.call.rawOutput.toString().contains("Command exited with code 0"))
    }

    @Test
    fun deniedToolEndsFailedAndPermissionIsCleared() {
        val s = replay("deny_permission")
        val tool = s.items.filterIsInstance<ChatItem.Tool>().single()
        assertEquals("failed", tool.call.status)
        assertTrue(s.pendingPermissions.isEmpty())
    }

    @Test
    fun cancelledPromptRecordsStopReasonAndStopsBeingBusy() {
        var s = SessionReducer.onPromptStarted(SessionState(), "sleep please")
        assertTrue(s.busy)
        s = replay("cancel_during_command", from = s)
        assertFalse(s.busy)
        assertEquals("cancelled", s.lastStopReason)
    }

    @Test
    fun promptStartedEchoesUserMessageLocally() {
        val s = SessionReducer.onPromptStarted(SessionState(), "hello")
        assertEquals(ChatItem.UserMessage("hello"), s.items.single())
        assertTrue(s.busy)
        assertNull(s.lastStopReason)
    }

    @Test
    fun titleAndUsageAreTracked() {
        val s = replay("edit_existing_file")
        assertNotNull(s.title)
        assertNotNull(s.usage)
        assertTrue(s.usage.used > 0)
    }

    @Test
    fun loadReplayRebuildsHistoryIncludingUserMessage() {
        // session_list_and_load 夹具的后半段是 session/load 回放的历史
        val s = replay("session_list_and_load")
        assertIs<ChatItem.UserMessage>(s.items.first())
        assertTrue(s.items.any { it is ChatItem.Tool })
        assertTrue(s.items.any { it is ChatItem.AgentMessage })
    }

    @Test
    fun answeringPermissionLocallyRemovesItImmediately() {
        val atRequest = replay("edit_existing_file", until = { it is RpcMessage.Request })
        val rpcId = atRequest.pendingPermissions.single().rpcId
        val s = SessionReducer.onPermissionAnswered(atRequest, rpcId)
        assertTrue(s.pendingPermissions.isEmpty())
    }

    @Test
    fun unknownUpdatesAreKeptForDebuggingButDoNotBreakState() {
        val s = SessionReducer.onUpdate(SessionState(), SessionUpdate.Unknown("brand_new", kotlinx.serialization.json.JsonObject(mapOf("x" to JsonPrimitive(1)))))
        assertEquals(1, s.unknownUpdates.size)
        assertTrue(s.items.isEmpty())
    }
}
