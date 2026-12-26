package com.skyphone.overlay.remote

import android.app.Activity
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.view.Display
import com.skyphone.overlay.MainActivity
import com.skyphone.overlay.OverlayLog
import com.skyphone.overlay.R
import com.skyphone.overlay.capture.Geometry
import com.skyphone.overlay.input.Aim
import com.skyphone.overlay.input.CommandExecutor
import com.skyphone.overlay.input.SkyAccessibilityService
import com.skyphone.overlay.service.OverlayService
import com.skyphone.overlay.ui.active
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** Waits for tasks from the backend and carries them out, one at a time. */
class RemoteTaskService : Service() {
    data class State(
        val active: Boolean = false,
        val link: LinkState = LinkState.CONNECTING,
        val task: String? = null,
        val step: String = "",
        val message: String = "",
    )

    companion object {
        private const val START = "remote.start"
        private const val STOP = "remote.stop"
        private const val DATA = "data"
        private const val CHANNEL = "skyphone_remote"
        private const val NOTIFICATION = 1003

        private val current = MutableStateFlow(State())
        val state = current.asStateFlow()
        private var instance: RemoteTaskService? = null

        /** [consent] is the result of the system's screen sharing prompt. Call while the app is visible. */
        fun start(context: Context, consent: Intent) {
            context.startForegroundService(Intent(context, RemoteTaskService::class.java)
                .setAction(START).putExtra(DATA, consent))
        }

        fun stop() {
            instance?.shutdown("已停止", "stopped_on_phone")
        }
    }

    private class Aborted(val code: String) : Exception(code)

    private class Running(val id: String, var job: Job? = null)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var rtc: QwenRtc? = null
    private var feed: ScreenFeed? = null
    private var executor: CommandExecutor? = null
    private var link: BackendLink? = null
    private var screenOn: PowerManager.WakeLock? = null
    private var running: Running? = null
    private var stopping = false
    private var rotation = -1

    /** Results the backend has not confirmed yet. They are sent again after a reconnect. */
    private val unconfirmed = LinkedHashMap<String, JSONObject>()

    private val networks = object : ConnectivityManager.NetworkCallback() {
        private var last: Network? = null
        override fun onAvailable(network: Network) {
            handler.post {
                val moved = last != null && last != network
                last = network
                if (moved) link?.reconnect() else link?.retryNow()
            }
        }
    }

    private val displays = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = Unit
        override fun onDisplayRemoved(id: Int) = Unit
        override fun onDisplayChanged(id: Int) {
            if (id != Display.DEFAULT_DISPLAY) return
            val geo = Geometry.current(this@RemoteTaskService)
            if (geo.rotation == rotation) return
            rotation = geo.rotation
            feed?.resize(geo.videoW, geo.videoH)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            START -> if (instance == null) {
                instance = this
                try {
                    begin(requireNotNull(intent.getParcelableExtra(DATA, Intent::class.java)))
                } catch (e: Exception) {
                    OverlayLog.e("Remote tasks could not start", e)
                    shutdown("启动失败，请检查权限后重试", "start_failed")
                }
            }
            STOP -> if (instance == null) stopSelf() else stop()
            else -> if (instance == null) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun begin(consent: Intent) {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "远程任务", NotificationManager.IMPORTANCE_LOW))
        startForeground(NOTIFICATION, notification("正在启动"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        check(!OverlayService.status.active) { "A voice session is running" }
        val pairing = requireNotNull(PairingStore(this).load()) { "Not paired" }

        val granted = getSystemService(MediaProjectionManager::class.java)
            .getMediaProjection(Activity.RESULT_OK, consent)!!
        projection = granted
        granted.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                shutdown("屏幕共享已被系统结束，请重新启动", "screen_sharing_ended")
            }
        }, handler)

        // Locking the phone ends screen sharing, and it takes a person to allow it again.
        @Suppress("DEPRECATION")
        screenOn = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "skyphone:remote").apply { acquire() }

        val media = QwenRtc(this)
        rtc = media
        val geo = Geometry.current(this)
        rotation = geo.rotation
        val screen = ScreenFeed(granted, resources.displayMetrics.densityDpi, media.helper, media.observer)
        feed = screen
        screen.start(geo.videoW, geo.videoH)
        getSystemService(DisplayManager::class.java).registerDisplayListener(displays, handler)

        executor = CommandExecutor(
            context = this,
            overlayBoundsProvider = { null },
            backendProvider = { SkyAccessibilityService.instance },
            onAfterAction = { screen.nudge() },
            canDispatchPhysical = { SkyAccessibilityService.instance != null },
            frame = { screen.sample },
        )

        val backend = BackendLink(pairing, scope, ::hello, ::onMessage)
        link = backend
        current.value = State(active = true)
        scope.launch {
            backend.state.collect { now ->
                current.update { it.copy(link = now) }
                notifyState()
            }
        }
        backend.start()
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(networks)
        OverlayLog.i("Remote tasks ready video=${geo.videoW}x${geo.videoH}")
    }

    private fun hello() = JSONObject().put("device", Build.MODEL)
        .put("running", running?.id ?: JSONObject.NULL)
        .put("finished", JSONArray(unconfirmed.values.toList()))

    private fun onMessage(message: JSONObject) {
        if (stopping) return
        val id = message.optString("id")
        when (message.optString("type")) {
            "ack" -> unconfirmed.remove(id)
            "cancel" -> if (running?.id == id) running?.job?.cancel()
            "task" -> when {
                id.isEmpty() || running?.id == id || id in unconfirmed -> Unit
                running != null -> report(id, TaskResult.failed("busy"))
                else -> {
                    val task = Running(id)
                    running = task
                    task.job = scope.launch {
                        execute(id, message.optString("text"), message.optInt("max_steps", 40), message.optLong("timeout", 300))
                    }
                }
            }
        }
    }

    private suspend fun execute(id: String, text: String, maxSteps: Int, timeoutSeconds: Long) {
        current.update { it.copy(task = text, step = "", message = "") }
        notifyState()
        OverlayLog.i("Remote task started steps<=$maxSteps timeout=${timeoutSeconds}s")
        var result = TaskResult.CANCELLED
        try {
            result = withTimeoutOrNull(timeoutSeconds * 1000) { engine(id).run(text, maxSteps) } ?: TaskResult.failed("timeout")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Aborted) {
            result = TaskResult.failed(e.code)
        } catch (e: Exception) {
            OverlayLog.e("Remote task failed", e)
            result = TaskResult.failed("internal: ${e.javaClass.simpleName}")
        } finally {
            running = null
            if (stopping) result = TaskResult.failed(stopCode)
            report(id, result)
            OverlayLog.i("Remote task ended ${result.status} ${result.error.orEmpty().substringBefore(':')}")
            current.update { it.copy(task = null, step = "", message = "上一个任务：" + when (result.status) {
                "succeeded" -> "已完成。" + result.answer.orEmpty()
                "cancelled" -> "已取消"
                else -> "没有完成。" + (result.answer ?: result.error.orEmpty())
            }) }
            notifyState()
        }
    }

    private fun engine(id: String): TaskEngine {
        val media = rtc!!
        val screen = feed!!
        val hands = PhoneHands(
            geometry = { Geometry.current(this) },
            aim = { x, y, target -> SkyAccessibilityService.instance?.aimAt(x, y, target) ?: Aim(x, y, null) },
            execute = { executor!!.executeBatch(it, android.os.SystemClock.elapsedRealtime()) },
            frame = { screen.sample },
        )
        return TaskEngine(
            connect = {
                checkUsable()
                media.connect(scope, { screen.streaming = it }) { sdp -> link!!.handshake(id, sdp) }
            },
            perform = { call ->
                checkUsable()
                hands.perform(call)
            },
            onStep = { n, call ->
                val (action, note) = call.summary()
                link?.send(JSONObject().put("type", "step").put("id", id).put("n", n).put("action", action).put("note", note))
                current.update { it.copy(step = "第 $n 步：$action $note") }
            },
        )
    }

    private suspend fun checkUsable() {
        if (!getSystemService(PowerManager::class.java).isInteractive ||
            getSystemService(KeyguardManager::class.java).isKeyguardLocked) throw Aborted("phone_locked")
        // The system restarts the accessibility service now and then.
        repeat(25) {
            if (SkyAccessibilityService.instance != null) return
            delay(200)
        }
        throw Aborted("accessibility_off")
    }

    private fun report(id: String, result: TaskResult) {
        val json = JSONObject().put("id", id).put("status", result.status)
            .put("answer", result.answer ?: JSONObject.NULL).put("error", result.error ?: JSONObject.NULL)
        unconfirmed[id] = json
        while (unconfirmed.size > 20) unconfirmed.remove(unconfirmed.keys.first())
        link?.send(JSONObject(json.toString()).put("type", "done"))
    }

    private var stopCode = ""

    private fun shutdown(message: String, code: String) {
        if (stopping) return
        stopping = true
        stopCode = code
        OverlayLog.i("Remote tasks stopping: $code")
        scope.launch {
            running?.job?.cancelAndJoin()
            link?.close()
            link = null
            runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networks) }
            runCatching { getSystemService(DisplayManager::class.java).unregisterDisplayListener(displays) }
            runCatching { feed?.stop() }
            runCatching { projection?.stop() }
            runCatching { rtc?.dispose() }
            runCatching { screenOn?.release() }
            instance = null
            current.value = State(message = message)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            scope.cancel()
        }
    }

    override fun onDestroy() {
        if (instance === this) shutdown("已停止", "service_destroyed")
        super.onDestroy()
    }

    private fun notifyState() {
        if (stopping) return
        val now = current.value
        val text = when {
            now.task != null -> "正在执行任务"
            now.link == LinkState.ONLINE -> "等待任务"
            now.link == LinkState.REFUSED -> "后台拒绝连接"
            else -> "正在连接后台"
        }
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(text)) }
    }

    private fun notification(text: String): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java)
            .setAction(MainActivity.ACTION_REMOTE)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), flags)
        val stop = PendingIntent.getService(this, 1, Intent(this, RemoteTaskService::class.java).setAction(STOP), flags)
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("远程任务 · $text")
            .setContentText("由后台控制这部手机")
            .setSmallIcon(R.drawable.mark)
            .setColor(Color.BLACK)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(Notification.Action.Builder(null, "停止", stop).build())
            .build()
    }
}
