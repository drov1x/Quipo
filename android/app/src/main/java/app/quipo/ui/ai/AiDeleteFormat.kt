package app.quipo.ui.ai

import app.quipo.data.RepeatRule
import app.quipo.data.Task
import app.quipo.data.TaskOccurrence

/**
 * AI 删除确认弹窗的纯函数（ToA §4/§5.1）：判断待删任务里哪些是重复日程或曾有 occurrence 历史。
 *
 * AI 工具传入的实体 id 是跨端稳定 id：任务为 `uuid`（缺失时 `local-<id>`，见 AndroidAiDataPort.idOf）。
 * 这里只做展示判定，不依赖 Compose / Android，JVM 单测见 `AiDeleteFormatTest`。
 */
object AiDeleteFormat {

    /** 与 `AndroidAiDataPort.idOf` 一致的引用 id。 */
    fun taskRefId(task: Task): String = task.uuid.ifBlank { "local-${task.id}" }

    /**
     * 返回待删任务 id 中「删除会连带全部重复历史」的集合：
     * 正在重复，或虽已停止但仍有 occurrence 历史（含已完成/已跳过）。
     */
    fun repeatHistoryTaskIds(
        taskIds: Collection<String>,
        tasks: List<Task>,
        occurrences: List<TaskOccurrence>
    ): Set<String> {
        if (taskIds.isEmpty()) return emptySet()
        val byRef = tasks.associateBy { taskRefId(it) }
        val withHistory = occurrences.mapTo(HashSet()) { it.taskId }
        return taskIds.filterTo(LinkedHashSet()) { id ->
            val task = byRef[id]
            task != null &&
                (task.repeatMode != RepeatRule.MODE_NONE || task.id in withHistory)
        }
    }

    /** 删除确认里的重复历史提示行；没有命中项时为 null（普通任务保持原提示）。 */
    fun repeatHistoryHint(hitCount: Int): String? = if (hitCount <= 0) {
        null
    } else {
        // 与 canonical 一致：任务/子任务/已有重复记录都进本机回收站，默认 30 天内可整系列恢复。
        // 只承诺「已有记录」，不承诺未来尚未物化的重复期；非任务类型不承诺可撤销。
        "其中 $hitCount 项重复日程的全部已有重复记录（含已完成/已跳过）会随任务移入本机回收站，" +
            "默认 30 天内可整系列恢复，子任务也一并恢复。"
    }

    /**
     * 单项卡片上的重复历史副标题（与 [repeatHistoryHint] 同一 Q7 口径）。
     *
     * 只说「已有重复记录随任务进本机回收站、30 天内可整系列恢复」：
     * 不写「全部重复记录一并删除」，不承诺未来尚未物化的重复期，也不承诺非任务可恢复。
     */
    fun repeatHistoryItemHint(): String =
        "重复日程 · 已有重复记录随任务移入本机回收站（默认 30 天内可整系列恢复）"
}
