package com.godviewer.app.shared

import android.content.Context
import java.io.File

/**
 * 目标进程落盘根目录：统一用中性目录名 [DIR]，避免目标应用扫描自己 filesDir 时
 * 直接看到可辨识的 "godviewer" 目录（防检测伪装）。
 *
 * 旧目录 [LEGACY_DIR] 里的文件在首次访问时 best-effort 迁移（rename 原子、同卷零拷贝；
 * 失败的文件留在旧目录，下个进程重试）。读路径回退只做在 [RuleStore] 的权威
 * rules.json 上，其余 Store 信任迁移结果（损坏即当空，绝不影响目标应用运行）。
 *
 * 宿主本体进程无检测顾虑，宿主侧目录（mirror / pending / popup log 等）沿用
 * `godviewer/` 命名，不经过本类。
 */
object GvDirs {
    /** 中性目录名：不得含 godviewer / gv 等可辨识字样。 */
    const val DIR = ".io_cache"

    /** 旧版目录名（迁移源，迁移失败时的回退读路径）。 */
    const val LEGACY_DIR = "godviewer"

    @Volatile
    private var migrated = false

    private val migrateLock = Any()

    /** 目标进程模块私有文件根目录（首次访问触发旧目录一次性迁移）。 */
    fun dataDir(context: Context): File {
        val app = context.applicationContext
        ensureMigrated(app)
        return File(app.filesDir, DIR)
    }

    /** 旧目录中的文件（迁移失败时的回退读路径用）。 */
    fun legacyFile(context: Context, name: String): File =
        File(File(context.applicationContext.filesDir, LEGACY_DIR), name)

    private fun ensureMigrated(app: Context) {
        if (migrated) return
        synchronized(migrateLock) {
            if (migrated) return
            runCatching {
                val legacy = File(app.filesDir, LEGACY_DIR)
                val target = File(app.filesDir, DIR)
                if (legacy.isDirectory && (target.isDirectory || target.mkdirs())) {
                    legacy.listFiles()?.forEach { child ->
                        val dst = File(target, child.name)
                        // dst 已存在说明迁移过或并发进程已迁，旧文件按过期处理
                        if (!dst.exists()) child.renameTo(dst)
                    }
                    if (legacy.listFiles()?.isEmpty() == true) legacy.delete()
                }
            }
            migrated = true
        }
    }
}
