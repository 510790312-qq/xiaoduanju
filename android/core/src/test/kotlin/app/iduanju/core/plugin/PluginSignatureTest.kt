package app.iduanju.core.plugin

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

/** U21 Ed25519 安装验签：载荷格式、好签名、坏签名、哈希不符、换公钥、未签名策略。 */
class PluginSignatureTest {

    private val src = "export default { home() {} }"
    private val id = "com.example.test.video"

    private fun baseManifest(): JSONObject = JSONObject(
        """{"schema":1,"id":"$id","name":"Test","version":"1.0.0","author":{"name":"t"},
        "type":"video","adult":false,"minAppVersion":"1.0","entry":"main.js","permissions":{"http":["*.example.com"],"media":["cdn.example.net"],"storage":true},
        "capabilities":["home","detail","play"],"settings":[]}""",
    )

    private fun bundleText(src: String, integrity: JSONObject?, version: String = "1.0.0"): String {
        val m = baseManifest()
        if (version != "1.0.0") m.put("version", version)
        if (integrity != null) m.put("integrity", integrity)
        return JSONObject().put("manifest", m).put("files", JSONObject().put("main.js", src)).toString()
    }

    private fun genKey(): KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    private fun rawPublicB64(kp: KeyPair): String {
        val encoded = kp.public.encoded // X509 SPKI：12 字节前缀 + 32 字节裸公钥
        assertEquals(44, encoded.size)
        return Base64.getEncoder().encodeToString(encoded.copyOfRange(encoded.size - 32, encoded.size))
    }

    private fun sign(kp: KeyPair, version: String, hashes: Map<String, String>): String {
        val payload = PluginSignature.signingPayload(id, version, hashes)
        val s = Signature.getInstance("Ed25519")
        s.initSign(kp.private)
        s.update(payload)
        return Base64.getEncoder().encodeToString(s.sign())
    }

    /** 带 files + signature 的完整 integrity 块（哈希与签名均为当前 src/version 算出）。 */
    private fun signedIntegrity(src: String, kp: KeyPair, version: String = "1.0.0"): JSONObject {
        val hash = PluginManifest.fileHash(src.toByteArray(Charsets.UTF_8))
        return JSONObject()
            .put("files", JSONObject().put("main.js", hash))
            .put(
                "signature",
                JSONObject().put("alg", "ed25519")
                    .put("publicKey", rawPublicB64(kp))
                    .put("value", sign(kp, version, mapOf("main.js" to hash))),
            )
    }

    private fun signedBundle(src: String, kp: KeyPair, version: String = "1.0.0"): PluginBundle =
        PluginBundle.parse(bundleText(src, signedIntegrity(src, kp, version), version))

    @Test fun signingPayloadMatchesIosFormat() {
        val payload = PluginSignature.signingPayload(id, "1.0.0", mapOf("z.js" to "sha256-Z", "a.js" to "sha256-A"))
        // iOS PluginManifest.signingPayload：["idj1", id, version] + 按文件名排序的 "file:hash" 行，\n 连接。
        assertEquals("idj1\n$id\n1.0.0\na.js:sha256-A\nz.js:sha256-Z", payload.toString(Charsets.UTF_8))
    }

    @Test fun goodSignatureVerifiesAndReturnsKeyToPin() {
        val kp = genKey()
        val bundle = signedBundle(src, kp)
        assertEquals(rawPublicB64(kp), PluginSignature.verifyForInstall(bundle, null))
        // 同一公钥更新：pin 住后再次校验仍通过。
        assertEquals(rawPublicB64(kp), PluginSignature.verifyForInstall(bundle, rawPublicB64(kp)))
    }

    @Test fun badSignatureRejected() {
        val kp = genKey()
        val good = signedIntegrity(src, kp)
        val badValue = good.getJSONObject("signature").getString("value").let {
            it.dropLast(1) + if (it.last() == 'A') 'B' else 'A'
        }
        good.getJSONObject("signature").put("value", badValue)
        val bundle = PluginBundle.parse(bundleText(src, good))
        try {
            PluginSignature.verifyForInstall(bundle, null)
            fail("bad signature must fail")
        } catch (e: PluginException) {
            assertTrue(e.message!!.contains("签名验证失败"))
        }
    }

    @Test fun signatureFromOtherKeyRejected() {
        val kpA = genKey()
        val kpB = genKey()
        // manifest 宣称 A 的公钥，签名却是 B 签的。
        val hash = PluginManifest.fileHash(src.toByteArray(Charsets.UTF_8))
        val integ = JSONObject()
            .put("files", JSONObject().put("main.js", hash))
            .put(
                "signature",
                JSONObject().put("alg", "ed25519")
                    .put("publicKey", rawPublicB64(kpA))
                    .put("value", sign(kpB, "1.0.0", mapOf("main.js" to hash))),
            )
        val bundle = PluginBundle.parse(bundleText(src, integ))
        try {
            PluginSignature.verifyForInstall(bundle, null)
            fail("signature from another key must fail")
        } catch (e: PluginException) {
            assertTrue(e.message!!.contains("签名验证失败"))
        }
    }

    @Test fun versionChangeInvalidatesSignature() {
        val kp = genKey()
        // 按 1.0.0 签名，manifest 版本改成 1.0.1 后载荷变了，签名必须失效。
        val bundle = PluginBundle.parse(bundleText(src, signedIntegrity(src, kp, "1.0.0"), "1.0.1"))
        try {
            PluginSignature.verifyForInstall(bundle, null)
            fail("version bump must invalidate the signature")
        } catch (e: PluginException) {
            assertTrue(e.message!!.contains("签名验证失败"))
        }
    }

    @Test fun keyChangeRejected() {
        val kp = genKey()
        val bundle = signedBundle(src, kp)
        try {
            PluginSignature.verifyForInstall(bundle, rawPublicB64(genKey()))
            fail("changed public key must fail")
        } catch (e: PluginException) {
            assertTrue(e.message!!.contains("公钥"))
        }
    }

    @Test fun unsignedUpdateToPinnedPluginRejected() {
        val kp = genKey()
        val unsigned = PluginBundle.parse(bundleText(src, null))
        try {
            PluginSignature.verifyForInstall(unsigned, rawPublicB64(kp))
            fail("unsigned update to a pinned plugin must fail")
        } catch (e: PluginException) {
            assertTrue(e.message!!.contains("缺少签名"))
        }
    }

    @Test fun unsignedFirstInstallAllowedAndReturnsNull() {
        val unsigned = PluginBundle.parse(bundleText(src, null))
        assertNull(PluginSignature.verifyForInstall(unsigned, null))
    }

    @Test fun malformedKeyOrSignatureRejectedNotCrash() {
        val kp = genKey()
        val integ = signedIntegrity(src, kp)
        integ.getJSONObject("signature").put("publicKey", "!!!not-base64!!!")
        val bundle = PluginBundle.parse(bundleText(src, integ))
        try {
            PluginSignature.verifyForInstall(bundle, null)
            fail("malformed public key must fail")
        } catch (e: PluginException) {
            assertTrue(e.message!!.contains("签名验证失败"))
        }
        // 31 字节公钥（长度不对）直接返回 false，不抛错。
        val shortKey = Base64.getEncoder().encodeToString(ByteArray(31))
        assertFalse(PluginSignature.verifyEd25519(shortKey, "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA==", ByteArray(0)))
    }

    @Test fun shorthandIntegrityHashMismatchFailsAtParse() {
        // 与 PluginHostTest.manifestAndBundle 43–44 行同断言：简写哈希不符时解析即抛错。
        val badStr = JSONObject().put("manifest", baseManifest().put("integrity", "sha256-AAAA"))
            .put("files", JSONObject().put("main.js", src)).toString()
        try {
            PluginBundle.parse(badStr)
            fail("mismatched string integrity must fail")
        } catch (_: PluginException) {
        }
        val goodHash = PluginManifest.fileHash(src.toByteArray(Charsets.UTF_8))
        val goodStr = JSONObject().put("manifest", baseManifest().put("integrity", goodHash))
            .put("files", JSONObject().put("main.js", src)).toString()
        assertEquals(goodHash, PluginBundle.parse(goodStr).manifest.integrityHash)
        assertNull(PluginSignature.verifyForInstall(PluginBundle.parse(goodStr), null))
    }

    @Test fun integrityFilesMismatchFailsAtParse() {
        val integ = JSONObject().put("files", JSONObject().put("main.js", "sha256-AAAA"))
        try {
            PluginBundle.parse(bundleText(src, integ))
            fail("mismatched files hash must fail")
        } catch (e: PluginException) {
            assertTrue(e.message!!.contains("哈希不符"))
        }
    }

    @Test fun tamperedContentFailsAtParse() {
        val kp = genKey()
        val integ = signedIntegrity(src, kp)
        // 改了脚本内容但声明的哈希还是旧的——解析时即拦下，根本到不了验签。
        try {
            PluginBundle.parse(bundleText("export default { home() { /* tampered */ } }", integ))
            fail("tampered content must fail hash check")
        } catch (e: PluginException) {
            assertTrue(e.message!!.contains("哈希不符"))
        }
    }

    @Test fun incompleteSignatureBlockIsManifestProblem() {
        val integ = JSONObject()
            .put("signature", JSONObject().put("alg", "ed25519").put("publicKey", rawPublicB64(genKey())))
        val m = PluginManifest.decode(baseManifest().put("integrity", integ))
        assertTrue(m.problems().any { it.contains("signature.value") })
        try {
            PluginBundle.parse(bundleText(src, integ))
            fail("incomplete signature block must fail manifest validation")
        } catch (e: PluginException) {
            assertTrue(e.message!!.contains("signature.value"))
        }
    }
}
