package app.quipo.ui.edit

import app.quipo.data.TaskList

/**
 * 清单下拉的一行（K12/M-U01-09）。
 *
 * 收件箱永远排第一：[colorIndex] 为 null 表示用中性色点，与真实清单一致地
 * 显示“色点 + 名称 + 选中标记”，不因为它是虚拟清单就少画一项。
 */
data class ListMenuOption(
    val id: Long?,
    val name: String,
    val colorIndex: Int?,
    val selected: Boolean
)

/** 收件箱的唯一显示名：触发器、菜单、写回都用它，避免文案分叉。 */
const val INBOX_NAME = "收件箱"

/** 生成下拉数据：收件箱在首项，其余按传入顺序；同一时刻最多一项 selected。 */
fun listMenuOptions(lists: List<TaskList>, currentListId: Long?): List<ListMenuOption> =
    buildList {
        add(
            ListMenuOption(
                id = null,
                name = INBOX_NAME,
                colorIndex = null,
                selected = currentListId == null
            )
        )
        lists.forEach { list ->
            add(
                ListMenuOption(
                    id = list.id,
                    name = list.name,
                    colorIndex = list.color,
                    selected = currentListId == list.id
                )
            )
        }
    }
