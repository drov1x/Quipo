package app.quipo.desktop

// ---------------------------------------------------------------------------
// AI/MCP 确认弹窗的纯文案与倒计时函数（可单测，UI 直接消费）
//
// 事实依据（只读）：
// - 任务删除进入本机回收站，默认 30 天可恢复，整系列/子任务/全部已有重复记录一并恢复；
//   回收站只在本机、不参与同步；删除本身会同步。
// - 只有任务进入回收站；清单/备忘/习惯/课程/历史课表不进入回收站。
// - 历史课表归档只在本机；课程清空与课表设置会同步到已配对设备；设置不重置。
// 详见 tmp/U07-contract-audit.md 与 tmp/DECISIONS.md 末尾 Q7 结论。
// ---------------------------------------------------------------------------

/** 确认弹窗剩余秒数：向上取整，最小 0（与 Android 同口径）。 */
fun remainingSeconds(expiresAt: Long, now: Long): Int {
    val left = expiresAt - now
    if (left <= 0L) return 0
    return ((left + 999) / 1000).toInt()
}

/**
 * 请求是否带有效截止时间：与 `McpDeleteUiController` / `McpTimetableStartNewUiController`
 * 的 `timeoutDelayMs` 判定一致（`expiresAt` 晚于 `requestedAt` 才可信）。
 * 缺失/非法时控制器会回退到 90 秒默认超时，倒计时不能谎称“即将取消”。
 */
fun hasValidDeadline(expiresAt: Long, requestedAt: Long): Boolean = expiresAt > requestedAt

/**
 * 倒计时文案（带 deadline 有效性）：
 * - 无有效 deadline：中性提示，不显示具体秒数、也不说“即将自动取消”；
 * - 有效：保持原口径（N 秒后自动取消 / 即将自动取消）。
 */
fun countdownLabel(seconds: Int, hasDeadline: Boolean): String = when {
    !hasDeadline -> "未提供有效倒计时；超时后会自动取消"
    seconds > 0 -> "$seconds 秒后自动取消"
    else -> "即将自动取消"
}

/**
 * 删除类型的同步属性：任务、清单、备忘、习惯、课程的删除会同步到其它设备；
 * 历史课表归档只保存在本机（见 [timetableArchiveNoticeLines]），删除不同步。
 */
fun DeleteItemKind.syncsOnDelete(): Boolean = this != DeleteItemKind.TIMETABLE_ARCHIVE

/**
 * 删除确认顶部的分层说明。
 *
 * - 任务：本机回收站、默认 30 天、整系列/子任务/已有重复记录一并恢复、不同步、仅本机恢复；
 * - 非任务：按实际能力明确“不进入回收站、不可恢复”；
 * - 同步说明按真实类型：只有会同步的类型才提示，历史课表归档明确本机；
 * - 边界：到期/彻底删除/恢复冲突不承诺。
 */
fun deleteNoticeLines(kinds: Set<DeleteItemKind>): List<String> {
    val lines = mutableListOf<String>()
    if (DeleteItemKind.TASK in kinds) {
        lines += "任务删除会移入本机回收站，默认 30 天内可恢复：整系列、全部已有重复记录" +
            "（含已完成/已跳过）与子任务会一并恢复。"
        lines += "回收站只保存在本机、不参与同步，只能在本机恢复；删除本身会同步到其它设备。"
        lines += "超过 30 天、已彻底删除或恢复冲突被拒绝后无法恢复；确认恢复时可选择覆盖。"
    }
    val others = kinds.filter { it != DeleteItemKind.TASK }
    if (others.isNotEmpty()) {
        val labels = others.joinToString("、") { it.label }
        lines += "${labels}不进入回收站，删除后不可恢复。"
        val synced = others.filter { it.syncsOnDelete() }
        val localOnly = others.filter { !it.syncsOnDelete() }
        // 任务段已写过“删除本身会同步”，不重复；只含本机归档时不写同步句。
        if (DeleteItemKind.TASK !in kinds && synced.isNotEmpty()) lines += "删除会同步到其它设备。"
        if (localOnly.isNotEmpty()) {
            val prefix = if (synced.isNotEmpty()) "其中" else ""
            lines += "${prefix}历史课表归档只保存在本机，删除不会同步到其它设备。"
        }
    }
    return lines
}

/** 单项：重复系列任务的可恢复说明（补 30 天窗口，不承诺未来未物化期）。 */
fun deleteRepeatItemText(): String =
    "重复系列：整系列与全部已有重复记录一并移入回收站，默认 30 天内可整系列恢复"

/** 单项：含子任务的可恢复说明。 */
fun deleteSubtaskItemText(count: Int): String =
    "含 $count 个子任务：一并移入回收站，默认 30 天内一并恢复"

/** 单项：非任务类型不进入回收站。 */
fun deleteNonTaskItemText(kind: DeleteItemKind): String =
    if (kind == DeleteItemKind.TASK) "" else "${kind.label}不进入回收站，删除后不可恢复"

/** 开始新课表确认的同步说明（Desktop 旧文案“手机端设置需要自己对齐”已废弃）。 */
fun timetableArchiveNoticeLines(): List<String> = listOf(
    "历史课表归档只保存在本机（会进入本机备份），不会同步到其它设备。",
    "课程清空与课表设置（学期、节次等）会同步到已配对设备；开启同步并配对后两端自动一致，无需手动对齐。",
    "本次不会重置课表设置，也不会删除设置的同步行。"
)

/** 开始新课表的主说明：只归档 + 清空课程，日程不受影响。 */
fun timetableArchiveSummary(courseCount: Int): String =
    "当前 $courseCount 门课程将归档到历史课表，然后清空全部课程（日程不受影响）；课表设置保持不变。"

/** 确认按钮与页脚统一用同一个动作名。 */
const val TIMETABLE_APPROVE_LABEL: String = "归档并清空"
