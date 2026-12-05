package com.godviewer.app.target.flutter

import android.app.Activity
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import com.godviewer.app.shared.GvLog
import com.godviewer.app.shared.IGNORE_HOOK
import com.godviewer.app.target.hook.ModuleRes.moduleRes
import java.lang.ref.WeakReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Flutter 手动框选区域浮层（兜底无 Semantics 的装饰图 / 广告 Banner / Canvas 自绘区）。
 *
 * 挂在当前 Activity 的 decorView 上，打 [IGNORE_HOOK] 标；
 * 拖拽拉出蓝色选区后回调屏幕像素 [Rect]，由调用方确认并落盘为归一化区域规则。
 */
internal object FlutterAreaSelector {

    private const val TAG = "FlutterAreaSelect"
    private const val STROKE_COLOR = 0xFF1565C0.toInt()
    private const val FILL_COLOR = 0x441565C0
    private const val SCRIM_COLOR = 0x44000000
    private const val MIN_BOX_DP = 16f

    private var overlayRef: WeakReference<View>? = null
    private var decorRef: WeakReference<ViewGroup>? = null

    fun isActive(): Boolean = overlayRef?.get()?.isAttachedToWindow == true

    fun cancel() {
        val overlay = overlayRef?.get()
        val decor = decorRef?.get()
        if (overlay != null && decor != null) {
            runCatching { decor.removeView(overlay) }
        }
        overlayRef = null
        decorRef = null
    }

    fun start(activity: Activity, onSelected: (Rect) -> Unit) {
        cancel()
        val decor = activity.window?.decorView as? ViewGroup ?: run {
            GvLog.w(TAG, "start skip: decor not ViewGroup")
            return
        }
        val container = FrameLayout(activity).apply {
            tag = IGNORE_HOOK
            isClickable = true
            isFocusable = true
        }
        val canvasView = SelectorCanvasView(activity) { rect ->
            cancel()
            onSelected(rect)
        }
        container.addView(
            canvasView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        container.addView(buildTopBar(activity))
        runCatching {
            decor.addView(
                container,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            overlayRef = WeakReference(container)
            decorRef = WeakReference(decor)
            GvLog.i(TAG, "area selector started")
        }.onFailure {
            GvLog.e(TAG, "area selector addView failed", it)
        }
    }

    private fun buildTopBar(activity: Activity): View {
        val dp = activity.resources.displayMetrics.density
        fun dip(v: Int) = (v * dp + 0.5f).toInt()

        val bar = FrameLayout(activity).apply {
            tag = IGNORE_HOOK
            setPadding(dip(16), dip(44), dip(16), dip(12))
        }
        val hint = TextView(activity).apply {
            tag = IGNORE_HOOK
            text = str("flutter_area_select_hint", "拖动框选要隐藏的区域")
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(dip(14), dip(8), dip(14), dip(8))
            background = GradientDrawable().apply {
                setColor(0xCC1C1E22.toInt())
                cornerRadius = 18f * dp
            }
        }
        val cancelBtn = TextView(activity).apply {
            tag = IGNORE_HOOK
            text = str("cancel", "取消")
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(dip(14), dip(8), dip(14), dip(8))
            background = GradientDrawable().apply {
                setColor(0xCC3A3E46.toInt())
                cornerRadius = 18f * dp
            }
            setOnClickListener { cancel() }
        }
        bar.addView(
            hint,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.START or Gravity.CENTER_VERTICAL,
            ),
        )
        bar.addView(
            cancelBtn,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.CENTER_VERTICAL,
            ),
        )
        return bar.apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            )
        }
    }

    private class SelectorCanvasView(
        private val activity: Activity,
        private val onDone: (Rect) -> Unit,
    ) : View(activity) {

        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = STROKE_COLOR
            style = Paint.Style.STROKE
            strokeWidth = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                2.5f,
                resources.displayMetrics,
            )
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = FILL_COLOR
            style = Paint.Style.FILL
        }
        private val minBoxPx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            MIN_BOX_DP,
            resources.displayMetrics,
        )
        private val box = RectF()
        private var startX = 0f
        private var startY = 0f
        private var dragging = false
        private val viewLoc = IntArray(2)

        init {
            tag = IGNORE_HOOK
            setBackgroundColor(SCRIM_COLOR)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (dragging && !box.isEmpty) {
                canvas.drawRect(box, fillPaint)
                canvas.drawRect(box, strokePaint)
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.x
                    startY = event.y
                    box.set(startX, startY, startX, startY)
                    dragging = true
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging) return true
                    box.set(
                        min(startX, event.x),
                        min(startY, event.y),
                        max(startX, event.x),
                        max(startY, event.y),
                    )
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) return true
                    dragging = false
                    val w = abs(event.x - startX)
                    val h = abs(event.y - startY)
                    if (w < minBoxPx || h < minBoxPx) {
                        box.setEmpty()
                        invalidate()
                        Toast.makeText(
                            activity,
                            str("flutter_area_too_small", "请按住拖动框选更大区域"),
                            Toast.LENGTH_SHORT,
                        ).show()
                        return true
                    }
                    getLocationOnScreen(viewLoc)
                    val screenRect = Rect(
                        (min(startX, event.x) + viewLoc[0]).toInt(),
                        (min(startY, event.y) + viewLoc[1]).toInt(),
                        (max(startX, event.x) + viewLoc[0]).toInt(),
                        (max(startY, event.y) + viewLoc[1]).toInt(),
                    )
                    onDone(screenRect)
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    box.setEmpty()
                    invalidate()
                    return true
                }
            }
            return true
        }
    }

    private fun str(name: String, fallback: String): String = runCatching {
        val id = moduleRes.getIdentifier(name, "string", null)
        if (id != 0) moduleRes.getString(id) else null
    }.getOrNull() ?: fallback
}
