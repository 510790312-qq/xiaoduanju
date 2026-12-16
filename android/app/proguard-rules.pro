# 瘦身 R8 规则：只裁未用类/资源，不改名。
# 原因：TVBox JAR 蜘蛛与插件经 DexClassLoader 加载，编译期链接宿主类名/签名
# （com.github.catvod.*、Gson、OkHttp、org.json、jsoup 等）；Chaquopy/QuickJS/Rhino
# 脚本回调 Java；ML Kit/sherpa-onnx/TDLib 走 JNI。改名会静默打断这些兼容路径，
# 故 -dontobfuscate，收益来自 tree-shaking（图标库等未用类）。
-dontobfuscate
# 优化保留默认（proguard-android-optimize），但关掉可能改变反射语义的激进优化：
# 不做字节码优化：全 keep 宿主面下优化收益小且本机 R8 优化阶段内存爆满；收益靠裁剪。
-dontoptimize

# 本应用与 core：插件/JAR/脚本可能反射任意宿主类，整包保留。
-keep class app.iduanju.** { *; }
-keep class com.github.catvod.** { *; }

# JAR 蜘蛛编译期链接的宿主第三方 API 面（类名+签名必须原样保留）。
-keep class com.google.gson.** { *; }
-keep class okhttp3.** { *; }
-keep class okio.** { *; }
-keep class org.json.** { *; }
-keep class org.jsoup.** { *; }

# 脚本运行时回调 Java（Python/JS/Rhino）。
-keep class com.chaquo.** { *; }
-keep class com.whl.quickjs.** { *; }
-keep class wang.harlon.** { *; }
-keep class org.mozilla.javascript.** { *; }
-keep class com.sun.jna.** { *; }

# JNI 原生库 Java 侧（无 consumer rules 的 sherpa-onnx/haze 一并保）。
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keep class org.drinkless.** { *; }
-keep class dev.chrisbanes.haze.** { *; }
-keepclasseswithmembernames class * { native <methods>; }

# media3 格式模块靠反射按 classpath 加载（DASH/SmoothStreaming/RTSP/RTMP/FFmpeg 扩展）。
-keep class androidx.media3.** { *; }

# ML Kit / GMS（consumer rules 之外再保模型与识别器入口）。
-keep class com.google.mlkit.** { *; }
-keep class com.google.android.gms.** { *; }

# Kotlin 序列化/反射元数据与协程续体。
-keepattributes Signature, InnerClasses, EnclosingMethod, *Annotation*, RuntimeVisibleAnnotations
-keep class kotlin.Metadata { *; }
-keepclassmembers class **$WhenMappings { <fields>; }
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
# Rhino 自带桌面调试器引用 AWT/Swing，Android 上不存在也永不加载。
-dontwarn java.awt.**
-dontwarn java.beans.**
-dontwarn javax.swing.**

# JAR 宿主签名可能暴露的集合类型 + ML Kit datatransport 按名字发现 + WebView JS 桥。
-keep class androidx.collection.** { *; }
-keep class com.google.android.datatransport.cct.CctBackendFactory { *; }
-keepclassmembers class * { @android.webkit.JavascriptInterface <methods>; }
