package com.godviewer.app.target.flutter

import android.app.Activity
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.godviewer.app.shared.GvLog
import com.godviewer.app.shared.IGNORE_HOOK
import com.godviewer.app.target.dialog.ModuleDialogUi
import com.godviewer.app.target.edit.ViewHitUtil
import com.godviewer.app.target.flutter.FlutterRuleManager.FlutterRule
import com.godviewer.app.target.hook.ModuleRes
import com.godviewer.app.target.hook.ModuleRes.moduleRes
import java.lang.ref.WeakReference

/**
 * Flutter 编辑流：编辑模式下的触摸 → 语义 hitTest / 区域兜底 → 高亮 + 操作弹窗（隐藏/恢复/框选）。
 *
 * 由 [com.godviewer.app.target.edit.EditModeTouchInterceptor] 在触摸命中 Flutter 表面时
 * 优先接入（原生 View 树对 Flutter 而言只有一整块 Surface，原生 hitTest 无意义）。
 */
object FlutterEditCoordinator {

    private const val TAG = "FlutterEdit"
    private const val HIGHLIGHT_STROKE_DP = 2.5f
    private const val HIGHLIGHT_CORNER_DP = 4f
    private const val HIGHLIGHT_STROKE = 0xFF1565C0.toInt()
    private const val HIGHLIGHT_FILL = 0x331565C0

    private var highlightRef: WeakReference<View>? = null
    private var highlightDecorRef: WeakReference<ViewGroup>? = null

    /**
     * 编辑模式点按处理。
     * @return true = 已按 Flutter 节点或区域兜底处理（消费本次触摸）
     */
    fun handleEditTap(activity: Activity, rawX: Float, rawY: Float): Boolean {
        val flutterView = FlutterBridge.flutterView() ?: return false
        if (!ViewHitUtil.pointInView(flutterView, rawX, rawY)) return false
        val containerBounds = Rect()
        if (!FlutterBridge.flutterViewBounds(containerBounds)) return false

        // 1. 优先检查是否点中已有的区域遮罩（方便恢复显示）
        val hitAreaRule = FlutterRuleManager.findAreaRuleAt(
            activityClass = activity.componentName.className,
            currentRoute = FlutterBridge.routeName,
            rawX = rawX,
            rawY = rawY,
            containerBounds = containerBounds,
        )
        if (hitAreaRule != null) {
            val areaRect = Rect()
            if (FlutterRuleManager.denormalizeArea(hitAreaRule, containerBounds, areaRect)) {
                showHighlight(activity, areaRect)
            }
            showAreaRestoreDialog(activity, hitAreaRule, containerBounds)
            return true
        }

        // 2. 语义树 hitTest
        val loc = intArrayOf(containerBounds.left, containerBounds.top)
        val node = FlutterBridge.hitTest(rawX, rawY, loc)
        if (node == null) {
            // 无 Semantics 区域（图片广告 / 装饰 widget / ExcludeSemantics）：提供框选区域兜底
            GvLog.d(TAG, "flutter hitTest miss at $rawX,$rawY -> offer area select")
            showNoSemanticsDialog(activity, containerBounds)
            return true
        }

        val screenRect = Rect()
        val hasRect = node.screenRect(loc, screenRect) && !screenRect.isEmpty
        if (hasRect) {
            showHighlight(activity, screenRect)
        }
        GvLog.d(TAG, "flutter tap -> $node")
        showNodeDialog(activity, node, if (hasRect) screenRect else null, containerBounds)
        return true
    }

    /** 清除选中节点/区域的蓝色高亮框 */
    fun clearHighlight() {
        val overlay = highlightRef?.get()
        val decor = highlightDecorRef?.get()
        if (overlay != null && decor != null) {
            runCatching { decor.removeView(overlay) }
        }
        highlightRef = null
        highlightDecorRef = null
    }

    private fun showHighlight(activity: Activity, screenRect: Rect) {
        clearHighlight()
        val decor = activity.window?.decorView as? ViewGroup ?: return
        if (screenRect.isEmpty) return
        val decorLoc = IntArray(2)
        decor.getLocationOnScreen(decorLoc)
        val relLeft = (screenRect.left - decorLoc[0]).toFloat()
        val relTop = (screenRect.top - decorLoc[1]).toFloat()
        val metrics = activity.resources.displayMetrics
        val strokePx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            HIGHLIGHT_STROKE_DP,
            metrics,
        ).toInt().coerceAtLeast(2)
        val cornerPx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            HIGHLIGHT_CORNER_DP,
            metrics,
        )
        val overlay = View(activity).apply {
            tag = IGNORE_HOOK
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(HIGHLIGHT_FILL)
                setStroke(strokePx, HIGHLIGHT_STROKE)
                cornerRadius = cornerPx
            }
            translationX = relLeft
            translationY = relTop
        }
        runCatching {
            decor.addView(
                overlay,
                ViewGroup.LayoutParams(
                    screenRect.width().coerceAtLeast(1),
                    screenRect.height().coerceAtLeast(1),
                ),
            )
            highlightRef = WeakReference(overlay)
            highlightDecorRef = WeakReference(decor)
        }.onFailure {
            GvLog.w(TAG, "showHighlight failed", it)
        }
    }

    private fun showNodeDialog(
        activity: Activity,
        node: FlutterSemanticsNode,
        screenRect: Rect?,
        containerBounds: Rect,
    ) {
        runCatching {
            val context = ModuleDialogUi.wrap(activity)
            val existing = FlutterRuleManager.findRuleForNode(
                activity.componentName.className,
                node,
            )
            val canCapture = FlutterRuleManager.canCapture(node)
            val panel = buildPanel(context, node, existing)
            var dialogRef: android.app.AlertDialog? = null

            // 辅助动作条：可点击节点提供「模拟点击」，所有节点均可进入「框选画板区域」
            val extras = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                val dp = context.resources.displayMetrics.density
                setPadding(0, (10 * dp + 0.5f).toInt(), 0, 0)
            }
            if (node.hasTapAction) {
                extras.addView(
                    chipButton(context, str("flutter_action_tap", "点击它")) {
                        dialogRef?.dismiss()
                        FlutterBridge.dispatchTap(node.id)
                    },
                )
            }
            extras.addView(
                chipButton(context, str("flutter_action_select_area", "框选画板区域")) {
                    dialogRef?.dismiss()
                    startAreaSelection(activity, containerBounds)
                },
            )
            (panel as? LinearLayout)?.addView(extras)

            val builder = android.app.AlertDialog.Builder(context)
                .setView(panel)
                .setNegativeButton(str("cancel", "取消"), null)
            when {
                existing != null -> {
                    builder.setPositiveButton(str("flutter_action_restore", "恢复显示")) { _, _ ->
                        FlutterRuleManager.deleteRule(existing)
                    }
                    if (canCapture) {
                        builder.setNeutralButton(str("flutter_action_edit_text", "画板改字")) { _, _ ->
                            showCanvasTextDialog(activity, node, existing)
                        }
                    }
                }
                canCapture -> {
                    builder.setPositiveButton(str("flutter_action_hide", "隐藏此控件")) { _, _ ->
                        FlutterRuleManager.saveHideRule(activity, node)
                    }
                    builder.setNeutralButton(str("flutter_action_edit_text", "画板改字")) { _, _ ->
                        showCanvasTextDialog(activity, node, null)
                    }
                }
                screenRect != null -> {
                    // 无语义标识但有几何矩形：直接退化为画板区域编辑/隐藏
                    builder.setPositiveButton(str("flutter_action_hide_area", "按此区域隐藏")) { _, _ ->
                        saveAreaAndToast(activity, screenRect, containerBounds, FlutterBridge.routeName)
                    }
                    builder.setNeutralButton(str("flutter_action_edit_canvas", "画板编辑")) { _, _ ->
                        showHighlight(activity, screenRect)
                        showAreaConfirmDialog(activity, screenRect, containerBounds)
                    }
                }
            }
            val dialog = builder.create()
            dialogRef = dialog
            dialog.setOnDismissListener { clearHighlight() }
            dialog.show()
            ModuleDialogUi.applyWindow(dialog, panel)
        }.onFailure {
            clearHighlight()
            GvLog.e(TAG, "flutter node dialog failed", it)
        }
    }

    /** 语义节点「画板改字」对话框：擦除原区域并在同位置重绘用户文字 + 可选底色 */
    private fun showCanvasTextDialog(
        activity: Activity,
        node: FlutterSemanticsNode,
        existing: FlutterRule?,
    ) {
        runCatching {
            val context = ModuleDialogUi.wrap(activity)
            val dp = context.resources.displayMetrics.density
            fun dip(v: Int) = (v * dp + 0.5f).toInt()

            val panel = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dip(20), dip(16), dip(20), dip(8))
            }
            panel.addView(
                TextView(context).apply {
                    text = str("flutter_canvas_text_title", "画板改字")
                    setTextColor(PALETTE_TEXT)
                    textSize = 16f
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(0, 0, 0, dip(10))
                },
            )
            val input = EditText(context).apply {
                setText(existing?.overlayText ?: node.displayText().orEmpty())
                hint = str("flutter_canvas_text_hint", "输入要绘制的新文字")
                setTextColor(PALETTE_TEXT)
                setHintTextColor(PALETTE_HINT)
                textSize = 14f
                setPadding(dip(12), dip(10), dip(12), dip(10))
                background = GradientDrawable().apply {
                    setColor(PALETTE_INPUT_BG)
                    cornerRadius = 8f * dp
                }
            }
            panel.addView(input)

            var chosenBg: Int? = existing?.overlayColor
            panel.addView(
                buildColorPickerRow(context, chosenBg) { color -> chosenBg = color },
            )

            val dialog = android.app.AlertDialog.Builder(context)
                .setView(panel)
                .setPositiveButton(str("flutter_action_apply", "应用到画板")) { _, _ ->
                    val newText = input.text?.toString()?.trim().orEmpty()
                    if (newText.isEmpty()) {
                        FlutterRuleManager.saveHideRule(activity, node)
                    } else {
                        FlutterRuleManager.saveTextRule(activity, node, newText, bgColor = chosenBg)
                    }
                }
                .setNegativeButton(str("cancel", "取消"), null)
                .create()
            dialog.setOnDismissListener { clearHighlight() }
            dialog.show()
            ModuleDialogUi.applyWindow(dialog, panel)
        }.onFailure {
            clearHighlight()
            GvLog.e(TAG, "flutter canvas text dialog failed", it)
        }
    }

    private fun showNoSemanticsDialog(activity: Activity, containerBounds: Rect) {
        runCatching {
            val context = ModuleDialogUi.wrap(activity)
            val panel = buildInfoPanel(
                context,
                title = str("flutter_no_semantics_title", "无语义控件区域"),
                body = str(
                    "flutter_no_semantics_desc",
                    "该位置没有 Flutter 语义节点（常见于图片广告或自绘装饰）。可手动框选一块区域进行遮罩隐藏。",
                ),
            )
            val dialog = android.app.AlertDialog.Builder(context)
                .setView(panel)
                .setPositiveButton(str("flutter_action_select_area", "框选区域隐藏")) { _, _ ->
                    startAreaSelection(activity, containerBounds)
                }
                .setNegativeButton(str("cancel", "取消"), null)
                .create()
            dialog.show()
            ModuleDialogUi.applyWindow(dialog, panel)
        }.onFailure {
            GvLog.e(TAG, "flutter no-semantics dialog failed", it)
        }
    }

    private fun showAreaRestoreDialog(
        activity: Activity,
        rule: FlutterRule,
        containerBounds: Rect,
    ) {
        runCatching {
            val context = ModuleDialogUi.wrap(activity)
            val routeLabel = rule.route ?: str("flutter_area_scope_all", "当前 Activity 全局")
            val body = listOf(
                "${str("flutter_field_kind", "类别")}: ${str("flutter_kind_area", "区域遮罩")}",
                "${str("flutter_field_route", "页面")}: $routeLabel",
            ).joinToString("\n")
            val panel = buildInfoPanel(
                context,
                title = str("flutter_area_rule_title", "已隐藏的区域"),
                body = body,
            )
            val dialog = android.app.AlertDialog.Builder(context)
                .setView(panel)
                .setPositiveButton(str("flutter_action_restore", "恢复显示")) { _, _ ->
                    FlutterRuleManager.deleteRule(rule)
                }
                .setNeutralButton(str("flutter_action_select_area", "重新框选")) { _, _ ->
                    startAreaSelection(activity, containerBounds)
                }
                .setNegativeButton(str("cancel", "取消"), null)
                .create()
            dialog.setOnDismissListener { clearHighlight() }
            dialog.show()
            ModuleDialogUi.applyWindow(dialog, panel)
        }.onFailure {
            clearHighlight()
            GvLog.e(TAG, "flutter area restore dialog failed", it)
        }
    }

    private fun startAreaSelection(activity: Activity, containerBounds: Rect) {
        clearHighlight()
        FlutterAreaSelector.start(activity) { selectedRect ->
            val freshBounds = Rect()
            val bounds = if (FlutterBridge.flutterViewBounds(freshBounds)) {
                freshBounds
            } else {
                containerBounds
            }
            showHighlight(activity, selectedRect)
            showAreaConfirmDialog(activity, selectedRect, bounds)
        }
    }

    private fun showAreaConfirmDialog(
        activity: Activity,
        selectedRect: Rect,
        containerBounds: Rect,
    ) {
        runCatching {
            val context = ModuleDialogUi.wrap(activity)
            val dp = context.resources.displayMetrics.density
            fun dip(v: Int) = (v * dp + 0.5f).toInt()

            val currentRoute = FlutterBridge.routeName?.takeIf { it.isNotBlank() }
            val infoLines = listOfNotNull(
                "${str("flutter_field_rect", "区域")}: [${selectedRect.left}, ${selectedRect.top}, ${selectedRect.right}, ${selectedRect.bottom}]",
                currentRoute?.let { "${str("flutter_field_route", "页面")}: $it" },
            ).joinToString("\n")
            val panel = buildInfoPanel(
                context,
                title = str("flutter_area_confirm_title", "画板区域编辑"),
                body = infoLines,
            ) as LinearLayout

            // 可选文字输入框（留空 = 纯擦除/涂色；填字 = 在该区域贴字）
            val textInput = EditText(context).apply {
                hint = str("flutter_area_text_optional", "可选：在此区域绘制文字（留空即擦除隐藏）")
                setTextColor(PALETTE_TEXT)
                setHintTextColor(PALETTE_HINT)
                textSize = 13f
                setPadding(dip(12), dip(9), dip(12), dip(9))
                background = GradientDrawable().apply {
                    setColor(PALETTE_INPUT_BG)
                    cornerRadius = 8f * dp
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dip(10) }
            }
            panel.addView(textInput)

            var chosenBg: Int? = null
            panel.addView(buildColorPickerRow(context, null) { color -> chosenBg = color })

            fun commit(routeScope: String?) {
                val txt = textInput.text?.toString()?.trim().orEmpty()
                val action = when {
                    txt.isNotEmpty() -> FlutterRuleManager.ACTION_TEXT
                    chosenBg != null -> FlutterRuleManager.ACTION_PAINT
                    else -> FlutterRuleManager.ACTION_HIDE
                }
                saveAreaAndToast(
                    activity = activity,
                    screenRect = selectedRect,
                    containerBounds = containerBounds,
                    route = routeScope,
                    action = action,
                    overlayText = txt.takeIf { it.isNotEmpty() },
                    overlayColor = chosenBg,
                )
            }

            val builder = android.app.AlertDialog.Builder(context)
                .setView(panel)
                .setNegativeButton(str("cancel", "取消"), null)
            if (currentRoute != null) {
                builder.setPositiveButton(str("flutter_area_hide_route", "仅当前页生效")) { _, _ ->
                    commit(currentRoute)
                }
                builder.setNeutralButton(str("flutter_area_hide_global", "全部页面生效")) { _, _ ->
                    commit(null)
                }
            } else {
                builder.setPositiveButton(str("flutter_action_apply", "应用到画板")) { _, _ ->
                    commit(null)
                }
                builder.setNeutralButton(str("flutter_action_reselect", "重新框选")) { _, _ ->
                    startAreaSelection(activity, containerBounds)
                }
            }
            val dialog = builder.create()
            dialog.setOnDismissListener { clearHighlight() }
            dialog.show()
            ModuleDialogUi.applyWindow(dialog, panel)
        }.onFailure {
            clearHighlight()
            GvLog.e(TAG, "flutter area confirm dialog failed", it)
        }
    }

    private fun saveAreaAndToast(
        activity: Activity,
        screenRect: Rect,
        containerBounds: Rect,
        route: String?,
        action: String = FlutterRuleManager.ACTION_HIDE,
        overlayText: String? = null,
        overlayColor: Int? = null,
    ) {
        val rule = FlutterRuleManager.saveAreaRule(
            activity = activity,
            screenRect = screenRect,
            containerBounds = containerBounds,
            route = route,
            action = action,
            overlayText = overlayText,
            overlayColor = overlayColor,
        )
        if (rule == null) {
            Toast.makeText(
                activity,
                str("flutter_area_too_small", "请按住拖动框选更大区域"),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun buildPanel(
        context: android.content.Context,
        node: FlutterSemanticsNode,
        existing: FlutterRule? = null,
    ): View {
        val body = listOfNotNull(
            line(str("flutter_field_kind", "类别"), node.kindHint()),
            line(str("flutter_field_label", "文本"), node.label),
            line(str("flutter_field_value", "值"), node.value),
            line(str("flutter_field_identifier", "标识"), node.identifier),
            line(str("flutter_field_route", "页面"), FlutterBridge.routeName),
            line(str("flutter_field_rect", "区域"), rectText(node)),
            existing?.overlayText?.let {
                line(str("flutter_field_override_text", "画板改字"), it)
            },
        ).joinToString("\n")
        return buildInfoPanel(
            context,
            title = node.displayText() ?: str("flutter_node_title", "Flutter 控件"),
            body = body,
        )
    }

    private fun chipButton(
        context: android.content.Context,
        label: String,
        onClick: () -> Unit,
    ): View {
        val dp = context.resources.displayMetrics.density
        fun dip(v: Int) = (v * dp + 0.5f).toInt()
        return TextView(context).apply {
            text = label
            setTextColor(PALETTE_TEXT)
            textSize = 12.5f
            setPadding(dip(12), dip(7), dip(12), dip(7))
            background = GradientDrawable().apply {
                setColor(PALETTE_INPUT_BG)
                cornerRadius = 16f * dp
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dip(8) }
            setOnClickListener { onClick() }
        }
    }

    /** 画板底色快选条：自动采样背景（null）+ 常用纯色块 */
    private fun buildColorPickerRow(
        context: android.content.Context,
        initial: Int?,
        onPicked: (Int?) -> Unit,
    ): View {
        val dp = context.resources.displayMetrics.density
        fun dip(v: Int) = (v * dp + 0.5f).toInt()

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dip(10), 0, dip(2))
        }
        val choices: List<Pair<Int?, String>> = listOf(
            null to str("flutter_color_auto", "自动"),
            0xFFFFFFFF.toInt() to "",
            0xFF1C1E22.toInt() to "",
            0xFF1565C0.toInt() to "",
            0xFFD32F2F.toInt() to "",
        )
        var selected: Int? = initial
        val views = ArrayList<TextView>(choices.size)

        fun refreshBorders() {
            for ((idx, tv) in views.withIndex()) {
                val c = choices[idx].first
                val isSel = c == selected
                tv.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 14f * dp
                    setColor(c ?: PALETTE_INPUT_BG)
                    setStroke(
                        dip(if (isSel) 2 else 1),
                        if (isSel) HIGHLIGHT_STROKE else 0x55888888,
                    )
                }
            }
        }

        for ((color, label) in choices) {
            val chip = TextView(context).apply {
                text = label
                gravity = Gravity.CENTER
                textSize = 11.5f
                setTextColor(PALETTE_TEXT)
                layoutParams = LinearLayout.LayoutParams(
                    if (label.isNotEmpty()) dip(48) else dip(28),
                    dip(28),
                ).apply { marginEnd = dip(8) }
                setOnClickListener {
                    selected = color
                    onPicked(color)
                    refreshBorders()
                }
            }
            views.add(chip)
            row.addView(chip)
        }
        refreshBorders()
        return row
    }

    private fun buildInfoPanel(
        context: android.content.Context,
        title: String,
        body: String,
    ): View {
        val dp = context.resources.displayMetrics.density
        fun dip(v: Int) = (v * dp + 0.5f).toInt()

        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dip(20), dip(16), dip(20), dip(8))
        }

        val titleView = TextView(context).apply {
            text = title
            setTextColor(PALETTE_TEXT)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dip(10))
        }
        panel.addView(titleView)
        panel.addView(memoLine(context, body))
        return panel
    }

    private fun rectText(node: FlutterSemanticsNode): String =
        "[${node.left.toInt()}, ${node.top.toInt()}, ${node.right.toInt()}, ${node.bottom.toInt()}]"

    private fun line(label: String, value: String?): String? =
        value?.takeIf { it.isNotBlank() }?.let { "$label: $it" }

    private fun memoLine(context: android.content.Context, text: String): View {
        val dp = context.resources.displayMetrics.density
        fun dip(v: Int) = (v * dp + 0.5f).toInt()
        return TextView(context).apply {
            this.text = text
            setTextColor(PALETTE_HINT)
            textSize = 13f
            setLineSpacing(0f, 1.15f)
            background = GradientDrawable().apply {
                setColor(PALETTE_INPUT_BG)
                cornerRadius = 8f * dp
            }
            setPadding(dip(12), dip(10), dip(12), dip(10))
        }
    }

    /** moduleRes 字符串按名解析；缺资源时退回内置中文，保证弹窗永不空白 */
    private fun str(name: String, fallback: String): String = runCatching {
        val id = moduleRes.getIdentifier(name, "string", null)
        if (id != 0) moduleRes.getString(id) else null
    }.getOrNull() ?: fallback

    private val PALETTE_TEXT: Int
        get() = runCatching {
            ModuleRes.moduleRes.getColor(
                moduleRes.getIdentifier("home_title_text", "color", null),
                null,
            )
        }.getOrDefault(Color.parseColor("#E6E8EC"))

    private val PALETTE_HINT: Int
        get() = runCatching {
            ModuleRes.moduleRes.getColor(
                moduleRes.getIdentifier("home_subtitle_text", "color", null),
                null,
            )
        }.getOrDefault(Color.parseColor("#9AA3AD"))

    private val PALETTE_INPUT_BG: Int
        get() = runCatching {
            ModuleRes.moduleRes.getColor(
                moduleRes.getIdentifier("home_link_chip_background", "color", null),
                null,
            )
        }.getOrDefault(Color.parseColor("#1AFFFFFF"))
}
