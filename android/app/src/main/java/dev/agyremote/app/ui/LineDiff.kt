package dev.agyremote.app.ui

enum class DiffKind { Context, Added, Removed }

data class DiffLine(val kind: DiffKind, val text: String)

sealed interface DiffRow {
    data class Line(val line: DiffLine) : DiffRow

    /** 折叠掉的连续未改动行数。 */
    data class Skipped(val count: Int) : DiffRow
}

/** 行级 diff：LCS 求公共行，其余按删除、新增输出；过大时退化为整体替换，避免 O(n·m) 爆内存。 */
object LineDiff {
    private const val MAX_CELLS = 4_000_000L

    fun compute(old: String?, new: String): List<DiffLine> {
        val b = lines(new)
        if (old == null) return b.map { DiffLine(DiffKind.Added, it) }
        val a = lines(old)
        if (a.size.toLong() * b.size > MAX_CELLS) {
            return a.map { DiffLine(DiffKind.Removed, it) } + b.map { DiffLine(DiffKind.Added, it) }
        }
        // lcs[i][j]：a[i..] 与 b[j..] 的最长公共子序列长度
        val lcs = Array(a.size + 1) { IntArray(b.size + 1) }
        for (i in a.indices.reversed()) {
            for (j in b.indices.reversed()) {
                lcs[i][j] = if (a[i] == b[j]) lcs[i + 1][j + 1] + 1 else maxOf(lcs[i + 1][j], lcs[i][j + 1])
            }
        }
        val out = ArrayList<DiffLine>(a.size + b.size)
        var i = 0
        var j = 0
        while (i < a.size && j < b.size) {
            when {
                a[i] == b[j] -> { out += DiffLine(DiffKind.Context, a[i]); i++; j++ }
                // 相等时优先先删后增，改动一行显示为「- 旧」「+ 新」
                lcs[i + 1][j] >= lcs[i][j + 1] -> out += DiffLine(DiffKind.Removed, a[i++])
                else -> out += DiffLine(DiffKind.Added, b[j++])
            }
        }
        while (i < a.size) out += DiffLine(DiffKind.Removed, a[i++])
        while (j < b.size) out += DiffLine(DiffKind.Added, b[j++])
        return out
    }

    /** 只保留改动附近 [context] 行，其余连续的未改动行折叠成一个 [DiffRow.Skipped]。 */
    fun fold(lines: List<DiffLine>, context: Int = 3): List<DiffRow> {
        val keep = BooleanArray(lines.size)
        lines.forEachIndexed { idx, l ->
            if (l.kind != DiffKind.Context) {
                for (k in maxOf(0, idx - context)..minOf(lines.lastIndex, idx + context)) keep[k] = true
            }
        }
        val rows = ArrayList<DiffRow>()
        var skipped = 0
        val unchanged = lines.none { it.kind != DiffKind.Context } // 完全没改动：原样显示，不折叠
        lines.forEachIndexed { idx, l ->
            if (keep[idx] || unchanged) {
                if (skipped > 0) rows += DiffRow.Skipped(skipped).also { skipped = 0 }
                rows += DiffRow.Line(l)
            } else {
                skipped++
            }
        }
        if (skipped > 0) rows += DiffRow.Skipped(skipped)
        return rows
    }

    private fun lines(s: String): List<String> = if (s.isEmpty()) emptyList() else s.removeSuffix("\n").split("\n")
}
