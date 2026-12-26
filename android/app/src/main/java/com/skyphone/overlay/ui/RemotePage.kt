package com.skyphone.overlay.ui

import android.app.AlertDialog
import android.content.Intent
import android.provider.Settings
import android.view.Gravity
import androidx.core.content.edit
import com.skyphone.overlay.MainActivity
import com.skyphone.overlay.Page
import com.skyphone.overlay.input.SkyAccessibilityService
import com.skyphone.overlay.remote.LinkState
import com.skyphone.overlay.remote.Pairing
import com.skyphone.overlay.remote.PairingStore
import com.skyphone.overlay.remote.RemoteTaskService

fun MainActivity.remotePage() = stack().apply {
    gravity = Gravity.TOP
    header("远程任务") { back() }
    val store = PairingStore(context)
    val pairing = store.load()
    val state = RemoteTaskService.state.value

    if (pairing == null) {
        put(label("由你的后台发送文字任务，手机自动执行。不需要 ChatGPT 账号，也不需要说话。", 16, muted), 22)
        val input = field("配对码", "粘贴后台显示的 skyphone1.…")
        put(button("保存配对码", true) {
            val parsed = Pairing.parse(input.text.toString())
            when {
                parsed == null -> input.error = "配对码不完整或格式不对，请重新复制"
                !store.save(parsed) -> toast("保存失败，请重试")
                else -> {
                    prefs.edit { putBoolean(MainActivity.REMOTE_FIRST, true) }
                    toast("已保存")
                    show(Page.REMOTE)
                }
            }
        }, 24)
        return@apply
    }

    val heading = when {
        !state.active -> "未启动"
        state.task != null -> "正在执行任务"
        else -> when (state.link) {
            LinkState.ONLINE -> "已连接，等待任务"
            LinkState.CONNECTING -> "正在连接后台…"
            LinkState.REFUSED -> "后台拒绝连接，请重新配对"
        }
    }
    put(label(heading, 25, bold = true), 36)
    val detail = when {
        state.task != null -> listOf(state.task, state.step).filter { it.isNotEmpty() }.joinToString("\n\n")
        state.message.isNotEmpty() -> state.message
        state.active -> "可以离开这个页面。请保持屏幕亮着，不要锁屏。"
        else -> "启动后会请求共享整个屏幕。只有执行任务时，画面才会发送给千问。"
    }
    put(label(detail, 16, muted), 14)
    if (state.active) put(button("停止", true) { RemoteTaskService.stop() }, 28)
    else put(button("启动", true) {
        prefs.edit { putBoolean(MainActivity.REMOTE_FIRST, true) }
        beginRemote()
    }, 28)

    section("状态")
    row("后台", pairing.host) {}
    row("无障碍服务", if (SkyAccessibilityService.instance != null) "已连接" else "去开启") {
        open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }
    row("麦克风权限", if (hasMic()) "已允许" else "启动时请求") {}
    put(label("千问的连接要求先有声音，所以每次连接会打开麦克风约 1 秒。发送的是静音，不会录到你说的话。", 14, muted)
        .apply { gravity = Gravity.START }, 12)
    if (!state.active) row("更换配对码") {
        AlertDialog.Builder(this@remotePage).setTitle("清除当前配对码？")
            .setMessage("清除后需要粘贴新的配对码才能接收任务。")
            .setNegativeButton("取消", null)
            .setPositiveButton("清除") { _, _ ->
                store.clear()
                prefs.edit { putBoolean(MainActivity.REMOTE_FIRST, false) }
                show(Page.REMOTE)
            }.show()
    }
}
