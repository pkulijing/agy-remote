package dev.agyremote.app.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

class BridgeFramesTest {
    @Test
    fun parsesWelcome() {
        val f = BridgeFrame.parse("""{"welcome":{"epoch":"abc","head":5}}""")
        assertEquals(BridgeFrame.Welcome("abc", 5), f)
    }

    @Test
    fun parsesEventWithSeqAndMessage() {
        val f = BridgeFrame.parse("""{"seq":3,"msg":{"jsonrpc":"2.0","id":1,"result":{}}}""")
        assertIs<BridgeFrame.Event>(f)
        assertEquals(3L, f.seq)
        assertEquals(JsonPrimitive(1), f.msg["id"])
    }

    @Test
    fun parsesResyncRequired() {
        val f = BridgeFrame.parse("""{"resync_required":{"reason":"events_lost","epoch":"e2","head":0}}""")
        assertEquals(BridgeFrame.ResyncRequired("events_lost", "e2", 0), f)
    }

    @Test
    fun unknownFrameIsKeptNotThrown() {
        val f = BridgeFrame.parse("""{"something_new":{"x":1}}""")
        assertIs<BridgeFrame.Unknown>(f)
    }

    @Test
    fun helloIncludesSinceAndEpochOnlyWhenBothKnown() {
        val full = Json.parseToJsonElement(ClientFrames.hello("tok", since = 7, epoch = "e1")).jsonObject
        val hello = full["hello"]!!.jsonObject
        assertEquals("tok", (hello["token"] as JsonPrimitive).content)
        assertEquals("7", (hello["since"] as JsonPrimitive).content)
        assertEquals("e1", (hello["epoch"] as JsonPrimitive).content)

        val fresh = Json.parseToJsonElement(ClientFrames.hello("tok", since = null, epoch = null)).jsonObject["hello"]!!.jsonObject
        assertNull(fresh["since"])
        assertNull(fresh["epoch"])
    }

    @Test
    fun classifiesJsonRpcMessages() {
        fun obj(s: String): JsonObject = Json.parseToJsonElement(s).jsonObject
        assertIs<RpcMessage.Response>(RpcMessage.classify(obj("""{"jsonrpc":"2.0","id":1,"result":{}}""")))
        assertIs<RpcMessage.Response>(RpcMessage.classify(obj("""{"jsonrpc":"2.0","id":1,"error":{"code":-32000,"message":"x"}}""")))
        val req = RpcMessage.classify(obj("""{"jsonrpc":"2.0","id":"1","method":"session/request_permission","params":{}}"""))
        assertIs<RpcMessage.Request>(req)
        assertEquals(JsonPrimitive("1"), req.id) // 字符串 id 必须原样保留，回复时要用
        assertIs<RpcMessage.Notification>(RpcMessage.classify(obj("""{"jsonrpc":"2.0","method":"session/update","params":{}}""")))
    }

    @Test
    fun buildsRequestsAndResponses() {
        val r = Rpc.request(5, "session/list", buildJsonObject { put("x", 1) })
        assertEquals("2.0", (r["jsonrpc"] as JsonPrimitive).content)
        assertEquals("5", (r["id"] as JsonPrimitive).content)
        assertEquals("session/list", (r["method"] as JsonPrimitive).content)

        val ok = Rpc.response(JsonPrimitive("1"), buildJsonObject { put("a", "b") })
        assertEquals(JsonPrimitive("1"), ok["id"]) // 保持字符串类型
    }
}
