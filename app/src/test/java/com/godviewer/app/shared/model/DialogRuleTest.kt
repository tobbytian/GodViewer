package com.godviewer.app.shared.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DialogRuleTest {

    private fun rule(
        versionCode: Int = 100,
        texts: List<String> = listOf("发现新版本 5.1", "优化性能", "修复已知问题", "立即更新", "稍后再说"),
    ) = DialogRule(
        packageName = "com.example",
        matchVersionCode = versionCode,
        activityClass = "com.example.HomeActivity",
        dialogClass = "com.example.UpdateDialog",
        texts = texts,
    )

    @Test
    fun matches_emptyTextsAlwaysRejected() {
        assertFalse(rule(texts = emptyList()).matches(100, "com.example.HomeActivity", listOf("hello")))
        assertFalse(rule().matches(100, "com.example.HomeActivity", emptyList()))
    }

    @Test
    fun matches_sameVersionUses60PercentWithDigitNormalization() {
        val r = rule(versionCode = 100)
        // 3/5 = 60%, 且数字归一化：5.1 -> #.# 等价 5.2 -> #.#
        assertTrue(
            r.matches(
                versionCode = 100,
                activityClass = "com.example.OtherActivity",
                candidateTexts = listOf("发现新版本 5.2", "优化性能", "修复已知问题"),
            ),
        )
        // 2/5 = 40% < 60%
        assertFalse(
            r.matches(
                versionCode = 100,
                activityClass = "com.example.HomeActivity",
                candidateTexts = listOf("发现新版本 5.2", "优化性能"),
            ),
        )
    }

    @Test
    fun matches_crossVersionUsesStricter80PercentThreshold() {
        val r = rule(versionCode = 100)
        // 3/5 = 60% < 80% -> 跨版本拒绝
        assertFalse(
            r.matches(
                versionCode = 101,
                activityClass = "com.example.HomeActivity",
                candidateTexts = listOf("发现新版本 5.2", "优化性能", "修复已知问题"),
            ),
        )
        // 4/5 = 80% -> 跨版本放行
        assertTrue(
            r.matches(
                versionCode = 101,
                activityClass = "com.example.HomeActivity",
                candidateTexts = listOf("发现新版本 5.2", "优化性能", "修复已知问题", "立即更新"),
            ),
        )
    }

    @Test
    fun sameFingerprintAs_normalizesDigits() {
        val a = rule(texts = listOf("跳过 3s", "广告"))
        val b = rule(texts = listOf("广告", "跳过 5s"))
        assertTrue(a.sameFingerprintAs(b))
    }

    @Test
    fun titleOf_prefersRealTextThenDescThenClassName() {
        assertEquals("发现新版本", DialogRule.titleOf(listOf("id:btn", "发现新版本"), "a.b.MyDialog"))
        assertEquals("关闭按钮", DialogRule.titleOf(listOf("id:btn", "desc:关闭按钮"), "a.b.MyDialog"))
        assertEquals("MyDialog", DialogRule.titleOf(listOf("id:btn"), "a.b.MyDialog"))
    }
}
