package dev.agyremote.app.session

import dev.agyremote.app.FakeConnection
import dev.agyremote.app.FakeTransport
import dev.agyremote.app.Fixtures
import dev.agyremote.app.client.ConnectionConfig
import dev.agyremote.app.client.ConnectionState
import dev.agyremote.app.protocol.Acp
import dev.agyremote.app.protocol.RpcMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

private const val EDIT_SESSION = "4dca36c7-28ff-4bf2-bc60-6bc63444542b"

/** 按真实抓包脚本化的假桥接：收到请求就用夹具里的真实帧回应。 */
private class ScriptedBridge(transport: FakeTransport) {
    var seq = 0L
    var epoch = "e1"
    val methods = mutableListOf<String>()
    val notifications = mutableListOf<JsonObject>()

    /** 客户端对权限请求的回复：id 与结论（选中的 optionId，或 "cancelled"）。 */
    val answers = mutableListOf<Pair<JsonElement, String>>()
    val loads = mutableListOf<JsonObject>()
    val resumes = mutableListOf<JsonObject>()

    /** 这些会话的 session/load 会返回指定错误。真实情况：桌面端会话 load 报 Session not found，只能 resume。 */
    val loadErrors = mutableMapOf<String, String>()

    /** 下一次握手后紧跟一个 resync_required（该 epoch），模拟 events_lost 这类「同一个 agent、事件被挤掉」的重连。 */
    var resyncOnNextHello: String? = null

    /** 这些方法的响应先扣住，调用 [releaseHeld] 才依次放行（模拟慢响应、丢失的响应）。 */
    val heldMethods = mutableSetOf<String>()
    private val held = mutableListOf<() -> Unit>()
    private var afterPermission: (() -> Unit)? = null
    lateinit var conn: FakeConnection

    private val sessionsResult: JsonObject = Fixtures.incoming("session_list_and_load")
        .map { RpcMessage.classify(it.msg!!) }
        .filterIsInstance<RpcMessage.Response>()
        .first { it.result?.jsonObject?.containsKey("sessions") == true }
        .result!!.jsonObject

    /** 抓包里的 session/load 回放：历史更新，不含响应。 */
    private val loadReplay: List<JsonObject> = Fixtures.incoming("session_list_and_load")
        .map { it.msg!! }
        .filter { RpcMessage.classify(it) is RpcMessage.Notification }

    private val promptFrames: List<JsonObject> = Fixtures.incoming("edit_existing_file")
        .map { it.msg!! }
        .filter { RpcMessage.classify(it) !is RpcMessage.Response }

    init {
        transport.onNewConnection = { c ->
            conn = c
            c.onSend = { handle(it) }
            c.open()
        }
    }

    fun emit(msg: JsonObject) = conn.receive("""{"seq":${++seq},"msg":$msg}""")

    private fun respond(id: JsonElement, result: JsonElement) =
        emit(buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("result", result) })

    private fun fail(id: JsonElement, message: String) = emit(
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("error", buildJsonObject { put("code", -32602); put("message", message) })
        },
    )

    fun releaseHeld() {
        val batch = held.toList()
        held.clear()
        batch.forEach { it() }
    }

    /** 不等客户端答复权限请求，直接让这一轮结束（模拟别处批准了、或 agent 自己走完了）。 */
    fun completePromptNow() {
        afterPermission?.invoke()
        afterPermission = null
    }

    private fun handle(text: String) {
        val o = Json.parseToJsonElement(text).jsonObject
        if (o.containsKey("hello")) {
            conn.receive("""{"welcome":{"epoch":"$epoch","head":$seq}}""")
            resyncOnNextHello?.let {
                resyncOnNextHello = null
                conn.receive("""{"resync_required":{"reason":"events_lost","epoch":"$it","head":$seq}}""")
            }
            return
        }
        val method = (o["method"] as? JsonPrimitive)?.content
        val id = o["id"]
        if (method == null) { // 客户端对 agent 请求的回复
            val outcome = o["result"]!!.jsonObject["outcome"]!!.jsonObject
            val verdict = (outcome["optionId"] as? JsonPrimitive)?.content ?: (outcome["outcome"] as JsonPrimitive).content
            answers += id!! to verdict
            afterPermission?.invoke()
            afterPermission = null
            return
        }
        methods += method
        val action: () -> Unit = {
            when (method) {
                "initialize" -> respond(id!!, buildJsonObject { put("protocolVersion", 1) })
                "session/list" -> respond(id!!, sessionsResult)
                "session/load" -> {
                    loads += o["params"]!!.jsonObject
                    val sid = (o["params"]!!.jsonObject["sessionId"] as JsonPrimitive).content
                    val failure = loadErrors[sid]
                    if (failure != null) {
                        fail(id!!, failure)
                    } else {
                        loadReplay.forEach(::emit)
                        respond(id!!, buildJsonObject { })
                    }
                }
                "session/resume" -> {
                    resumes += o["params"]!!.jsonObject
                    respond(id!!, buildJsonObject { })
                }
                "session/new" -> respond(id!!, buildJsonObject { put("sessionId", "new-session-1") })
                "session/prompt" -> {
                    val splitAt = promptFrames.indexOfFirst { RpcMessage.classify(it) is RpcMessage.Request }
                    promptFrames.take(splitAt + 1).forEach(::emit)
                    afterPermission = {
                        promptFrames.drop(splitAt + 1).forEach(::emit)
                        respond(id!!, buildJsonObject { put("stopReason", "end_turn") })
                    }
                }
                "session/cancel" -> notifications += o
            }
        }
        // 通知（没有 id）没有响应可扣
        if (method in heldMethods && id != null) held += action else action()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteControllerTest {
    private val config = ConnectionConfig("localhost", 8765, "tok")

    private class Rig(val t: FakeTransport, val bridge: ScriptedBridge, val c: RemoteController)

    private fun TestScope.rig(): Rig {
        val t = FakeTransport()
        val bridge = ScriptedBridge(t)
        return Rig(t, bridge, RemoteController(t, backgroundScope))
    }

    private fun TestScope.connected(): Rig = rig().also {
        it.c.connect(config)
        runCurrent()
    }

    private fun TestScope.opened(): Rig = connected().also { r ->
        r.c.openSession(r.c.ui.value.sessions.first { it.id == EDIT_SESSION })
        runCurrent()
    }

    private fun resyncFrame(epoch: String) =
        """{"resync_required":{"reason":"agent_restarted","epoch":"$epoch","head":0}}"""

    @Test
    fun connectInitializesOnceThenListsSessionsNewestFirst() = runTest {
        val r = connected()
        assertIs<ConnectionState.Connected>(r.c.ui.value.connection)
        assertEquals(listOf("initialize", "session/list"), r.bridge.methods)
        val sessions = r.c.ui.value.sessions
        assertEquals(4, sessions.size)
        assertEquals(sessions.sortedByDescending { it.updatedAt }, sessions)
    }

    @Test
    fun openSessionLoadsHistoryWithItsWorkingDirectory() = runTest {
        val r = opened()
        val params = r.bridge.loads.single()
        assertEquals("/tmp/agy-m0", (params["cwd"] as JsonPrimitive).content)
        assertEquals(EDIT_SESSION, (params["sessionId"] as JsonPrimitive).content)
        val ui = r.c.ui.value
        assertEquals(EDIT_SESSION, ui.selected?.id)
        assertFalse(ui.loadingHistory)
        assertIs<ChatItem.UserMessage>(ui.chat.items.first())
        assertTrue(ui.chat.items.any { it is ChatItem.Tool })
    }

    @Test
    fun promptSurfacesPermissionThenAnswerLetsTheTurnFinish() = runTest {
        val r = opened()
        val before = r.c.ui.value.chat.items.size
        r.c.send("edit notes.txt")
        runCurrent()
        assertTrue(r.c.ui.value.chat.busy)
        val perm = r.c.ui.value.chat.pendingPermissions.single()
        assertEquals("edit", perm.toolCall.kind)

        r.c.answerPermission(perm, perm.options.first { it.isAllow })
        runCurrent()
        // 回复里的 id 必须保持 agent 发来的字符串类型
        assertEquals(JsonPrimitive("1") to "allow", r.bridge.answers.single())
        val chat = r.c.ui.value.chat
        assertTrue(chat.pendingPermissions.isEmpty())
        assertFalse(chat.busy)
        assertEquals("end_turn", chat.lastStopReason)
        assertTrue(chat.items.size > before)
        assertEquals("completed", chat.items.filterIsInstance<ChatItem.Tool>().last { it.call.kind == "edit" }.call.status)
    }

    @Test
    fun cancelSendsSessionCancelForTheSelectedSession() = runTest {
        val r = opened()
        r.c.send("do something long")
        runCurrent()
        r.c.cancel()
        runCurrent()
        val n = r.bridge.notifications.single()
        assertEquals(EDIT_SESSION, ((n["params"] as JsonObject)["sessionId"] as JsonPrimitive).content)
    }

    @Test
    fun cancelAnswersPendingPermissionRequestsWithCancelled() = runTest {
        val r = opened()
        r.c.send("edit notes.txt")
        runCurrent()
        assertEquals(1, r.c.ui.value.chat.pendingPermissions.size)

        r.c.cancel()
        runCurrent()

        // ACP：取消一轮时，挂起的权限请求要以 cancelled 作答，agent 才不会一直等
        assertEquals(JsonPrimitive("1") to "cancelled", r.bridge.answers.single())
        assertTrue(r.c.ui.value.chat.pendingPermissions.isEmpty())
        assertEquals(1, r.bridge.notifications.size)
    }

    @Test
    fun updatesForOtherSessionsDoNotTouchTheOpenChat() = runTest {
        val r = opened()
        val before = r.c.ui.value.chat
        r.bridge.emit(
            Json.parseToJsonElement(
                """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"someone-else","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"leak"}}}}""",
            ).jsonObject,
        )
        runCurrent()
        assertEquals(before, r.c.ui.value.chat)
    }

    @Test
    fun resyncReinitializesAndReloadsTheOpenSession() = runTest {
        val r = opened()
        r.bridge.epoch = "e2" // agent 重启
        r.bridge.conn.receive(resyncFrame("e2"))
        runCurrent()
        assertEquals(2, r.bridge.methods.count { it == "initialize" })
        assertEquals(2, r.bridge.loads.size)
        assertIs<ChatItem.UserMessage>(r.c.ui.value.chat.items.first())
    }

    @Test
    fun resyncClearsTheChatAtOnceAndBlocksSendingUntilTheSessionIsReloaded() = runTest {
        val r = opened()
        r.bridge.heldMethods += "initialize" // 让重新初始化卡住，观察中间状态
        r.bridge.epoch = "e2"
        r.bridge.conn.receive(resyncFrame("e2"))
        runCurrent()

        val mid = r.c.ui.value
        assertTrue(mid.loadingHistory, "重新同步期间应显示加载中")
        assertTrue(mid.chat.items.isEmpty(), "旧 agent 的对话已经失效，不能继续显示")
        r.c.send("too early")
        runCurrent()
        assertFalse(r.bridge.methods.contains("session/prompt"), "会话还没在新 agent 里加载，不能发提示词")

        r.bridge.heldMethods.clear()
        r.bridge.releaseHeld()
        runCurrent()
        assertFalse(r.c.ui.value.loadingHistory)
        assertTrue(r.c.ui.value.chat.items.isNotEmpty())
    }

    @Test
    fun interruptedResyncStillReloadsTheSessionAfterReconnecting() = runTest {
        val r = opened()
        r.bridge.heldMethods += "initialize"
        r.bridge.epoch = "e2"
        r.bridge.conn.receive(resyncFrame("e2"))
        runCurrent()
        // 重新初始化还没完成，网络又断了；重连后桥接不会再发 resync（游标已经更新）
        r.bridge.conn.fail()
        runCurrent()
        r.bridge.heldMethods.clear()
        r.bridge.releaseHeld() // 丢掉扣住的旧响应：旧连接上的请求永远等不到回复
        advanceTimeBy(1000)
        runCurrent()
        advanceTimeBy(RemoteController.RPC_TIMEOUT_MS + 1)
        runCurrent()

        assertTrue(r.bridge.loads.size >= 2, "重连后应当重新加载当前会话")
        assertFalse(r.c.ui.value.loadingHistory)
        assertTrue(r.c.ui.value.chat.items.isNotEmpty())
    }

    @Test
    fun lostInitializeResponseTimesOutInsteadOfBlockingLaterConnections() = runTest {
        val r = rig()
        r.bridge.heldMethods += "initialize"
        r.c.connect(config)
        runCurrent() // initialize 已发出，但响应永远不会来
        advanceTimeBy(RemoteController.RPC_TIMEOUT_MS + 1)
        runCurrent()
        assertNotNull(r.c.ui.value.error, "超时应当给出提示")

        r.bridge.heldMethods.clear()
        r.bridge.conn.fail()
        runCurrent()
        advanceTimeBy(1000)
        runCurrent()
        assertEquals(4, r.c.ui.value.sessions.size, "之后的重连必须还能完成初始化并拉到会话列表")
    }

    @Test
    fun reconnectWithoutResyncDoesNotInitializeAgain() = runTest {
        val r = connected()
        r.bridge.conn.fail()
        runCurrent()
        advanceTimeBy(1000)
        runCurrent()
        assertIs<ConnectionState.Connected>(r.c.ui.value.connection)
        assertEquals(1, r.bridge.methods.count { it == "initialize" })
    }

    @Test
    fun sendWhileDisconnectedReportsAnErrorAndStaysIdle() = runTest {
        val r = rig()
        r.c.send("hello")
        runCurrent()
        assertNotNull(r.c.ui.value.error)
        assertFalse(r.c.ui.value.chat.busy)
        r.c.clearError()
        assertNull(r.c.ui.value.error)
    }

    @Test
    fun newSessionSelectsItWithAnEmptyChat() = runTest {
        val r = connected()
        r.c.newSession("/tmp/agy-m0")
        runCurrent()
        val ui = r.c.ui.value
        assertEquals("new-session-1", ui.selected?.id)
        assertEquals("/tmp/agy-m0", ui.selected?.cwd)
        assertTrue(ui.chat.items.isEmpty())
    }

    @Test
    fun slowNewSessionDoesNotHijackASessionTheUserOpenedInTheMeantime() = runTest {
        val r = connected()
        r.bridge.heldMethods += "session/new"
        r.c.newSession("/tmp/agy-m0")
        runCurrent()
        r.c.openSession(r.c.ui.value.sessions.first { it.id == EDIT_SESSION })
        runCurrent()
        r.bridge.releaseHeld()
        runCurrent()
        assertEquals(EDIT_SESSION, r.c.ui.value.selected?.id)
    }

    @Test
    fun sessionThatCannotBeLoadedFallsBackToResumeAndSaysHistoryIsUnavailable() = runTest {
        val r = connected()
        val desktopSession = r.c.ui.value.sessions.first { it.id != EDIT_SESSION }
        r.bridge.loadErrors[desktopSession.id] = "Session not found: ${desktopSession.id}"
        r.c.openSession(desktopSession)
        runCurrent()

        assertEquals(listOf(desktopSession.id), r.bridge.resumes.map { (it["sessionId"] as JsonPrimitive).content })
        val ui = r.c.ui.value
        assertEquals(desktopSession.id, ui.selected?.id)
        assertNull(ui.error, "找不到历史不应该弹错误")
        assertTrue(ui.historyUnavailable)
        assertFalse(ui.loadingHistory)
        assertTrue(ui.chat.items.isEmpty())
    }

    @Test
    fun historyUnavailableFlagIsClearedWhenOpeningAnotherSession() = runTest {
        val r = connected()
        val desktopSession = r.c.ui.value.sessions.first { it.id != EDIT_SESSION }
        r.bridge.loadErrors[desktopSession.id] = "Session not found: ${desktopSession.id}"
        r.c.openSession(desktopSession)
        runCurrent()
        r.c.openSession(r.c.ui.value.sessions.first { it.id == EDIT_SESSION })
        runCurrent()
        assertFalse(r.c.ui.value.historyUnavailable)
        assertTrue(r.c.ui.value.chat.items.isNotEmpty())
    }

    @Test
    fun otherLoadErrorsAreStillReportedAndDoNotFallBackToResume() = runTest {
        val r = connected()
        val s = r.c.ui.value.sessions.first()
        r.bridge.loadErrors[s.id] = "Internal error"
        r.c.openSession(s)
        runCurrent()
        assertEquals("Internal error", r.c.ui.value.error)
        assertFalse(r.c.ui.value.historyUnavailable)
        assertTrue(r.bridge.resumes.isEmpty())
    }

    @Test
    fun errorFromASupersededOpenIsNotShownOnTheNewerSession() = runTest {
        val r = connected()
        val first = r.c.ui.value.sessions.first { it.id != EDIT_SESSION }
        r.bridge.loadErrors[first.id] = "Internal error"
        r.bridge.heldMethods += "session/load"
        r.c.openSession(first)
        runCurrent()
        r.bridge.heldMethods.clear()
        r.c.openSession(r.c.ui.value.sessions.first { it.id == EDIT_SESSION })
        runCurrent()
        r.bridge.releaseHeld() // 第一个会话的（失败的）响应此时才到
        runCurrent()
        assertNull(r.c.ui.value.error)
        assertEquals(EDIT_SESSION, r.c.ui.value.selected?.id)
    }

    @Test
    fun closeSessionReturnsToTheListAndDropsTheChat() = runTest {
        val r = opened()
        assertTrue(r.c.ui.value.chat.items.isNotEmpty())
        r.c.closeSession()
        assertNull(r.c.ui.value.selected)
        assertTrue(r.c.ui.value.chat.items.isEmpty())
    }

    @Test
    fun finishingAnOldPromptDoesNotTouchTheSessionNowOnScreen() = runTest {
        val r = opened()
        r.c.send("edit notes.txt")
        runCurrent()
        assertEquals(1, r.c.ui.value.chat.pendingPermissions.size)

        val other = r.c.ui.value.sessions.first { it.id != EDIT_SESSION }
        r.c.openSession(other)
        runCurrent()
        val before = r.c.ui.value.chat
        r.bridge.completePromptNow() // 第一个会话的那一轮此时才结束
        runCurrent()

        assertEquals(other.id, r.c.ui.value.selected?.id)
        assertNull(r.c.ui.value.chat.lastStopReason, "别的会话的结束状态不能写到当前会话上")
        assertEquals(before.busy, r.c.ui.value.chat.busy)
    }

    @Test
    fun disconnectCancelsInFlightWorkSoNoStaleErrorAppears() = runTest {
        val r = opened()
        r.c.send("edit notes.txt")
        runCurrent()
        assertTrue(r.c.ui.value.chat.busy)
        r.c.disconnect()
        runCurrent()
        assertNull(r.c.ui.value.error, "断开后，旧请求失败不应该再弹错误")
        assertEquals(ConnectionState.Disconnected, r.c.ui.value.connection)
    }

    @Test
    fun disconnectReleasesTheConnectionScopeSoNoCoroutinesLingerOnADeadClient() = runTest {
        val r = opened()
        val parent = backgroundScope.coroutineContext[kotlinx.coroutines.Job]!!
        r.c.disconnect()
        runCurrent()
        // 重连一次再断开：每次 connect 都会开一个连接级作用域，断开后必须全部回收
        val baseline = parent.children.count()
        repeat(3) {
            r.c.connect(config)
            runCurrent()
            r.c.disconnect()
            runCurrent()
        }
        assertEquals(baseline, parent.children.count(), "断开后不应留下任何连接级协程")
    }

    @Test
    fun resyncRightAfterTheHandshakeDoesNotShowASpuriousError() = runTest {
        val r = rig()
        r.bridge.heldMethods += "initialize"
        r.c.connect(config)
        runCurrent() // initialize 在途
        r.bridge.conn.receive(resyncFrame("e1")) // 此时桥接要求重新同步：在途请求被打断
        runCurrent()
        assertNull(r.c.ui.value.error, "重新同步打断初始化是预期内的，不是错误")
    }

    @Test
    fun aTurnInterruptedByResyncIsExplainedToTheUser() = runTest {
        val r = opened()
        r.c.send("edit notes.txt")
        runCurrent()
        r.bridge.epoch = "e2"
        r.bridge.conn.receive(resyncFrame("e2"))
        runCurrent()
        val error = r.c.ui.value.error
        assertNotNull(error)
        assertTrue(error.contains("中断"), error)
        assertFalse(r.c.ui.value.chat.busy)
    }

    @Test
    fun hostOutsidePolicyIsRefused() = runTest {
        val r = rig()
        r.c.connect(ConnectionConfig("example.com", 8765, "tok"))
        runCurrent()
        assertIs<ConnectionState.Failed>(r.c.ui.value.connection)
        assertEquals(0, r.t.connections.size)
    }

    @Test
    fun answerPermissionRemovesTheCardImmediately() = runTest {
        val r = opened()
        r.c.send("edit")
        runCurrent()
        val perm = r.c.ui.value.chat.pendingPermissions.single()
        // 先看一眼 Acp 也能解析出同样的选项，避免只测了 controller 自己的假设
        assertEquals(listOf("allow", "deny"), perm.options.map { it.id })
        assertNotNull(Acp.permissionResult("allow"))
        r.c.answerPermission(perm, perm.options.first { !it.isAllow })
        assertTrue(r.c.ui.value.chat.pendingPermissions.isEmpty())
    }

    @Test
    fun eventsLostResyncAfterReconnectReloadsTheSessionOnlyOnce() = runTest {
        val r = opened()
        assertEquals(1, r.bridge.loads.size)
        r.bridge.resyncOnNextHello = "e1"
        r.bridge.conn.fail()
        runCurrent()
        advanceTimeBy(1000)
        runCurrent()
        assertEquals(2, r.bridge.loads.size, "握手与 resync 同时要求重建，也只能 session/load 一次")
        assertFalse(r.c.ui.value.loadingHistory)
        val users = r.c.ui.value.chat.items.filterIsInstance<ChatItem.UserMessage>()
        assertEquals(users.distinct().size, users.size, "历史不能被回放两遍")
    }

    @Test
    fun failedResyncDoesNotLeaveTheSpinnerOrSendingStuck() = runTest {
        val r = opened()
        r.bridge.heldMethods += "initialize"
        r.bridge.epoch = "e2"
        r.bridge.conn.receive(resyncFrame("e2"))
        runCurrent()
        advanceTimeBy(RemoteController.RPC_TIMEOUT_MS + 1) // initialize 响应丢了
        runCurrent()
        assertFalse(r.c.ui.value.loadingHistory, "重建失败后不能一直转圈")

        // 连接还在，用户再发消息：应当顺手重试重建，而不是永远被拒绝
        r.bridge.heldMethods.clear()
        r.c.send("retry")
        runCurrent()
        assertEquals(2, r.bridge.loads.size)
        assertFalse(r.c.ui.value.loadingHistory)
        r.c.send("edit notes.txt")
        runCurrent()
        assertTrue(r.bridge.methods.contains("session/prompt"))
    }

    @Test
    fun anOldPromptCompletingAfterReopeningTheSameSessionDoesNotTouchTheNewChat() = runTest {
        val r = opened()
        r.c.send("edit notes.txt")
        runCurrent()
        assertTrue(r.c.ui.value.chat.busy)
        val session = r.c.ui.value.selected!!
        r.c.closeSession()
        r.c.openSession(session)
        runCurrent()
        val before = r.c.ui.value.chat.lastStopReason
        r.bridge.completePromptNow()
        runCurrent()
        assertEquals(before, r.c.ui.value.chat.lastStopReason, "旧的一轮结束不能写进重新打开的会话")
    }
}
