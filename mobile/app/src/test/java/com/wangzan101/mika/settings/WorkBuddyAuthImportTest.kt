package com.wangzan101.mika.settings

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkBuddyAuthImportTest {
    @Test fun nestedAuthFileBecomesNormalizedNestedJson() {
        val raw = """
            {"auth":{"accessToken":"a1","refreshToken":"r1","expiresAt":2000000000,"domain":"www.codebuddy.cn","realm":"cn"},
             "account":{"uid":"u-1","enterpriseId":"e1","nickname":"Nick"},"device_token":"d1"}
        """.trimIndent().toByteArray()
        val r = WorkBuddyAuthImport.parse(raw, "workbuddy-u-1.json")
        assertEquals(1, r.entries.size)
        assertTrue(r.errors.isEmpty())
        val e = r.entries[0]
        assertEquals("u-1", e.uid)
        val o = Json.parseToJsonElement(e.json).jsonObject
        val auth = o.getValue("auth").jsonObject
        assertEquals("a1", auth.getValue("accessToken").jsonPrimitive.content)
        assertEquals("r1", auth.getValue("refreshToken").jsonPrimitive.content)
        assertEquals("2000000000", auth.getValue("expiresAt").jsonPrimitive.content)
        assertEquals("cn", auth.getValue("realm").jsonPrimitive.content)
        assertEquals("Nick", o.getValue("account").jsonObject.getValue("nickname").jsonPrimitive.content)
        assertEquals("d1", o.getValue("device_token").jsonPrimitive.content)
    }

    @Test fun flatSnakeCaseFileInfersCnRealmAndConvertsMillis() {
        val raw = """
            {"access_token":"a2","refresh_token":"r2","expires_at":1900000000000,
             "domain":"www.workbuddy.cn","uid":"u_2","nickname":"N2"}
        """.trimIndent().toByteArray()
        val r = WorkBuddyAuthImport.parse(raw, "flat.json")
        assertEquals(1, r.entries.size)
        assertTrue(r.errors.isEmpty())
        val o = Json.parseToJsonElement(r.entries[0].json).jsonObject
        val auth = o.getValue("auth").jsonObject
        assertEquals("cn", auth.getValue("realm").jsonPrimitive.content)
        assertEquals("1900000000", auth.getValue("expiresAt").jsonPrimitive.content)
        assertEquals("a2", auth.getValue("accessToken").jsonPrimitive.content)
    }

    @Test fun cockpitArrayImportsEachCnAccountAndSkipsInvalid() {
        val raw = """
            [
              {"uid":"c1","access_token":"at1","refresh_token":"rt1","expires_at":1800000000000,"domain":"www.codebuddy.cn","email":"a@b.c"},
              {"uid":"c2","access_token":"at2","refresh_token":"rt2","domain":"","nickname":"CN"},
              {"uid":"bad uid","access_token":"x","refresh_token":"y"},
              {"uid":"c3","access_token":""}
            ]
        """.trimIndent().toByteArray()
        val r = WorkBuddyAuthImport.parse(raw, "cockpit.json")
        assertEquals(listOf("c1", "c2"), r.entries.map { it.uid })
        assertEquals(2, r.errors.size)
        val c1 = Json.parseToJsonElement(r.entries[0].json).jsonObject
        assertEquals("cn", c1.getValue("auth").jsonObject.getValue("realm").jsonPrimitive.content)
        assertEquals("1800000000", c1.getValue("auth").jsonObject.getValue("expiresAt").jsonPrimitive.content)
        assertEquals("a@b.c", c1.getValue("account").jsonObject.getValue("nickname").jsonPrimitive.content)
        val c2 = Json.parseToJsonElement(r.entries[1].json).jsonObject
        assertEquals("cn", c2.getValue("auth").jsonObject.getValue("realm").jsonPrimitive.content)
    }

    @Test fun globalAccountsAreRejected() {
        val nested = """
            {"auth":{"accessToken":"g1","refreshToken":"r1","expiresAt":1820905789,"domain":"www.workbuddy.ai"},
             "account":{"uid":"g-1"}}
        """.trimIndent().toByteArray()
        val r1 = WorkBuddyAuthImport.parse(nested, "global-intl.json")
        assertTrue(r1.entries.isEmpty())
        assertTrue(r1.errors.single().contains("只支持国内版账号"))

        val legacyIntl = """
            {"auth":{"accessToken":"g2","refreshToken":"r2","expiresAt":1820905789,"domain":"www.codebuddy.ai"},
             "account":{"uid":"g-2"}}
        """.trimIndent().toByteArray()
        val r2 = WorkBuddyAuthImport.parse(legacyIntl, "old-intl.json")
        assertTrue(r2.entries.isEmpty())
        assertTrue(r2.errors.single().contains("不支持国际版"))

        val explicitRealm = """{"uid":"g-3","access_token":"g3","realm":"global"}""".toByteArray()
        val r3 = WorkBuddyAuthImport.parse(explicitRealm, "explicit.json")
        assertTrue(r3.entries.isEmpty())
        assertTrue(r3.errors.single().contains("不支持国际版"))

        // 同一个 cockpit 数组里混有国际版时，只导入国内版账号。
        val mixed = """
            [
              {"uid":"cn1","access_token":"a1","domain":"www.codebuddy.cn"},
              {"uid":"gl1","access_token":"g1","domain":"www.workbuddy.ai"},
              {"uid":"gl2","access_token":"g2","domain":"workbuddy.ai","realm":"global"}
            ]
        """.trimIndent().toByteArray()
        val rm = WorkBuddyAuthImport.parse(mixed, "mixed.json")
        assertEquals(listOf("cn1"), rm.entries.map { it.uid })
        assertEquals(2, rm.errors.size)
    }

    @Test fun isGlobalCredentialDetectsOldAndNewIntlFiles() {
        assertTrue(WorkBuddyAuthImport.isGlobalCredential("""{"auth":{"domain":"www.codebuddy.ai"}}""".toByteArray()))
        assertTrue(WorkBuddyAuthImport.isGlobalCredential("""{"auth":{"domain":"workbuddy.ai"}}""".toByteArray()))
        assertTrue(WorkBuddyAuthImport.isGlobalCredential("""{"auth":{"realm":"global"}}""".toByteArray()))
        assertFalse(WorkBuddyAuthImport.isGlobalCredential("""{"auth":{"domain":"www.codebuddy.cn","realm":"cn"}}""".toByteArray()))
        assertFalse(WorkBuddyAuthImport.isGlobalCredential("""{"uid":"cn","access_token":"a"}""".toByteArray()))
        assertFalse(WorkBuddyAuthImport.isGlobalCredential("not json".toByteArray()))
    }

    @Test fun wrapperAndInvalidJsonReportUsefulErrors() {
        val wrapper = """{"accounts":[{"uid":"w1","access_token":"a","refresh_token":"r","domain":"www.codebuddy.cn"}]}""".toByteArray()
        assertEquals(listOf("w1"), WorkBuddyAuthImport.parse(wrapper, "w.json").entries.map { it.uid })
        val bad = WorkBuddyAuthImport.parse("not json".toByteArray(), "bad.json")
        assertTrue(bad.entries.isEmpty())
        assertTrue(bad.errors.single().contains("不是有效的 JSON"))
        val unknown = WorkBuddyAuthImport.parse("""{"foo":1}""".toByteArray(), "unknown.json")
        assertTrue(unknown.entries.isEmpty())
        assertTrue(unknown.errors.single().contains("不认识的凭证格式"))
    }
}
