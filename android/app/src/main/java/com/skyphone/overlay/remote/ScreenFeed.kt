package com.skyphone.overlay.remote

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.SystemClock
import android.view.Surface
import com.skyphone.overlay.OverlayLog
import com.skyphone.overlay.input.ScrollFrame
import com.skyphone.overlay.input.ScrollSample
import org.webrtc.CapturerObserver
import org.webrtc.SurfaceTextureHelper
import org.webrtc.ThreadUtils
import org.webrtc.VideoFrame

/**
 * Mirrors the screen and hands the newest picture to WebRTC once a second, also while nothing on the screen moves.
 *
 * Once a second is deliberate. The model samples slowly and queues what it cannot keep up with: at 5 pictures a
 * second its view fell further behind the longer a session ran; at 1 it stayed current.
 */
class ScreenFeed(
    private val projection: MediaProjection,
    private val densityDpi: Int,
    private val helper: SurfaceTextureHelper,
    private val output: CapturerObserver,
) {
    private val handler = helper.handler
    private var display: VirtualDisplay? = null
    private var surface: Surface? = null
    private var latest: VideoFrame.I420Buffer? = null
    private var takenAt = 0L
    private var sequence = 0L
    private var trailing = false
    private var stopped = false

    /** Only while a task runs. Between tasks nothing leaves the phone. */
    @Volatile var streaming = false
        set(on) {
            field = on
            if (on) nudge()
        }

    /** A coarse picture of the newest frame, for telling whether an action changed the screen. */
    @Volatile var sample: ScrollSample? = null
        private set

    private val again = Runnable {
        trailing = false
        if (!stopped) helper.forceFrame()
    }

    private val tick = object : Runnable {
        override fun run() {
            if (stopped) return
            handler.postDelayed(this, PERIOD_MS)
            val buffer = latest ?: return
            if (!streaming) return
            buffer.retain()
            val frame = VideoFrame(buffer, 0, System.nanoTime())
            output.onFrameCaptured(frame)
            frame.release()
        }
    }

    /** Reads the screen again even if nothing was drawn. */
    fun nudge() {
        handler.post { if (!stopped) helper.forceFrame() }
    }

    fun start(width: Int, height: Int) = ThreadUtils.invokeAtFrontUninterruptibly(handler, Runnable {
        helper.setTextureSize(width, height)
        helper.startListening(::take)
        val target = Surface(helper.surfaceTexture)
        surface = target
        display = projection.createVirtualDisplay("skyphone-remote", width, height, densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, target, null, handler)
        output.onCapturerStarted(true)
        handler.postDelayed(tick, PERIOD_MS)
    })

    // Android 14+ allows one virtual display per consent, so rotation resizes it instead of making another.
    fun resize(width: Int, height: Int) {
        handler.post {
            val current = display ?: return@post
            if (stopped) return@post
            val old = surface
            helper.setTextureSize(width, height)
            val target = Surface(helper.surfaceTexture)
            runCatching {
                current.resize(width, height, densityDpi)
                current.surface = target
            }.onSuccess {
                surface = target
                old?.release()
            }.onFailure {
                OverlayLog.e("Remote screen resize failed", it)
                target.release()
            }
        }
    }

    // Runs for every drawn frame, so most are dropped. The last one of a burst must not be: it is what the screen
    // settles on, and Android sends no more until something moves again.
    private fun take(frame: VideoFrame) {
        if (!streaming) return
        val now = SystemClock.elapsedRealtime()
        val wait = takenAt + MIN_GAP_MS - now
        if (wait > 0) {
            if (!trailing) {
                trailing = true
                handler.postDelayed(again, wait)
            }
            return
        }
        takenAt = now
        val copy = frame.buffer.toI420() ?: return
        latest?.release()
        latest = copy
        sample = ScrollSample(++sequence, shrink(copy))
    }

    private fun shrink(full: VideoFrame.I420Buffer): ScrollFrame {
        val small = full.cropAndScale(0, 0, full.width, full.height, ScrollFrame.COLS + 4, ScrollFrame.ROWS + 12)
        val yuv = small.toI420()!!
        try {
            val data = ByteArray(ScrollFrame.COLS * ScrollFrame.ROWS)
            val plane = yuv.dataY
            for (row in 0 until ScrollFrame.ROWS) {
                plane.position((row + 6) * yuv.strideY + 2)
                plane.get(data, row * ScrollFrame.COLS, ScrollFrame.COLS)
            }
            return ScrollFrame(full.width, full.height, 0, data)
        } finally {
            yuv.release()
            small.release()
        }
    }

    fun stop() {
        streaming = false
        ThreadUtils.invokeAtFrontUninterruptibly(handler, Runnable {
            if (stopped) return@Runnable
            stopped = true
            handler.removeCallbacks(tick)
            handler.removeCallbacks(again)
            helper.stopListening()
            runCatching { display?.release() }
            runCatching { surface?.release() }
            output.onCapturerStopped()
            latest?.release()
            latest = null
        })
    }

    private companion object {
        const val PERIOD_MS = 1_000L
        const val MIN_GAP_MS = 120L
    }
}
