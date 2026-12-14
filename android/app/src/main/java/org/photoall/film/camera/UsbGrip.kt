package org.photoall.film.camera

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent

/**
 * The photography grip read straight over USB (Android's UsbManager, with the user's permission),
 * while the camera screen is open. Read as a plain input device it gives only part of itself: HyperOS
 * hands the dial's scrolls and the video key to Xiaomi's own camera and gallery alone (a fixed list in
 * libmiinputflinger, MiInputDispatcherStubImpl; seen with a grip, 2026-12-14: each detent arrived as
 * an unknown key without its direction). Its one interface is ordinary HID (class 3, no boot
 * protocol), which Android lets an app open. The kernel's driver lets go of it meanwhile and gets it
 * back when the camera closes.
 */
class UsbGrip(private val context: Context, private val on: (Event) -> Unit, private val note: (String) -> Unit) {
    sealed class Event {
        class Key(val code: Int, val down: Boolean) : Event()
        class Dial(val steps: Int) : Event()
    }

    private val usb = context.getSystemService(UsbManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var reader: Reader? = null
    private var asked: String? = null // once a plug-in: a refusal is not asked again
    /** The grip is being read here: what the system still passes on is not wanted twice. */
    val reading: Boolean get() = reader != null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            @Suppress("DEPRECATION") val d = i.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            when (i.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> main.postDelayed({ connect() }, 600) // the system reads its name first
                UsbManager.ACTION_USB_DEVICE_DETACHED -> if (d != null && isGrip(d)) { asked = null; disconnect() }
                PERMISSION -> {
                    val ok = usb?.deviceList?.values?.any { isGrip(it) && usb.hasPermission(it) } == true
                    note(if (ok) "USB 权限：已允许" else "USB 权限：未允许，拨轮和录像键不可用")
                    if (ok) connect()
                }
            }
        }
    }

    fun start() {
        val f = IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED).apply {
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED); addAction(PERMISSION)
        }
        // the attach and detach come from the system, the answer from our own pending intent
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") context.registerReceiver(receiver, f)
        connect()
    }

    fun stop() {
        runCatching { context.unregisterReceiver(receiver) }
        disconnect()
    }

    private fun isGrip(d: UsbDevice) = d.vendorId == Grip.XIAOMI && d.productId in PRODUCTS

    private fun connect() {
        if (reader != null) return
        val manager = usb ?: return
        val d = manager.deviceList.values.firstOrNull { isGrip(it) } ?: return
        if (!manager.hasPermission(d)) {
            if (asked == d.deviceName) return
            asked = d.deviceName
            note("手柄 ${d.productName}（%04x:%04x）：请求 USB 权限".format(d.vendorId, d.productId))
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            manager.requestPermission(d, PendingIntent.getBroadcast(context, 0, Intent(PERMISSION).setPackage(context.packageName), flags))
            return
        }
        val face = (0 until d.interfaceCount).map { d.getInterface(it) }.firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_HID } ?: return
        val end = (0 until face.endpointCount).map { face.getEndpoint(it) }.firstOrNull { it.direction == UsbConstants.USB_DIR_IN } ?: return
        val link = manager.openDevice(d) ?: return note("手柄打不开")
        // its report descriptor: where each key and the dial sit in a report
        val buf = ByteArray(4096)
        if (!link.claimInterface(face, true)) { link.close(); return note("手柄接口被占用") }
        val n = link.controlTransfer(0x81, 0x06, 0x2200, face.id, buf, buf.size, 1000)
        val fields = if (n > 0) runCatching { HidReport.parse(buf, n) }.getOrNull() else null
        note("手柄描述符 $n 字节：" + (0 until maxOf(0, n)).joinToString("") { "%02x".format(buf[it]) })
        if (fields.isNullOrEmpty()) { link.releaseInterface(face); link.close(); return note("手柄描述符读不懂，改用系统给的按键") }
        note("手柄直连：${d.productName}，${fields.size} 个字段")
        reader = Reader(link, face, end, HidReport(fields)).also { it.start() }
    }

    private fun disconnect() { reader?.running = false; reader = null }

    private inner class Reader(val link: UsbDeviceConnection, val face: UsbInterface, val end: UsbEndpoint, val hid: HidReport) : Thread("grip") {
        @Volatile var running = true
        private var logged = 0
        override fun run() {
            val buf = ByteArray(end.maxPacketSize)
            var failed = 0
            try {
                while (running) {
                    val t = android.os.SystemClock.uptimeMillis()
                    val n = link.bulkTransfer(end, buf, buf.size, 400)
                    if (n <= 0) {
                        // a timeout is quiet; an instant failure, again and again, is the grip gone
                        if (android.os.SystemClock.uptimeMillis() - t < 100 && ++failed > 20) break
                        if (android.os.SystemClock.uptimeMillis() - t < 100) sleep(20) else failed = 0
                        continue
                    }
                    failed = 0
                    if (logged++ < 400) note("报告 " + (0 until n).joinToString(" ") { "%02x".format(buf[it]) })
                    for ((usage, value) in hid.read(buf, n)) {
                        val e = if (usage == WHEEL) Event.Dial(value) else KEYS[usage]?.let { Event.Key(it, value != 0) } ?: continue
                        main.post { if (running) on(e) }
                    }
                }
            } finally {
                runCatching { link.releaseInterface(face) } // the kernel's driver takes it back
                link.close()
                if (reader === this) reader = null
            }
        }
    }

    companion object {
        private const val PERMISSION = "org.photoall.film.x17u.GRIP_PERMISSION"
        /** P1G (17 Ultra's grip with the dial) and the others HyperOS has key layouts for. */
        private val PRODUCTS = setOf(0x50ed, 0x5083, 0x50b2, 0x50b7, 0x50f1)
        private const val WHEEL = 0x00010038
        /**
         * HID usages as the P1G sends them: half press and shutter on the Camera Control page (0x90), each a
         * 16-bit value that is not zero while held; lever and video key on the Consumer page.
         */
        private val KEYS = mapOf(
            0x00900020 to KeyEvent.KEYCODE_FOCUS, 0x00900021 to KeyEvent.KEYCODE_CAMERA,
            0x000c022d to KeyEvent.KEYCODE_ZOOM_IN, 0x000c022e to KeyEvent.KEYCODE_ZOOM_OUT,
            0x000c0289 to KeyEvent.KEYCODE_MACRO_1,
        )
    }
}

/** Input reports of a HID device, by its report descriptor: which usage changed, and to what. */
class HidReport(private val fields: List<Field>) {
    /** [usages]: one for a variable field; for an array, what its values 0.. stand for. */
    class Field(val report: Int, val bit: Int, val size: Int, val signed: Boolean, val relative: Boolean, val array: Boolean,
                val usages: List<Int>, val min: Int)

    private val numbered = fields.any { it.report != 0 }
    private val last = HashMap<Int, Int>()          // a variable's value
    private val held = HashMap<Int, Set<Int>>()     // the usages an array report holds down

    /** The changes a report brings: keys that went down (1) or up (0), and turns of relative axes. */
    fun read(data: ByteArray, n: Int): List<Pair<Int, Int>> {
        if (n < 1) return emptyList()
        val id = if (numbered) data[0].toInt() and 255 else 0
        val base = if (numbered) 8 else 0
        val out = ArrayList<Pair<Int, Int>>()
        var inArrays: HashSet<Int>? = null
        for (f in fields) {
            if (f.report != id || base + f.bit + f.size > n * 8) continue
            val v = bits(data, base + f.bit, f.size, f.signed)
            if (f.array) {
                val set = inArrays ?: HashSet<Int>().also { inArrays = it }
                f.usages.getOrNull(v - f.min)?.takeIf { v != 0 }?.let { set += it }
            } else {
                val usage = f.usages.firstOrNull() ?: continue
                if (f.relative) { if (v != 0) out += usage to v }
                else if (last.put(usage, v) ?: 0 != v) out += usage to v
            }
        }
        inArrays?.let { now ->
            val before = held.put(id, now) ?: emptySet()
            for (u in before - now) out += u to 0
            for (u in now - before) out += u to 1
        }
        return out
    }

    companion object {
        fun bits(d: ByteArray, at: Int, size: Int, signed: Boolean): Int {
            var v = 0L
            for (i in 0 until minOf(size, 32)) if ((d[(at + i) / 8].toInt() shr ((at + i) % 8)) and 1 != 0) v = v or (1L shl i)
            if (signed && size in 1..31 && v and (1L shl (size - 1)) != 0L) v -= 1L shl size
            return v.toInt()
        }

        /** The input fields of a report descriptor (HID 1.11, short items). */
        fun parse(d: ByteArray, n: Int): List<Field> {
            class Global(var page: Int = 0, var min: Int = 0, var size: Int = 0, var count: Int = 0, var id: Int = 0)
            var g = Global()
            val stack = ArrayDeque<Global>()
            val usages = ArrayList<Int>()
            var from: Int? = null
            val at = HashMap<Int, Int>() // bits so far, by report
            val out = ArrayList<Field>()
            var p = 0
            while (p < n) {
                val head = d[p].toInt() and 255
                if (head == 0xFE) { p += 3 + (d[p + 1].toInt() and 255); continue } // a long item
                val len = (head and 3).let { if (it == 3) 4 else it }
                if (p + 1 + len > n) break
                var raw = 0
                for (i in 0 until len) raw = raw or ((d[p + 1 + i].toInt() and 255) shl (8 * i))
                val signed = when (len) { 1 -> raw.toByte().toInt(); 2 -> raw.toShort().toInt(); else -> raw }
                fun usage(v: Int) = if (len == 4) v else (g.page shl 16) or v
                when (head and 0xFC) {
                    0x04 -> g.page = raw
                    0x14 -> g.min = signed
                    0x74 -> g.size = raw
                    0x84 -> g.id = raw
                    0x94 -> g.count = raw
                    0xA4 -> stack.addLast(Global(g.page, g.min, g.size, g.count, g.id))
                    0xB4 -> stack.removeLastOrNull()?.let { g = it }
                    0x08 -> usages += usage(raw)
                    0x18 -> from = usage(raw)
                    0x28 -> { val a = from; val b = usage(raw); if (a != null && b >= a && b - a < 4096) for (u in a..b) usages += u; from = null }
                    0x80 -> {
                        val start = at[g.id] ?: 0
                        if (raw and 1 == 0) { // data, not padding
                            val variable = raw and 2 != 0
                            for (k in 0 until g.count) {
                                val mine = if (!variable) usages.toList() else listOfNotNull(usages.getOrNull(k) ?: usages.lastOrNull())
                                if (mine.isNotEmpty()) out += Field(g.id, start + k * g.size, g.size, g.min < 0, raw and 4 != 0, !variable, mine, g.min)
                            }
                        }
                        at[g.id] = start + g.size * g.count
                        usages.clear(); from = null
                    }
                    0x90, 0xB0, 0xA0, 0xC0 -> { usages.clear(); from = null } // output, feature, collections
                }
                p += 1 + len
            }
            return out
        }
    }
}
