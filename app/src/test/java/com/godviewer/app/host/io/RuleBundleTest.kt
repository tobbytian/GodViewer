package com.godviewer.app.host.io

import com.godviewer.app.shared.model.DialogRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleBundleTest {

    @Test
    fun encodeAndDecode_roundTrip() {
        val bundle = RuleBundle(
            format = RuleBundle.FORMAT,
            formatVersion = RuleBundle.FORMAT_VERSION,
            exportedAt = 123456L,
            apps = listOf(
                RuleBundle.AppEntry(
                    packageName = "com.example",
                    label = "Example",
                    dialogRules = listOf(
                        DialogRule("com.example", 1, "Main", "Dlg", listOf("更新")),
                    ),
                ),
            ),
        )
        val decoded = RuleBundle.decode(RuleBundle.encode(bundle)).getOrThrow()
        assertEquals(bundle, decoded)
    }

    @Test
    fun decode_rejectsInvalidInputs() {
        assertTrue(RuleBundle.decode("").isFailure)
        assertTrue(RuleBundle.decode("{not-json").isFailure)
        assertTrue(RuleBundle.decode("""{"format":"wrong","format_version":1,"apps":[{}]}""").isFailure)
        assertTrue(
            RuleBundle.decode(
                """{"format":"godviewer-rules-bundle","format_version":99,"apps":[{"package":"a"}]}""",
            ).isFailure,
        )
        assertTrue(
            RuleBundle.decode(
                """{"format":"godviewer-rules-bundle","format_version":1,"apps":[]}""",
            ).isFailure,
        )
    }
}
