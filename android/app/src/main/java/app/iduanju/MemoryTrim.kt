package app.iduanju

import android.content.ComponentCallbacks2

/**
 * Android 17 内存上限（对所有应用生效）：界面不可见时限额约为可见时一半，
 * 后台音乐/听书时整个进程（含图片缓存）都按不可见限额计。
 * 界面不可见或内存紧张时释放图片内存缓存（磁盘缓存保留，回前台不重新下载），
 * 不碰播放器与前台服务。
 */
object MemoryTrim {
    fun shouldClearImageMemoryCache(level: Int): Boolean =
        level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
}
