package com.godviewer.app.target.flutter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FlutterPopupCloserTest {

    private fun node(id: Int, label: String?, tappable: Boolean): FlutterSemanticsNode =
        FlutterSemanticsNode().apply {
            this.id = id
            this.label = label
            this.actions = if (tappable) (1 shl FlutterSemanticsNode.ACTION_TAP) else 0
        }

    @Test
    fun findCloseButton_requiresTapActionAndWhitelistLabel() {
        val nodes = listOf(
            node(1, "立即更新", tappable = true),
            node(2, "关闭", tappable = false),
            node(3, "稍后再说", tappable = true),
        )
        assertEquals(3, FlutterPopupCloser.findCloseButton(nodes)?.id)
    }

    @Test
    fun findCloseButton_returnsNullWhenOnlyDangerousButtonsExist() {
        val nodes = listOf(
            node(1, "立即更新", tappable = true),
            node(2, "同意并继续", tappable = true),
        )
        assertNull(FlutterPopupCloser.findCloseButton(nodes))
    }
}
