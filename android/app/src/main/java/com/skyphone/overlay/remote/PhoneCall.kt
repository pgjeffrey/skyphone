package com.skyphone.overlay.remote

import org.json.JSONArray
import org.json.JSONObject

/** One thing the model may do. Anything that does not parse into this is refused, never guessed. */
sealed interface PhoneCall {
    data class Tap(val x: Int, val y: Int, val target: String, val long: Boolean) : PhoneCall
    data class Swipe(val direction: String) : PhoneCall
    data class Type(val text: String) : PhoneCall
    data class Key(val name: String) : PhoneCall
    data class OpenApp(val name: String) : PhoneCall
    data class Wait(val seconds: Int) : PhoneCall
    data class Finish(val success: Boolean, val answer: String) : PhoneCall

    /** Shown to the backend. What was typed stays out of it, because it may be a password. */
    fun summary(): Pair<String, String> = when (this) {
        is Tap -> (if (long) "long_press" else "tap") to target
        is Swipe -> "swipe" to direction
        is Type -> "type" to "${text.length} 个字符"
        is Key -> "key" to name
        is OpenApp -> "open_app" to name
        is Wait -> "wait" to "$seconds 秒"
        is Finish -> "finish" to answer
    }

    companion object {
        val DIRECTIONS = listOf("up", "down", "left", "right")
        val KEYS = listOf("back", "home", "recents", "enter", "delete")

        class Invalid(message: String) : Exception(message)

        private fun need(ok: Boolean, message: String) {
            if (!ok) throw Invalid(message)
        }

        fun parse(name: String, arguments: String): PhoneCall {
            val a = runCatching { JSONObject(arguments.ifBlank { "{}" }) }.getOrNull()
                ?: throw Invalid("参数不是有效的 JSON")
            return when (name) {
                "tap", "long_press" -> {
                    val point = a.optJSONArray("point")
                    val xy = if (point?.length() == 2) List(2) { point.optDouble(it, -1.0) } else emptyList()
                    need(xy.size == 2 && xy.all { it in 0.0..1000.0 }, "point 必须是两个 0-1000 的整数 [x, y]")
                    Tap(xy[0].toInt(), xy[1].toInt(), a.optString("target").take(60), name == "long_press")
                }
                "swipe" -> a.optString("direction").let {
                    need(it in DIRECTIONS, "direction 必须是 $DIRECTIONS 之一")
                    Swipe(it)
                }
                "type" -> a.optString("text").let {
                    need(it.isNotEmpty() && it.length <= 2000, "text 必须是 1-2000 个字符")
                    Type(it)
                }
                "key" -> a.optString("name").let {
                    need(it in KEYS, "name 必须是 $KEYS 之一")
                    Key(it)
                }
                "open_app" -> a.optString("name").trim().let {
                    need(it.length in 1..60, "name 是应用名称")
                    OpenApp(it)
                }
                "wait" -> Wait(a.optInt("seconds", 2).coerceIn(1, 15))
                "finish" -> {
                    need(a.opt("success") is Boolean, "success 必须是 true 或 false")
                    Finish(a.getBoolean("success"), a.optString("answer").take(2000))
                }
                else -> throw Invalid("没有这个工具：${name.take(40)}")
            }
        }

        private fun tool(name: String, description: String, properties: JSONObject, vararg required: String) = JSONObject()
            .put("type", "function").put("name", name).put("description", description)
            .put("parameters", JSONObject().put("type", "object").put("properties", properties)
                .put("required", JSONArray(required.toList())))

        private fun text(description: String) = JSONObject().put("type", "string").put("description", description)
        private fun choice(options: List<String>) = JSONObject().put("type", "string").put("enum", JSONArray(options))

        // One [x, y] pair: asked for as separate numbers, the model still answers with pairs and the call is lost.
        private fun target() = JSONObject()
            .put("point", JSONObject().put("type", "array").put("items", JSONObject().put("type", "integer"))
                .put("minItems", 2).put("maxItems", 2)
                .put("description", "[x, y]，最新画面的 0-1000 网格，左上角 [0,0]，右下角 [1000,1000]"))
            .put("target", text("要点的控件名称"))

        fun tools(): JSONArray = JSONArray()
            .put(tool("tap", "点击一个点。对准控件本身的中心。", target(), "point", "target"))
            .put(tool("long_press", "长按一个点。", target(), "point", "target"))
            .put(tool("swipe", "翻看更多内容。down 看下面的内容，up 看上面的，right 看右边的，left 看左边的。",
                JSONObject().put("direction", choice(DIRECTIONS)), "direction"))
            .put(tool("type", "在当前输入框里输入文字，会替换原有内容。先点一下输入框。",
                JSONObject().put("text", text("要输入的文字")), "text"))
            .put(tool("key", "按键：back 返回，home 回桌面，recents 最近任务，enter 确认或搜索，delete 删一个字。",
                JSONObject().put("name", choice(KEYS)), "name"))
            .put(tool("open_app", "按名称直接打开应用，比在桌面上找图标快。",
                JSONObject().put("name", text("应用名称，例如 微信")), "name"))
            .put(tool("wait", "等页面加载。", JSONObject().put("seconds", JSONObject().put("type", "integer")
                .put("description", "1-15")), "seconds"))
            .put(tool("finish", "结束任务。最新画面已显示任务完成时 success=true；确实做不到时 success=false 并说明原因。",
                JSONObject().put("success", JSONObject().put("type", "boolean"))
                    .put("evidence", text("最新画面上能证明结果的内容，照实写：页面标题、开关是开还是关、出现的文字"))
                    .put("answer", text("给用户的一两句话：做了什么、看到什么结果")), "success", "evidence", "answer"))
    }
}
