package app.quipo.domain

import app.quipo.data.Course
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

/**
 * 历史课表的序列化：设置 + 课程一起打包成一段 JSON。
 *
 * 用 JSON 而不是给 courses 表加"版本号"字段，是为了让归档数据自成一体——
 * 将来课表字段变了，旧归档仍然能按老结构解出来展示。
 */
object TimetableCodec {

    fun encode(settings: TimetableSettings, courses: List<Course>): String {
        val periods = JSONArray()
        settings.periods.forEach { p ->
            periods.put(JSONArray().put(p.startMinute).put(p.endMinute))
        }

        val courseArray = JSONArray()
        courses.forEach { c ->
            courseArray.put(
                JSONObject().apply {
                    put("name", c.name)
                    put("room", c.room)
                    put("teacher", c.teacher)
                    put("weekday", c.weekday)
                    put("start", c.startPeriod)
                    put("end", c.endPeriod)
                    put("weeks", c.weeks)
                    put("color", c.color)
                    // 可选字段：旧归档没有 note，解码缺省空串
                    put("note", c.note)
                }
            )
        }

        return JSONObject().apply {
            put("semesterMonday", settings.semesterMonday.toEpochDay())
            put("totalWeeks", settings.totalWeeks)
            put("showWeekends", settings.showWeekends)
            put("showInactiveCourses", settings.showInactiveCourses)
            put("morning", settings.morningCount)
            put("afternoon", settings.afternoonCount)
            put("evening", settings.eveningCount)
            put("periodMinutes", settings.periodMinutes)
            put("breakMinutes", settings.breakMinutes)
            put("periods", periods)
            put("courses", courseArray)
        }.toString()
    }

    /** 解不出来就退回默认设置 + 空课程，不让历史页崩掉。 */
    fun decode(payload: String): Pair<TimetableSettings, List<Course>> = runCatching {
        val json = JSONObject(payload)

        val periodsJson = json.optJSONArray("periods") ?: JSONArray()
        val periods = (0 until periodsJson.length()).mapNotNull { i ->
            val pair = periodsJson.optJSONArray(i) ?: return@mapNotNull null
            PeriodTime(pair.optInt(0, 0), pair.optInt(1, 0))
        }

        val settings = TimetableSettings(
            semesterMonday = LocalDate.ofEpochDay(json.optLong("semesterMonday", 0L)),
            totalWeeks = json.optInt("totalWeeks", 20),
            showWeekends = json.optBoolean("showWeekends", false),
            // 老归档没有这一项：历史课表不画非本周课程，免得看着乱
            showInactiveCourses = json.optBoolean("showInactiveCourses", false),
            morningCount = json.optInt("morning", 4),
            afternoonCount = json.optInt("afternoon", 4),
            eveningCount = json.optInt("evening", 3),
            periodMinutes = json.optInt("periodMinutes", 45),
            breakMinutes = json.optInt("breakMinutes", 5),
            periods = periods.ifEmpty {
                TimetableSettings.generatePeriods(4, 4, 3, 45, 5)
            }
        )

        val courseJson = json.optJSONArray("courses") ?: JSONArray()
        val courses = (0 until courseJson.length()).mapNotNull { i ->
            val obj = courseJson.optJSONObject(i) ?: return@mapNotNull null
            Course(
                id = i.toLong() + 1,
                name = obj.optString("name"),
                room = obj.optString("room"),
                teacher = obj.optString("teacher"),
                weekday = obj.optInt("weekday", 1),
                startPeriod = obj.optInt("start", 1),
                endPeriod = obj.optInt("end", 1),
                weeks = obj.optString("weeks"),
                color = obj.optInt("color", 0),
                note = obj.optString("note", "")
            )
        }

        settings to courses
    }.getOrElse { TimetableSettings() to emptyList() }

    /** 归档列表用的备注摘要（旧归档没有 note 时为空串）。 */
    fun noteSummary(payload: String): String {
        val noted = decode(payload).second.filter { it.note.isNotBlank() }
        if (noted.isEmpty()) return ""
        val first = noted.first()
        val sample = "${first.name}：${first.note.replace('\n', ' ')}".take(24)
        return " · ${noted.size} 门有备注（$sample${if (noted.size > 1) "…" else ""}）"
    }
}
