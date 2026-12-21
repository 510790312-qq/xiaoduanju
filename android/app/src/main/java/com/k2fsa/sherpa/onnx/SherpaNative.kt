package com.k2fsa.sherpa.onnx

/**
 * Native library loading for sherpa-onnx.
 *
 * 瘦身：libonnxruntime.so + libsherpa-onnx-jni.so 不再打包进 APK（压缩后约 7.5MB），
 * 首次使用原声识别/麦克风时随识别模型一起下载到 filesDir 并校验 SHA-256 后
 * 由应用层 System.load 绝对路径，再把 [loaded] 置 true；本包的 companion init
 * 见 loaded 即跳过 loadLibrary。未预加载时回退 loadLibrary（本地调试包若自带 jniLibs）。
 */
object SherpaNative {
    @Volatile var loaded: Boolean = false

    fun ensureLoaded() {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            System.loadLibrary("sherpa-onnx-jni")
            loaded = true
        }
    }
}
