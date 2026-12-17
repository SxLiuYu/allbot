package com.wangzan101.mika.phone

import android.content.Context
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.a11y.PhoneOcr
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.cap.phone.a11y.ScreenReader
import com.wangzan101.mika.cap.phone.a11y.launchableApps
import com.wangzan101.mika.core.phone.PhoneAppsResult
import com.wangzan101.mika.core.phone.PhoneAppInfo
import com.wangzan101.mika.core.phone.PhoneDataException
import com.wangzan101.mika.core.phone.PhoneDataPort
import com.wangzan101.mika.core.phone.PhoneElementInfo
import com.wangzan101.mika.core.phone.PhoneNotificationInfo
import com.wangzan101.mika.core.phone.PhoneScreenData
import com.wangzan101.mika.core.phone.PhoneScreenOptions
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.VisibleTextLine
import com.wangzan101.mika.core.userscreen.UserScreenText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** 把手机已有的读屏能力接成只读端口。只走无障碍树、本机 OCR 和包管理器,不操作手机。 */
class AndroidPhoneData(private val context: Context) : PhoneDataPort {

    override suspend fun screen(options: PhoneScreenOptions): PhoneScreenData {
        val service = ScreenAccessibility.instance.value
            ?: throw PhoneDataException("accessibility_unavailable", "无障碍服务未开启或已断开")
        val allWindows = service.windowsOn(Display.DEFAULT_DISPLAY)
        val metrics = realMetrics() ?: context.resources.displayMetrics
        val width = metrics.widthPixels
        val height = metrics.heightPixels

        // 先看前台包名、过应用访问规则，再读无障碍树：被禁用的 App 连树都不读
        val access = (context.applicationContext as? MikaApp)?.appAccess?.current()
        val pkg = ScreenReader.topPackage(allWindows)
        val denial = access?.denial(pkg)
        if (denial != null) {
            throw PhoneDataException(denial.code, "当前应用被应用访问规则禁止读取：${denial.packageName ?: pkg ?: ""}")
        }
        // 分屏/弹窗里可能同时有别的 App：被应用访问禁用的窗口也整窗跳过，不只拦最上面那个
        val windows = allWindows.filter { w ->
            w.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                (w.root?.packageName?.toString()?.let { access?.denial(it) == null } ?: true)
        }
        val read = ScreenReader.read(windows, width, height)

        val snapshot = ScreenSnapshot(
            snapshotId = "phone-data-${System.currentTimeMillis()}",
            packageName = pkg,
            elements = read.entries.map { it.element },
            width = width,
            height = height,
            hasWindow = read.anyAppWindow,
            windows = read.windows,
        )

        var ocrLines: List<VisibleTextLine>? = null
        var protected = false
        var ocrStatus = "skipped"
        // 防截屏页面只有试了截图才会报 Secure：ocr=false 也截一次，只判保护、不认字
        val shot = service.takeMainScreenshot()
        if (options.ocr) {
            ocrStatus = "not_needed"
            when (shot) {
                is ScreenAccessibility.MainShot.Ok -> {
                    if (UserScreenText.needsOcr(snapshot)) {
                        val copy = shot.bitmap.copy(Bitmap.Config.ARGB_8888, false)
                        shot.bitmap.recycle()
                        ocrLines = try {
                            withTimeoutOrNull(OCR_TIMEOUT_MS) { PhoneOcr.read(copy) }
                        } catch (e: CancellationException) {
                            // 认字没跑完时 PhoneOcr 不会回收位图;取消要往上传,位图先还回去
                            if (!copy.isRecycled) copy.recycle()
                            throw e
                        } catch (e: Exception) {
                            if (!copy.isRecycled) copy.recycle()
                            null
                        }
                        ocrStatus = if (ocrLines == null) "failed" else "ok"
                    } else {
                        shot.bitmap.recycle()
                    }
                }
                ScreenAccessibility.MainShot.Secure -> {
                    protected = true
                    ocrStatus = "secure"
                }
                is ScreenAccessibility.MainShot.Failed -> ocrStatus = "screenshot_failed"
            }
        } else {
            when (shot) {
                is ScreenAccessibility.MainShot.Ok -> shot.bitmap.recycle()
                ScreenAccessibility.MainShot.Secure -> {
                    protected = true
                    ocrStatus = "secure"
                }
                is ScreenAccessibility.MainShot.Failed -> Unit
            }
        }

        val (lines, usedOcr) = UserScreenText.lines(snapshot, ocrLines)
        val full = lines.joinToString("\n") { it.text }
        val truncated = full.length > options.maxChars
        // 密码元素已被过滤掉，留下的 secret 恒为 false
        val elements = if (options.elements) snapshot.elements
            .filter { !it.secret }
            .take(MAX_ELEMENTS)
            .map { PhoneElementInfo(it.role, it.name, it.bounds, it.clickable, it.editable, false) }
        else null
        return PhoneScreenData(
            packageName = pkg,
            appLabel = pkg?.let(::appLabel),
            width = width,
            height = height,
            text = if (truncated) full.take(options.maxChars) else full,
            usedOcr = usedOcr,
            ocrStatus = ocrStatus,
            protected = protected,
            truncated = truncated,
            elements = elements,
            capturedAtMs = System.currentTimeMillis(),
        )
    }

    override suspend fun apps(query: String?, limit: Int): PhoneAppsResult {
        val all = launchableApps(context.packageManager, context.packageName)
        val q = query?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()
        val filtered = if (q == null) all else all.filter { (pkg, label) ->
            pkg.lowercase().contains(q) || label.lowercase().contains(q)
        }
        return PhoneAppsResult(
            total = filtered.size,
            apps = filtered.take(limit).map { (pkg, label) -> PhoneAppInfo(pkg, label) },
        )
    }

    override suspend fun notifications(limit: Int, sinceMs: Long?): List<PhoneNotificationInfo> =
        ScreenAccessibility.recentNotifications(limit, sinceMs)

    private fun realMetrics(): DisplayMetrics? = runCatching {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return null
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return null
        val metrics = DisplayMetrics()
        display.getRealMetrics(metrics)
        metrics.takeIf { it.widthPixels > 0 && it.heightPixels > 0 }
    }.getOrNull()

    private fun appLabel(pkg: String): String? = runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrNull()

    private companion object {
        const val OCR_TIMEOUT_MS = 4_000L
        const val MAX_ELEMENTS = 200
    }
}
