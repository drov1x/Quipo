package app.quipo.desktop

// ---------------------------------------------------------------------------
// 备忘「未保存修改」判定：纯逻辑，不依赖 Compose UI，方便单测。
//
// 编辑器打开时记下基线原文（新建为 ""，已有备忘为 memoText(memo)），之后每次
// onMarkdownChange 都拿当前 Markdown 文本和基线比较：完全一致就不算改动。
// 这样打开时的解析/渲染不会误判，用户改完又手动还原成相同文本也不会 dirty。
// ---------------------------------------------------------------------------

/** 打开备忘编辑器时的基线原文：新建备忘是空串，已有备忘是保存的 Markdown 原文。 */
fun memoUnsavedBaseline(original: String?): String = original ?: ""

/**
 * 当前 Markdown 文本相对基线原文是否有未保存修改。
 *
 * 只做文本比较：表格编辑、无表头开关、粘贴 Markdown、列表勾选等任何最终改变了
 * Markdown 原文的操作都会命中；仅打开表格预览（不改文本）不会。
 */
fun hasUnsavedMemoChanges(baseline: String, current: String): Boolean = baseline != current

/**
 * 备忘页对外暴露的未保存状态汇总。
 *
 * [dirty] 用于退出/关窗拦截；[prompting] 表示确认弹窗正在显示，此时全局快捷键
 * （撤销/新建等）要让路给弹窗。
 */
data class MemoGuardState(
    val dirty: Boolean = false,
    val prompting: Boolean = false
)
