package com.wangzan101.mika.about

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdateAutoDownloadTest {
    private val release = ReleaseInfo("0.2.0", "Mika 0.2.0", "", null, "https://github.com/example/releases", "https://relay.sxliuyu.bond/mika/mika-0.2.0.apk")

    @Test fun downloadsOnceOnWifi() {
        assertEquals(release.apkUrl, UpdateAutoDownload.next(release, onWifi = true, attemptedUrl = null))
        assertNull(UpdateAutoDownload.next(release, onWifi = true, attemptedUrl = release.apkUrl))
    }

    @Test fun skipsWithoutWifiOrRelease() {
        assertNull(UpdateAutoDownload.next(release, onWifi = false, attemptedUrl = null))
        assertNull(UpdateAutoDownload.next(null, onWifi = true, attemptedUrl = null))
        assertNull(UpdateAutoDownload.next(release.copy(apkUrl = null), onWifi = true, attemptedUrl = null))
    }
}
