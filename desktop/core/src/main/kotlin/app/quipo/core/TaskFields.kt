package app.quipo.core

/**
 * 任务布尔字段的统一读取口径。
 *
 * 旧/外部数据可能把 `done` / `important` / `urgent` 存成 Boolean，也可能是同步来的 0/1 Number。
 * Store 写路径与 UI 读路径必须用同一实现，否则会出现“看板归 Q4、归类却认为已在目标象限”的分歧。
 */
object TaskFields {
    fun flag(value: Any?): Boolean = when (value) {
        is Boolean -> value
        is Number -> value.toLong() != 0L
        else -> false
    }
}
