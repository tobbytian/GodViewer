package com.godviewer.app.target.flutter

import com.godviewer.app.BuildConfig
import com.godviewer.app.shared.GvLog
import com.godviewer.app.target.hook.ModuleRes
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Flutter Native (ShadowHook) 实验探针桥（`feature/flutter-shadowhook`）。
 *
 * 仅在编译开关 `godviewer.enableNativeHook=true` 开启且目标为 Flutter App 时尝试加载模块自带的
 * `libshadowhook.so` + `libgv_flutter_hook.so`；未编入 `.so` 或加载失败时静默降级，
 * 绝不影响目标 App 或现有语义桥功能。
 */
object FlutterNativeProbe {

    private const val TAG = "FlutterNative"
    private val attempted = AtomicBoolean(false)

    @Volatile
    var loaded = false
        private set

    /**
     * 在确认目标是 Flutter App 后调用：按模块自身 `nativeLibraryDir` 绝对路径加载 `.so`，
     * 初始化 ShadowHook 并跑一次 S1 探针（扫描 `libflutter.so` 基址与 `dart:ui` 锚点）。
     */
    fun tryAttach() {
        if (!BuildConfig.ENABLE_FLUTTER_NATIVE_HOOK) return
        if (!attempted.compareAndSet(false, true)) return

        val libDir = ModuleRes.moduleNativeLibDir
        if (libDir.isNullOrBlank()) {
            GvLog.w(TAG, "skip native probe: moduleNativeLibDir unavailable")
            return
        }
        val shadowSo = File(libDir, "libshadowhook.so")
        val hookSo = File(libDir, "libgv_flutter_hook.so")
        if (!shadowSo.exists() || !hookSo.exists()) {
            GvLog.w(
                TAG,
                "skip native probe: .so missing in $libDir " +
                    "(shadow=${shadowSo.exists()} hook=${hookSo.exists()})",
            )
            return
        }

        runCatching {
            // 必须先加载 libshadowhook.so，再加载依赖它的 libgv_flutter_hook.so
            System.load(shadowSo.absolutePath)
            System.load(hookSo.absolutePath)
            val rc = nativeInit()
            if (rc != 0) {
                GvLog.w(TAG, "nativeInit returned rc=$rc")
                return
            }
            loaded = true
            val summary = nativeProbe()
            GvLog.i(TAG, "S1 probe ok: $summary")
        }.onFailure {
            GvLog.w(TAG, "native probe load/init failed; fallback to semantics-only", it)
        }
    }

    /** 重新触发一次 S1 探测（用于 libflutter.so 延迟加载后的二次扫描） */
    fun probeNow(): String? {
        if (!loaded) return null
        return runCatching { nativeProbe() }
            .onFailure { GvLog.w(TAG, "nativeProbe failed", it) }
            .getOrNull()
    }

    /** 预留给 S2：下发原文本 -> 替换文本规则 */
    fun setTextRule(from: String, to: String) {
        if (!loaded) return
        runCatching { nativeSetTextRule(from, to) }
            .onFailure { GvLog.w(TAG, "nativeSetTextRule failed", it) }
    }

    fun clearTextRules() {
        if (!loaded) return
        runCatching { nativeClearTextRules() }
            .onFailure { GvLog.w(TAG, "nativeClearTextRules failed", it) }
    }

    private external fun nativeInit(): Int
    private external fun nativeProbe(): String
    private external fun nativeSetTextRule(from: String, to: String)
    private external fun nativeClearTextRules()
}
