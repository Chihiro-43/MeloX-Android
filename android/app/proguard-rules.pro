# ── 2026-10-24：保留 android.util.Log 调用（性能同正式版 + 仍能抓日志）──────────
# 背景：AGP 的 `proguard-android-optimize.txt` 带 `-assumenosideeffects class
# android.util.Log`，R8 会把 Log 的 v/d/i/w/e 调用当无副作用**整条删除**
# （release dex 里 `util/Log` 引用为 0，已用 dexdump 实证）⇒ 这就是「正式版
# 抓不到日志」的真因，与 ROM 无关。
# 破解：用 `-keep` 把 android.util.Log 整个钉住。R8 不会对被 keep 的方法应用
# 无副作用假设，因此调用点全部保留；而 Log 是 framework 类、不进本包 dex，
# 对包体与优化强度零影响。debugPerf（isMinifyEnabled=true + isDebuggable=false）
# 借此同时拿到 release 级 R8 优化与可见日志。
-keep class android.util.Log {
    public static *** v(...);
    public static *** d(...);
    public static *** i(...);
    public static *** w(...);
    public static *** e(...);
    public static *** wtf(...);
    public static int println(int, java.lang.String, java.lang.String);
    public static boolean isLoggable(java.lang.String, int);
}

# JavaScript bridges are invoked by name from bundled WebView assets.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# JSON/domain objects are decoded explicitly; retain enum names used in persisted settings.
-keepclassmembers enum com.lladlam.melox.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Kotlin file-level static functions are resolved by R8 as *Kt classes.
# Retain the ones that are referenced across module boundaries or via companion objects.
-keep class com.lladlam.melox.core.account.NeteaseSessionStoreKt { *; }
-keep class com.lladlam.melox.core.provider.qqmusic.QQMusicSessionStoreKt { *; }
-keep class com.lladlam.melox.core.provider.kugou.KugouSessionStoreKt { *; }
-keep class com.lladlam.melox.core.provider.qqmusic.QQMusicApiClientKt { *; }
-keep class com.lladlam.melox.core.network.NeteaseSearchClientKt { *; }

# Android 10/EMUI crash fix: the always-composed audio-output entry must stay
# free of API-30/34 MediaRouter2 types. R8 may merge small Kotlin file facades,
# which would pull those references back into the cold-start class.
-keep class com.lladlam.melox.ui.player.MeloXAudioOutputDialogKt { *; }
-keep class com.lladlam.melox.ui.player.MeloXModernAudioOutputDialogKt { *; }

# Shizuku and optional vendor bridges are discovered through Android framework metadata.
-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**
-keep class com.lladlam.melox.platform.xiaomi.ShizukuKeepAliveService { *; }
# Keep optional vendor references behind their guarded call sites in release builds.
-keep class com.lladlam.melox.platform.xiaomi.HyperOsFocusBridge { *; }
-keep class com.lladlam.melox.platform.xiaomi.ShizukuXmsfNetworkHelper { *; }
-keep class com.lladlam.melox.platform.lyricon.MeloXLyriconBridge { *; }
-keep class org.lsposed.hiddenapibypass.** { *; }
-dontwarn org.lsposed.hiddenapibypass.**
-dontwarn com.apple.android.music.**

## Rules for NewPipeExtractor
-keep class org.mozilla.javascript.** { *; }
-keep class org.mozilla.classfile.ClassFileWriter
-dontwarn org.mozilla.javascript.tools.**

# ONNX Runtime calls Java methods/fields by name from native code
# (convertToTensorInfo -> GetMethodID). R8 must not rename or remove the
# ai.onnxruntime classes or AutoSync crashes in release builds.
-keep class ai.onnxruntime.** { *; }
-keepclassmembers class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**

# SuperLyricApi talks to an optional system service through a hidden API that
# only exists at runtime on the device; the class itself is fine.
-dontwarn android.os.ServiceManager
# The SDK is an inter-app contract (other lyric apps discover these classes),
# so keep it intact through R8.
-keep class com.hchen.superlyricapi.** { *; }

# Rhino JS engine references desktop APIs that are unavailable on Android.
-dontwarn java.beans.BeanDescriptor
-dontwarn java.beans.BeanInfo
-dontwarn java.beans.IntrospectionException
-dontwarn java.beans.Introspector
-dontwarn java.beans.PropertyDescriptor
-dontwarn javax.script.AbstractScriptEngine
-dontwarn javax.script.Bindings
-dontwarn javax.script.Compilable
-dontwarn javax.script.CompiledScript
-dontwarn javax.script.Invocable
-dontwarn javax.script.ScriptContext
-dontwarn javax.script.ScriptEngine
-dontwarn javax.script.ScriptEngineFactory
-dontwarn javax.script.ScriptException
-dontwarn javax.script.SimpleBindings
-dontwarn jdk.dynalink.**

# ── 性能诊断日志通道（2026-10-24 实测补丁）────────────────────────────────
# 上面那条 `-keep class android.util.Log` 并不能救回日志：R8 的
# `-assumenosideeffects class android.util.Log`（来自 proguard-android-optimize.txt）
# 仍然会删掉**调用点**，keep 只保证方法本身存在。dexdump 实证：加了 keep 之后
# debugPerf/release 的 dex 里 `Landroid/util/Log;->i` 引用数还是 0，一行日志都抓不到。
# 可靠做法是走 MeloXPerfLog（内部带 AtomicLong 副作用，调用点无法被优化掉）。
-keep class com.lladlam.melox.playback.MeloXPerfLog { *; }
# 临时诊断（用完即删）：转场玻璃门控日志闸门
-keep class com.lladlam.melox.playback.MeloXGlassDiag { *; }
