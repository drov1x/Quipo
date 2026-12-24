package app.quipo.widget

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import app.quipo.MainActivity

/**
 * 小组件点击 → 打开 App 里的页面。
 *
 * 路由统一走 [MainActivity.EXTRA_OPEN_TAB]（取值是 `Routes` 里的路由字符串，见 MainActivity.consumeIntent），
 * 不额外定义一套 deep link。
 */
object WidgetIntents {

    /**
     * @param requestCode 必须区分不同点击目标：PendingIntent 的 extras 不参与相等判断，
     *   同一个 requestCode 的两次点击会复用同一个 PendingIntent。
     */
    fun openRoute(context: Context, route: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            // singleTop + CLEAR_TOP：App 已在后台时走 onNewIntent 复用同一个 Activity，不会叠多层
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_OPEN_TAB, route)
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /**
     * 行首圆圈：直接在小组件里切换任务完成状态（不打开 App）。
     *
     * @param requestCode 必须与同一行「打开详情」的 requestCode 不同：
     *   PendingIntent 的 extras 不参与相等判断，同 code 会互相覆盖。
     */
    fun toggleDone(context: Context, taskId: Long, requestCode: Int): PendingIntent {
        val intent = Intent(context, WidgetActionReceiver::class.java).apply {
            action = WidgetActionReceiver.ACTION_TOGGLE_DONE
            putExtra(WidgetActionReceiver.EXTRA_TASK_ID, taskId)
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
