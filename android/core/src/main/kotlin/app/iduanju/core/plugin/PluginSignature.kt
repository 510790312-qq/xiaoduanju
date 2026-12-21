package app.iduanju.core.plugin

import app.iduanju.core.util.Base64Codec
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/**
 * Ed25519 安装验签 (U21)。
 *
 * 现状（两端共缺）：iOS 的 `PluginManifest.signingPayload` 全仓零调用，`validate()` 只取
 * `publicKey` 作 `signedBy`；Android 此前只校验 `signatureAlg == "ed25519"` 这个字符串，
 * `install()` 不校验文件哈希与签名；`fileHashes` 两端都只写不比对。
 *
 * 策略（TOFU pin + 哈希比对 + 未签名放行并标注）：
 * - 文件哈希：`PluginBundle.parse` 时就比对 manifest 声明的 `integrity.files` / 简写
 *   `integrity` 字符串与包内文件的实际 SHA-256 哈希，不符直接拒绝安装（被篡改的包在
 *   执行任何代码之前就被拦下）。这也是 `PluginHostTest.manifestAndBundle` 断言的行为。
 * - 签名：签名覆盖的载荷与 iOS `PluginManifest.signingPayload` 逐字节一致：
 *   `["idj1", id, version] + sorted "file:hash"` 行，用 `\n` 连接、UTF-8 编码；
 *   `integrity.signature = {alg: "ed25519", publicKey: base64 32 字节裸公钥, value: base64 签名}`。
 *   用 JDK 自带的 `java.security.Signature("Ed25519")` 验证，不引新依赖。
 * - TOFU pin：首次安装带签名的插件时固定其公钥（`Installed.signedBy`）；之后更新必须
 *   用同一公钥签名且验证通过，否则拒绝。带签名的插件一旦 pin 住，绝不接受未签名更新
 *   （防止攻击者把签名剥掉后降级安装）。
 * - 无签名旧插件：按现有流程放行，但不固定公钥，并在插件列表标注「未签名」。不悄悄
 *   拒绝（市面上绝大多数现有插件包都没有签名，一刀切会把用户已装的插件全堵死），
 *   也不悄悄放行（列表上看得见，作者以后补签名时首次更新即 pin 住）。
 */
object PluginSignature {

    /** iOS `PluginManifest.signingPayload`：`["idj1", id, version] + sorted "file:hash"` 行，`\n` 连接。 */
    fun signingPayload(id: String, version: String, fileHashes: Map<String, String>): ByteArray {
        val lines = fileHashes.keys.sorted().map { "$it:${fileHashes.getValue(it)}" }
        return (listOf("idj1", id, version) + lines).joinToString("\n").toByteArray(Charsets.UTF_8)
    }

    /** 包内每个文件的实际哈希（`PluginManifest.fileHash`，即 `sha256-` + base64）。 */
    fun actualFileHashes(bundle: PluginBundle): Map<String, String> =
        bundle.files.mapValues { (_, src) -> PluginManifest.fileHash(src.toByteArray(Charsets.UTF_8)) }

    /**
     * 比对 manifest 声明的 integrity 哈希与包内文件的实际哈希。
     * 声明了哈希的文件缺失或哈希不符都抛 `E_INSTALL`。无任何 integrity 声明时不做任何事。
     */
    fun verifyFileHashes(bundle: PluginBundle) {
        val m = bundle.manifest
        val declared = m.integrityFiles.toMutableMap()
        m.integrityHash?.let { if (declared[m.entry] == null) declared[m.entry] = it }
        for ((name, hash) in declared) {
            val src = bundle.files[name]
                ?: throw PluginException("E_INSTALL", "插件缺少声明了哈希的文件：$name")
            val actual = PluginManifest.fileHash(src.toByteArray(Charsets.UTF_8))
            if (actual != hash) {
                throw PluginException("E_INSTALL", "插件文件哈希不符：$name（文件可能已被篡改）")
            }
        }
    }

    /**
     * Ed25519 验证。公钥是 base64 编码的 32 字节裸公钥（iOS 规范），先包一层
     * X509 SubjectPublicKeyInfo 再交给 [KeyFactory]。任何格式错误都返回 false，不抛错。
     */
    fun verifyEd25519(publicKeyB64: String, signatureB64: String, payload: ByteArray): Boolean {
        return try {
            val rawKey = Base64Codec.decode(publicKeyB64)
            val sig = Base64Codec.decode(signatureB64)
            if (rawKey.size != 32 || sig.size != 64) return false
            // Ed25519 SPKI DER 前缀（302a300506032b6570032100）+ 32 字节裸公钥。
            val spkiPrefix = byteArrayOf(
                0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00,
            )
            val key = KeyFactory.getInstance("Ed25519")
                .generatePublic(X509EncodedKeySpec(spkiPrefix + rawKey))
            val verifier = Signature.getInstance("Ed25519")
            verifier.initVerify(key)
            verifier.update(payload)
            verifier.verify(sig)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 安装时完整校验（接进 `PluginStore.prepareInstall`，在探针执行脚本之前）：
     * 文件哈希 → 未签名处理 → 公钥 pin 比对 → Ed25519 签名验证。
     * @param pinnedPublicKey 首次安装时固定下来的公钥（`Installed.signedBy`），首次安装为 null。
     * @return 要固定下来的公钥；无签名插件返回 null（调用方不 pin，列表标注「未签名」）。
     * @throws PluginException 哈希不符 / 签名无效 / 公钥更换 / 已 pin 的插件收到未签名更新。
     */
    fun verifyForInstall(bundle: PluginBundle, pinnedPublicKey: String?): String? {
        verifyFileHashes(bundle)
        val m = bundle.manifest
        val key = m.signaturePublicKey
        val value = m.signatureValue
        if (key.isNullOrBlank() || value.isNullOrBlank()) {
            if (pinnedPublicKey != null) {
                throw PluginException(
                    "E_INSTALL",
                    "插件更新缺少签名：该插件首次安装时已固定签名公钥，不接受未签名更新",
                )
            }
            return null
        }
        if (pinnedPublicKey != null && key != pinnedPublicKey) {
            throw PluginException("E_INSTALL", "插件签名公钥与首次安装时不一致，插件可能已被替换")
        }
        val declared = m.integrityFiles.ifEmpty {
            m.integrityHash?.let { mapOf(m.entry to it) }.orEmpty()
        }
        val hashes = declared.ifEmpty { actualFileHashes(bundle) }
        val payload = signingPayload(m.id, m.version, hashes)
        if (!verifyEd25519(key, value, payload)) {
            throw PluginException("E_INSTALL", "插件签名验证失败：签名与插件内容不符")
        }
        return key
    }
}
