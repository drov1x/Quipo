package app.quipo.domain.markdown
/**
 * GFM 表格的纯数据与纯逻辑。
 *
 * 单元格只存纯文本（不解析行内 Markdown）；序列化时转义 `|` 与 `\`。
 * 编辑器里的表格二级页和卡片预览都复用这里。
 *
 * [hasHeader] = false 时表格没有列标题：内存里 header 为空，序列化成 GFM 时写一行
 * 空表头（GFM 语法要求分隔行前必须有一行），重新解析时「全空表头」会还原成无表头。
 * 也就是说**全空表头只在内存里存在**：保存再打开会归一化成无表头，内容不会丢。
 */
data class MemoTable(
    val header: List<String> = emptyList(),
    val rows: List<List<String>>,
    val hasHeader: Boolean = true
) {
    val columns: Int
        get() = maxOf(
            if (hasHeader) header.size else 0,
            rows.maxOfOrNull { it.size } ?: 0,
            1
        )

    /** 显示行数（含表头行）。 */
    val displayRowCount: Int get() = rows.size + if (hasHeader) 1 else 0

    /** 行列补齐成矩形；至少 1 列、1 行数据。 */
    fun normalized(): MemoTable {
        val cols = columns
        return MemoTable(
            header = if (hasHeader) List(cols) { header.getOrElse(it) { "" } } else emptyList(),
            rows = rows.map { row -> List(cols) { row.getOrElse(it) { "" } } }
                .ifEmpty { listOf(List(cols) { "" }) },
            hasHeader = hasHeader
        )
    }

    /** [row] 是显示行号：有表头时 0 = 表头，1.. = 数据行；无表头时 0.. = 数据行。 */
    fun cell(row: Int, column: Int): String {
        val n = normalized()
        return if (n.hasHeader && row == 0) {
            n.header.getOrElse(column) { "" }
        } else {
            val dataIndex = if (n.hasHeader) row - 1 else row
            n.rows.getOrNull(dataIndex)?.getOrElse(column) { "" } ?: ""
        }
    }

    fun withCell(row: Int, column: Int, value: String): MemoTable {
        val n = normalized()
        if (n.hasHeader && row == 0) {
            return n.copy(header = n.header.toMutableList().also {
                if (column in it.indices) it[column] = value
            })
        }
        val dataIndex = if (n.hasHeader) row - 1 else row
        if (dataIndex !in n.rows.indices) return n
        return n.copy(rows = n.rows.toMutableList().also { all ->
            all[dataIndex] = all[dataIndex].toMutableList().also {
                if (column in it.indices) it[column] = value
            }
        })
    }

    fun addRow(): MemoTable {
        val n = normalized()
        return n.copy(rows = n.rows + listOf(List(n.columns) { "" }))
    }

    /** 删除数据行；无论有没有表头，都至少保留一行数据行（表头可开关，正文永远要有编辑入口）。 */
    fun removeRow(index: Int): MemoTable {
        val n = normalized()
        if (n.rows.size <= 1 || index !in n.rows.indices) return n
        return n.copy(rows = n.rows.toMutableList().also { it.removeAt(index) })
    }

    fun addColumn(): MemoTable {
        val n = normalized()
        return n.copy(
            header = if (n.hasHeader) n.header + "" else emptyList(),
            rows = n.rows.map { it + "" }
        )
    }

    /** 至少保留一列。 */
    fun removeColumn(index: Int): MemoTable {
        val n = normalized()
        if (n.columns <= 1 || index !in 0 until n.columns) return n
        return n.copy(
            header = if (n.hasHeader) n.header.toMutableList().also { it.removeAt(index) } else emptyList(),
            rows = n.rows.map { row -> row.toMutableList().also { it.removeAt(index) } }
        )
    }

    /**
     * 关掉列标题：表头行**原样**变成第一条数据行，行数不变。
     *
     * 即使表头行全空也保留这一行：否则「开 → 关」会少一行，用户反复开关时行数会抖动。
     */
    fun withoutHeader(): MemoTable {
        val n = normalized()
        if (!n.hasHeader) return n
        return n.copy(header = emptyList(), rows = listOf(n.header) + n.rows, hasHeader = false)
    }

    /**
     * 打开列标题：把当前第一条数据行转成表头，不新插行。
     *
     * 唯一例外：无表头且只有一行时，这一行变成表头后至少要留一行数据行可编辑，
     * 因此补一行空数据行；之后反复开关稳定在两行，不再增减。
     */
    fun withHeader(): MemoTable {
        val n = normalized()
        if (n.hasHeader) return n
        val header = n.rows.first()
        val rows = n.rows.drop(1).ifEmpty { listOf(List(n.columns) { "" }) }
        return n.copy(header = header, rows = rows, hasHeader = true)
    }

    fun toggleHeader(): MemoTable = if (hasHeader) withoutHeader() else withHeader()
}

/** 新表格：默认开启列标题，2 列；一行空白表头 + 2 行数据（数据行数与原 2×2 一致）。 */
fun defaultMemoTable(): MemoTable = MemoTable(
    header = listOf("", ""),
    rows = listOf(listOf("", ""), listOf("", "")),
    hasHeader = true
)

/**
 * 尝试从 [lines] 的 [index] 起解析一个 GFM 表格。
 *
 * 条件：表头行含 `|`，下一行是 `--- | :---:` 这样的分隔行。
 * 返回表格和下一行下标；不是表格返回 null。
 */
fun parseMemoTableAt(lines: List<String>, index: Int): Pair<MemoTable, Int>? {
    if (index + 1 >= lines.size) return null
    val headerLine = lines[index]
    if (!headerLine.contains('|') || headerLine.isBlank()) return null
    val delimiterCells = splitTableRow(lines[index + 1])
    if (delimiterCells.isEmpty() ||
        !delimiterCells.all { it.trim().matches(Regex("^:?-{1,}:?$")) }
    ) {
        return null
    }

    val rawHeader = splitTableRow(headerLine)
    if (rawHeader.isEmpty()) return null
    val rawRows = ArrayList<List<String>>()
    var i = index + 2
    while (i < lines.size) {
        val line = lines[i]
        if (line.isBlank()) break
        val trimmed = line.trimStart()
        if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) break
        if (!line.contains('|')) break
        rawRows += splitTableRow(line)
        i++
    }

    val cols = maxOf(rawHeader.size, delimiterCells.size, rawRows.maxOfOrNull { it.size } ?: 0)
        .coerceAtLeast(1)
    // 全空表头 = 用户在编辑器里关掉了列标题。
    val hasHeader = rawHeader.any { it.isNotBlank() }
    val table = MemoTable(
        header = if (hasHeader) List(cols) { rawHeader.getOrElse(it) { "" } } else emptyList(),
        rows = rawRows.map { row -> List(cols) { row.getOrElse(it) { "" } } }
            .ifEmpty { listOf(List(cols) { "" }) },
        hasHeader = hasHeader
    )
    return table to i
}

/**
 * 拆一行 GFM 表格：`| a | b |` / `a | b` 都行。
 *
 * 支持 `\|` 转义管道、`\\` 转义反斜杠；单元格 trim。
 */
fun splitTableRow(line: String): List<String> {
    val cells = ArrayList<String>()
    val buffer = StringBuilder()
    var i = 0
    while (i < line.length) {
        val ch = line[i]
        if (ch == '\\' && i + 1 < line.length) {
            when (line[i + 1]) {
                '|' -> {
                    buffer.append('|')
                    i += 2
                    continue
                }
                '\\' -> {
                    buffer.append('\\')
                    i += 2
                    continue
                }
            }
            buffer.append('\\')
            i++
            continue
        }
        if (ch == '|') {
            cells += buffer.toString().trim()
            buffer.clear()
            i++
            continue
        }
        buffer.append(ch)
        i++
    }
    cells += buffer.toString().trim()

    // 去掉首尾管道产生的空单元格（只有确实是可选的外框时才去）。
    if (cells.size > 1 && line.trimStart().startsWith("|")) cells.removeAt(0)
    if (cells.size > 1 && hasUnescapedTrailingPipe(line)) cells.removeAt(cells.lastIndex)
    return if (cells.isEmpty()) listOf("") else cells
}

private fun hasUnescapedTrailingPipe(line: String): Boolean {
    val trimmed = line.trimEnd()
    if (!trimmed.endsWith("|")) return false
    var backslashes = 0
    var i = trimmed.length - 2
    while (i >= 0 && trimmed[i] == '\\') {
        backslashes++
        i--
    }
    return backslashes % 2 == 0
}

/** 表格块 → 标准 GFM Markdown。无表头时写一行空表头以满足 GFM 语法。 */
fun serializeMemoTable(table: MemoTable): String {
    val n = table.normalized()
    val sb = StringBuilder()
    fun row(cells: List<String>) {
        sb.append('|')
        cells.forEach { cell ->
            sb.append(' ')
            sb.append(escapeTableCell(cell))
            sb.append(" |")
        }
        sb.append('\n')
    }
    row(if (n.hasHeader) n.header else List(n.columns) { "" })
    sb.append('|')
    repeat(n.columns) { sb.append(" --- |") }
    sb.append('\n')
    n.rows.forEach { row(it) }
    return sb.toString().trimEnd()
}

/** 单元格纯文本 → Markdown 单元格（换行压成空格，`\`/`|` 转义）。 */
fun escapeTableCell(value: String): String =
    value.replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ')
        .replace("\\", "\\\\")
        .replace("|", "\\|")
