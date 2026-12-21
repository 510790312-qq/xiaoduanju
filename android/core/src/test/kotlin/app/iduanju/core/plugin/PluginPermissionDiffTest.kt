package app.iduanju.core.plugin

import org.junit.Assert.*
import org.junit.Test

/** U12: iOS `PermissionDiff` (STV/Plugins/PluginManifest.swift:269) + `PluginStore.validate`
 * downgrade rejection (STV/Plugins/PluginStore.swift:697-699). */
class PluginPermissionDiffTest {

    private fun manifest(
        version: String = "1.0.0",
        type: String = "video",
        adult: Boolean = false,
        http: List<String> = listOf("a.example.com"),
        media: List<String>? = null,
        cloudflare: Boolean = false,
        storage: Boolean = false,
        login: Boolean = false,
        cookieShare: String = "",
    ): PluginManifest {
        val mediaJson = media?.joinToString(",", "[", "]") { "\"$it\"" } ?: "null"
        val json = """{"schema":1,"id":"com.test.site","name":"Test","version":"$version",
            "author":{"name":"t"},"type":"$type","adult":$adult,"minAppVersion":"1.0.0",
            "entry":"main.js","capabilities":["detail","play"],
            "permissions":{"http":[${http.joinToString(",") { "\"$it\"" }}],"media":$mediaJson,
            "cloudflare":$cloudflare,"storage":$storage,"login":$login,"cookieShare":[$cookieShare]}}"""
        return PluginManifest.decode(json)
    }

    @Test fun identicalManifestsHaveEmptyDiff() {
        val d = PluginPermissionDiff.between(manifest(), manifest())
        assertTrue(d.isEmpty)
        assertFalse(d.needsConsent)
        assertTrue(d.describeLines().isEmpty())
    }

    @Test fun addedHttpDomainNeedsConsent() {
        val d = PluginPermissionDiff.between(manifest(), manifest(http = listOf("a.example.com", "b.example.com")))
        assertEquals(listOf("b.example.com"), d.addedHTTP)
        assertTrue(d.removedHTTP.isEmpty())
        assertTrue(d.needsConsent)
        assertTrue(d.describeLines().any { it.contains("新增联网域名") && it.contains("b.example.com") })
    }

    @Test fun removedHttpDomainAloneNeedsNoConsent() {
        val d = PluginPermissionDiff.between(
            manifest(http = listOf("a.example.com", "old.example.com")),
            manifest(http = listOf("a.example.com")),
        )
        assertEquals(listOf("old.example.com"), d.removedHTTP)
        assertFalse(d.needsConsent)
    }

    @Test fun mediaDiffUsesMediaDomainsWithHttpFallback() {
        // media null → mediaDomains falls back to http, so changing http also changes media.
        val d = PluginPermissionDiff.between(manifest(), manifest(http = listOf("a.example.com", "b.example.com")))
        assertEquals(listOf("b.example.com"), d.addedMedia)
        // Explicit media list: http change alone must not move media.
        val d2 = PluginPermissionDiff.between(
            manifest(media = listOf("m.example.com")),
            manifest(http = listOf("a.example.com", "b.example.com"), media = listOf("m.example.com")),
        )
        assertTrue(d2.addedMedia.isEmpty())
        assertEquals(listOf("b.example.com"), d2.addedHTTP)
    }

    @Test fun flagChanges() {
        val d = PluginPermissionDiff.between(manifest(), manifest(cloudflare = true, storage = true, login = true, adult = true))
        assertEquals(
            listOf("新增：允许过 Cloudflare 验证", "新增：插件私有存储", "新增：请你登录该站点", "新增：成人内容"),
            d.flags,
        )
        assertTrue(d.needsConsent)
        val d2 = PluginPermissionDiff.between(manifest(cloudflare = true), manifest())
        assertEquals(listOf("取消：允许过 Cloudflare 验证"), d2.flags)
        assertFalse(d2.needsConsent)
    }

    @Test fun typeChangeIsFlagged() {
        val d = PluginPermissionDiff.between(manifest(type = "video"), manifest(type = "shortdrama"))
        assertEquals(listOf("新增：类型改为 短剧"), d.flags)
        assertTrue(d.needsConsent)
    }

    @Test fun cookieShareAddAndRemove() {
        val rule = """{"from":"a.example.com","to":["b.example.com"],"names":["sid"]}"""
        val added = PluginPermissionDiff.between(manifest(), manifest(cookieShare = rule))
        assertEquals(listOf("新增：跨授权域名共享指定登录 Cookie"), added.flags)
        assertTrue(added.needsConsent)
        val removed = PluginPermissionDiff.between(manifest(cookieShare = rule), manifest())
        assertEquals(listOf("取消：部分跨域名 Cookie 共享"), removed.flags)
        assertFalse(removed.needsConsent)
    }

    @Test fun downgradeRejectedSameAndNewerAllowed() {
        assertEquals(
            "版本 1.0.1 比已安装的 1.0.2 旧",
            PluginInstallValidation.downgradeError("1.0.1", "1.0.2"),
        )
        assertNull(PluginInstallValidation.downgradeError("1.0.2", "1.0.2"))
        assertNull(PluginInstallValidation.downgradeError("1.0.3", "1.0.2"))
        assertNull(PluginInstallValidation.downgradeError("1.0.10", "1.0.9"))
        assertNull(PluginInstallValidation.downgradeError("2.0.0", null))
    }
}
