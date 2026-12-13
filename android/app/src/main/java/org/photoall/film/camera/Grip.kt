package org.photoall.film.camera

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.input.InputManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Xiaomi's photography grip (and any Bluetooth or USB remote that speaks the same keys), read as the
 * ordinary input device it is. Found in HyperOS OS4.0.7.0 (2026-12-14), not yet tried with a grip:
 *
 * - Its key layouts (system_ext/usr/keylayout/Vendor_2717_Product_5083 / 50b2 / 50b7 / 50f1.kl) name
 *   the keys CAMERA (shutter), FOCUS (half press), ZOOM_IN, ZOOM_OUT and MACRO_1 (video). The system
 *   passes them to the app in front, except MACRO_1: its policy drops that one for every app but
 *   com.android.camera.
 * - The dial is a scroll: ACTION_SCROLL with AXIS_SCROLL, as Xiaomi's own camera reads it.
 *
 * Every event of an outside device is also written to grip-log.txt in the app's files folder: the grip
 * takes the USB port, so what it sends is read back from there afterwards.
 */
class Grip(private val context: Context, private val on: Actions) {
    interface Actions {
        fun shutter()
        fun halfPress(down: Boolean)
        /** A short push of the zoom lever: the next focal length ([dir] 1 longer). */
        fun zoomStep(dir: Int)
        /** The lever held: the zoom runs by [factor] a frame, until [zoomEnd]. */
        fun zoomRun(factor: Float)
        fun zoomEnd()
        /** One detent of the dial. */
        fun dial(dir: Int)
        /** What came in, in words (for the on-screen hint). */
        fun seen(text: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private val log = File(context.getExternalFilesDir(null), "grip-log.txt")
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val inputs = context.getSystemService(InputManager::class.java)
    private var zoomDir = 0
    private var running = false
    private var dialLeft = 0f

    private val run = object : Runnable {
        override fun run() {
            if (zoomDir == 0) return
            running = true
            on.zoomRun(if (zoomDir > 0) RUN_FACTOR else 1f / RUN_FACTOR)
            main.postDelayed(this, 33)
        }
    }

    private val devices = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(id: Int) = describe(id, "接入")
        override fun onInputDeviceRemoved(id: Int) { write("移除 设备 $id") ; release() }
        override fun onInputDeviceChanged(id: Int) = describe(id, "变化")
    }

    /** The system's own word that a grip came or went (sent to everyone; only written down). */
    private val state = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            @Suppress("DEPRECATION")
            write("广播 ${i.action}：" + (i.extras?.keySet()?.joinToString { "$it=${i.extras?.get(it)}" } ?: "无内容"))
        }
    }

    fun start() {
        inputs?.registerInputDeviceListener(devices, main)
        runCatching {
            val filter = IntentFilter(STATE_ACTION)
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(state, filter, Context.RECEIVER_EXPORTED)
            else @Suppress("UnspecifiedRegisterReceiverFlag") context.registerReceiver(state, filter)
        }
        inputs?.inputDeviceIds?.forEach { describe(it, "已在") }
    }

    fun stop() {
        inputs?.unregisterInputDeviceListener(devices)
        runCatching { context.unregisterReceiver(state) }
        release()
    }

    private fun release() {
        main.removeCallbacks(run)
        if (running) on.zoomEnd()
        running = false
        zoomDir = 0
    }

    private fun describe(id: Int, what: String) {
        val d = runCatching { InputDevice.getDevice(id) }.getOrNull() ?: return
        if (!outside(d)) return
        val has = KEYS.keys.filter { runCatching { d.hasKeys(it)[0] }.getOrDefault(false) }.joinToString { KEYS[it]!! }
        write("$what 设备 $id「${d.name}」%04x:%04x 来源 0x%x 按键 [$has] 轴 [${d.motionRanges.joinToString { MotionEvent.axisToString(it.axis) }}]"
            .format(Locale.US, d.vendorId, d.productId, d.sources))
        if (d.vendorId == XIAOMI && has.contains("快门") && what == "接入") on.seen("手柄已连接：${d.name}")
    }

    /** Not one of the phone's own (its buttons, its zoom ring, the virtual keyboard). */
    private fun outside(d: InputDevice?): Boolean = d != null && !d.isVirtual && (Build.VERSION.SDK_INT < 29 || d.isExternal)

    /** True when the key was the grip's and has been dealt with. */
    fun key(e: KeyEvent): Boolean {
        val d = e.device
        if (outside(d) || e.keyCode in KEYS) {
            write("键 ${KeyEvent.keyCodeToString(e.keyCode)} 扫描码 ${e.scanCode} ${if (e.action == KeyEvent.ACTION_DOWN) "按下" else "松开"} 重复 ${e.repeatCount}" +
                (d?.let { " ← 「${it.name}」%04x:%04x".format(Locale.US, it.vendorId, it.productId) } ?: ""))
            if (e.repeatCount == 0 && e.action == KeyEvent.ACTION_DOWN) on.seen("${KEYS[e.keyCode] ?: KeyEvent.keyCodeToString(e.keyCode)}（扫描码 ${e.scanCode}）")
        }
        val down = e.action == KeyEvent.ACTION_DOWN
        when (e.keyCode) {
            KeyEvent.KEYCODE_CAMERA -> if (down && e.repeatCount == 0) on.shutter()
            KeyEvent.KEYCODE_FOCUS -> if (e.repeatCount == 0) on.halfPress(down)
            KeyEvent.KEYCODE_ZOOM_IN, KeyEvent.KEYCODE_ZOOM_OUT -> {
                val dir = if (e.keyCode == KeyEvent.KEYCODE_ZOOM_IN) 1 else -1
                if (down && e.repeatCount == 0) {
                    release()
                    zoomDir = dir
                    main.postDelayed(run, HOLD_MS)
                } else if (!down && zoomDir == dir) {
                    val held = running
                    release()
                    if (!held && !e.isCanceled) on.zoomStep(dir)
                }
            }
            else -> return false
        }
        return true
    }

    /** The dial. The phone's own zoom ring (focus_ring_bridge) is read by its sensor, not here. */
    fun scroll(e: MotionEvent): Boolean {
        if (e.action != MotionEvent.ACTION_SCROLL) return false
        val d = e.device
        val v = e.getAxisValue(MotionEvent.AXIS_SCROLL)
        val h = e.getAxisValue(MotionEvent.AXIS_HSCROLL); val w = e.getAxisValue(MotionEvent.AXIS_VSCROLL)
        write("拨轮 SCROLL $v H $h V $w 来源 0x%x".format(Locale.US, e.source) + (d?.let { " ← 「${it.name}」%04x:%04x".format(Locale.US, it.vendorId, it.productId) } ?: ""))
        if (d != null && (!outside(d) || d.name.contains("focus_ring"))) return false
        if (!e.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER) && v == 0f) return false // a mouse's wheel is not the dial
        val turn = if (v != 0f) v else if (w != 0f) w else h
        if (turn == 0f) return false
        on.seen("拨轮 %+.1f".format(Locale.US, turn))
        if (turn * dialLeft < 0f) dialLeft = 0f
        dialLeft += turn
        while (kotlin.math.abs(dialLeft) >= 0.99f) {
            val dir = if (dialLeft > 0) 1 else -1
            dialLeft -= dir
            on.dial(dir)
        }
        return true
    }

    private fun write(line: String) {
        val stamped = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date()) + " " + line
        Log.i(X17u.TAG, "grip: $line")
        writer.execute {
            runCatching {
                if (log.length() > 400_000) log.writeText(log.readText().takeLast(200_000))
                log.appendText(stamped + "\n")
            }
        }
    }

    companion object {
        const val XIAOMI = 0x2717
        const val STATE_ACTION = "miui.intent.action.ACTION_HANDLE_STATE_CHANGED"
        private const val HOLD_MS = 380L
        private const val RUN_FACTOR = 1.022f // about a doubling a second
        private val KEYS = mapOf(
            KeyEvent.KEYCODE_CAMERA to "快门", KeyEvent.KEYCODE_FOCUS to "半按对焦",
            KeyEvent.KEYCODE_ZOOM_IN to "变焦 +", KeyEvent.KEYCODE_ZOOM_OUT to "变焦 −",
            KeyEvent.KEYCODE_MACRO_1 to "录像键",
        )
    }
}
