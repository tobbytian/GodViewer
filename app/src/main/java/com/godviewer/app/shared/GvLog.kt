package com.godviewer.app.shared

import android.util.Log
import com.godviewer.app.BuildConfig
import com.godviewer.app.shared.diag.DiagBuffer

/**
 * 模块日志：同时写 logcat、libxposed 框架日志与 [DiagBuffer]（**全量 debug，不只闪退**）。
 *
 * 宿主进程 logcat 搜 `GodViewer`；目标进程（frameworkSink 已注入）logcat tag 用中性前缀
 * [NEUTRAL_PREFIX] 防被目标应用辨识，debug 构建仍保留 `GodViewer` 便于调试过滤。
 * LSPosed 框架日志与 DiagBuffer 记录的是同一 fullTag。目标进程会把 ring 落盘
 * `diag-ring.txt`（见 [GvDirs]），并 best-effort 推到宿主；设置页可复制全量调试日志 / 清空。
 *
 * API 102 迁移：框架日志经 [frameworkSink]（GodViewerModule.onModuleLoaded 注入 `module.log`），
 * 不再使用旧 `XposedBridge.log`；宿主进程 sink 为空，仅 logcat + DiagBuffer。
 */
object GvLog {
    private const val HOST_PREFIX = "GodViewer"

    /** 目标进程 logcat 中性 tag 前缀（release 生效；debug 构建保留 [HOST_PREFIX]）。 */
    private const val NEUTRAL_PREFIX = "SysUtil"

    /** libxposed 框架日志出口；target 进程由 GodViewerModule 注入。 */
    @Volatile
    internal var frameworkSink: FrameworkSink? = null

    fun interface FrameworkSink {
        fun log(priority: Int, tag: String?, msg: String, tr: Throwable?)
    }

    fun d(tag: String, msg: String) {
        runCatching { Log.d(fullTag(tag), msg) }
        runCatching { frameworkSink?.log(Log.DEBUG, fullTag(tag), msg, null) }
        runCatching { DiagBuffer.append("D", fullTag(tag), msg) }
    }

    fun i(tag: String, msg: String) {
        runCatching { Log.i(fullTag(tag), msg) }
        runCatching { frameworkSink?.log(Log.INFO, fullTag(tag), msg, null) }
        runCatching { DiagBuffer.append("I", fullTag(tag), msg) }
    }

    fun w(tag: String, msg: String, tr: Throwable? = null) {
        runCatching { Log.w(fullTag(tag), msg, tr) }
        runCatching { frameworkSink?.log(Log.WARN, fullTag(tag), msg, tr) }
        runCatching { DiagBuffer.append("W", fullTag(tag), msg, tr) }
    }

    fun e(tag: String, msg: String, tr: Throwable? = null) {
        runCatching { Log.e(fullTag(tag), msg, tr) }
        runCatching { frameworkSink?.log(Log.ERROR, fullTag(tag), msg, tr) }
        runCatching { DiagBuffer.append("E", fullTag(tag), msg, tr) }
    }

    private fun fullTag(tag: String): String {
        val prefix = if (frameworkSink != null && !BuildConfig.DEBUG) NEUTRAL_PREFIX else HOST_PREFIX
        return if (tag.startsWith(prefix)) tag else "$prefix.$tag"
    }
}
