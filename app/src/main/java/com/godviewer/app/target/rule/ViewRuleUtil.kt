package com.godviewer.app.target.rule

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.view.View
import android.view.ViewGroup
import android.view.ViewParent
import android.widget.TextView
import com.godviewer.app.shared.GvLog
import com.godviewer.app.shared.model.ViewRule

/**
 * 视图标识与匹配工具（GodMode ViewHelper 移植，只使用公共 API）。
 *
 * 持久化重放的核心：规则里记录视图在 Activity 视图树中的深度路径
 * （自 decorView 向下逐层 childIndex），重启后用相同路径重新定位视图。
 *
 * 匹配原则（双锚，借鉴 GodMode-Pro CompositeMatcher）：depth 是主锚，resourceName
 * 是交叉验证锚；**错配宿主内容的代价高于暂时漏应用**——漏应用可由下一帧布局
 * 重放兜底，错配（改错视图）不可恢复。因此 depth 命中但资源名不符时直接判失配，
 * 且带资源名锚的规则不再做 text 兜底（text 兜底是"命中同文本其他视图"的误配源）。
 */

/** 诊断码：匹配失败的原因，"规则没生效"排查的第一入口 */
object MatchMiss {
    const val DEPTH_PATH_MISSING = "depth_path_missing"
    const val CLASS_MISMATCH = "class_mismatch"
    const val NAME_MISMATCH = "name_mismatch"
    const val NAME_ANCHOR_FAILED = "name_anchor_failed"
    const val TEXT_MISS = "text_miss"
    const val NO_LOCATOR = "no_locator"
}

/**
 * 一次匹配的结果：[view] 非空即命中；为空时 [reason] 是 [MatchMiss] 中的诊断码。
 */
data class MatchAttempt(val view: View?, val reason: String?) {
    companion object {
        fun hit(view: View) = MatchAttempt(view, null)
        fun miss(reason: String) = MatchAttempt(null, reason)
    }
}

/** 自 decorView 向下逐层 childIndex 组成的路径 */
fun getViewHierarchyDepth(view: View): List<Int> {
    val depth = ArrayList<Int>()
    var v: View = view
    var parent: ViewParent? = view.parent
    while (parent is ViewGroup) {
        depth.add(0, parent.indexOfChild(v))
        v = parent
        parent = v.parent
    }
    return depth
}

/**
 * 视图相对 [root] 的 childIndex 路径（[view] 即 [root] 时为空路径）；
 * [view] 不在 [root] 子树内时返回 null。
 */
fun pathWithin(view: View, root: View): List<Int>? {
    if (view === root) return emptyList()
    val path = ArrayList<Int>()
    var v: View = view
    var parent: ViewParent? = view.parent
    while (parent is ViewGroup) {
        path.add(0, parent.indexOfChild(v))
        v = parent
        parent = v.parent
        if (v === root) return path
    }
    return null
}

/** 从 Activity 的 decorView 按 depth 路径定位视图 */
fun findViewByDepth(activity: Activity, depth: List<Int>): View? {
    return findViewByDepth(activity.window.decorView, depth)
}

internal fun findViewByDepth(root: View, depth: List<Int>): View? {
    var view = root
    for (index in depth) {
        view = if (view is ViewGroup && index in 0 until view.childCount) {
            view.getChildAt(index)
        } else {
            return null
        }
    }
    return view
}

/** 递归按文字查找视图 */
fun findViewByText(view: View, text: String): View? {
    if (view is TextView && view.text?.toString() == text) {
        return view
    }
    if (view is ViewGroup) {
        for (i in 0 until view.childCount) {
            findViewByText(view.getChildAt(i), text)?.let { return it }
        }
    }
    return null
}

/** 视图所在视图树的根 View（沿 parent 向上到顶） */
private fun rootViewOf(view: View): View {
    var v: View = view
    var parent: ViewParent? = view.parent
    while (parent is ViewGroup) {
        v = parent
        parent = v.parent
    }
    return v
}

/**
 * 从 [candidate] 及其 [Activity.getParent] 链（兼容 ActivityGroup / LocalActivityManager
 * 内嵌子 Activity，如微博 MainTabActivity）中查找真正持有 [root] 的顶层窗口 Activity。
 */
private fun matchWindowOwner(candidate: Activity, root: View): Activity? {
    var current: Activity? = candidate
    var steps = 0
    while (current != null && steps < 8) {
        if (current.window?.decorView === root) {
            return current
        }
        val parent = current.parent
        if (parent === current) break
        current = parent
        steps++
    }
    return null
}

/**
 * 从视图上溯找到所属 Activity。
 *
 * 优先解析真正持有当前窗口根（`decorView === rootView`）的顶层 Activity，
 * 避免 ActivityGroup 子 Activity 或跨 Context 挂树时误取内层 Activity
 * 导致 [isInActivityWindow] 误判；若视图确实不在任何 Activity 主窗口内
 * （如 Dialog / PopupWindow），则回退返回沿途找到的第一个 Activity。
 */
fun getAttachedActivityFromView(view: View): Activity? {
    val root = rootViewOf(view)
    getActivityFromViewContext(root.context)?.let { rootAct ->
        matchWindowOwner(rootAct, root)?.let { return it }
    }
    var firstFallback: Activity? = null
    var current: View? = view
    while (current != null) {
        val act = getActivityFromViewContext(current.context)
        if (act != null) {
            if (firstFallback == null) {
                firstFallback = act
            }
            matchWindowOwner(act, root)?.let { return it }
        }
        current = current.parent as? ViewGroup
    }
    return firstFallback
}

private fun getActivityFromViewContext(context: Context): Activity? {
    if (context is Activity) {
        return context
    }
    if (context is ContextWrapper) {
        // 不直接取 baseContext，某些 App（如微信的 PluginContextWrapper）
        // getBaseContext 返回自身会导致死循环，这里兜底
        val base = context.baseContext
        return if (base == context) null else getActivityFromViewContext(base)
    }
    return null
}

/** 视图是否属于 Activity 自身的窗口（排除对话框 / PopupWindow 的视图） */
fun isInActivityWindow(view: View, activity: Activity): Boolean {
    return rootViewOf(view) === activity.window.decorView
}

/** 目标应用当前版本号 */
fun versionCode(activity: Activity): Int {
    return try {
        activity.packageManager.getPackageInfo(activity.packageName, 0).versionCode
    } catch (e: PackageManager.NameNotFoundException) {
        0
    }
}

/** 视图资源名（如 "com.example:id/title"），无资源 id 时为 null */
fun resourceNameOf(view: View): String? {
    if (view.id == View.NO_ID) {
        return null
    }
    return try {
        view.resources.getResourceName(view.id)
    } catch (e: Exception) {
        null
    }
}

/** 把 "pkg:type/entry" 形式的资源名解析为资源 id */
fun resolveResourceId(view: View, resourceName: String): Int {
    return try {
        val start = resourceName.split(":")
        if (start.size < 2) return View.NO_ID
        val end = start[1].split("/")
        if (end.size < 2) return View.NO_ID
        view.resources.getIdentifier(end[1], end[0], start[0])
    } catch (e: Exception) {
        View.NO_ID
    }
}

/**
 * 在 Activity 中按规则定位视图（老签名，重放之外的还原路径使用）。
 *
 * 匹配顺序：depth 路径（命中后必须通过资源名交叉验证）→ resourceName 锚
 * → text（仅无资源名锚的规则）。每个候选都校验 viewClass。
 * 详见 [findViewBestMatchAttempt] 与类头的"双锚"原则说明。
 */
fun findViewBestMatch(activity: Activity, rule: ViewRule): View? {
    return if (rule.windowKey != null) ViewRuleWindows.find(activity, rule)
    else findViewBestMatchAttempt(activity, rule).view
}

/**
 * 在 Activity 中按规则定位视图，失败时带 [MatchMiss] 诊断码。
 *
 * - depth 主锚：命中后若有资源名则强制交叉验证，不符即失配（宁漏勿错）；
 * - 非严格模式（应用已升级、depth 可能漂移）下 depth 失配可回落资源名锚恢复；
 * - text 兜底只对没有资源名锚的规则启用（带锚规则的 text 兜底是误配源）。
 */
fun findViewBestMatchAttempt(activity: Activity, rule: ViewRule): MatchAttempt {
    if (rule.windowKey != null) return MatchAttempt.miss(MatchMiss.NO_LOCATOR)
    val strict = versionCode(activity) == rule.matchVersionCode
    val ruleName = rule.resourceName
    // 1) depth 主锚
    findViewByDepth(activity, rule.depth)?.let { view ->
        if (view.javaClass.name != rule.viewClass) {
            return@let
        }
        if (ruleName.isNullOrEmpty() || resourceNameOf(view) == ruleName) {
            return MatchAttempt.hit(view)
        }
        // depth 命中但资源名不符：布局已漂移或路径撞上同类节点。
        // 严格模式（同版本）直接失配；非严格模式回落资源名锚尝试恢复。
        if (strict) {
            return MatchAttempt.miss(MatchMiss.NAME_MISMATCH)
        }
    }
    // 2) resourceName 锚（depth 失配或非严格漂移时的恢复路径）
    if (!ruleName.isNullOrEmpty()) {
        val id = resolveResourceId(activity.window.decorView, ruleName)
        if (id != View.NO_ID) {
            activity.findViewById<View>(id)?.let { view ->
                if (view.javaClass.name == rule.viewClass) {
                    return MatchAttempt.hit(view)
                }
            }
        }
        return MatchAttempt.miss(MatchMiss.NAME_ANCHOR_FAILED)
    }
    // 3) text 兜底（仅无资源名锚的规则）
    if (!rule.text.isNullOrEmpty()) {
        findViewByText(activity.window.decorView, rule.text)?.let { view ->
            if (view.javaClass.name == rule.viewClass) {
                return MatchAttempt.hit(view)
            }
        }
        return MatchAttempt.miss(MatchMiss.TEXT_MISS)
    }
    return MatchAttempt.miss(if (rule.depth.isEmpty()) MatchMiss.NO_LOCATOR else MatchMiss.DEPTH_PATH_MISSING)
}
