package app.quipo.ui.timetable

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.quipo.data.TimetableArchive
import app.quipo.domain.TimetableCodec
import app.quipo.domain.archiveCourseSummary
import app.quipo.ui.components.EmptyHint
import app.quipo.ui.theme.Space
import java.time.Instant
import java.time.ZoneId

/** 以往课表列表。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TimetableArchiveListScreen(
    archives: List<TimetableArchive>,
    onOpen: (Long) -> Unit,
    onDelete: (Long) -> Unit,
    onBack: () -> Unit
) {
    var pendingDelete by remember { mutableStateOf<TimetableArchive?>(null) }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = { Text("以往课表") },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                ),
                windowInsets = WindowInsets(0, 0, 0, 0),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        }
    ) { padding ->
        if (archives.isEmpty()) {
            Box(Modifier.padding(padding).fillMaxSize()) {
                EmptyHint(
                    title = "还没有归档的课表",
                    description = "在「课表设置」里点「开始新课表」，当前课表会自动归档到这里；归档只保存在本设备（不同步到 PC）。"
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.padding(padding).fillMaxSize(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    start = Space.pageGutter,
                    end = Space.pageGutter,
                    top = Space.s,
                    bottom = Space.xxl
                ),
                verticalArrangement = Arrangement.spacedBy(Space.s)
            ) {
                items(archives, key = { it.id }) { archive ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .background(MaterialTheme.colorScheme.surface)
                            .clickable { onOpen(archive.id) }
                            .padding(horizontal = Space.m, vertical = Space.m),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = archive.name,
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "${archive.courseCount} 门课 · ${
                                    formatDate(archive.createdAt)
                                } 归档${TimetableCodec.noteSummary(archive.payload)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        IconButton(
                            onClick = { pendingDelete = archive },
                            modifier = Modifier.size(44.dp)
                        ) {
                            Icon(
                                Icons.Default.Delete,
                                contentDescription = "删除归档",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
        }
    }

    pendingDelete?.let { archive ->
        val keepFocus = remember { FocusRequester() }
        LaunchedEffect(Unit) { keepFocus.requestFocus() }
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除归档") },
            text = { Text("「${archive.name}」会被永久删除。") },
            confirmButton = {
                TextButton(onClick = {
                    onDelete(archive.id)
                    pendingDelete = null
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingDelete = null },
                    modifier = Modifier.focusRequester(keepFocus)
                ) { Text("取消") }
            }
        )
    }
}

/** 只读查看某份归档。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TimetableArchiveDetailScreen(
    archive: TimetableArchive?,
    onBack: () -> Unit
) {
    if (archive == null) {
        Box(Modifier.fillMaxSize()) {
            EmptyHint(title = "归档不存在", description = "它可能已经被删除了。")
        }
        return
    }

    val (settings, courses) = remember(archive.id) { TimetableCodec.decode(archive.payload) }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = { Text(archive.name) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                ),
                windowInsets = WindowInsets(0, 0, 0, 0),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        }
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            ArchiveCourseSummaryCard(courses)
            Box(Modifier.weight(1f)) {
                TimetableScreen(
                    settings = settings,
                    courses = courses,
                    initialWeek = 1,
                    onOpenSettings = {},
                    onEditCourse = { _, _, _ -> },
                    readOnly = true
                )
            }
        }
    }
}

/** Q5=C：归档详情以网格为主，顶部保留可扫读的课程清单摘要。 */
@Composable
private fun ArchiveCourseSummaryCard(courses: List<app.quipo.data.Course>) {
    val summary = remember(courses) {
        archiveCourseSummary(courses, maxRows = 3)
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.pageGutter, vertical = Space.xs)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(horizontal = Space.m, vertical = Space.s)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "课程清单 · ${summary.courseCount} 门",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = summary.periodRange,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (summary.rows.isEmpty()) {
            Text(
                text = "这份归档没有课程",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        summary.rows.forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = row.name,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = row.schedule,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (row.note.isNotBlank()) {
                Text(
                    text = "备注：${row.note}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (summary.hiddenCount > 0) {
            Text(
                text = "还有 ${summary.hiddenCount} 门课程在下方网格中",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (summary.notedCount > 0) {
            Text(
                text = "共 ${summary.notedCount} 门课程有备注",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private fun formatDate(millis: Long): String {
    val date = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalDate()
    return "${date.year}/${"%02d".format(date.monthValue)}/${"%02d".format(date.dayOfMonth)}"
}
