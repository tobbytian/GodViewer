package com.godviewer.app.target.flutter

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FlutterRuleManagerTest {

    @Test
    fun legacySemanticRuleJson_deserializesWithNullAreaAndRoute() {
        val legacyJson = """
            {
              "packageName": "com.example.app",
              "activityClass": "com.example.MainActivity",
              "matchVersionCode": 100,
              "identifier": "ad_banner",
              "label": "推广",
              "value": null,
              "kind": "Image",
              "action": "hide",
              "createdAt": 1700000000000
            }
        """.trimIndent()
        val rule = Gson().fromJson(legacyJson, FlutterRuleManager.FlutterRule::class.java)
        assertFalse(rule.isAreaRule())
        assertTrue(rule.matchesRoute(null))
        assertTrue(rule.matchesRoute("/home"))
        assertEquals("com.example.MainActivity|ad_banner|推广||Image", rule.key())
    }

    @Test
    fun areaRule_matchesOnlyBoundRouteWhenSpecified() {
        val routeBound = FlutterRuleManager.FlutterRule(
            packageName = "com.example.app",
            activityClass = "com.example.MainActivity",
            matchVersionCode = 100,
            identifier = null,
            label = null,
            value = null,
            kind = "Area",
            route = "/home",
            areaLeft = 0.1f,
            areaTop = 0.2f,
            areaRight = 0.9f,
            areaBottom = 0.35f,
        )
        assertTrue(routeBound.isAreaRule())
        assertTrue(routeBound.matchesRoute("/home"))
        assertFalse(routeBound.matchesRoute("/profile"))
        assertFalse(routeBound.matchesRoute(null))
    }

    @Test
    fun areaRule_globalMatchesAnyRouteAndHasDistinctKey() {
        val globalArea = FlutterRuleManager.FlutterRule(
            packageName = "com.example.app",
            activityClass = "com.example.MainActivity",
            matchVersionCode = 100,
            identifier = null,
            label = null,
            value = null,
            kind = "Area",
            route = null,
            areaLeft = 0.1f,
            areaTop = 0.2f,
            areaRight = 0.9f,
            areaBottom = 0.35f,
        )
        val homeArea = FlutterRuleManager.FlutterRule(
            packageName = "com.example.app",
            activityClass = "com.example.MainActivity",
            matchVersionCode = 100,
            identifier = null,
            label = null,
            value = null,
            kind = "Area",
            route = "/home",
            areaLeft = 0.1f,
            areaTop = 0.2f,
            areaRight = 0.9f,
            areaBottom = 0.35f,
        )
        assertTrue(globalArea.isAreaRule())
        assertTrue(globalArea.matchesRoute(null))
        assertTrue(globalArea.matchesRoute("/detail"))
        assertNotEquals(globalArea.key(), homeArea.key())
    }

    @Test
    fun canvasTextAndPaintRules_flagsAndSerialization() {
        val textRule = FlutterRuleManager.FlutterRule(
            packageName = "com.example.app",
            activityClass = "com.example.MainActivity",
            matchVersionCode = 100,
            identifier = null,
            label = "点击按钮进行连接",
            value = null,
            kind = "View",
            action = FlutterRuleManager.ACTION_TEXT,
            overlayText = "GodViewerCanvas",
            overlayColor = null,
        )
        assertTrue(textRule.isTextRule())
        assertFalse(textRule.isPaintRule())
        assertFalse(textRule.isAreaRule())

        val paintRule = FlutterRuleManager.FlutterRule(
            packageName = "com.example.app",
            activityClass = "com.example.MainActivity",
            matchVersionCode = 100,
            identifier = null,
            label = null,
            value = null,
            kind = "Area",
            action = FlutterRuleManager.ACTION_PAINT,
            areaLeft = 0.1f,
            areaTop = 0.1f,
            areaRight = 0.5f,
            areaBottom = 0.2f,
            overlayColor = 0xFF1565C0.toInt(),
        )
        assertTrue(paintRule.isPaintRule())
        assertTrue(paintRule.isAreaRule())
        assertFalse(paintRule.isTextRule())

        val roundTrip = Gson().fromJson(Gson().toJson(textRule), FlutterRuleManager.FlutterRule::class.java)
        assertEquals("GodViewerCanvas", roundTrip.overlayText)
        assertEquals(FlutterRuleManager.ACTION_TEXT, roundTrip.action)
    }
}
