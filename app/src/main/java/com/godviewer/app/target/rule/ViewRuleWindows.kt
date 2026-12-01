package com.godviewer.app.target.rule

import android.app.Activity
import android.os.Looper
import android.view.View
import android.view.ViewTreeObserver
import android.widget.TextView
import com.godviewer.app.shared.GvLog
import com.godviewer.app.shared.model.ViewRule
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/** Roots observed at window show time, independent of whether edit mode is enabled. */
internal object ViewRuleWindows {
    private val activityRoots = WeakHashMap<View, WeakReference<Activity>>()
    private val windows = WeakHashMap<View, Window>()

    private class Window(activity: Activity, val key: String) {
        val owner = WeakReference(activity)
    }

    fun noteActivity(activity: Activity) {
        activityRoots[activity.window.decorView] = WeakReference(activity)
    }

    fun forgetActivity(activity: Activity) {
        activityRoots.remove(activity.window.decorView)
    }

    fun activityFor(view: View): Activity? {
        val root = view.rootView
        return windows[root]?.owner?.get()
            ?: activityRoots[root]?.get()
            ?: getAttachedActivityFromView(view)?.takeIf { isInActivityWindow(view, it) }
    }

    fun keyFor(view: View): String? {
        val root = view.rootView
        val window = windows[root] ?: return null
        val activity = window.owner.get() ?: return null
        return window.key.takeIf { matchingRoot(activity, it) === root }
    }

    fun register(root: View, content: View, kind: String, explicitOwner: Activity? = null) {
        if (!root.isAttachedToWindow) {
            root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) {
                    view.removeOnAttachStateChangeListener(this)
                    runCatching { register(view, content, kind, explicitOwner) }
                        .onFailure { GvLog.w("Rule", "window registration failed", it) }
                }

                override fun onViewDetachedFromWindow(view: View) = Unit
            })
            return
        }
        if (root.handler?.looper !== Looper.myLooper()) return
        val token = root.applicationWindowToken
        val owner = explicitOwner
            ?: getAttachedActivityFromView(content)?.takeUnless { it.isDestroyed || it.isFinishing }
            ?: activityRoots.entries.singleOrNull { (decor, _) ->
                token != null && decor.applicationWindowToken == token
            }?.value?.get()
            ?: return
        if (owner.isDestroyed || owner.isFinishing || root === owner.window.decorView) return
        val key = listOf(kind, root.javaClass.name, content.javaClass.name, resourceNameOf(content).orEmpty())
            .joinToString("|")
        if (windows[root]?.let { it.key == key && it.owner.get() === owner } == true) return
        val window = Window(owner, key)
        windows[root] = window
        val replay = ViewTreeObserver.OnGlobalLayoutListener {
            if (windows[root] === window) replay(root, window)
        }
        root.viewTreeObserver.addOnGlobalLayoutListener(replay)
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit

            override fun onViewDetachedFromWindow(view: View) {
                if (windows[view] === window) windows.remove(view)
                view.viewTreeObserver.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(replay)
                view.removeOnAttachStateChangeListener(this)
            }
        })
        replay(root, window)
    }

    private fun matchingRoot(activity: Activity, key: String): View? =
        windows.entries.singleOrNull { (root, window) ->
            root.isAttachedToWindow && window.key == key && window.owner.get() === activity
        }?.key

    fun find(activity: Activity, rule: ViewRule): View? {
        if (rule.repeatable || activity.componentName.className != rule.activityClass) return null
        val key = rule.windowKey ?: return null
        val root = matchingRoot(activity, key) ?: return null
        if (versionCode(activity) != rule.matchVersionCode) return null
        return findInRoot(root, rule)
    }

    private fun findInRoot(root: View, rule: ViewRule): View? {
        val view = findViewByDepth(root, rule.depth) ?: return null
        if (view.javaClass.name != rule.viewClass || resourceNameOf(view) != rule.resourceName) return null
        if (rule.description != null && view.contentDescription?.toString() != rule.description) return null
        if (rule.text != null) {
            val text = (view as? TextView)?.text?.toString()
            if (text != rule.text && !(rule.changedText && text == rule.modified.text)) return null
        }
        return view
    }

    private fun replay(root: View, window: Window) {
        val activity = window.owner.get() ?: return
        val rules = ViewRuleManager.rulesForWindow(activity.componentName.className, window.key)
        if (rules.isEmpty() || matchingRoot(activity, window.key) !== root) return
        val appVersion = versionCode(activity)
        for (rule in rules) {
            if (rule.matchVersionCode != appVersion) continue
            runCatching {
                findInRoot(root, rule)?.let { ViewRuleManager.applyRuleToView(it, rule) }
            }.onFailure { GvLog.w("Rule", "window rule replay failed", it) }
        }
    }
}
