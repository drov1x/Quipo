package app.quipo.ai.agent

import app.quipo.ai.contract.AiContract
import app.quipo.ai.model.AiPermission
import java.time.ZoneId

/**
 * 系统提示分两段：
 * - 稳定段：身份、工具规则、同步/删除/课表口径、不可信内容提示、权限；同一权限下逐字节不变，利于上下文缓存；
 * - 动态段：当前时间/时区，作为每个用户轮次前的尾部 system 消息写入历史。
 *
 * 文案来自 `contracts/ai/v1` canonical（经 [AiContract] 读取打包资源），不在本文件手写。
 */
internal object SystemPrompt {
    fun stable(permission: AiPermission): String = AiContract.stablePrompt(permission)

    fun dynamic(nowMillis: Long, zone: ZoneId): String = AiContract.dynamicTime(nowMillis, zone)
}
