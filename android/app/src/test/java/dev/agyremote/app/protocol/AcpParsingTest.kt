package dev.agyremote.app.protocol

import dev.agyremote.app.Fixtures
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

class AcpParsingTest {
    private fun params(s: String): JsonObject = Json.parseToJsonElement(s).jsonObject

    @Test
    fun parsesAgentMessageChunk() {
        val (sid, u) = Acp.parseUpdate(
            params("""{"sessionId":"s1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"hi"}}}"""),
        )!!
        assertEquals("s1", sid)
        assertEquals(SessionUpdate.AgentText("hi"), u)
    }

    @Test
    fun parsesThoughtAndUserChunks() {
        val t = Acp.parseUpdate(params("""{"sessionId":"s","update":{"sessionUpdate":"agent_thought_chunk","content":{"type":"text","text":"hmm"}}}"""))!!.second
        assertEquals(SessionUpdate.AgentThought("hmm"), t)
        val u = Acp.parseUpdate(params("""{"sessionId":"s","update":{"sessionUpdate":"user_message_chunk","content":{"type":"text","text":"yo"}}}"""))!!.second
        assertEquals(SessionUpdate.UserText("yo"), u)
    }

    @Test
    fun parsesToolCallWithDiffContent() {
        val u = Acp.parseUpdate(
            params(
                """{"sessionId":"s","update":{"sessionUpdate":"tool_call_update","toolCallId":"c1","status":"completed","kind":"edit",
                   "title":"File notes.txt","rawInput":{"Path":"/x"},"content":[{"type":"diff","path":"/x","oldText":"a","newText":"b"}]}}""",
            ),
        )!!.second
        assertIs<SessionUpdate.ToolCall>(u)
        assertEquals("c1", u.id)
        assertEquals("completed", u.status)
        assertEquals("edit", u.kind)
        assertEquals(listOf(ToolContent.Diff("/x", "a", "b")), u.content)
    }

    @Test
    fun diffWithoutOldTextMeansNewFile() {
        val u = Acp.parseUpdate(
            params("""{"sessionId":"s","update":{"sessionUpdate":"tool_call","toolCallId":"c","content":[{"type":"diff","path":"/n","newText":"hi"}]}}"""),
        )!!.second as SessionUpdate.ToolCall
        assertEquals(listOf(ToolContent.Diff("/n", null, "hi")), u.content)
    }

    @Test
    fun toolCallFieldsAbsentStayNullSoUpdatesCanMerge() {
        val u = Acp.parseUpdate(
            params("""{"sessionId":"s","update":{"sessionUpdate":"tool_call_update","toolCallId":"c","status":"failed"}}"""),
        )!!.second as SessionUpdate.ToolCall
        assertEquals("failed", u.status)
        assertNull(u.title)
        assertNull(u.content)
    }

    @Test
    fun parsesUsageAndTitle() {
        assertEquals(
            SessionUpdate.Usage(17615, 1048576),
            Acp.parseUpdate(params("""{"sessionId":"s","update":{"sessionUpdate":"usage_update","used":17615,"size":1048576}}"""))!!.second,
        )
        assertEquals(
            SessionUpdate.Title("Create Hello.txt File"),
            Acp.parseUpdate(params("""{"sessionId":"s","update":{"sessionUpdate":"session_info_update","title":"Create Hello.txt File"}}"""))!!.second,
        )
    }

    @Test
    fun unknownUpdateTypeIsPreservedNotDropped() {
        val u = Acp.parseUpdate(params("""{"sessionId":"s","update":{"sessionUpdate":"brand_new_thing","x":1}}"""))!!.second
        assertIs<SessionUpdate.Unknown>(u)
        assertEquals("brand_new_thing", u.type)
    }

    @Test
    fun availableCommandsUpdateIsIgnored() {
        val u = Acp.parseUpdate(params("""{"sessionId":"s","update":{"sessionUpdate":"available_commands_update","availableCommands":[]}}"""))!!.second
        assertEquals(SessionUpdate.Ignored, u)
    }

    @Test
    fun malformedUpdateReturnsNull() {
        assertNull(Acp.parseUpdate(params("""{"sessionId":"s"}""")))
        assertNull(Acp.parseUpdate(params("""{"update":{"sessionUpdate":"agent_message_chunk"}}""")))
    }

    @Test
    fun parsesRealPermissionRequestFromEditFixture() {
        val frame = Fixtures.incoming("edit_existing_file")
            .map { RpcMessage.classify(it.msg!!) }
            .filterIsInstance<RpcMessage.Request>()
            .single()
        val perm = Acp.parsePermissionRequest(frame)
        assertNotNull(perm)
        assertEquals("edit", perm.toolCall.kind)
        assertEquals(listOf("allow", "deny"), perm.options.map { it.id })
        assertEquals(listOf("allow_once", "reject_once"), perm.options.map { it.kind })
        assertEquals(frame.id, perm.rpcId)
        assertEquals(listOf(ToolContent.Diff("/tmp/agy-m0/notes.txt", "beta", "BETA")), perm.toolCall.content)
    }

    @Test
    fun parsesSessionListFromFixture() {
        val response = Fixtures.incoming("session_list_and_load")
            .map { RpcMessage.classify(it.msg!!) }
            .filterIsInstance<RpcMessage.Response>()
            .first { it.result?.jsonObject?.containsKey("sessions") == true }
        val sessions = Acp.parseSessionList(response.result!!.jsonObject)
        assertEquals(4, sessions.size)
        assertTrue(sessions.any { it.id == "4dca36c7-28ff-4bf2-bc60-6bc63444542b" && it.cwd == "/tmp/agy-m0" })
        assertEquals("重构订单服务的超时重试", sessions.first { it.id.endsWith("0002") }.title)
    }

    @Test
    fun parsesPromptStopReason() {
        val resp = Fixtures.incoming("cancel_during_command")
            .map { RpcMessage.classify(it.msg!!) }
            .filterIsInstance<RpcMessage.Response>()
            .last()
        assertEquals("cancelled", Acp.stopReason(resp))
    }
}
