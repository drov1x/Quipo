package app.quipo.ui.search

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import app.quipo.data.Task
import app.quipo.data.TaskList
import app.quipo.domain.TaskSearch
import app.quipo.ui.components.TaskRow
import app.quipo.ui.theme.ListPalette
import app.quipo.ui.theme.Space
import kotlinx.coroutines.delay

/**
 * 独立搜索页（最小版）。
 *
 * 顶部返回 + 自动聚焦输入框；结果直接复用 [TaskRow]：
 * 点行进详情、点左侧勾选圈完成/取消完成，结果随 tasks 流实时更新。
 *
 * 查询词用 `rememberSaveable` 存在本页：进详情再返回时还在（NavHost 保存返回栈上的页面状态）。
 * 不做历史、筛选、高亮、分区、多选。
 */
@Composable
fun SearchScreen(
    tasks: List<Task>,
    lists: List<TaskList>,
    glowStyle: Int = 1,
    onOpen: (Long) -> Unit,
    onToggleDone: (Task) -> Unit,
    onBack: () -> Unit
) {
    var query by rememberSaveable { mutableStateOf("") }
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val listState = rememberLazyListState()
    // 只在第一次进入时自动聚焦/弹键盘；从详情返回时恢复现场但不重新弹键盘
    var focusedOnce by rememberSaveable { mutableStateOf(false) }

    val results = remember(tasks, query) { TaskSearch.search(tasks, query) }
    val listColorById = remember(lists) { lists.associate { it.id to it.color } }
    val baseAccent = MaterialTheme.colorScheme.primary
    fun accentOf(task: Task) =
        task.listId?.let { listColorById[it] }?.let { ListPalette.color(it) } ?: baseAccent

    // 查询变化后结果从顶部开始看
    LaunchedEffect(query) {
        if (results.isNotEmpty()) listState.scrollToItem(0)
    }

    LaunchedEffect(Unit) {
        if (!focusedOnce) {
            focusedOnce = true
            // 等页面切换动画铺开后再要焦点，键盘不会在转场中途闪一下
            delay(180)
            focusRequester.requestFocus()
            keyboard?.show()
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .imePadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = Space.xs, end = Space.l, top = Space.s, bottom = Space.s),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(Space.touchMin)) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
            }
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(focusRequester),
                placeholder = { Text("搜索标题或备注") },
                leadingIcon = {
                    Icon(Icons.Default.Search, contentDescription = null)
                },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) {
                            Icon(Icons.Default.Clear, contentDescription = "清除")
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(24.dp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() })
            )
        }

        when {
            query.isBlank() -> SearchEmptyState("搜索标题或备注")
            results.isEmpty() -> SearchEmptyState("没有找到相关日程")
            else -> LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = Space.pageGutter,
                    end = Space.pageGutter,
                    top = Space.xs,
                    bottom = Space.listBottom
                ),
                verticalArrangement = Arrangement.spacedBy(Space.s)
            ) {
                items(results, key = { it.id }) { task ->
                    TaskRow(
                        task = task,
                        onClick = { onOpen(task.id) },
                        onToggleDone = { onToggleDone(task) },
                        accentColor = accentOf(task),
                        glowStyle = glowStyle,
                        modifier = Modifier.animateItem()
                    )
                }
            }
        }
    }
}

/** 搜索页空态：只有一句提示，不做插画/chips/历史。 */
@Composable
private fun SearchEmptyState(text: String) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = Space.xl),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
