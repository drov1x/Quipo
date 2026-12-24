package app.quipo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import app.quipo.core.ReminderPrefs
import app.quipo.core.ReminderStrength
import app.quipo.core.ReminderType

/**
 * 提醒设置（本地、不参与同步）。
 * 覆盖总开关、分类开关与强度、课表提前量、汇总时间、免打扰、稍后间隔。
 */
@Composable
fun ReminderSettingsDialog(
    prefs: ReminderPrefs,
    onChange: (ReminderPrefs) -> Unit,
    onClose: () -> Unit,
    onTest: (() -> Unit)? = null
) {
    val closeFocus = remember { FocusRequester() }
    val doneFocus = remember { FocusRequester() }
    DialogScrim(onClose, firstFocus = closeFocus, lastFocus = doneFocus) {
        Column(
            Modifier.width(620.dp).heightIn(max = 680.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(Ink.surface).border(1.dp, Ink.outline, RoundedCornerShape(24.dp))
                .padding(24.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("提醒设置", style = AppType.title, color = Ink.ink)
                Spacer(Modifier.weight(1f))
                Box(
                    Modifier.size(30.dp).clip(RoundedCornerShape(9.dp))
                        .focusRequester(closeFocus)
                        .clickable(onClick = onClose),
                    contentAlignment = Alignment.Center
                ) { Glyph(GlyphIcon.CLOSE, Ink.muted, size = 14.dp) }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "提醒只保存在本机、不随同步走；关闭窗口后要在托盘常驻（或开机自启）才能继续按时提醒。",
                style = AppType.micro, color = Ink.faint
            )
            Spacer(Modifier.height(16.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionLabel("允许提醒")
                Spacer(Modifier.weight(1f))
                ToggleChip("开", prefs.enabled, MaterialTheme.colorScheme.primary) {
                    onChange(prefs.copy(enabled = true))
                }
                ToggleChip("关", !prefs.enabled, MaterialTheme.colorScheme.primary) {
                    onChange(prefs.copy(enabled = false))
                }
            }
            Spacer(Modifier.height(6.dp))
            Text("总开关；关掉后所有提醒都不再弹出。", style = AppType.micro, color = Ink.faint)

            Spacer(Modifier.height(18.dp))
            SectionLabel("分类与强度")
            Spacer(Modifier.height(8.dp))
            ReminderTypeRow(prefs, ReminderType.TASK, "日程提醒", onChange)
            ReminderTypeRow(prefs, ReminderType.HABIT, "习惯提醒", onChange)
            ReminderTypeRow(prefs, ReminderType.MEMO, "备忘提醒", onChange)
            ReminderTypeRow(prefs, ReminderType.POMODORO, "番茄钟结束", onChange)
            Spacer(Modifier.height(8.dp))
            Text(
                "静默：只在托盘气泡提示；提示音：气泡 + 提示音 + 提醒卡；闹铃：置顶提醒卡 + 循环响铃（Windows 锁屏/安全桌面下无法弹出，解锁后由错过补齐补一条）。",
                style = AppType.micro, color = Ink.faint
            )

            Spacer(Modifier.height(18.dp))
            SectionLabel("课表与汇总")
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val courseOn = prefs.typeEnabled[ReminderType.COURSE] == true
                ToggleChip("上课提醒", courseOn, MaterialTheme.colorScheme.primary) {
                    onChange(prefs.copy(typeEnabled = prefs.typeEnabled + (ReminderType.COURSE to !courseOn)))
                }
                Text("提前", style = AppType.meta, color = Ink.muted)
                listOf(5, 10, 15, 20, 30).forEach { minutes ->
                    ToggleChip("$minutes 分钟", prefs.courseMinutes == minutes, MaterialTheme.colorScheme.primary) {
                        onChange(prefs.copy(courseMinutes = minutes))
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val digestOn = prefs.typeEnabled[ReminderType.DIGEST] == true
                ToggleChip("汇总提醒", digestOn, MaterialTheme.colorScheme.primary) {
                    onChange(prefs.copy(typeEnabled = prefs.typeEnabled + (ReminderType.DIGEST to !digestOn)))
                }
                Text("汇总始终静默，不升级为闹铃。", style = AppType.micro, color = Ink.faint)
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ToggleChip("晚间盘点", prefs.digestEvening, MaterialTheme.colorScheme.primary) {
                    onChange(prefs.copy(digestEvening = !prefs.digestEvening))
                }
                MinuteField(prefs.digestEveningMinute, { onChange(prefs.copy(digestEveningMinute = it)) }, Modifier.width(96.dp))
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ToggleChip("早间安排", prefs.digestMorning, MaterialTheme.colorScheme.primary) {
                    onChange(prefs.copy(digestMorning = !prefs.digestMorning))
                }
                MinuteField(prefs.digestMorningMinute, { onChange(prefs.copy(digestMorningMinute = it)) }, Modifier.width(96.dp))
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ToggleChip("周日回顾", prefs.weeklyReview, MaterialTheme.colorScheme.primary) {
                    onChange(prefs.copy(weeklyReview = !prefs.weeklyReview))
                }
                MinuteField(prefs.weeklyReviewMinute, { onChange(prefs.copy(weeklyReviewMinute = it)) }, Modifier.width(96.dp))
            }

            Spacer(Modifier.height(18.dp))
            SectionLabel("稍后与免打扰")
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("稍后", style = AppType.meta, color = Ink.muted)
                listOf(5, 10, 15, 30).forEach { minutes ->
                    ToggleChip("$minutes 分钟", prefs.snoozeMinutes == minutes, MaterialTheme.colorScheme.primary) {
                        onChange(prefs.copy(snoozeMinutes = minutes))
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ToggleChip("免打扰", prefs.quietEnabled, MaterialTheme.colorScheme.primary) {
                    onChange(prefs.copy(quietEnabled = !prefs.quietEnabled))
                }
                MinuteField(prefs.quietStartMinute, { onChange(prefs.copy(quietStartMinute = it)) }, Modifier.width(96.dp))
                Text("至", style = AppType.meta, color = Ink.muted)
                MinuteField(prefs.quietEndMinute, { onChange(prefs.copy(quietEndMinute = it)) }, Modifier.width(96.dp))
            }
            Spacer(Modifier.height(6.dp))
            Text("免打扰时段内普通提醒降为静默（不响铃、不弹提醒卡），闹铃不受影响。", style = AppType.micro, color = Ink.faint)

            Spacer(Modifier.height(20.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (onTest != null) {
                    ActionButton("测试提醒", false, onTest)
                }
                Spacer(Modifier.weight(1f))
                ActionButton("完成", true, modifier = Modifier.focusRequester(doneFocus), onClick = onClose)
            }
        }
    }
}

@Composable
private fun ReminderTypeRow(
    prefs: ReminderPrefs,
    type: ReminderType,
    label: String,
    onChange: (ReminderPrefs) -> Unit
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(label, style = AppType.body, color = Ink.ink, modifier = Modifier.width(88.dp))
        // 分类开关只看分类位，不受总开关影响：总开关关闭时仍能单独设置分类。
        val configured = prefs.typeEnabled[type] ?: (type != ReminderType.COURSE && type != ReminderType.DIGEST)
        ToggleChip(if (configured) "开" else "关", configured, MaterialTheme.colorScheme.primary) {
            onChange(prefs.copy(typeEnabled = prefs.typeEnabled + (type to !configured)))
        }
        Spacer(Modifier.width(4.dp))
        // 强度选中状态同样只看当前强度；总开关关闭时也保持可见。
        ToggleChip("静默", prefs.strength(type) == ReminderStrength.SILENT, MaterialTheme.colorScheme.primary) {
            onChange(prefs.copy(typeStrength = prefs.typeStrength + (type to ReminderStrength.SILENT)))
        }
        ToggleChip("提示音", prefs.strength(type) == ReminderStrength.NOTIFICATION, MaterialTheme.colorScheme.primary) {
            onChange(prefs.copy(typeStrength = prefs.typeStrength + (type to ReminderStrength.NOTIFICATION)))
        }
        ToggleChip("闹铃", prefs.strength(type) == ReminderStrength.ALARM, MaterialTheme.colorScheme.primary) {
            onChange(prefs.copy(typeStrength = prefs.typeStrength + (type to ReminderStrength.ALARM)))
        }
    }
}

@Composable
private fun MinuteField(minute: Int, onChange: (Int) -> Unit, modifier: Modifier = Modifier) {
    var text by remember(minute) { mutableStateOf(formatMinuteOfDay(minute)) }
    AppTextField(
        value = text,
        onValueChange = { raw ->
            text = raw
            val match = Regex("^(\\d{1,2}):(\\d{2})$").find(raw.trim())
            if (match != null) {
                val h = match.groupValues[1].toIntOrNull()
                val m = match.groupValues[2].toIntOrNull()
                if (h != null && m != null && h in 0..23 && m in 0..59) onChange(h * 60 + m)
            }
        },
        placeholder = "HH:mm",
        modifier = modifier,
        height = 36.dp
    )
}
