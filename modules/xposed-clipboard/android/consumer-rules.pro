# LSPosed 通过 java_init.list 中的类名加载模块入口，必须保留类名与成员。
-keep class expo.modules.xposedclipboard.hook.XposedClipboardEntry { *; }
-keep class expo.modules.xposedclipboard.hook.** { *; }
-keep class expo.modules.xposedclipboard.gboard.GboardHooks { *; }
-keep class expo.modules.xposedclipboard.gboard.GboardPolicy { *; }
-keep class expo.modules.xposedclipboard.gboard.GboardHistoryRules { *; }
-keep class expo.modules.xposedclipboard.gboard.GboardMerge { *; }

# Expo 模块与 ContentProvider 由清单/自动链接按名称加载。
-keep class expo.modules.xposedclipboard.XposedClipboardModule { *; }
-keep class expo.modules.xposedclipboard.XposedEngineModule { *; }
-keep class expo.modules.xposedclipboard.XposedClipboardProvider { *; }
-keep class expo.modules.xposedclipboard.gboard.GboardSettingsModule { *; }
-keep class expo.modules.xposedclipboard.gboard.GboardImageProvider { *; }

# 跨进程回调 AIDL 的 Stub / Proxy 需要保留。
-keep class expo.modules.xposedclipboard.IXposedClipboardCallback { *; }
-keep class expo.modules.xposedclipboard.IXposedClipboardCallback$Stub { *; }
-keep class expo.modules.xposedclipboard.IXposedClipboardCallback$Stub$Proxy { *; }

# libxposed API 由框架在运行时提供，不在 APK 中；service 用于应用进程连接 LSPosed。
-dontwarn io.github.libxposed.**

# SystemUI 后台引擎（移植自 syncclipboard-xposed）：只保留反射/序列化/Room 必需项，
# 其余引擎类交给 R8 正常裁剪与混淆。
-keep class io.github.erenche.syncclipboard.bridge.** { *; }
-keep class io.github.erenche.syncclipboard.xposed.hook.** { *; }
-keep class io.github.erenche.syncclipboard.common.BuildConfig { *; }
-keep class io.github.erenche.syncclipboard.xposed.BuildConfig { *; }
-keep class io.github.erenche.syncclipboard.xposed.history.db.** { *; }
-keep class * extends androidx.room.RoomDatabase { *; }
-keep,includedescriptorclasses class io.github.erenche.syncclipboard.**$$serializer { *; }
-keepclassmembers class io.github.erenche.syncclipboard.** { *** Companion; }
-keepclasseswithmembers class io.github.erenche.syncclipboard.** { kotlinx.serialization.KSerializer serializer(...); }
-dontwarn io.ktor.**
-dontwarn org.slf4j.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-keep class io.github.libxposed.service.** { *; }

# DexKit 通过 JNI 反射访问，保留其桥接类与注解。
-keep class org.luckypray.dexkit.** { *; }
-keepclasseswithmembernames class * { native <methods>; }
