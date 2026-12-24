package app.quipo.domain

import app.quipo.data.Task

/**
 * 日程搜索的纯匹配逻辑（最小版）。
 *
 * 规则：
 * - 只匹配 [Task.title] 与 [Task.notes]，不搜清单名、日期、id；
 * - 大小写不敏感；
 * - 按空白分词，多个关键词是 **AND**：每个词都要在 title 或 notes 里出现；
 * - 空查询（含纯空白）返回空列表——搜索页不会因为没输入就显示全部日程；
 * - 排序只分两层：标题命中的排在「只有备注命中」的前面，同层保持入参顺序（稳定）。
 *
 * 不做高亮、NFKC 全半角归一、日期搜索、历史、多选、相关度分层。
 */
object TaskSearch {

    /** 查询分词：trim 后按任意空白切开，丢掉空串。 */
    fun tokens(query: String): List<String> =
        query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }

    /** 是否是有意义的查询（非空且不是纯空白）。 */
    fun isActive(query: String): Boolean = tokens(query).isNotEmpty()

    /**
     * 在 [tasks] 上过滤并做最小排序。
     *
     * @return 空查询时为空列表；否则为命中任务（标题命中在前，仅备注命中在后）。
     */
    fun search(tasks: List<Task>, query: String): List<Task> {
        val words = tokens(query)
        if (words.isEmpty()) return emptyList()

        val titleHits = ArrayList<Task>()
        val notesOnlyHits = ArrayList<Task>()
        for (task in tasks) {
            val title = task.title
            val notes = task.notes
            val matches = words.all { word ->
                title.contains(word, ignoreCase = true) || notes.contains(word, ignoreCase = true)
            }
            if (!matches) continue
            // 任意一个关键词命中标题就算标题组；整条任务只落在其中一组，不会重复
            if (words.any { title.contains(it, ignoreCase = true) }) {
                titleHits += task
            } else {
                notesOnlyHits += task
            }
        }
        return titleHits + notesOnlyHits
    }
}
