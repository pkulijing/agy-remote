package dev.agyremote.app

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** 读取 fixtures/<name>.jsonl：每行 {"dir": "in"|"out", "frame": {...}}。 */
object Fixtures {
    data class Recorded(val direction: String, val frame: JsonObject) {
        /** 桥接帧里的 msg；不是 {seq,msg} 帧（welcome 等）则为 null。 */
        val msg: JsonObject? get() = frame["msg"]?.jsonObject
        val seq: Long? get() = (frame["seq"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLong()
    }

    fun load(name: String): List<Recorded> {
        val stream = Fixtures::class.java.classLoader!!.getResourceAsStream("fixtures/$name.jsonl")
            ?: error("missing fixture $name (cwd=${File(".").absolutePath})")
        return stream.bufferedReader().readLines().filter { it.isNotBlank() }.map {
            val o = Json.parseToJsonElement(it).jsonObject
            Recorded(
                (o["dir"] as kotlinx.serialization.json.JsonPrimitive).content,
                o["frame"]!!.jsonObject,
            )
        }
    }

    fun incoming(name: String): List<Recorded> = load(name).filter { it.direction == "in" && it.msg != null }
}
