package dev.agyremote.app.ui

import dev.agyremote.app.protocol.ToolContent
import dev.agyremote.app.session.ToolState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

class ToolPresentationTest {
    private fun tool(rawInput: String? = null, rawOutput: String? = null, content: List<ToolContent> = emptyList()) = ToolState(
        id = "c",
        rawInput = rawInput?.let(Json::parseToJsonElement),
        rawOutput = rawOutput?.let(Json::parseToJsonElement),
        content = content,
    )

    @Test
    fun labelsForKindsAndStatuses() {
        assertEquals("编辑", ToolPresentation.kindLabel("edit"))
        assertEquals("执行", ToolPresentation.kindLabel("execute"))
        assertEquals("读取", ToolPresentation.kindLabel("read"))
        assertEquals("工具", ToolPresentation.kindLabel(null))
        assertEquals("工具", ToolPresentation.kindLabel("something_new"))
        assertEquals("等待批准", ToolPresentation.statusLabel("pending"))
        assertEquals("失败", ToolPresentation.statusLabel("failed"))
        assertEquals("something_new", ToolPresentation.statusLabel("something_new"))
    }

    @Test
    fun commandComesFromRawInput() {
        assertEquals("ls -la", ToolPresentation.command(tool(rawInput = """{"CommandLine":"ls -la","WaitMsBeforeAsync":5000}""")))
        assertNull(ToolPresentation.command(tool(rawInput = """{"Path":"/x"}""")))
        assertNull(ToolPresentation.command(tool()))
    }

    @Test
    fun outputHandlesObjectStringAndEmptyShapes() {
        assertEquals("hello", ToolPresentation.output(tool(rawOutput = """{"output":"hello"}""")))
        // 工具被拒绝时 rawOutput 是一段纯字符串
        assertEquals("permission denied", ToolPresentation.output(tool(rawOutput = "\"permission denied\"")))
        assertNull(ToolPresentation.output(tool(rawOutput = "{}")))
        assertNull(ToolPresentation.output(tool()))
    }

    @Test
    fun diffsAreExtractedFromContent() {
        val d = ToolContent.Diff("/a", "x", "y")
        val t = tool(content = listOf(ToolContent.Text("note"), d))
        assertEquals(listOf(d), ToolPresentation.diffs(t))
    }

    @Test
    fun displayPathShortensHomeAndKeepsTheTail() {
        assertEquals("work/app-backend", ToolPresentation.shortPath("/Users/dev/work/app-backend"))
        assertEquals("agy-m0", ToolPresentation.shortPath("/tmp/agy-m0"))
        assertEquals("/", ToolPresentation.shortPath("/"))
        assertEquals("~", ToolPresentation.shortPath("/Users/dev"))
        assertEquals("", ToolPresentation.shortPath(null))
    }

    @Test
    fun jsonPrimitiveRawOutputStillWorksForNonStrings() {
        assertNull(ToolPresentation.output(ToolState(id = "c", rawOutput = JsonPrimitive(3))))
    }
}
