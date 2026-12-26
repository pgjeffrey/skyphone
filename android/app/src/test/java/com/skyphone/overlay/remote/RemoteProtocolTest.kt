package com.skyphone.overlay.remote

import com.skyphone.overlay.capture.ScreenGeometry
import com.skyphone.overlay.input.Aim
import com.skyphone.overlay.input.BatchResult
import com.skyphone.overlay.input.ScreenBounds
import com.skyphone.overlay.input.ScrollFrame
import com.skyphone.overlay.input.ScrollSample
import com.skyphone.overlay.input.UiCandidate
import com.skyphone.overlay.input.aim
import com.skyphone.overlay.webrtc.RemoteCommandUpdate
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RemoteProtocolTest {
    private val token = "a".repeat(43)
    private val pin = "0f".repeat(32)

    @Test
    fun pairingSurvivesCopyingAndRefusesAnythingUnencrypted() {
        val pairing = Pairing("wss://203.0.113.5:8443/v1/phone", token, pin)
        val code = pairing.encode()
        assertEquals(pairing, Pairing.parse(code))
        assertEquals(pairing, Pairing.parse(" ${code.take(30)}\n${code.drop(30)} "))
        assertEquals("203.0.113.5", pairing.host)
        assertNull(Pairing.parse(pairing.copy(url = "ws://203.0.113.5/v1/phone").encode()))
        assertNull(Pairing.parse(pairing.copy(url = "wss://user@203.0.113.5/v1/phone").encode()))
        assertNull(Pairing.parse(pairing.copy(token = "short").encode()))
        assertNull(Pairing.parse(pairing.copy(pin = "abc").encode()))
        assertNull(Pairing.parse(code.dropLast(9)))
        assertNull(Pairing.parse(""))
        assertFalse(pairing.toString().contains(token))
    }

    @Test
    fun readsTheCodePrintedByTheServer() {
        // Made by pairing_code() in server/skyphone_server.py.
        val code = "skyphone1.eyJ1Ijoid3NzOi8vZXhhbXBsZS5jb20vdjEvcGhvbmUiLCJ0IjoiYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYSJ9"
        assertEquals(Pairing("wss://example.com/v1/phone", token, null), Pairing.parse(code))
    }

    private fun refused(name: String, arguments: String) =
        assertThrows(PhoneCall.Companion.Invalid::class.java) { PhoneCall.parse(name, arguments) }

    @Test
    fun parsesOnlyWellFormedCalls() {
        assertEquals(PhoneCall.Tap(10, 990, "确定", false), PhoneCall.parse("tap", """{"point":[10,990],"target":"确定"}"""))
        assertEquals(PhoneCall.Tap(1, 2, "", true), PhoneCall.parse("long_press", """{"point":[1,2]}"""))
        assertEquals(PhoneCall.Wait(15), PhoneCall.parse("wait", """{"seconds":999}"""))
        refused("tap", """{"point":[10]}""")
        refused("tap", """{"point":[10,1001]}""")
        refused("tap", """{"point":["a","b"]}""")
        refused("tap", """{"x":1,"y":2}""")
        refused("tap", "not json")
        refused("swipe", """{"direction":"sideways"}""")
        refused("type", """{"text":""}""")
        refused("key", """{"name":"power"}""")
        refused("finish", """{"answer":"done"}""")
        refused("shell", "{}")
    }

    @Test
    fun everyToolIsUnderstoodAndTypedTextIsNotReported() {
        val tools = PhoneCall.tools()
        val names = List(tools.length()) { tools.getJSONObject(it).getString("name") }
        assertEquals(listOf("tap", "long_press", "swipe", "type", "key", "open_app", "wait", "finish"), names)
        assertFalse(PhoneCall.Type("hunter2").summary().toString().contains("hunter2"))
    }

    private fun node(name: String, l: Int, t: Int, r: Int, b: Int, clickable: Boolean = true) =
        UiCandidate(name, "", "", clickable, true, ScreenBounds(l, t, r, b))

    @Test
    fun aimCorrectsNearMissesButKeepsPointsThatAlreadyHit() {
        val screen = listOf(
            node("", 0, 300, 1080, 450), node("WLAN", 60, 340, 200, 400, clickable = false),
            node("", 0, 450, 1080, 600), node("蓝牙", 60, 490, 200, 550, clickable = false),
            node("返回", 20, 100, 120, 200),
        )
        // On the row above, but the name says which one was meant.
        assertEquals(Aim(130f, 370f, "WLAN"), aim(screen, 500f, 470f, "WLAN", 60f))
        assertEquals(Aim(500f, 370f, "WLAN"), aim(screen, 500f, 370f, "无线", 60f))
        assertEquals(Aim(70f, 150f, "返回"), aim(screen, 150f, 150f, "箭头", 60f))
        assertEquals(Aim(600f, 1500f, ""), aim(screen, 600f, 1500f, "箭头", 60f))
        assertEquals(Aim(5f, 6f, null), aim(emptyList(), 5f, 6f, "x", 60f))
    }

    @Test
    fun aimLeavesThePointAloneWhenANameAppearsTwice() {
        val twice = listOf(node("删除", 0, 0, 100, 100), node("删除", 0, 400, 100, 500), node("编辑", 0, 200, 100, 300))
        assertEquals(Aim(50f, 250f, "编辑"), aim(twice, 50f, 250f, "删除", 20f))
        val nested = listOf(node("删除", 0, 0, 300, 100), node("删除", 100, 20, 200, 80, clickable = false))
        assertEquals(Aim(150f, 50f, "删除"), aim(nested, 700f, 700f, "删除", 20f))
    }

    @Test
    fun aimReadsTheSwitchOfARow() {
        fun row(on: Boolean) = listOf(node("", 0, 0, 1000, 100), node("蓝牙", 20, 20, 200, 80, clickable = false),
            node("", 850, 20, 980, 80, clickable = false).copy(checked = on))
        assertEquals(Aim(100f, 50f, "蓝牙", false), aim(row(false), 100f, 50f, "蓝牙", 20f))
        assertEquals(true, aim(row(true), 900f, 50f, "开关", 20f).checked)
        assertEquals(Aim(50f, 50f, "开关", true), aim(listOf(node("", 0, 0, 100, 100).copy(checked = true)), 50f, 50f, "x", 20f))
        val two = row(true) + node("", 700, 20, 800, 80, clickable = false).copy(checked = false)
        assertNull(aim(two, 100f, 50f, "蓝牙", 20f).checked)
    }

    @Test
    fun reportsTheRealSwitchStateAndMisses() = runBlocking {
        val states = ArrayDeque(listOf(Aim(1f, 1f, "蓝牙", false), Aim(1f, 1f, "蓝牙", true), Aim(1f, 1f, ""), Aim(1f, 1f, null)))
        val hands = PhoneHands({ ScreenGeometry(1080, 2400, 480, 1056, 0) }, { _, _, _ -> states.removeFirst() },
            { BatchResult(listOf(outcome), false, 1) }, { null }, {})
        val tap = PhoneCall.Tap(1, 1, "", false)
        assertEquals("已开启", hands.perform(tap).getString("switch_now"))
        val missed = hands.perform(tap)
        assertEquals("空白处", missed.getString("hit"))
        assertTrue(missed.getString("result").contains("点空"))
        assertFalse(hands.perform(tap).has("hit"))
    }

    private val sent = ArrayList<JSONObject>()
    private var outcome = JSONObject().put("status", "succeeded")
    private val pictures = ArrayDeque<ScrollSample>()
    private val hands = PhoneHands(
        geometry = { ScreenGeometry(1080, 2400, 480, 1056, 0) },
        aim = { x, y, _ -> Aim(x, y, "设置") },
        execute = { updates: List<RemoteCommandUpdate> ->
            sent += updates.map { it.command }
            BatchResult(listOf(outcome), false, 1)
        },
        frame = { pictures.removeFirstOrNull() },
        pause = {},
    )

    private fun picture(shade: Int) = ScrollSample(1, ScrollFrame(480, 1056, 0,
        ByteArray(ScrollFrame.COLS * ScrollFrame.ROWS) { shade.toByte() }))

    @Test
    fun turnsGridPointsIntoVideoPixelsAndReportsTheHit() = runBlocking {
        val note = hands.perform(PhoneCall.Tap(500, 250, "设置", false))
        assertEquals("computer.click", sent[0].getString("type"))
        assertEquals(239.5, sent[0].getDouble("x"), 1.0)
        assertEquals(263.75, sent[0].getDouble("y"), 1.0)
        assertTrue(note.getBoolean("ok"))
        assertEquals("设置", note.getString("hit"))
        hands.perform(PhoneCall.Swipe("down"))
        assertTrue(sent[1].getDouble("dy") > 0)
        hands.perform(PhoneCall.Key("delete"))
        assertEquals("backspace", sent[2].getString("key"))
    }

    @Test
    fun saysSoWhenNothingChangedOrTheActionFailed() = runBlocking {
        val tap = PhoneCall.Tap(1, 1, "", false)
        pictures += listOf(picture(0), picture(0), picture(0), picture(0), picture(0), picture(200))
        assertTrue(hands.perform(tap).getString("result").contains("没有明显变化"))
        assertTrue(hands.perform(tap).getString("result").contains("换一种办法"))
        assertEquals("已执行", hands.perform(tap).getString("result"))
        outcome = JSONObject().put("status", "failed").put("code", "no_input_target")
        val note = hands.perform(PhoneCall.Type("x"))
        assertFalse(note.getBoolean("ok"))
        assertTrue(note.getString("result").contains("没有找到输入框"))
    }
}
