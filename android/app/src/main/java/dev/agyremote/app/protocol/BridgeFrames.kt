package dev.agyremote.app.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull

/** 桥接服务发给客户端的帧，见仓库根目录 src/agy_remote/bridge.py 顶部的线协议说明。 */
sealed interface BridgeFrame {
    data class Welcome(val epoch: String, val head: Long) : BridgeFrame

    data class Event(val seq: Long, val msg: JsonObject) : BridgeFrame

    data class ResyncRequired(val reason: String, val epoch: String, val head: Long) : BridgeFrame

    /** 不认识的帧：保留原文，不抛异常，协议后续可能增加新帧类型。 */
    data class Unknown(val raw: JsonObject) : BridgeFrame

    companion object {
        fun parse(text: String): BridgeFrame {
            val o = Json.parseToJsonElement(text).jsonObject
            (o["welcome"] as? JsonObject)?.let { w ->
                val epoch = w.str("epoch")
                val head = w.long("head")
                if (epoch != null && head != null) return Welcome(epoch, head)
            }
            (o["resync_required"] as? JsonObject)?.let { r ->
                val reason = r.str("reason")
                val epoch = r.str("epoch")
                val head = r.long("head")
                if (reason != null && epoch != null && head != null) return ResyncRequired(reason, epoch, head)
            }
            val seq = o.long("seq")
            val msg = o["msg"] as? JsonObject
            if (seq != null && msg != null) return Event(seq, msg)
            return Unknown(o)
        }
    }
}

object ClientFrames {
    /** since 与 epoch 都有才一起发；桥接只在两者齐全时才补发，缺一个等同于全新客户端。 */
    fun hello(token: String, since: Long?, epoch: String?): String = buildJsonObject {
        put(
            "hello",
            buildJsonObject {
                put("token", token)
                if (since != null && epoch != null) {
                    put("since", since)
                    put("epoch", epoch)
                }
            },
        )
    }.toString()
}

sealed interface RpcMessage {
    data class Response(val id: JsonElement, val result: JsonElement?, val error: JsonObject?) : RpcMessage

    /** agent 发给客户端的请求（例如权限请求），回复时 id 必须原样（含字符串类型）带回。 */
    data class Request(val id: JsonElement, val method: String, val params: JsonObject) : RpcMessage

    data class Notification(val method: String, val params: JsonObject) : RpcMessage

    companion object {
        fun classify(obj: JsonObject): RpcMessage {
            val method = obj.str("method")
            val id = obj["id"]
            val params = obj["params"] as? JsonObject ?: JsonObject(emptyMap())
            return when {
                method != null && id != null -> Request(id, method, params)
                method != null -> Notification(method, params)
                id != null && (obj.containsKey("result") || obj.containsKey("error")) ->
                    Response(id, obj["result"], obj["error"] as? JsonObject)
                else -> throw IllegalArgumentException("not a JSON-RPC message: $obj")
            }
        }
    }
}

object Rpc {
    fun request(id: Long, method: String, params: JsonObject): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("method", method)
        put("params", params)
    }

    fun notification(method: String, params: JsonObject): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("method", method)
        put("params", params)
    }

    fun response(id: JsonElement, result: JsonElement): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("result", result)
    }
}
