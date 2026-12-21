package app.iduanju.core.plugin

/**
 * U12: iOS `PermissionDiff` (STV/Plugins/PluginManifest.swift:269) — what changed between two
 * versions of a plugin, shown before an update is applied.
 *
 * Pure data + pure computation (no Android, no I/O): the install flow in app
 * `PluginStore` computes this from the installed manifest and the new one, and the UI shows
 * [describeLines] in a confirmation dialog when [needsConsent] is true.
 */
data class PluginPermissionDiff(
    val addedHTTP: List<String> = emptyList(),
    val removedHTTP: List<String> = emptyList(),
    val addedMedia: List<String> = emptyList(),
    val removedMedia: List<String> = emptyList(),
    /** e.g. "新增：允许过 Cloudflare 验证" / "取消：插件私有存储" (same wording as iOS). */
    val flags: List<String> = emptyList(),
) {
    /** iOS: consent is needed for added domains, or any flag starting with "新增". Removals alone don't need consent. */
    val needsConsent: Boolean get() = addedHTTP.isNotEmpty() || addedMedia.isNotEmpty() || flags.any { it.startsWith("新增") }
    val isEmpty: Boolean get() = addedHTTP.isEmpty() && removedHTTP.isEmpty() && addedMedia.isEmpty() && removedMedia.isEmpty() && flags.isEmpty()

    /** Human-readable lines for the update confirmation dialog. */
    fun describeLines(): List<String> = buildList {
        if (addedHTTP.isNotEmpty()) add("新增联网域名：${addedHTTP.joinToString("、")}")
        if (removedHTTP.isNotEmpty()) add("移除联网域名：${removedHTTP.joinToString("、")}")
        if (addedMedia.isNotEmpty()) add("新增媒体域名：${addedMedia.joinToString("、")}")
        if (removedMedia.isNotEmpty()) add("移除媒体域名：${removedMedia.joinToString("、")}")
        addAll(flags)
    }

    fun describe(): String = describeLines().joinToString("；")

    companion object {
        fun between(old: PluginManifest, new: PluginManifest): PluginPermissionDiff {
            val oh = old.httpDomains.toSet(); val nh = new.httpDomains.toSet()
            val om = old.mediaDomains.toSet(); val nm = new.mediaDomains.toSet()
            val flags = ArrayList<String>()
            fun flag(name: String, a: Boolean, b: Boolean) {
                if (a != b) flags.add((if (b) "新增：" else "取消：") + name)
            }
            flag("允许过 Cloudflare 验证", old.cloudflare, new.cloudflare)
            flag("插件私有存储", old.storage, new.storage)
            flag("请你登录该站点", old.login, new.login)
            flag("成人内容", old.adult, new.adult)
            fun shareKey(r: CookieShareRule) =
                "${r.from}->${r.to.sorted().joinToString(",")}[${r.names.sorted().joinToString(",")}]"
            val oldShare = old.cookieShare.map(::shareKey).toSet()
            val newShare = new.cookieShare.map(::shareKey).toSet()
            if (newShare.subtract(oldShare).isNotEmpty()) flags.add("新增：跨授权域名共享指定登录 Cookie")
            else if (oldShare.subtract(newShare).isNotEmpty()) flags.add("取消：部分跨域名 Cookie 共享")
            if (old.type != new.type) flags.add("新增：类型改为 ${new.type?.label ?: new.typeRaw}")
            return PluginPermissionDiff(
                addedHTTP = (nh - oh).sorted(),
                removedHTTP = (oh - nh).sorted(),
                addedMedia = (nm - om).sorted(),
                removedMedia = (om - nm).sorted(),
                flags = flags,
            )
        }
    }
}

/** U12: iOS `PluginStore.validate` (STV/Plugins/PluginStore.swift:690-704) — install-time checks that
 * need no engine and no I/O. */
object PluginInstallValidation {
    /** Reject a version older than the installed one; null when the install may proceed. */
    fun downgradeError(newVersion: String, existingVersion: String?): String? {
        if (existingVersion == null) return null
        return if (PluginManifest.compare(newVersion, existingVersion) < 0)
            "版本 $newVersion 比已安装的 $existingVersion 旧" else null
    }
}
