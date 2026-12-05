package com.godviewer.app.host.mirror

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.godviewer.app.shared.GvLog
import com.godviewer.app.shared.mirror.RuleMirrorProtocol

/**
 * Host-side receiver: target processes push mirrored rules.json here via explicit Intent.
 */
open class RuleMirrorReceiverImpl : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent == null) {
            return
        }
        if (intent.action != RuleMirrorProtocol.ACTION_MIRROR_RULES) {
            return
        }
        val token = intent.getStringExtra(RuleMirrorProtocol.EXTRA_TOKEN)
        if (token != RuleMirrorProtocol.MIRROR_TOKEN) {
            GvLog.w(TAG, "reject mirror: bad token")
            return
        }
        val packageName = intent.getStringExtra(RuleMirrorProtocol.EXTRA_PACKAGE)
        val json = intent.getStringExtra(RuleMirrorProtocol.EXTRA_JSON)
        if (packageName.isNullOrBlank() || json.isNullOrBlank()) {
            GvLog.w(TAG, "reject mirror: missing extras")
            return
        }
        val ok = RuleMirrorStore.writeMirror(context.applicationContext, packageName, json)
        GvLog.d(TAG, "mirror receive pkg=$packageName ok=$ok")
    }

    companion object {
        private const val TAG = "GodViewer.Mirror"
    }
}
