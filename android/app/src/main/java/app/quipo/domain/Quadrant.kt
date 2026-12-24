package app.quipo.domain

import app.quipo.data.Task

/**
 * 艾森豪威尔四象限。
 *
 * 用「重要 × 紧急」两个布尔量推导位置，而不是把象限当字段存下来 ——
 * 这样用户改一个开关，象限自动跟着变，不会出现数据不一致。
 */
enum class Quadrant(val title: String, val hint: String) {
    Q1("重要且紧急", "马上做"),
    Q2("重要不紧急", "计划做"),
    Q3("紧急不重要", "尽快处理"),
    Q4("不重要不紧急", "有空再说");

    companion object {
        fun of(important: Boolean, urgent: Boolean): Quadrant = when {
            important && urgent -> Q1
            important -> Q2
            urgent -> Q3
            else -> Q4
        }
    }
}

fun Task.quadrant(): Quadrant = Quadrant.of(important, urgent)
