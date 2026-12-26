package com.skyphone.overlay.remote

import com.skyphone.overlay.capture.ScreenGeometry
import com.skyphone.overlay.input.Aim
import com.skyphone.overlay.input.BatchResult
import com.skyphone.overlay.input.ScrollSample
import com.skyphone.overlay.webrtc.RemoteCommandUpdate
import kotlinx.coroutines.delay
import org.json.JSONObject

/** Turns a [PhoneCall] into a command for the existing executor and reports what really happened. */
class PhoneHands(
    private val geometry: () -> ScreenGeometry,
    private val aim: (x: Float, y: Float, target: String) -> Aim,
    private val execute: suspend (List<RemoteCommandUpdate>) -> BatchResult,
    private val frame: () -> ScrollSample?,
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    private var serial = 0
    private var last: PhoneCall? = null
    private var idle = 0

    suspend fun perform(call: PhoneCall): JSONObject {
        val geo = geometry()
        var hit: Aim? = null
        val command = when (call) {
            is PhoneCall.Tap -> {
                val at = aim(geo.toPhysicalX(call.x * (geo.videoW - 1) / 1000f),
                    geo.toPhysicalY(call.y * (geo.videoH - 1) / 1000f), call.target)
                hit = at
                command(if (call.long) "computer.long_press" else "computer.click")
                    .put("x", geo.toVideoX(at.x).toDouble()).put("y", geo.toVideoY(at.y).toDouble())
            }
            // The executor's deltas follow the content: positive dy reveals what is below.
            is PhoneCall.Swipe -> command("computer.scroll").put("x", geo.videoW / 2).put("y", geo.videoH / 2)
                .put("dx", when (call.direction) { "right" -> geo.videoW * 0.6; "left" -> -geo.videoW * 0.6; else -> 0.0 })
                .put("dy", when (call.direction) { "down" -> geo.videoH * 0.5; "up" -> -geo.videoH * 0.5; else -> 0.0 })
            is PhoneCall.Type -> command("computer.text").put("text", call.text)
            is PhoneCall.Key -> command("computer.press").put("key", if (call.name == "delete") "backspace" else call.name)
            is PhoneCall.OpenApp -> command("computer.launch_app").put("app", call.name)
            is PhoneCall.Wait -> {
                pause(call.seconds * 1000L)
                return JSONObject().put("ok", true).put("result", "已等待")
            }
            is PhoneCall.Finish -> error("finish is handled by the engine")
        }
        val before = frame()
        val result = execute(listOf(RemoteCommandUpdate("remote-${++serial}", "ready", null, command))).results.single()
        val ok = result.optString("status") == "succeeded"
        val note = JSONObject().put("ok", ok)
        hit?.label?.let { note.put("hit", it.ifEmpty { "空白处" }) }
        if (!ok) {
            last = call
            idle = 0
            return note.put("result", "没有成功：" + (REASONS[result.optString("code")] ?: result.optString("code")))
        }
        pause(400)
        val after = frame()
        val moved = before == null || after == null || !after.sameDisplay(before) || after.changed(before)
        idle = if (!moved && call == last) idle + 1 else 0
        last = call
        // Read back from the system, because a switch is small and the model tends to see what it expects.
        hit?.takeIf { it.checked != null }?.let { aim(it.x, it.y, "").checked }?.let {
            note.put("switch_now", if (it) "已开启" else "已关闭")
        }
        return note.put("result", when {
            hit?.label?.isEmpty() == true -> "系统报告这里没有控件，很可能点空了。看最新画面，重新对准再点"
            moved -> "已执行"
            idle > 0 -> "已执行，但同样的操作连续几次都没有让画面明显变化，请换一种办法"
            else -> "已执行，画面没有明显变化（开关之类的小变化可能检测不到，以画面为准）"
        })
    }

    private fun command(type: String) = JSONObject().put("type", type)

    private companion object {
        val REASONS = mapOf(
            "accessibility_not_connected" to "无障碍服务断开了",
            "no_input_target" to "没有找到输入框，请先点一下输入框",
            "enter_not_handled" to "这个输入框不支持确认键，请点屏幕上的搜索或确认按钮",
            "backspace_not_handled" to "这个输入框不支持删除键",
            "gesture_cancelled" to "手势被系统取消了",
            "execution_failed" to "画面没有滚动，可能已经到头",
            "app_ambiguous" to "有多个应用名称相近，请用更完整的名称",
            "app_launch_failed" to "系统没能打开这个应用",
            "app_not_found" to "没有找到这个应用，请检查名称或回桌面找图标",
        )
    }
}
