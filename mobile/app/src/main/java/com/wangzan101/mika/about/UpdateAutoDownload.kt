package com.wangzan101.mika.about

/** 有新版时在 Wi-Fi 下自动下一次,同一版本 URL 每个进程只试一次;没 Wi-Fi 不偷跑流量。 */
object UpdateAutoDownload {
    fun next(release: ReleaseInfo?, onWifi: Boolean, attemptedUrl: String?): String? {
        val url = release?.apkUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (!onWifi || url == attemptedUrl) return null
        return url
    }
}
