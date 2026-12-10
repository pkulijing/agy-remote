package dev.agyremote.app.ui

import dev.agyremote.app.ui.DiffKind.Added
import dev.agyremote.app.ui.DiffKind.Context
import dev.agyremote.app.ui.DiffKind.Removed
import kotlin.test.Test
import kotlin.test.assertEquals

class LineDiffTest {
    private fun l(kind: DiffKind, text: String) = DiffLine(kind, text)

    @Test
    fun replacedLineShowsRemovedThenAddedWithSurroundingContext() {
        val d = LineDiff.compute("alpha\nbeta\ngamma\n", "alpha\nBETA\ngamma\n")
        assertEquals(listOf(l(Context, "alpha"), l(Removed, "beta"), l(Added, "BETA"), l(Context, "gamma")), d)
    }

    @Test
    fun fragmentDiffFromAPermissionRequest() {
        assertEquals(listOf(l(Removed, "beta"), l(Added, "BETA")), LineDiff.compute("beta", "BETA"))
    }

    @Test
    fun newFileIsAllAdded() {
        assertEquals(listOf(l(Added, "hi")), LineDiff.compute(null, "hi\n"))
        assertEquals(listOf(l(Added, "a"), l(Added, "b")), LineDiff.compute(null, "a\nb"))
    }

    @Test
    fun identicalTextIsAllContext() {
        assertEquals(listOf(l(Context, "a"), l(Context, "b")), LineDiff.compute("a\nb\n", "a\nb\n"))
    }

    @Test
    fun insertionAndDeletion() {
        assertEquals(listOf(l(Context, "a"), l(Added, "x"), l(Context, "b")), LineDiff.compute("a\nb\n", "a\nx\nb\n"))
        assertEquals(listOf(l(Context, "a"), l(Removed, "b")), LineDiff.compute("a\nb\n", "a\n"))
    }

    @Test
    fun clearingTheWholeFileIsAllRemoved() {
        assertEquals(listOf(l(Removed, "a"), l(Removed, "b")), LineDiff.compute("a\nb\n", ""))
    }

    @Test
    fun blankLinesInTheMiddleArePreserved() {
        assertEquals(
            listOf(l(Context, "a"), l(Context, ""), l(Removed, "b"), l(Added, "c")),
            LineDiff.compute("a\n\nb\n", "a\n\nc\n"),
        )
    }

    @Test
    fun hugeInputsFallBackToWholesaleReplaceInsteadOfBlowingUp() {
        val old = (1..3000).joinToString("\n") { "old $it" }
        val new = (1..3000).joinToString("\n") { "new $it" }
        val d = LineDiff.compute(old, new)
        assertEquals(6000, d.size)
        assertEquals(3000, d.count { it.kind == Removed })
        assertEquals(3000, d.count { it.kind == Added })
    }

    @Test
    fun foldsLongUnchangedRunsKeepingContextAroundChanges() {
        val old = (1..20).joinToString("\n") { "line $it" } + "\n"
        val new = old.replace("line 10\n", "LINE 10\n")
        val rows = LineDiff.fold(LineDiff.compute(old, new), context = 2)
        // 前 7 行折叠（1..7），保留 8、9，改动 10，保留 11、12，后 8 行折叠（13..20）
        assertEquals(DiffRow.Skipped(7), rows.first())
        assertEquals(DiffRow.Skipped(8), rows.last())
        assertEquals(
            listOf("line 8", "line 9", "line 10", "LINE 10", "line 11", "line 12"),
            rows.filterIsInstance<DiffRow.Line>().map { it.line.text },
        )
    }

    @Test
    fun shortUnchangedRunsBetweenChangesAreNotFolded() {
        val d = LineDiff.compute("a\nb\nc\nd\n", "A\nb\nc\nD\n")
        val rows = LineDiff.fold(d, context = 2)
        assertEquals(true, rows.none { it is DiffRow.Skipped })
    }
}
