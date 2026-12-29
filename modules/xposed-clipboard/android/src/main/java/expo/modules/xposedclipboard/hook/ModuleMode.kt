package expo.modules.xposedclipboard.hook

import android.content.SharedPreferences

/**
 * LSPosed 远程偏好中的模块运行模式（App 写入，SystemUI/system_server/Gboard 进程读取）。
 *
 * 单 APK 双模式：非 root 模式不安装任何 LSPosed 钩子；只有 root 模式才启用
 * 剪贴板桥、SystemUI 引擎、通知验证码截获、局域网补权与 Gboard 增强。
 * 未写入时按 root 兼容旧版本行为。
 */
internal object ModuleMode {
    const val GROUP = "syncclipboard_mode"
    const val KEY = "appMode"
    const val ROOT = "root"
    const val NON_ROOT = "nonroot"

    fun isRoot(prefs: SharedPreferences?): Boolean =
        (prefs?.getString(KEY, ROOT) ?: ROOT) != NON_ROOT
}
