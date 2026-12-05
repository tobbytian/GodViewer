package com.godviewer.app.host

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.view.menu.MenuBuilder
import androidx.recyclerview.widget.LinearLayoutManager
import com.godviewer.app.R
import com.godviewer.app.databinding.ActivityRuleMirrorDetailBinding
import com.godviewer.app.host.control.HostControlNotifier
import com.godviewer.app.host.control.PendingCommandStore
import com.godviewer.app.host.io.RuleBundle
import com.godviewer.app.host.io.RuleTransfer
import com.godviewer.app.host.mirror.RuleMirrorStore
import com.godviewer.app.host.prefs.HostPrefs
import com.godviewer.app.host.ui.ConfirmDialog
import com.godviewer.app.host.ui.HostActivity
import com.godviewer.app.host.ui.PopupSettingsActivity
import com.godviewer.app.host.ui.RuleTransferUi
import com.godviewer.app.shared.GvJson
import com.godviewer.app.shared.control.HostControlBridge
import com.godviewer.app.shared.model.DialogRule
import com.godviewer.app.shared.model.ViewRule
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Host-side package rule list, styled like the in-target rule manager rows.
 * Adapter / DiffUtil 已拆至 [RuleMirrorDetailAdapter]。
 */
class RuleMirrorDetailActivity : HostActivity() {
    private val binding by lazy { ActivityRuleMirrorDetailBinding.inflate(layoutInflater) }
    private lateinit var packageName: String

    /** 下发删除/刷新命令后延迟回读镜像确认结果用 */
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 导入：SAF 选 JSON → 只取本应用 entry → 入队下发 */
    private val importDocLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val json = RuleTransfer.readText(this, uri)
        if (json == null) {
            Toast.makeText(
                this,
                getString(R.string.import_invalid, "read failed"),
                Toast.LENGTH_LONG,
            ).show()
            return@registerForActivityResult
        }
        RuleTransferUi.startImportFlow(this, json, onlyPackage = packageName) { _, _ -> reload() }
    }

    /** 导出：SAF 建文件 → 结果返回时读最新镜像写出 */
    private val exportDocLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument(),
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val bundle = RuleBundle.forPackage(this, packageName)
        if (bundle == null) {
            Toast.makeText(this, R.string.export_empty, Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        val ok = RuleTransfer.writeText(this, uri, RuleBundle.encode(bundle))
        Toast.makeText(
            this,
            if (ok) {
                getString(
                    R.string.export_done,
                    1,
                    bundle.apps.sumOf { it.viewRules.size + it.dialogRules.size },
                )
            } else {
                getString(R.string.export_save_failed)
            },
            Toast.LENGTH_LONG,
        ).show()
    }

    private var suppressNotifyCallback = false
    private var selectionMode = false
    private val selectedKeys = LinkedHashSet<ViewRule.RuleKey>()
    private var rulesCache: List<ViewRule> = emptyList()
    private var dialogRulesCache: List<DialogRule> = emptyList()
    private var pendingDialogKeys: Set<DialogRule.Key> = emptySet()
    private var pendingViewKeys: Set<ViewRule.RuleKey> = emptySet()

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            setSelectionMode(false)
        }
    }

    private val adapter = RuleMirrorDetailAdapter(
        onClick = { rule -> onRuleClicked(rule) },
        onLongClick = { rule -> onRuleLongClicked(rule) },
        onToggleSelection = { rule -> toggleSelection(rule) },
        onDialogClick = { rule -> confirmDeleteDialogRule(rule) },
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        onBackPressedDispatcher.addCallback(this, backCallback)

        packageName = intent.getStringExtra(EXTRA_PACKAGE).orEmpty()
        val label = intent.getStringExtra(EXTRA_LABEL)
            ?.takeIf { it.isNotBlank() }
            ?: RuleMirrorStore.loadAppLabel(this, packageName)

        binding.toolbar.title = getString(R.string.manage_rules)
        binding.toolbar.setNavigationOnClickListener {
            if (selectionMode) setSelectionMode(false) else finish()
        }
        binding.toolbar.inflateMenu(R.menu.menu_rule_mirror_detail)
        (binding.toolbar.menu as? MenuBuilder)?.setGroupDividerEnabled(true)
        tintMenuItemDanger(R.id.action_delete_all)
        tintMenuItemDanger(R.id.action_delete_selected)
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_delete_all -> { confirmDeleteAllRules(); true }
                R.id.action_export -> { onExportClicked(); true }
                R.id.action_import -> { onImportClicked(); true }
                R.id.action_refresh_mirror -> { refreshMirror(); true }
                R.id.action_select_multiple -> { setSelectionMode(true); true }
                R.id.action_select_all -> {
                    rulesCache.forEach { selectedKeys.add(it.key()) }
                    updateSelectionUi()
                    renderRows()
                    true
                }
                R.id.action_delete_selected -> { confirmDeleteSelectedRules(); true }
                else -> false
            }
        }
        binding.appLabelView.text = label
        binding.packageNameView.text = packageName
        val icon = RuleMirrorStore.loadAppIcon(this, packageName)
        if (icon != null) {
            binding.appIcon.setImageDrawable(icon)
        } else {
            binding.appIcon.setImageResource(R.mipmap.ic_launcher)
        }

        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        binding.recyclerView.adapter = adapter
        reload()

        binding.appNotifySwitch.setOnCheckedChangeListener { _, checked ->
            if (suppressNotifyCallback) return@setOnCheckedChangeListener
            HostPrefs.setAppNotifyDisabled(this, packageName, !checked)
            HostControlNotifier.refresh(this)
        }

        binding.popupSettingsRow.setOnClickListener {
            startActivity(
                Intent(this, PopupSettingsActivity::class.java)
                    .putExtra(PopupSettingsActivity.EXTRA_PACKAGE, packageName),
            )
        }
    }

    override fun onResume() {
        super.onResume()
        reload()
        refreshAppNotifySwitch()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun tintMenuItemDanger(itemId: Int) {
        val item = binding.toolbar.menu.findItem(itemId) ?: return
        val title = item.title?.toString() ?: return
        item.title = android.text.SpannableString(title).apply {
            setSpan(
                android.text.style.ForegroundColorSpan(
                    androidx.core.content.ContextCompat.getColor(
                        this@RuleMirrorDetailActivity, R.color.md_theme_light_error,
                    ),
                ),
                0,
                length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
    }

    private fun reload() {
        val rules = RuleMirrorStore.loadRules(this, packageName)
            .sortedByDescending { it.timestamp }
        val dialogRules = RuleMirrorStore.loadDialogRules(this, packageName)
            .sortedByDescending { it.timestamp }
        rulesCache = rules
        dialogRulesCache = dialogRules
        pendingDialogKeys = PendingCommandStore.pendingDialogDeleteKeys(this, packageName)
        pendingViewKeys = PendingCommandStore.pendingViewDeleteKeys(this, packageName) +
            PendingCommandStore.pendingViewUpdateKeys(this, packageName)
        selectedKeys.retainAll(rules.map { it.key() }.toSet())
        renderRows()
    }

    private fun renderRows() {
        val rows = buildList {
            if (dialogRulesCache.isNotEmpty()) {
                add(RuleMirrorDetailAdapter.Row.Header(getString(R.string.dialog_rules_section)))
                dialogRulesCache.forEach {
                    add(
                        RuleMirrorDetailAdapter.Row.DialogRuleRow(
                            rule = it,
                            pending = it.key() in pendingDialogKeys,
                        ),
                    )
                }
                add(RuleMirrorDetailAdapter.Row.Header(getString(R.string.view_rules_section)))
            }
            rulesCache.forEach {
                val key = it.key()
                add(
                    RuleMirrorDetailAdapter.Row.ViewRuleRow(
                        rule = it,
                        pending = key in pendingViewKeys,
                        selectionMode = selectionMode,
                        selected = key in selectedKeys,
                    ),
                )
            }
        }
        adapter.submit(packageName, rows)
        binding.emptyView.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        binding.toolbar.menu.findItem(R.id.action_delete_all)?.isEnabled = rows.isNotEmpty()
        applyMenuMode()
    }

    // ---------- 多选模式 ----------

    private fun setSelectionMode(enabled: Boolean) {
        selectionMode = enabled
        backCallback.isEnabled = enabled
        if (!enabled) selectedKeys.clear()
        updateSelectionUi()
        renderRows()
    }

    private fun updateSelectionUi() {
        binding.toolbar.title = if (selectionMode) {
            getString(R.string.selected_count, selectedKeys.size)
        } else {
            getString(R.string.manage_rules)
        }
        applyMenuMode()
    }

    private fun applyMenuMode() {
        binding.toolbar.menu.apply {
            findItem(R.id.action_delete_all)?.isVisible = !selectionMode
            findItem(R.id.action_select_multiple)?.isVisible = !selectionMode
            findItem(R.id.action_export)?.isVisible = !selectionMode
            findItem(R.id.action_import)?.isVisible = !selectionMode
            findItem(R.id.action_refresh_mirror)?.isVisible = !selectionMode
            findItem(R.id.action_select_all)?.isVisible = selectionMode
            findItem(R.id.action_delete_selected)?.apply {
                isVisible = selectionMode
                isEnabled = selectedKeys.isNotEmpty()
            }
        }
    }

    // ---------- 导入 / 导出 / 刷新 ----------

    private fun onExportClicked() {
        HostControlBridge.requestMirrorPush(this, packageName)
        RuleTransferUi.showExportOptions(
            activity = this,
            onPickFile = {
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                exportDocLauncher.launch("godviewer-$packageName-$stamp.json")
            },
            onShare = { json ->
                val ok = RuleTransfer.shareJson(
                    this,
                    json,
                    getString(R.string.rules_export_title),
                )
                if (!ok) {
                    Toast.makeText(this, R.string.export_save_failed, Toast.LENGTH_SHORT).show()
                }
            },
            onCopy = { json ->
                val ok = RuleTransfer.copyToClipboard(this, json)
                Toast.makeText(
                    this,
                    if (ok) R.string.export_copy_done else R.string.export_save_failed,
                    Toast.LENGTH_SHORT,
                ).show()
            },
            buildJson = {
                RuleBundle.forPackage(this, packageName)?.let { RuleBundle.encode(it) }
            },
        )
    }

    private fun onImportClicked() {
        RuleTransferUi.showImportOptions(
            activity = this,
            onPickFile = { importDocLauncher.launch(arrayOf("*/*")) },
            onPaste = {
                val json = RuleTransfer.pasteFromClipboard(this)
                if (json == null) {
                    Toast.makeText(this, R.string.import_clipboard_empty, Toast.LENGTH_SHORT)
                        .show()
                } else {
                    RuleTransferUi.startImportFlow(this, json, onlyPackage = packageName) { _, _ ->
                        reload()
                    }
                }
            },
        )
    }

    private fun refreshMirror() {
        HostControlBridge.requestMirrorPush(this, packageName)
        Toast.makeText(this, R.string.mirror_refresh_requested, Toast.LENGTH_SHORT).show()
        mainHandler.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            reload()
        }, MIRROR_REFRESH_DELAY_MS)
    }

    private fun toggleSelection(rule: ViewRule) {
        val key = rule.key()
        if (!selectedKeys.remove(key)) selectedKeys.add(key)
        updateSelectionUi()
        renderRows()
    }

    private fun onRuleClicked(rule: ViewRule) {
        if (selectionMode) {
            toggleSelection(rule)
            return
        }
        startActivity(
            Intent(this, RuleMirrorRuleDetailActivity::class.java)
                .putExtra(RuleMirrorRuleDetailActivity.EXTRA_PACKAGE, packageName)
                .putExtra(RuleMirrorRuleDetailActivity.EXTRA_RULE_JSON, GvJson.gson.toJson(rule)),
        )
    }

    private fun onRuleLongClicked(rule: ViewRule): Boolean {
        if (selectionMode) {
            toggleSelection(rule)
        } else {
            confirmDeleteSingleRule(rule)
        }
        return true
    }

    // ---------- 统一删除下发与延迟回读确认 ----------

    private fun submitAndVerifyDelete(
        submitted: Boolean,
        failedRes: Int,
        doneMessage: () -> String,
        isCleared: () -> Boolean,
        onAfter: () -> Unit = {},
    ) {
        if (!submitted) {
            Toast.makeText(this, failedRes, Toast.LENGTH_LONG).show()
            return
        }
        mainHandler.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            val cleared = isCleared()
            Toast.makeText(
                this,
                if (cleared) doneMessage() else getString(R.string.delete_queued),
                if (cleared) Toast.LENGTH_SHORT else Toast.LENGTH_LONG,
            ).show()
            onAfter()
            reload()
        }, DELETE_VERIFY_DELAY_MS)
    }

    private fun confirmDeleteSingleRule(rule: ViewRule) {
        ConfirmDialog.showDelete(
            this,
            getString(R.string.delete_rule),
            getString(R.string.delete_rule_confirm_message),
        ) { requestDeleteRules(listOf(rule)) }
    }

    private fun confirmDeleteDialogRule(rule: DialogRule) {
        ConfirmDialog.showDelete(
            this,
            getString(R.string.delete_dialog_rule),
            getString(R.string.delete_dialog_rule_confirm_message),
        ) { requestDeleteDialogRules(listOf(rule)) }
    }

    private fun requestDeleteDialogRules(rules: List<DialogRule>) {
        if (rules.isEmpty()) return
        submitAndVerifyDelete(
            submitted = PendingCommandStore.submitDeleteDialogRules(this, packageName, rules),
            failedRes = R.string.delete_dialog_rule_failed,
            doneMessage = { getString(R.string.delete_dialog_rule_done) },
            isCleared = {
                val remaining = RuleMirrorStore.loadDialogRules(this, packageName)
                rules.none { r -> remaining.any { it.key() == r.key() } }
            },
        )
    }

    private fun confirmDeleteSelectedRules() {
        val selected = rulesCache.filter { it.key() in selectedKeys }
        if (selected.isEmpty()) return
        ConfirmDialog.showDelete(
            this,
            getString(R.string.delete_selected),
            getString(R.string.delete_selected_confirm_message, selected.size),
        ) { requestDeleteRules(selected) }
    }

    private fun requestDeleteRules(rules: List<ViewRule>) {
        if (rules.isEmpty()) return
        val single = rules.size == 1
        submitAndVerifyDelete(
            submitted = PendingCommandStore.submitDeleteRules(this, packageName, rules),
            failedRes = if (single) R.string.delete_rule_failed else R.string.delete_rules_failed,
            doneMessage = {
                if (single) getString(R.string.delete_rule_done)
                else getString(R.string.delete_rules_done, rules.size)
            },
            isCleared = {
                val remaining = RuleMirrorStore.loadRules(this, packageName)
                rules.none { r -> remaining.any { it.key() == r.key() } }
            },
            onAfter = { if (!single) setSelectionMode(false) },
        )
    }

    private fun refreshAppNotifySwitch() {
        val globalOn = HostPrefs.isHostNotifyEnabled(this)
        binding.appNotifySwitch.isEnabled = globalOn
        binding.appNotifyHint.setText(
            if (globalOn) R.string.mirror_detail_notify_subtitle
            else R.string.mirror_detail_notify_disabled_hint,
        )
        suppressNotifyCallback = true
        binding.appNotifySwitch.isChecked =
            globalOn && !HostPrefs.isAppNotifyDisabled(this, packageName)
        suppressNotifyCallback = false
    }

    private fun confirmDeleteAllRules() {
        val count = RuleMirrorStore.loadRules(this, packageName).size +
            RuleMirrorStore.loadDialogRules(this, packageName).size
        if (count <= 0) return
        val label = binding.appLabelView.text?.toString().orEmpty().ifBlank { packageName }
        ConfirmDialog.showDelete(
            this,
            getString(R.string.delete_all_rules),
            getString(R.string.delete_all_rules_confirm_message, label, count),
        ) { requestDeleteAllRules(count) }
    }

    private fun requestDeleteAllRules(expectedCount: Int) {
        submitAndVerifyDelete(
            submitted = PendingCommandStore.submitDeleteAll(this, packageName),
            failedRes = R.string.delete_all_rules_failed,
            doneMessage = { getString(R.string.delete_all_rules_done, expectedCount) },
            isCleared = {
                RuleMirrorStore.loadRules(this, packageName).isEmpty() &&
                    RuleMirrorStore.loadDialogRules(this, packageName).isEmpty()
            },
        )
    }

    companion object {
        const val EXTRA_PACKAGE = "package_name"
        const val EXTRA_LABEL = "label"

        private const val DELETE_VERIFY_DELAY_MS = 1_200L
        private const val MIRROR_REFRESH_DELAY_MS = 800L

        fun formatTimestamp(timestamp: Long): String {
            val date = Date(timestamp)
            val cal = Calendar.getInstance()
            val today = cal.get(Calendar.DAY_OF_YEAR) to cal.get(Calendar.YEAR)
            cal.time = date
            val that = cal.get(Calendar.DAY_OF_YEAR) to cal.get(Calendar.YEAR)
            val pattern = if (today == that) "HH:mm:ss" else "yyyy-MM-dd"
            return SimpleDateFormat(pattern, Locale.getDefault()).format(date)
        }
    }
}
