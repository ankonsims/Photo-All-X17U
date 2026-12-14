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
 * Xiaomi's photography grip (and any Bluetooth or USB remote that speaks the same keys). Tried with the
 * 17 Ultra's grip with the dial (P1G, 2717:50ed) on HyperOS OS4.0.7.0, 2026-12-14:
 *
 * - As an input device it gives any app the half press (FOCUS), the shutter (CAMERA) and the lever
 *   (ZOOM_IN, ZOOM_OUT). The dial and the video key the system keeps for Xiaomi's own camera.
 * - Read over USB ([UsbGrip], the user's permission asked once a plug-in) it gives everything.
 *
 * Every event is also written to grip-log.txt in the app's files folder: the grip takes the USB port,
 * so what it sends is read back from there afterwards.
 */
class Grip(private val context: Context, private val on: Actions) {
    interface Actions {
        fun shutter()
        fun halfPress(down: Boolean)
        /** A short push of the lever ([dir] 1 towards tele). */
        fun lever(dir: Int)
        /** The lever held: called every 33 ms ([tick] 0, 1, …) until [leverEnd]. */
        fun leverRun(dir: Int, tick: Int)
        fun leverEnd()
        /** The video key. */
        fun video()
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
    private var tick = 0
    private val usb = UsbGrip(context, { e ->
        when (e) {
            is UsbGrip.Event.Key -> {
                write("直连 ${KEYS[e.code] ?: e.code} ${if (e.down) "按下" else "松开"}")
                if (e.down) on.seen(KEYS[e.code] ?: "${e.code}")
                press(e.code, e.down)
            }
            is UsbGrip.Event.Dial -> { write("直连 拨轮 ${e.steps}"); on.seen("拨轮 %+d".format(e.steps)); turn(e.steps.toFloat()) }
        }
    }, { write("USB $it") })
    /** Reads the grip over USB as well (the dial, the video key); off: only what the system passes on. */
    var direct = true
        set(value) { if (field != value) { field = value; if (started) { if (value) usb.start() else usb.stop() } } }
    private var started = false

    private val run = object : Runnable {
        override fun run() {
            if (zoomDir == 0) return
            running = true
            on.leverRun(zoomDir, tick++)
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
        started = true
        if (direct) usb.start()
    }

    fun stop() {
        if (started && direct) usb.stop()
        started = false
        inputs?.unregisterInputDeviceListener(devices)
        runCatching { context.unregisterReceiver(state) }
        release()
    }

    private fun release() {
        main.removeCallbacks(run)
        if (running) on.leverEnd()
        running = false
        tick = 0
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
        if (e.keyCode !in KEYS) return false
        if (e.repeatCount == 0) press(e.keyCode, e.action == KeyEvent.ACTION_DOWN, e.isCanceled)
        return true
    }

    /** A key of the grip, from the system or over USB. */
    private fun press(code: Int, down: Boolean, cancelled: Boolean = false) {
        when (code) {
            KeyEvent.KEYCODE_CAMERA -> if (down) on.shutter()
            KeyEvent.KEYCODE_FOCUS -> on.halfPress(down)
            KeyEvent.KEYCODE_MACRO_1 -> if (down) on.video()
            KeyEvent.KEYCODE_ZOOM_IN, KeyEvent.KEYCODE_ZOOM_OUT -> {
                val dir = if (code == KeyEvent.KEYCODE_ZOOM_IN) 1 else -1
                if (down) {
                    release()
                    zoomDir = dir
                    main.postDelayed(run, HOLD_MS)
                } else if (zoomDir == dir) {
                    val held = running
                    release()
                    if (!held && !cancelled) on.lever(dir)
                }
            }
        }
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
        turn(turn)
        return true
    }

    private fun turn(by: Float) {
        if (by * dialLeft < 0f) dialLeft = 0f
        dialLeft += by
        while (kotlin.math.abs(dialLeft) >= 0.99f) {
            val dir = if (dialLeft > 0) 1 else -1
            dialLeft -= dir
            on.dial(dir)
        }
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
        private val KEYS = mapOf(
            KeyEvent.KEYCODE_CAMERA to "快门", KeyEvent.KEYCODE_FOCUS to "半按对焦",
            KeyEvent.KEYCODE_ZOOM_IN to "变焦 +", KeyEvent.KEYCODE_ZOOM_OUT to "变焦 −",
            KeyEvent.KEYCODE_MACRO_1 to "录像键",
        )
    }
}
