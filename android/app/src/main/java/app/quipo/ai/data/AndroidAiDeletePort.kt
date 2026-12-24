package app.quipo.ai.data

import android.content.Context
import app.quipo.ai.tools.AiDeletePort
import app.quipo.ai.tools.DeleteItemOutcome
import app.quipo.ai.tools.DeleteKind
import app.quipo.data.AppDatabase
import app.quipo.data.TaskRepository
import app.quipo.notify.ReminderScheduler
import app.quipo.widget.WidgetUpdater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.room.withTransaction

/**
 * 统一删除端口的 Android 实现（用户确认后由 DeleteCoordinator 逐项调用）。
 *
 * 全部走现有删除路径（Room DAO / Repository），因此 SQLite 触发器照常记录 outbox，
 * 提醒与小组件照常刷新。墓碑只在收到远端删除 op 时由同步层写入，因此本地刚删除的行
 * 在墓碑出现前会被判为 `not_found` 而不是 `already_deleted`（与 PC 的差异，已在交付文档记录）。
 *
 * 清单删除在**事务内**重新统计所有未删除任务（含已完成）：非空返回 `not_deleted`
 * 且错误码 `LIST_NOT_EMPTY`；空才解除归属并删除清单行。确认期间变非空只会失败该项。
 */
class AndroidAiDeletePort(
    context: Context,
    private val data: AndroidAiDataPort,
    private val db: AppDatabase = AppDatabase.get(context),
    /** 删除后的收尾（提醒对账 + 小组件刷新）；测试可注入空实现。 */
    private val afterDelete: () -> Unit = {
        ReminderScheduler.reconcileAsync(context.applicationContext)
        WidgetUpdater.refreshAll(context.applicationContext)
    }
) : AiDeletePort {

    private val app: Context = context.applicationContext
    private val dao = db.aiDao()
    private val taskDao = db.taskDao()
    private val habitDao = db.habitDao()
    // 删除系列必须显式先删 occurrence 再删 task（同一事务），不能只依赖外键级联。
    private val repo = TaskRepository(taskDao, db)

    override suspend fun delete(kind: DeleteKind, id: String): DeleteItemOutcome = when (kind) {
        DeleteKind.TASK -> deleteTask(id)
        DeleteKind.LIST -> deleteList(id)
        DeleteKind.MEMO -> deleteMemo(id)
        DeleteKind.HABIT -> deleteHabit(id)
        DeleteKind.COURSE -> deleteCourse(id)
        DeleteKind.TIMETABLE_ARCHIVE -> deleteArchive(id)
    }

    private suspend fun deleteTask(id: String): DeleteItemOutcome {
        val tombstone = data.tombstone("task", id)
        val row = data.findTaskRow(id)
        if (row == null) return missing(tombstone)
        return try {
            withContext(Dispatchers.IO) {
                // 先逐条删除 occurrence（发 delete op/墓碑），再删任务与子任务。
                repo.delete(row)
            }
            afterDelete()
            DeleteItemOutcome(DeleteItemOutcome.RESULT_DELETED)
        } catch (e: Exception) {
            DeleteItemOutcome(DeleteItemOutcome.RESULT_FAILED, "INTERNAL")
        }
    }

    private suspend fun deleteList(id: String): DeleteItemOutcome {
        val tombstone = data.tombstone("list", id)
        val row = data.findListRow(id)
        if (row == null) return missing(tombstone)
        return try {
            val count = withContext(Dispatchers.IO) {
                db.withTransaction {
                    // 事务内校验：入队后、确认期间新加进清单的任务也算非空。
                    val count = dao.countTasksInList(row.id)
                    if (count == 0) {
                        taskDao.detachTasksFromList(row.id)
                        taskDao.deleteList(row.id)
                    }
                    count
                }
            }
            if (count > 0) {
                DeleteItemOutcome(
                    result = DeleteItemOutcome.RESULT_NOT_DELETED,
                    errorCode = "LIST_NOT_EMPTY",
                    reason = "清单内还有 $count 个任务（含已完成），未删除"
                )
            } else {
                afterDelete()
                DeleteItemOutcome(DeleteItemOutcome.RESULT_DELETED)
            }
        } catch (e: Exception) {
            DeleteItemOutcome(DeleteItemOutcome.RESULT_FAILED, "INTERNAL")
        }
    }

    private suspend fun deleteMemo(id: String): DeleteItemOutcome {
        val tombstone = data.tombstone("memo", id)
        val row = data.entity("memo", id)
        if (row == null) return missing(tombstone)
        val localId = (row.data["localId"] as? Number)?.toLong()
            ?: return DeleteItemOutcome(DeleteItemOutcome.RESULT_FAILED, "INTERNAL")
        return try {
            withContext(Dispatchers.IO) {
                db.withTransaction { habitDao.deleteMemo(localId) }
            }
            afterDelete()
            DeleteItemOutcome(DeleteItemOutcome.RESULT_DELETED)
        } catch (e: Exception) {
            DeleteItemOutcome(DeleteItemOutcome.RESULT_FAILED, "INTERNAL")
        }
    }

    private suspend fun deleteHabit(id: String): DeleteItemOutcome {
        val tombstone = data.tombstone("habit", id)
        val row = data.entity("habit", id)
        if (row == null) return missing(tombstone)
        val localId = (row.data["localId"] as? Number)?.toLong()
            ?: return DeleteItemOutcome(DeleteItemOutcome.RESULT_FAILED, "INTERNAL")
        return try {
            // 与 ScheduleViewModel.deleteHabits 一致：整批事务里先删打卡日志再删习惯。
            withContext(Dispatchers.IO) {
                db.withTransaction {
                    habitDao.deleteLogsOf(localId)
                    habitDao.deleteHabit(localId)
                }
            }
            afterDelete()
            DeleteItemOutcome(DeleteItemOutcome.RESULT_DELETED)
        } catch (e: Exception) {
            DeleteItemOutcome(DeleteItemOutcome.RESULT_FAILED, "INTERNAL")
        }
    }

    private suspend fun deleteCourse(id: String): DeleteItemOutcome {
        val tombstone = data.tombstone("course", id)
        val row = data.findCourseRow(id)
        if (row == null) return missing(tombstone)
        return try {
            withContext(Dispatchers.IO) {
                db.withTransaction { taskDao.deleteCourse(row.id) }
            }
            afterDelete()
            DeleteItemOutcome(DeleteItemOutcome.RESULT_DELETED)
        } catch (e: Exception) {
            DeleteItemOutcome(DeleteItemOutcome.RESULT_FAILED, "INTERNAL")
        }
    }

    private suspend fun deleteArchive(id: String): DeleteItemOutcome {
        val row = data.findArchiveRow(id) ?: return unchangedMissing()
        return try {
            withContext(Dispatchers.IO) {
                db.withTransaction { taskDao.deleteArchive(row.id) }
            }
            afterDelete()
            DeleteItemOutcome(DeleteItemOutcome.RESULT_DELETED)
        } catch (e: Exception) {
            DeleteItemOutcome(DeleteItemOutcome.RESULT_FAILED, "INTERNAL")
        }
    }

    private fun unchangedMissing(): DeleteItemOutcome =
        DeleteItemOutcome(DeleteItemOutcome.RESULT_NOT_FOUND, "NOT_FOUND")

    private fun missing(tombstone: app.quipo.ai.data.AiEntity?): DeleteItemOutcome =
        if (tombstone != null) {
            DeleteItemOutcome(DeleteItemOutcome.RESULT_ALREADY_DELETED, "ALREADY_DELETED")
        } else {
            DeleteItemOutcome(DeleteItemOutcome.RESULT_NOT_FOUND, "NOT_FOUND")
        }
}
