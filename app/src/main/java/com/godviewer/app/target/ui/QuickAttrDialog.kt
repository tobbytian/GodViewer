package com.godviewer.app.target.ui

import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.isVisible
import com.godviewer.app.R
import com.godviewer.app.databinding.LayoutQuickAttrDialogBinding
import com.godviewer.app.shared.GvLog
import com.godviewer.app.shared.ViewSnapshot
import com.godviewer.app.shared.px
import com.godviewer.app.target.dialog.ModuleDialogUi
import com.godviewer.app.target.edit.EditMode
import com.godviewer.app.target.edit.SelectedViewHighlight
import com.godviewer.app.target.edit.ViewHitUtil
import com.godviewer.app.target.handler.imageview.ImageViewAttrDialog
import com.godviewer.app.target.handler.textview.TextEditingDialog
import com.godviewer.app.target.hook.ModuleRes
import com.godviewer.app.target.hook.ModuleRes.moduleRes
import com.godviewer.app.target.rule.ViewRuleManager

/**
 * 精简编辑弹窗：展示元素名称、预览图、父/子控件快速切换和 隐藏/高级/取消。
 *
 * 支持在弹窗内直接逐级切换到直接父控件，或一键回退到刚才选过的子控件 / 选择直接子控件，
 * 同步更新预览图与高亮框；点击"高级"后进入对应当前选中控件的完整 [BaseAttrDialog] 编辑界面。
 *
 * 使用 [ModuleDialogUi] 隔离目标应用主题。
 */
class QuickAttrDialog(
    private val itemView: View,
    private val editorFactory: () -> BaseAttrDialog<*>
) : AlertDialog(ModuleDialogUi.dialogContext(itemView)) {

    /** 当前精简弹窗正在操作的控件（支持通过父/子按钮原地切换） */
    private var currentView: View = itemView

    /** 点击「父控件」上移前记录的子控件栈，点「子控件」时优先逐级回退 */
    private val childHistory = ArrayDeque<View>()

    private val binding by lazy {
        LayoutQuickAttrDialogBinding.bind(
            ModuleDialogUi.inflate(context, R.layout.layout_quick_attr_dialog)
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        // 注入布局不得引用模块 @drawable（LayoutInflater 用目标 Context inflate，
        // @drawable 会拿模块 ID 撞目标资源表直接崩）：缩略图底框改代码注入
        binding.previewImage.background = moduleRes.getDrawable(R.drawable.bg_thumb_frame, null)
        setupText()
        setupButtons()
        // 返回键 / 点外部关闭都会走到 cancel()：与按钮各留一条痕迹，
        // 弹窗关闭后若完全没有对应日志，说明点击没到达任何监听器（被吞）
        setOnCancelListener { GvLog.d(TAG, "canceled by back/outside") }
        refreshViewState()
        ModuleDialogUi.normalizeTree(binding.root)
    }

    override fun setTitle(title: CharSequence?) {
        binding.title.text = SpannableString(title)
    }

    override fun show() {
        runCatching {
            if (!ModuleRes.isModuleResReady()) {
                GvLog.w(TAG, "QuickAttr show skip: moduleRes not ready view=${currentView.javaClass.name}")
                return
            }
            val host = ModuleDialogUi.activityOf(context)
                ?: ModuleDialogUi.activityFromView(currentView)
            if (host != null && (host.isFinishing || host.isDestroyed)) {
                GvLog.w(
                    TAG,
                    "QuickAttr show skip: host finishing view=${currentView.javaClass.name}",
                )
                return
            }
            GvLog.d(
                TAG,
                "QuickAttr show begin ${currentView.javaClass.name} " +
                    "host=${host?.javaClass?.simpleName ?: "?"} tokenOk=${host != null}",
            )
            super.show()
            ModuleDialogUi.applyWindow(this, binding.root)
            GvLog.d(
                TAG,
                "QuickAttr show ok showing=$isShowing view=${currentView.javaClass.name}",
            )
        }.onFailure {
            GvLog.e(TAG, "QuickAttr show failed view=${currentView.javaClass.name}", it)
        }
    }

    companion object {
        private const val TAG = "UI"
    }

    private fun setupText() {
        binding.parentButton.text = SpannableString(moduleRes.getText(R.string.parent))
        binding.childrenButton.text = SpannableString(moduleRes.getText(R.string.children))
        binding.undoButton.text = SpannableString(moduleRes.getText(R.string.undo))
        binding.hideButton.text = SpannableString(moduleRes.getText(R.string.hide))
        binding.advancedButton.text = SpannableString(moduleRes.getText(R.string.advanced))
        binding.cancelButton.text = SpannableString(moduleRes.getText(R.string.cancel))
        binding.exitEditModeButton.text =
            SpannableString(moduleRes.getText(R.string.exit_edit_mode))
    }

    private fun setupButtons() {
        binding.parentButton.setOnClickListener {
            val parent = directParentOf(currentView) ?: return@setOnClickListener
            GvLog.d(TAG, "quick parent -> ${parent.javaClass.name}")
            childHistory.addLast(currentView)
            selectView(parent)
        }
        binding.childrenButton.setOnClickListener {
            // 优先回退刚才点「父控件」上移前的子控件
            val previous = popValidHistoryChild()
            if (previous != null) {
                GvLog.d(TAG, "quick child back -> ${previous.javaClass.name}")
                selectView(previous)
                return@setOnClickListener
            }
            val children = AttrDialogHierarchy.findChildren(currentView)
            when (children.size) {
                0 -> Unit
                1 -> {
                    val only = children.first()
                    GvLog.d(TAG, "quick child single -> ${only.javaClass.name}")
                    selectView(only)
                }
                else -> {
                    GvLog.d(TAG, "quick children picker n=${children.size}")
                    AttrDialogHierarchy.openPicker(
                        anchor = currentView,
                        dismissCurrent = { dismiss() },
                        titleRes = R.string.select_children,
                        candidates = children,
                        onBack = { show() },
                        onSelected = { selected ->
                            childHistory.clear()
                            selectView(selected)
                            show()
                        },
                    )
                }
            }
        }
        binding.cancelButton.setOnClickListener {
            GvLog.d(TAG, "cancel clicked")
            dismiss()
        }
        // 撤销上一个规则操作（如刚隐藏了别的视图）；无可撤销操作时隐藏按钮
        binding.undoButton.setOnClickListener {
            val undone = ViewRuleManager.undoLastOperation(ViewRuleManager.activityFor(currentView))
            GvLog.d(TAG, "undo clicked undone=$undone")
            dismiss()
        }
        binding.undoButton.isVisible = ViewRuleManager.canUndo()
        // 撤销按钮消失时清掉取消按钮的单侧 8dp 间距，左缘与上一行对齐
        (binding.cancelButton.layoutParams as ViewGroup.MarginLayoutParams).marginStart =
            if (binding.undoButton.isVisible) 8.px() else 0
        // 退出编辑模式：状态写 OFF 后关闭，目标应用恢复正常点击（无感，本次运行生效）
        binding.exitEditModeButton.setOnClickListener {
            EditMode.setEnabled(false)
            dismiss()
        }
        binding.advancedButton.setOnClickListener {
            GvLog.d(TAG, "open advanced editor view=${currentView.javaClass.name}")
            val next = createEditorForCurrentView()
            // 高级页标题栏的返回箭头回本精简页：持实例，返回时重新 show
            next.backAction = { show() }
            // 先关精简弹窗，再下一帧打开高级页，避免 window token 冲突导致空白/闪退
            dismiss()
            Handler(Looper.getMainLooper()).post {
                runCatching { next.show() }
                    .onFailure { GvLog.e(TAG, "open advanced editor failed", it) }
            }
        }
        binding.hideButton.setOnClickListener {
            hideAndDismiss()
        }
    }

    private fun directParentOf(view: View): ViewGroup? {
        val parent = view.parent as? ViewGroup ?: return null
        return parent.takeUnless { ViewHitUtil.isGodViewerUi(it) }
    }

    private fun popValidHistoryChild(): View? {
        while (childHistory.isNotEmpty()) {
            val candidate = childHistory.removeLast()
            if (candidate.isAttachedToWindow && !ViewHitUtil.isGodViewerUi(candidate)) {
                return candidate
            }
        }
        return null
    }

    private fun hasValidHistoryChild(): Boolean =
        childHistory.any { it.isAttachedToWindow && !ViewHitUtil.isGodViewerUi(it) }

    /** 原地切换到新控件：同步高亮蓝框、标题、预览图与父/子按钮状态 */
    private fun selectView(target: View) {
        currentView = target
        runCatching { SelectedViewHighlight.show(target) }
            .onFailure { GvLog.w(TAG, "highlight switch failed", it) }
        refreshViewState()
    }

    private fun refreshViewState() {
        setTitle(currentView::class.java.name)
        renderPreview()
        val hasParent = directParentOf(currentView) != null
        val hasChild = hasValidHistoryChild() || AttrDialogHierarchy.findChildren(currentView).isNotEmpty()
        binding.parentButton.isEnabled = hasParent
        binding.parentButton.alpha = if (hasParent) 1f else 0.45f
        binding.childrenButton.isEnabled = hasChild
        binding.childrenButton.alpha = if (hasChild) 1f else 0.45f
    }

    private fun createEditorForCurrentView(): BaseAttrDialog<*> {
        val target = currentView
        if (target === itemView) return editorFactory()
        return when (target) {
            is TextView -> TextEditingDialog(target)
            is ImageView -> ImageViewAttrDialog(target)
            else -> DefaultAttrDialog(target)
        }
    }

    private fun renderPreview() {
        val bmp = ViewSnapshot.capture(currentView, maxEdge = 400)
        if (bmp != null) {
            binding.previewImage.setImageBitmap(bmp)
            binding.previewImage.isVisible = true
        } else {
            binding.previewImage.isVisible = false
        }
    }

    // 与 BaseAttrDialog 的"隐藏"逻辑一致：持久化 visibility = GONE 并立即生效
    private fun hideAndDismiss() {
        val target = currentView
        val rule = ViewRuleManager.findRule(target) ?: ViewRuleManager.createRule(target)
        if (rule != null) {
            rule.modified = rule.modified.copy(visibility = View.GONE)
            rule.changedVisibility = true
            if (rule.repeatable) {
                // 列表项规则：保存后对账一次，所有同类项立即生效
                ViewRuleManager.saveRule(rule, applyIn = ViewRuleManager.activityFor(target))
                toastRepeatableApplied()
            } else {
                ViewRuleManager.applyRuleToView(target, rule)
                ViewRuleManager.saveRule(rule)
            }
            GvLog.d(
                TAG,
                "quick hide view=${target.javaClass.name} key=${rule.key()} " +
                    "repeatable=${rule.repeatable}",
            )
        } else {
            GvLog.w(
                TAG,
                "quick hide skipped: createRule null view=${target.javaClass.name} " +
                    "root=${target.rootView?.javaClass?.name}",
            )
            toastRuleUnavailable()
            return
        }
        // 隐藏后立刻取消高亮，等下一次点击再亮
        SelectedViewHighlight.clear()
        dismiss()
    }

    /** repeatable 规则保存后的用户提示：本规则作用于所有同类项，不是只隐藏点选的那一个 */
    private fun toastRepeatableApplied() {
        runCatching {
            Toast.makeText(
                context,
                moduleRes.getString(R.string.repeatable_applied_toast),
                Toast.LENGTH_SHORT,
            ).show()
        }.onFailure { GvLog.w(TAG, "repeatable toast failed", it) }
    }

    /** 控件已脱离界面或窗口暂不支持时的用户提示 */
    private fun toastRuleUnavailable() {
        runCatching {
            Toast.makeText(
                context,
                moduleRes.getString(R.string.view_rule_unavailable),
                Toast.LENGTH_SHORT,
            ).show()
        }.onFailure { GvLog.w(TAG, "rule unavailable toast failed", it) }
    }
}
