package com.wangzan101.mika.core.adb

import org.junit.Assert.assertEquals
import org.junit.Test

class AdbServiceTypesTest {
    /** 系统 NsdManager 的服务类型要带结尾的点（DNS-SD 完整服务名），少了查不到 adbd。 */
    @Test
    fun dnsSdServiceNameEndsWithDot() {
        assertEquals("_adb-tls-connect._tcp.", AdbServiceTypes.dnsSd(AdbServiceTypes.CONNECT))
        assertEquals("_adb-tls-pairing._tcp.", AdbServiceTypes.dnsSd(AdbServiceTypes.PAIRING))
        assertEquals("_adb-tls-connect._tcp.", AdbServiceTypes.dnsSd("_adb-tls-connect._tcp."))
    }
}
