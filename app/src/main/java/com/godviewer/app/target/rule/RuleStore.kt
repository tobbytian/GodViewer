package com.godviewer.app.target.rule

import android.content.Context
import com.godviewer.app.target.mirror.RuleMirrorPush
import com.godviewer.app.shared.GvDirs
import com.godviewer.app.shared.GvLog
import com.godviewer.app.shared.model.ViewRule
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

/**
 * 规则存储：JSON 文件保存在目标应用自己的数据目录
 * （files/.io_cache/rules.json，中性目录名防检测，见 [GvDirs]），
 * 读写都在被注入的目标进程内完成，无需跨进程 / 系统级权限，天然兼容 Android 16。
 */
internal class RuleStore(private val context: Context) {

    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()
    private val executor = Executors.newSingleThreadExecutor()

    private val rulesFile: File
        get() = File(GvDirs.dataDir(context), "rules.json")

    @Synchronized
    fun load(): List<ViewRule> {
        return try {
            val file = rulesFile
            // 迁移失败时回退读旧目录（GvDirs 首次访问已 best-effort 迁移）
            val effective = if (file.exists()) file else GvDirs.legacyFile(context, "rules.json")
            if (!effective.exists()) {
                return emptyList()
            }
            val wrapper = gson.fromJson(effective.readText(), RulesFile::class.java)
            wrapper?.rules ?: emptyList()
        } catch (e: Exception) {
            // 文件损坏时当作无规则处理，绝不能让目标应用崩溃
            emptyList()
        }
    }

    fun save(rules: List<ViewRule>) {
        executor.execute {
            try {
                val file = rulesFile
                val dir = file.parentFile
                if (dir != null && !dir.exists()) {
                    dir.mkdirs()
                }
                // 原子写：先写临时文件再 rename，避免写一半损坏 rules.json
                val tmp = File(dir, "rules.json.tmp")
                FileOutputStream(tmp).use { out ->
                    out.write(gson.toJson(RulesFile(SCHEMA_VERSION, rules)).toByteArray(Charsets.UTF_8))
                    out.fd.sync()
                }
                if (tmp.exists()) {
                    tmp.renameTo(file)
                }
                // 镜像同步到本体（失败不影响目标应用）
                val packageName = rules.firstOrNull()?.packageName
                    ?: context.packageName
                RuleMirrorPush.pushFromTarget(context, packageName, rules)
            } catch (e: Exception) {
                // 持久化失败不影响目标应用运行，但必须留痕（对齐 DialogRuleStore）
                GvLog.w("Rule", "rules persist failed", e)
            }
        }
    }

    private data class RulesFile(val schemaVersion: Int = SCHEMA_VERSION, val rules: List<ViewRule> = emptyList())

    companion object {
        private const val SCHEMA_VERSION = 1
    }
}
