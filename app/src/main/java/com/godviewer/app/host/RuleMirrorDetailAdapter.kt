package com.godviewer.app.host

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.godviewer.app.R
import com.godviewer.app.databinding.ItemMirroredRuleBinding
import com.godviewer.app.databinding.ItemSectionHeaderBinding
import com.godviewer.app.host.mirror.RuleMirrorStore
import com.godviewer.app.shared.model.DialogRule
import com.godviewer.app.shared.model.ViewRule

/**
 * 宿主侧单应用规则列表 Adapter（从 [RuleMirrorDetailActivity] 拆出）。
 *
 * 使用 [DiffUtil] 局部刷新替代整表 `notifyDataSetChanged()`，并把多选/待同步状态编码进不可变 [Row]，
 * 勾选切换时仅更新受影响的条目（配合 [RuleMirrorStore] 缩略图 LruCache 消除主线程解码抖动）。
 */
internal class RuleMirrorDetailAdapter(
    private val onClick: (ViewRule) -> Unit,
    private val onLongClick: (ViewRule) -> Boolean,
    private val onToggleSelection: (ViewRule) -> Unit,
    private val onDialogClick: (DialogRule) -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    sealed class Row {
        data class Header(val title: String) : Row()

        data class ViewRuleRow(
            val rule: ViewRule,
            val pending: Boolean,
            val selectionMode: Boolean,
            val selected: Boolean,
        ) : Row()

        data class DialogRuleRow(
            val rule: DialogRule,
            val pending: Boolean,
        ) : Row()
    }

    private var pkg: String = ""
    private var items: List<Row> = emptyList()

    fun submit(packageName: String, rows: List<Row>) {
        val oldItems = items
        val pkgChanged = pkg != packageName
        pkg = packageName
        if (pkgChanged || oldItems.isEmpty()) {
            items = rows
            notifyDataSetChanged()
            return
        }
        val diff = DiffUtil.calculateDiff(RowDiffCallback(oldItems, rows))
        items = rows
        diff.dispatchUpdatesTo(this)
    }

    override fun getItemViewType(position: Int): Int = when (items[position]) {
        is Row.Header -> VIEW_TYPE_HEADER
        is Row.ViewRuleRow -> VIEW_TYPE_VIEW_RULE
        is Row.DialogRuleRow -> VIEW_TYPE_DIALOG_RULE
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            VIEW_TYPE_HEADER -> SectionHeaderHolder(
                ItemSectionHeaderBinding.inflate(inflater, parent, false),
            )
            VIEW_TYPE_DIALOG_RULE -> DialogRuleHolder(
                ItemMirroredRuleBinding.inflate(inflater, parent, false),
            )
            else -> RuleHolder(
                ItemMirroredRuleBinding.inflate(inflater, parent, false),
            )
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = items[position]) {
            is Row.Header -> (holder as SectionHeaderHolder).bind(row)
            is Row.ViewRuleRow -> (holder as RuleHolder).bind(row)
            is Row.DialogRuleRow -> (holder as DialogRuleHolder).bind(row)
        }
    }

    override fun getItemCount(): Int = items.size

    private class SectionHeaderHolder(
        private val binding: ItemSectionHeaderBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(row: Row.Header) {
            binding.sectionTitle.text = row.title
        }
    }

    private inner class RuleHolder(
        private val binding: ItemMirroredRuleBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(row: Row.ViewRuleRow) {
            val ctx = binding.root.context
            val rule = row.rule
            val hidden = rule.changedVisibility && rule.modified.visibility == View.GONE
            val prefix = if (hidden) ctx.getString(R.string.hidden_status) + " · " else ""
            val shortView = rule.viewClass.substringAfterLast('.')
            binding.ruleTitle.text = prefix + shortView.ifBlank { rule.viewClass }
            binding.ruleSubtitle.text = if (row.pending) {
                ctx.getString(R.string.popup_pending_sync) + " · " +
                    RuleMirrorDetailActivity.formatTimestamp(rule.timestamp)
            } else {
                RuleMirrorDetailActivity.formatTimestamp(rule.timestamp)
            }

            val thumb = RuleMirrorStore.loadThumbnail(ctx, pkg, rule)
            if (thumb != null) {
                binding.ruleThumb.setImageBitmap(thumb)
            } else {
                binding.ruleThumb.setImageResource(android.R.drawable.ic_menu_gallery)
            }
            binding.ruleCheckbox.isVisible = row.selectionMode
            binding.ruleCheckbox.isChecked = row.selected
            binding.ruleCheckbox.setOnClickListener { onToggleSelection(rule) }
            binding.root.setOnClickListener { onClick(rule) }
            binding.root.setOnLongClickListener { onLongClick(rule) }
        }
    }

    private inner class DialogRuleHolder(
        private val binding: ItemMirroredRuleBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(row: Row.DialogRuleRow) {
            val ctx = binding.root.context
            val rule = row.rule
            binding.ruleTitle.text = rule.title().take(48)
            val shortActivity = rule.activityClass.substringAfterLast('.')
            binding.ruleSubtitle.text = buildString {
                if (row.pending) {
                    append(ctx.getString(R.string.popup_pending_delete))
                    append(" · ")
                }
                append(shortActivity.ifBlank { "-" })
                append(" · ")
                append(RuleMirrorDetailActivity.formatTimestamp(rule.timestamp))
            }
            binding.ruleThumb.setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
            binding.ruleCheckbox.isVisible = false
            binding.root.setOnClickListener { onDialogClick(rule) }
            binding.root.setOnLongClickListener {
                onDialogClick(rule)
                true
            }
        }
    }

    private class RowDiffCallback(
        private val oldList: List<Row>,
        private val newList: List<Row>,
    ) : DiffUtil.Callback() {
        override fun getOldListSize(): Int = oldList.size
        override fun getNewListSize(): Int = newList.size

        override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
            val o = oldList[oldItemPosition]
            val n = newList[newItemPosition]
            return when {
                o is Row.Header && n is Row.Header -> o.title == n.title
                o is Row.ViewRuleRow && n is Row.ViewRuleRow -> o.rule.key() == n.rule.key()
                o is Row.DialogRuleRow && n is Row.DialogRuleRow -> o.rule.key() == n.rule.key()
                else -> false
            }
        }

        override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
            oldList[oldItemPosition] == newList[newItemPosition]
    }

    companion object {
        private const val VIEW_TYPE_HEADER = 0
        private const val VIEW_TYPE_VIEW_RULE = 1
        private const val VIEW_TYPE_DIALOG_RULE = 2
    }
}
