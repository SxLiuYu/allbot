package com.wangzan101.mika.core.phone

/** 只读手机数据工具的参数。文字上限只裁输出，不影响读屏本身。 */
data class PhoneScreenOptions(
    val ocr: Boolean = true,
    val elements: Boolean = false,
    val maxChars: Int = 8000,
)

/** 屏上的一个可读元素；bounds 与无障碍树一致，为 0–999。 */
data class PhoneElementInfo(
    val role: String,
    val name: String,
    val bounds: List<Int>,
    val clickable: Boolean,
    val editable: Boolean,
    val secret: Boolean,
)

/** 当前主屏的只读快照。 */
data class PhoneScreenData(
    val packageName: String?,
    val appLabel: String?,
    val width: Int,
    val height: Int,
    val text: String,
    val usedOcr: Boolean,
    val ocrStatus: String,
    val protected: Boolean,
    val truncated: Boolean,
    val elements: List<PhoneElementInfo>?,
    val capturedAtMs: Long,
)

data class PhoneAppInfo(val packageName: String, val label: String)

/** [total] 是过滤后的总数，[apps] 已按 limit 截断。 */
data class PhoneAppsResult(val total: Int, val apps: List<PhoneAppInfo>)

/** 一条通知；[packageName]、[title]、[text] 拿不到时为 null。 */
data class PhoneNotificationInfo(
    val atMs: Long,
    val packageName: String?,
    val title: String?,
    val text: String?,
)

/** code 是直接给电脑看的稳定错误码，message 是可读说明。 */
class PhoneDataException(val code: String, message: String) : Exception(message)

/** 手机数据端口：只读，三个方法都不改手机状态。 */
interface PhoneDataPort {
    suspend fun screen(options: PhoneScreenOptions): PhoneScreenData
    suspend fun apps(query: String?, limit: Int): PhoneAppsResult
    suspend fun notifications(limit: Int, sinceMs: Long?): List<PhoneNotificationInfo>
}
