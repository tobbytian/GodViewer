package com.godviewer.app.target.flutter

import com.godviewer.app.shared.AndroidAppCompat
import com.godviewer.app.shared.GvLog
import com.godviewer.app.shared.entry.PopupIntercept

/**
 * Flutter 弹窗自动关闭策略（从 [FlutterBridge] 拆出）。
 *
 * 受 [PopupIntercept.isEnabled] 闸门控制：仅在用户开启弹窗自动拦截时才会在检测到新路由后
 * 尝试点击白名单中的关闭按钮，避免在编辑模式或普通页面误点「确定/取消」。
 */
internal object FlutterPopupCloser {

    private const val TAG = "FlutterPopup"
    private const val AUTO_CLOSE_DELAY_MS = 600L

    /** 自动关闭的按钮文案白名单（App 自己点掉 = 真移除弹窗） */
    private val CLOSE_LABELS = setOf(
        "关闭", "跳过", "取消", "知道了", "知道啦", "以后再说", "稍后再说", "稍后",
        "忽略", "不再提示", "暂不更新", "×", "✕", "x", "X",
        "Close", "Skip", "Cancel", "Later", "Not now", "No thanks", "Dismiss", "OK",
    )

    @Volatile
    private var lastAutoCloseRoute: String? = null

    fun onRouteChanged(
        route: String?,
        postDelayed: (Long, () -> Unit) -> Unit,
        nodesProvider: () -> Collection<FlutterSemanticsNode>,
        dispatchTap: (Int) -> Boolean,
    ) {
        if (route.isNullOrEmpty()) return
        val app = runCatching { AndroidAppCompat.currentApplication() }.getOrNull() ?: return
        if (!PopupIntercept.isEnabled(app)) return
        if (lastAutoCloseRoute == route) return
        lastAutoCloseRoute = route
        postDelayed(AUTO_CLOSE_DELAY_MS) {
            if (!PopupIntercept.isEnabled(app)) return@postDelayed
            val button = findCloseButton(nodesProvider())
            if (button == null) {
                GvLog.d(TAG, "popup \"$route\" has no close button; skip auto-close")
            } else if (dispatchTap(button.id)) {
                GvLog.i(
                    TAG,
                    "popup auto-closed via \"${button.displayText()}\" route=\"$route\"",
                )
            }
        }
    }

    internal fun findCloseButton(nodes: Collection<FlutterSemanticsNode>): FlutterSemanticsNode? =
        nodes.firstOrNull { node ->
            node.hasTapAction && node.displayText()?.trim()?.let { it in CLOSE_LABELS } == true
        }
}
