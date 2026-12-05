package com.godviewer.app.target.flutter

import android.app.Activity
import android.content.Context
import android.graphics.Rect
import com.godviewer.app.shared.GvDirs
import com.godviewer.app.shared.GvLog
import com.godviewer.app.target.rule.versionCode
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

/**
 * Flutter 规则管理：把语义节点隐藏规则或手动框选的区域遮罩规则持久化到
 * `files/.io_cache/flutter_rules.json`（中性目录名防检测，见 [GvDirs]），
 * 进程重启后随语义树与页面状态重放（遮罩盖回）。
 *
 * 刻意不复用 `rules.json`：其 schema 已冻结（宿主/镜像/导入导出均依赖），
 * Flutter 规则独立成文件独立演进，待协议扩展后再并入镜像推送。
 *
 * 两类规则：
 * 1. **语义规则**：`identifier` 优先，其次 `label + value`；
 * 2. **区域规则**（兜底无 Semantics 的图片广告 / 自绘区域）：相对 FlutterView 的归一化比例
 *    `[areaLeft, areaTop, areaRight, areaBottom]`（`0f..1f`），可选绑定 `route` 防跨页误盖。
 */
object FlutterRuleManager {

    private const val TAG = "FlutterRule"
    private const val FILE = "flutter_rules.json"
    private const val SCHEMA_VERSION = 1
    const val ACTION_HIDE = "hide"
    const val ACTION_TEXT = "text"
    const val ACTION_PAINT = "paint"
    private const val KIND_AREA = "Area"
    private const val MIN_AREA_RATIO = 0.005f

    class FlutterRule(
        val packageName: String,
        val activityClass: String,
        val matchVersionCode: Int,
        val identifier: String?,
        val label: String?,
        val value: String?,
        val kind: String,
        val action: String = ACTION_HIDE,
        val createdAt: Long = System.currentTimeMillis(),
        val route: String? = null,
        val areaLeft: Float? = null,
        val areaTop: Float? = null,
        val areaRight: Float? = null,
        val areaBottom: Float? = null,
        val overlayText: String? = null,
        val overlayColor: Int? = null,
        val textColor: Int? = null,
    ) {
        fun isAreaRule(): Boolean =
            areaLeft != null && areaTop != null && areaRight != null && areaBottom != null

        fun isTextRule(): Boolean = action == ACTION_TEXT && !overlayText.isNullOrEmpty()

        fun isPaintRule(): Boolean = action == ACTION_PAINT && overlayColor != null

        fun matchesRoute(currentRoute: String?): Boolean =
            route.isNullOrBlank() || route == currentRoute

        /** 稳定唯一键（upsert / 遮罩回收用） */
        fun key(): String {
            if (isAreaRule()) {
                val l = ((areaLeft ?: 0f) * 1000).toInt()
                val t = ((areaTop ?: 0f) * 1000).toInt()
                val r = ((areaRight ?: 0f) * 1000).toInt()
                val b = ((areaBottom ?: 0f) * 1000).toInt()
                return listOf(activityClass, "area", route ?: "", "$l,$t,$r,$b")
                    .joinToString("|")
            }
            return listOfNotNull(activityClass, identifier ?: "", label ?: "", value ?: "", kind)
                .joinToString("|")
        }

        override fun toString(): String =
            "FlutterRule($action:${key()})"
    }

    private data class RulesFile(
        val schemaVersion: Int = SCHEMA_VERSION,
        val rules: List<FlutterRule> = emptyList(),
    )

    @Volatile
    private var initialized = false
    private var appContext: Context? = null
    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()
    private val executor = Executors.newSingleThreadExecutor()

    @Volatile
    private var rules: List<FlutterRule> = emptyList()

    fun init(application: Context) {
        if (initialized) return
        initialized = true
        appContext = application.applicationContext
        runCatching {
            rules = load()
            GvLog.d(TAG, "flutter rules loaded: ${rules.size}")
        }.onFailure {
            rules = emptyList()
            GvLog.e(TAG, "flutter rules load failed; continue empty", it)
        }
        // 启动即有规则 → 引擎捕获后需要自动开启语义树做遮罩重放
        FlutterBridge.refreshActivation()
    }

    fun hasRules(): Boolean = rules.isNotEmpty()

    fun allRules(): List<FlutterRule> = rules

    fun rulesForActivity(activityClass: String): List<FlutterRule> =
        rules.filter { it.activityClass == activityClass }

    /** 该节点是否具备建立规则的最小标识（identifier 或 label/value 至少其一） */
    fun canCapture(node: FlutterSemanticsNode): Boolean =
        !node.identifier.isNullOrBlank() ||
            !node.label.isNullOrBlank() ||
            !node.value.isNullOrBlank()

    /** 保存/更新一条隐藏规则（按 key upsert），立即生效 */
    fun saveHideRule(activity: Activity, node: FlutterSemanticsNode): FlutterRule? {
        if (!canCapture(node)) return null
        val rule = FlutterRule(
            packageName = activity.packageName,
            activityClass = activity.componentName.className,
            matchVersionCode = versionCode(activity),
            identifier = node.identifier?.takeIf { it.isNotBlank() },
            label = node.label?.takeIf { it.isNotBlank() },
            value = node.value?.takeIf { it.isNotBlank() },
            kind = node.kindHint(),
            route = FlutterBridge.routeName?.takeIf { it.isNotBlank() },
        )
        return upsertRule(rule)
    }

    /** 保存/更新一条语义节点画板改字规则（擦除原节点后在同位置绘制新文字），立即生效 */
    fun saveTextRule(
        activity: Activity,
        node: FlutterSemanticsNode,
        newText: String,
        bgColor: Int? = null,
        textColor: Int? = null,
    ): FlutterRule? {
        if (!canCapture(node) || newText.isEmpty()) return null
        val rule = FlutterRule(
            packageName = activity.packageName,
            activityClass = activity.componentName.className,
            matchVersionCode = versionCode(activity),
            identifier = node.identifier?.takeIf { it.isNotBlank() },
            label = node.label?.takeIf { it.isNotBlank() },
            value = node.value?.takeIf { it.isNotBlank() },
            kind = node.kindHint(),
            action = ACTION_TEXT,
            route = FlutterBridge.routeName?.takeIf { it.isNotBlank() },
            overlayText = newText,
            overlayColor = bgColor,
            textColor = textColor,
        )
        return upsertRule(rule)
    }

    /**
     * 保存一条区域遮罩/画板覆绘规则（相对 FlutterView 归一化比例，兜底无 Semantics 控件/图片广告）。
     *
     * @param route 非空时仅在该 Flutter 语义路由生效，避免单 Activity 跨页误盖
     */
    fun saveAreaRule(
        activity: Activity,
        screenRect: Rect,
        containerBounds: Rect,
        route: String? = null,
        action: String = ACTION_HIDE,
        overlayText: String? = null,
        overlayColor: Int? = null,
        textColor: Int? = null,
    ): FlutterRule? {
        val ratio = normalizeArea(screenRect, containerBounds) ?: return null
        val rule = FlutterRule(
            packageName = activity.packageName,
            activityClass = activity.componentName.className,
            matchVersionCode = versionCode(activity),
            identifier = null,
            label = null,
            value = null,
            kind = KIND_AREA,
            action = action,
            route = route?.takeIf { it.isNotBlank() },
            areaLeft = ratio[0],
            areaTop = ratio[1],
            areaRight = ratio[2],
            areaBottom = ratio[3],
            overlayText = overlayText?.takeIf { it.isNotEmpty() },
            overlayColor = overlayColor,
            textColor = textColor,
        )
        return upsertRule(rule)
    }

    private fun upsertRule(rule: FlutterRule): FlutterRule {
        val index = rules.indexOfFirst { it.key() == rule.key() }
        rules = if (index >= 0) {
            rules.toMutableList().apply { set(index, rule) }
        } else {
            rules + rule
        }
        persist()
        FlutterMaskController.refresh()
        FlutterBridge.refreshActivation()
        GvLog.i(TAG, "flutter rule saved: $rule")
        return rule
    }

    /** 删除规则并立即撤下对应遮罩 */
    fun deleteRule(rule: FlutterRule) {
        val before = rules.size
        rules = rules.filterNot { it.key() == rule.key() }
        if (rules.size != before) {
            persist()
            FlutterMaskController.refresh()
            FlutterBridge.refreshActivation()
        }
        GvLog.i(TAG, "flutter rule deleted: ${rule.key()}")
    }

    /** 清空本应用全部 Flutter 规则（宿主「删除全部规则」联动） */
    fun deleteAll(): Int {
        val count = rules.size
        if (count == 0) return 0
        rules = emptyList()
        persist()
        FlutterMaskController.clear()
        FlutterBridge.refreshActivation()
        GvLog.i(TAG, "flutter rules cleared: $count")
        return count
    }

    /** 查找命中某节点的既有语义规则（编辑弹窗判断「恢复显示」可用性） */
    fun findRuleForNode(activityClass: String, node: FlutterSemanticsNode): FlutterRule? =
        rulesForActivity(activityClass).firstOrNull { rule ->
            !rule.isAreaRule() && matches(rule, node)
        }

    /** 查找屏幕点命中的既有区域遮罩规则（优先取面积最小的规则，便于恢复显示） */
    fun findAreaRuleAt(
        activityClass: String,
        currentRoute: String?,
        rawX: Float,
        rawY: Float,
        containerBounds: Rect,
    ): FlutterRule? {
        val x = rawX.toInt()
        val y = rawY.toInt()
        val rect = Rect()
        var best: FlutterRule? = null
        var bestArea = Long.MAX_VALUE
        for (rule in rulesForActivity(activityClass)) {
            if (!rule.isAreaRule()) continue
            if (!rule.matchesRoute(currentRoute)) continue
            if (!denormalizeArea(rule, containerBounds, rect)) continue
            if (!rect.contains(x, y)) continue
            val area = rect.width().toLong() * rect.height().toLong()
            if (area < bestArea) {
                bestArea = area
                best = rule
            }
        }
        return best
    }

    /** 将屏幕像素矩形归一化为相对容器 [0f..1f] 比例；面积过小返回 null */
    internal fun normalizeArea(screenRect: Rect, containerBounds: Rect): FloatArray? {
        val cw = containerBounds.width().toFloat()
        val ch = containerBounds.height().toFloat()
        if (cw <= 0f || ch <= 0f) return null
        val l = ((screenRect.left - containerBounds.left) / cw).coerceIn(0f, 1f)
        val t = ((screenRect.top - containerBounds.top) / ch).coerceIn(0f, 1f)
        val r = ((screenRect.right - containerBounds.left) / cw).coerceIn(0f, 1f)
        val b = ((screenRect.bottom - containerBounds.top) / ch).coerceIn(0f, 1f)
        if (r - l < MIN_AREA_RATIO || b - t < MIN_AREA_RATIO) return null
        return floatArrayOf(l, t, r, b)
    }

    /** 将归一化区域规则还原为屏幕像素矩形 */
    internal fun denormalizeArea(rule: FlutterRule, containerBounds: Rect, out: Rect): Boolean {
        val l = rule.areaLeft ?: return false
        val t = rule.areaTop ?: return false
        val r = rule.areaRight ?: return false
        val b = rule.areaBottom ?: return false
        val cw = containerBounds.width()
        val ch = containerBounds.height()
        if (cw <= 0 || ch <= 0 || r <= l || b <= t) return false
        out.set(
            containerBounds.left + (l * cw + 0.5f).toInt(),
            containerBounds.top + (t * ch + 0.5f).toInt(),
            containerBounds.left + (r * cw + 0.5f).toInt(),
            containerBounds.top + (b * ch + 0.5f).toInt(),
        )
        return !out.isEmpty
    }

    private fun matches(rule: FlutterRule, node: FlutterSemanticsNode): Boolean {
        val identifier = rule.identifier
        if (!identifier.isNullOrBlank()) {
            return node.identifier == identifier
        }
        val label = rule.label
        val value = rule.value
        if (label.isNullOrBlank() && value.isNullOrBlank()) return false
        return node.label == label && node.value == value &&
            (node.label != null || node.value != null)
    }

    private fun persist() {
        val context = appContext ?: return
        val snapshot = rules
        executor.execute {
            runCatching {
                val file = File(GvDirs.dataDir(context), FILE)
                val dir = file.parentFile
                if (dir != null && !dir.exists()) dir.mkdirs()
                // 原子写：先写临时文件再 rename（与 rules.json 一致），损坏即当空规则
                val tmp = File(dir, "$FILE.tmp")
                FileOutputStream(tmp).use { out ->
                    out.write(
                        gson.toJson(RulesFile(SCHEMA_VERSION, snapshot)).toByteArray(Charsets.UTF_8),
                    )
                    out.fd.sync()
                }
                if (tmp.exists()) tmp.renameTo(file)
            }.onFailure {
                // 持久化失败不影响目标应用运行，但必须留痕（对齐 RuleStore）
                GvLog.w(TAG, "flutter rules persist failed", it)
            }
        }
    }

    private fun load(): List<FlutterRule> {
        val context = appContext ?: return emptyList()
        val file = File(GvDirs.dataDir(context), FILE)
        if (!file.exists()) return emptyList()
        return runCatching {
            gson.fromJson(file.readText(), RulesFile::class.java)?.rules ?: emptyList()
        }.onFailure {
            GvLog.w(TAG, "flutter rules corrupted; treated as empty", it)
        }.getOrDefault(emptyList())
    }
}
