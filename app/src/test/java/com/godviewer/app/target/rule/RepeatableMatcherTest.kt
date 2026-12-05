package com.godviewer.app.target.rule

import com.godviewer.app.shared.model.ViewAttrSnapshot
import com.godviewer.app.shared.model.ViewRule
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RepeatableMatcherTest {

    private fun dummyRule(viewType: Int = 0): ViewRule {
        val snap = ViewAttrSnapshot(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, null, null, Int.MAX_VALUE, null, null)
        return ViewRule(
            packageName = "com.example",
            matchVersionCode = 1,
            activityClass = "com.example.MainActivity",
            viewClass = "android.widget.TextView",
            depth = listOf(0, 1),
            resourceName = "com.example:id/title",
            text = "Ad",
            description = null,
            repeatable = true,
            itemRootClass = "android.widget.FrameLayout",
            viewType = viewType,
            original = snap,
            modified = snap,
        )
    }

    @Test
    fun textMatches_modesAndFallback() {
        assertFalse(textMatches(null, "abc", ViewRule.MATCH_MODE_EXACT))
        assertTrue(textMatches("广告", "广告", null))
        assertFalse(textMatches("广告1", "广告", ViewRule.MATCH_MODE_EXACT))
        assertTrue(textMatches("这是一条广告", "广告", ViewRule.MATCH_MODE_CONTAINS))
        assertTrue(textMatches("推广 · 推荐", "推广", ViewRule.MATCH_MODE_PREFIX))
        assertTrue(textMatches("限时推广", "推广", ViewRule.MATCH_MODE_SUFFIX))
        assertTrue(textMatches("跳过 3s", "^跳过\\s+\\d+s$", ViewRule.MATCH_MODE_REGEX))
        // 非法正则回落精确匹配，不抛异常
        assertTrue(textMatches("[unclosed", "[unclosed", ViewRule.MATCH_MODE_REGEX))
        assertFalse(textMatches("other", "[unclosed", ViewRule.MATCH_MODE_REGEX))
    }

    @Test
    fun viewTypeMatches_enforcesZeroTolerance() {
        assertTrue(viewTypeMatches(dummyRule(viewType = 0), -1))
        assertTrue(viewTypeMatches(dummyRule(viewType = 0), 5))
        assertTrue(viewTypeMatches(dummyRule(viewType = 3), 3))
        assertFalse(viewTypeMatches(dummyRule(viewType = 3), 2))
        assertFalse(viewTypeMatches(dummyRule(viewType = 3), -1))
    }
}
