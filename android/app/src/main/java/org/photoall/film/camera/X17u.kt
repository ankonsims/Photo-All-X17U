package org.photoall.film.camera

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Rect
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Xiaomi 17 Ultra (Leica edition) additions, found by probing the phone (adb dumpsys):
 *
 * - The zoom ring is read by an optical tracking sensor (Maxic mt350x, sensor type
 *   "xiaomi.sensor.optical_tracking", no permission). Its input device (focus_ring_bridge,
 *   a rotary encoder) stays quiet for other apps, so the sensor is read directly: values[0]
 *   is a running count that grows one way and shrinks the other as the ring turns.
 * - Every lens of the logical camera lists RAW among its multi-resolution outputs, and the
 *   main and telephoto list the CROPPED_RAW stream use case (in-sensor zoom).
 *
 * Log tag "X17U": the ring's counts and the zoom probe, for tuning on the phone.
 */
object X17u {
    const val TAG = "X17U"
    const val RING_SENSOR = "xiaomi.sensor.optical_tracking"
    const val DEBUG_ACTION = "org.photoall.film.x17u.DEBUG"

    /** Ring counts for a doubling of the zoom (tuned on the phone; the log shows the counts). */
    @Volatile var countsPerDoubling = 900f
    /** Turning the ring the other way zooms in (the user's choice on the 17 Ultra: reversed). */
    @Volatile var reversed = true
    /** RAW from whichever lens is in use (multi-resolution output), where the camera offers it. */
    @Volatile var multiRaw = true
    /**
     * Ask for the in-sensor-zoom RAW (CROPPED_RAW) where the camera lists it. Off: the 17
     * Ultra lists it but always gave the whole sensor (2x, every session tried, with and
     * without Qualcomm's in-sensor zoom keys), and asking turns the shading map off at some
     * zooms for nothing. On for testing over adb (--ez cropped true).
     */
    @Volatile var croppedRaw = false
    /** Log the zoom, the lens in use and the crops a few times a second. */
    @Volatile var probe = false
    /**
     * Qualcomm's in-sensor zoom switches, listed among the 17 Ultra's session keys (the
     * HAL's "InSensorZoomQuadMode"): asked for with the CROPPED_RAW stream when on.
     */
    @Volatile var insensorKeys = false
    val INSENSOR_ZOOM: android.hardware.camera2.CaptureRequest.Key<Int> =
        android.hardware.camera2.CaptureRequest.Key("org.codeaurora.qcamera3.sessionParameters.EnableInsensorZoom", Int::class.javaObjectType)
    val INSENSOR_SNAPSHOT: android.hardware.camera2.CaptureRequest.Key<Int> =
        android.hardware.camera2.CaptureRequest.Key("org.codeaurora.qcamera3.sessionParameters.EnableSnapshotOnlyInsensorZoom", Int::class.javaObjectType)

    /** Open this camera id instead (a physical lens opened on its own, as Xiaomi's Pro mode does). */
    @Volatile var forceId: String? = null

    /**
     * Use the hidden back camera 5 for the back camera 0. Same lenses (3, 2, 4), but on 5 the
     * telephoto zooms optically from 3.40 to 4.30 (75 to 100 mm, the RAW is the whole sensor at
     * each step: measured on the phone, 2026-12-01); on 0 it stays at 3.40 and the rest is crop.
     */
    @Volatile var hiddenBack = true

    /**
     * Zoom the way Xiaomi's photo mode does (recorded 2026-12-01): CONTROL_ZOOM_RATIO stays 1,
     * the zoom goes in SCALER_CROP_REGION and com.xiaomi.camera.userZoomRatio. With the
     * in-sensor zoom session key, its 2x RAW is read from the middle of the sensor. Null: off.
     */
    @Volatile var cropZoom: Float? = null
    /**
     * Xiaomi's photo-mode session, recorded from its own camera at 2x (2026-12-01): with all of
     * it on camera 5 (operating mode 0x9002), the main camera's RAW is read from the middle of
     * the sensor at 2x (rawCropRegion [1024 768 2048 1536]); with EnableInsensorZoom and
     * clientName alone it was not. [isz] puts it on: session keys, request keys, crop zoom.
     */
    val XIAOMI_PHOTO_SESSION: Map<String, Any> = mapOf(
        "org.codeaurora.qcamera3.sessionParameters.EnableInsensorZoom" to 1,
        "org.codeaurora.qcamera3.sessionParameters.enableMFNR" to 1,
        "org.codeaurora.qcamera3.sessionParameters.ExtendedMaxZoom" to 1,
        "org.codeaurora.qcamera3.sessionParameters.HDRMode" to 0,
        "org.codeaurora.qcamera3.sessionParameters.SnapshotHDRMode" to 0,
        "org.codeaurora.qcamera3.sessionParameters.EnableAutoHDR" to 0,
        "org.codeaurora.qcamera3.sessionParameters.EnableHDRDCGMode" to 0,
        "xiaomi.superResolution.enabled" to 1.toByte(),
        "xiaomi.asd.enabled" to 1.toByte(),
        "xiaomi.depurple.enabled" to 1.toByte(),
        "xiaomi.HeicSnapshot.enabled" to 1.toByte(),
        "xiaomi.app.module" to 163,
        "com.xiaomi.sessionparams.clientName" to "com.android.camera".toByteArray() + byteArrayOf(0),
        "com.xiaomi.sessionparams.stylizationType" to 1.toByte(),
        "com.xiaomi.sessionparams.selfieUnfold" to 0,
        "com.xiaomi.sessionparams.customizeFunctionMask" to 4L,
        "com.xiaomi.sessionparams.trdCloudSwitch" to 120L,
        "com.xiaomi.camera.thirdPartyCalled" to 0.toByte(),
        "com.xiaomi.objectTrackingConfig.FeatureEnable" to 1.toByte(),
        "com.xiaomi.customquality.enable" to 1.toByte(),
        "com.xiaomi.sessionparams.autoCropEnable" to 0.toByte(),
    )
    val XIAOMI_PHOTO_REQUEST: Map<String, Any> = mapOf(
        "xiaomi.superResolution.enabled" to 1.toByte(),
        "xiaomi.superResolution.rawEnabled" to 1.toByte(),
        "xiaomi.superResolution.IszQuadRawEnabled" to 1.toByte(),
    )
    const val XIAOMI_PHOTO_MODE = 0x9002
    fun isz(on: Boolean) {
        sessionVendor.clear(); vendor.clear()
        if (on) { sessionVendor.putAll(XIAOMI_PHOTO_SESSION); vendor.putAll(XIAOMI_PHOTO_REQUEST) }
        opMode = if (on) XIAOMI_PHOTO_MODE else 0
        cropZoom = if (on) 2f else null
    }

    /**
     * Full-size RAW (50 MP on the main camera) the way Rawr does it on the 17 Ultra (its
     * xiaomi-17u branch, merged upstream as adityawarmanfw/rawr#143): an unadvertised RAW_SENSOR
     * output at twice the binned size with stream use case 0x80103, its reader with usage
     * CPU_READ_OFTEN | RENDERSCRIPT (Xiaomi's cameraserver skips its own size check for that
     * bit), a small YUV stream in the session, and on the still only: current_mode 0 and
     * xiaomi.remosaic.enabled 1 (the HAL remosaics to Bayer). The viewfinder stays binned.
     */
    @Volatile var fullRes = true
    const val FULL_USE_CASE = 0x80103L
    const val MAIN_ID = "2"
    /** From this zoom up, a still on the main camera takes the full-size RAW and keeps its middle quarter. */
    const val FULL_MIN_ZOOM = 1.3f
    const val FULL_USAGE = 0x100003L
    val CURRENT_MODE: android.hardware.camera2.CaptureRequest.Key<Int> =
        android.hardware.camera2.CaptureRequest.Key("org.codeaurora.qcamera3.sensor_meta_data.current_mode", Int::class.javaObjectType)
    val REMOSAIC: android.hardware.camera2.CaptureRequest.Key<Byte> =
        android.hardware.camera2.CaptureRequest.Key("xiaomi.remosaic.enabled", Byte::class.javaObjectType)

    /** fullShot's sensor mode (current_mode), remosaic flag, and target: false full-size, true binned (testing). */
    @Volatile var probeMode = 0
    @Volatile var probeRemosaic = 1
    @Volatile var probeBinned = false
    /** Log the value statistics of the next N binned RAW frames (testing). */
    @Volatile var statsNext = 0

    /** Min, max, bits a value needs, MIPI packing, and how often values sit on multiples of 4 and 16. */
    fun imageStats(img: android.media.Image): String {
        val plane = img.planes[0]
        val sh = plane.buffer.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        var min = 65535; var max = 0; var m4 = 0; var m16 = 0; var n = 0
        val stride = plane.rowStride / 2
        var y = 0
        while (y < img.height * 7 / 8) {
            var x = 0
            while (x < img.width) { val v = sh.get(y * stride + x).toInt() and 0xFFFF
                if (v < min) min = v; if (v > max) max = v; if (v % 4 == 0) m4++; if (v % 16 == 0) m16++; n++; x += 61 }
            y += 37
        }
        val packed = runCatching { packedBits(img) }.getOrNull()
        val bits = 32 - Integer.numberOfLeadingZeros(maxOf(1, max))
        return "${img.width}x${img.height} min $min max $max (~${bits} bit) packed ${packed ?: "no"} mod4 %.2f mod16 %.2f".format(
            java.util.Locale.US, m4.toFloat() / maxOf(1, n), m16.toFloat() / maxOf(1, n))
    }

    /** Preview and analysis streams at Xiaomi's photo-mode 1440x1080 (testing). */
    @Volatile var xiaomiSizes = false
    /** RAW in every repeating request (the zero-lag ring) whatever the HDR setting (testing). */
    @Volatile var forceRing = false

    /** Add a 4096x3072 BLOB stream and save what it gives on each still (testing). */
    @Volatile var blobRaw = false

    /** Leave the RAW stream out of the session (testing whether it stops the in-sensor zoom). */
    @Volatile var noRaw = false
    val USER_ZOOM: android.hardware.camera2.CaptureRequest.Key<Float> =
        android.hardware.camera2.CaptureRequest.Key("com.xiaomi.camera.userZoomRatio.userZoomRatio", Float::class.javaObjectType)

    /** Keep each DNG written in the app's external files folder (testing). */
    @Volatile var keepDng = false

    /**
     * The telephoto's and the ultra-wide's white brought to the main lens's: the same scene came
     * out of them a little off (tele cooler under warm light, ultra-wide greener), measured against
     * the main lens on whole scenes under daylight and under incandescent light (2026-12-02). The
     * shift differs with the light, so each lens has both: von Kries gains on the Bradford cones
     * (L M S, test lens to main), placed by the frame's own AsShotNeutral R/B under each light,
     * interpolated on log R/B between them (about linear in mired) and held at the ends.
     */
    class LensWhite(val dayRb: Double, val warmRb: Double, val day: DoubleArray, val warm: DoubleArray)
    val LENS_WHITE = mapOf(
        "4" to LensWhite(0.479 / 0.651, 0.679 / 0.378, doubleArrayOf(1.019, 0.962, 1.003), doubleArrayOf(0.953, 0.959, 0.884)),
        "3" to LensWhite(0.497 / 0.616, 0.653 / 0.421, doubleArrayOf(1.091, 1.036, 0.916), doubleArrayOf(1.000, 1.017, 0.923)),
    )
    /**
     * Off by default (on: --ez lensmatch true). Tried on new scenes (12-02 17:20, outdoors, auto
     * and fixed daylight white) it made the telephoto further from the main lens, not closer: the
     * daylight anchor did not repeat half an hour later (blue/green 1.04 then 0.88), so the
     * anchors measured from single scenes are not the lens's own. Kept for a chart calibration.
     */
    @Volatile var lensMatch = false
    fun lensWhite(lens: String?): LensWhite? = if (lensMatch) lens?.let { LENS_WHITE[it] } else null

    /**
     * The AsShotNeutral that makes the develop (raw / n, then the ForwardMatrix [fm] to XYZ D50)
     * land where the cone gains would move it: n' = n / (FM^-1 W50 FM 1), green kept at 1.
     * Tried on the measured frames it reaches the same colour difference as the gains in XYZ.
     */
    fun matchNeutral(n: DoubleArray, fm: DoubleArray, w: LensWhite): Pair<DoubleArray, Double>? {
        if (n.any { it <= 0 }) return null
        val t = ((ln(n[0] / n[2]) - ln(w.dayRb)) / (ln(w.warmRb) - ln(w.dayRb))).coerceIn(0.0, 1.0)
        val k = DoubleArray(3) { w.day[it] + (w.warm[it] - w.day[it]) * t }
        val a = Mat.bradford(Mat.D50, Mat.D65)
        val w50 = Mat.mul(Mat.invert(a)!!, Mat.mul(Mat.cone(k), a))
        val fmInv = Mat.invert(fm) ?: return null
        val d = Mat.apply(Mat.mul(fmInv, Mat.mul(w50, fm)), doubleArrayOf(1.0, 1.0, 1.0))
        if (d.any { it <= 0 }) return null
        val m = DoubleArray(3) { n[it] / d[it] }
        return DoubleArray(3) { m[it] / m[1] } to t
    }
    const val HIDDEN_BACK = "5"

    /**
     * The main camera opened on its own for the focal lengths it covers (23 to under 75 mm: zoom
     * [MAIN_DIRECT_FROM] to [MAIN_DIRECT_TO] of the back camera): there the full-size (50 MP) RAW
     * can be asked for, which camera 5's session refuses (error 4). Off: camera 5 for everything.
     */
    @Volatile var mainDirect = true
    const val MAIN_DIRECT_FROM = 0.95f
    const val MAIN_DIRECT_TO = 3.3f

    /**
     * Past the telephoto's optical end (100 mm): camera 4 opened on its own, its lens group held at
     * 4.30x by Xiaomi's zoom debug keys (without them it stays at 3.40 for a third-party app), and
     * the still taken as the 50 MP frame (8160x6144, current_mode 1; Rawr's recipe). Its middle
     * quarter is 8.6x (200 mm) at a real sensor pixel for every RAW pixel.
     */
    @Volatile var teleDirect = true
    const val TELE_ID = "4"
    const val TELE_DIRECT_FROM = 4.45f
    const val TELE_END = 4.30f
    /** Camera 4's own zoom ratio 1 is 3.2x of the main lens. */
    const val TELE_BASE = 3.2f
    /**
     * The telephoto's 50 MP pixels are a quarter of the binned ones, and four times as noisy at the same
     * ISO (4.13 in green from two still frames, 2026-12-14); the capture result still gives the binned
     * noise. The merge took the rest for movement and hardly merged. (The main camera's agrees as it is.)
     */
    const val TELE_FULL_NOISE = 4.1
    /** Frames taken for one 200 mm photo and merged by the engine: small pixels far from the light. 1: single. */
    @Volatile var teleBurst = 6
    /** The still's sensor mode for the full-size RAW, by camera. */
    @Volatile var teleFullMode = 1
    @Volatile var teleRemosaic: Int? = null
    private val ZOOM_DEBUG = android.hardware.camera2.CaptureRequest.Key("xiaomi.zoomRatio.debug.zoomRatioDebugEnable", Int::class.javaObjectType)
    private val ZOOM_CODE = android.hardware.camera2.CaptureRequest.Key("xiaomi.zoomRatio.debug.setZoomRatioCode", Float::class.javaObjectType)
    fun holdTeleEnd(b: android.hardware.camera2.CaptureRequest.Builder) {
        runCatching { b.set(ZOOM_DEBUG, 1) }.onFailure { Log.w(TAG, "zoom debug key", it) }
        runCatching { b.set(ZOOM_CODE, TELE_END) }.onFailure { Log.w(TAG, "zoom code key", it) }
    }

    /** The front camera's photo from its RAW, through the same Camera2 session as the back ones. */
    @Volatile var frontRaw = true
    const val FRONT_ID = "1"
    @Volatile var frontFull = true
    /**
     * Past this metered ISO a still keeps to the binned frame: twice where each full-size mode's
     * gain ends (2026-12-14: main ISO 3188, telephoto 1280, front 398). The telephoto's merged burst
     * beat one binned frame on small print up to about 8000, and was blotchy at 12000.
     */
    fun fullMaxIso(cameraId: String): Int = when (cameraId) { TELE_ID -> if (teleBurst > 1) 8000 else 2560; FRONT_ID -> 800; else -> 6400 }

    /** At 1x on the main camera, the still read in the sensor's 14-bit dual-gain mode ([DCG_MODE]). */
    @Volatile var dcg14 = true
    /** The main sensor's 14-bit binned mode (current_mode; 4 and 5 measured 14 bit, 2026-12-02). */
    const val DCG_MODE = 4
    /**
     * The dual-gain mode tops out near ISO 800 (2026-12-05, a dark room: the ordinary mode metered
     * ISO 12750 at 1/100, the 14-bit still came back at ISO 797, four stops darker). Above this the
     * still stays in the ordinary mode, which reaches the exposure the meter asked for.
     */
    const val DCG_MAX_ISO = 800
    /** The 14-bit dual-gain mode for a still metered at [iso] (null: not known yet, assumed fine). */
    fun dcgFor(iso: Int?): Boolean = dcg14 && (iso == null || iso <= DCG_MAX_ISO)

    /** The camera to open for [id] at [zoom]: the main camera on its own, or the hidden back camera 5. */
    fun openId(manager: android.hardware.camera2.CameraManager, id: String, zoom: Float = 1f): String {
        if (!hiddenBack || id != "0" || Build.VERSION.SDK_INT < 28) return id
        if (mainDirect && zoom >= MAIN_DIRECT_FROM && zoom <= MAIN_DIRECT_TO &&
            runCatching { manager.getCameraCharacteristics(MAIN_ID) }.isSuccess) return MAIN_ID
        if (teleDirect && fullRes && zoom >= TELE_DIRECT_FROM && Build.VERSION.SDK_INT >= 33 &&
            runCatching { manager.getCameraCharacteristics(TELE_ID) }.isSuccess) return TELE_ID
        return runCatching {
            val mine = manager.getCameraCharacteristics(id).physicalCameraIds
            val hidden = manager.getCameraCharacteristics(HIDDEN_BACK)
            val logical = hidden.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) == true
            if (logical && mine.isNotEmpty() && hidden.physicalCameraIds == mine) HIDDEN_BACK else id
        }.getOrDefault(id)
    }

    /**
     * Keep the telephoto on the telephoto: Xiaomi's camera sets these on camera 5 so a close or
     * dark subject does not swap the telephoto for a crop of the main camera (teleFallback).
     */
    @Volatile var noTeleFallback = true
    private val autoSession: Map<String, Any> = mapOf("com.xiaomi.teleFallback.isDisable" to 1.toByte())
    private val autoRequest: Map<String, Any> = mapOf("xiaomi.smoothTransition.disablefallback" to 1.toByte())
    fun autoSession(cameraId: String): Map<String, Any> = if (noTeleFallback && cameraId == HIDDEN_BACK) autoSession else emptyMap()
    fun autoRequest(cameraId: String): Map<String, Any> = if (noTeleFallback && cameraId == HIDDEN_BACK) autoRequest else emptyMap()

    /** The telephoto's lens position (Xiaomi's zoom ratio, 3.40 to 4.30), null where not reported. */
    fun teleRatio(vararg results: CaptureResult?): Float? =
        results.firstNotNullOfOrNull { r -> r?.let { runCatching { it.get(OPT_CURRENT) }.getOrNull() } }
            ?.takeIf { it in 3.0f..4.6f }

    /**
     * Focal length and f-number of the telephoto at lens position [ratio]. The HAL reports
     * 19.9 mm f/2.39 at every position; the frame measured 1.26x larger at 4.30 than at 3.40,
     * so the focal length scales with the ratio. The f-number follows Xiaomi's own camera
     * (2.39 at 3.40, 2.96 at 4.30).
     */
    fun teleOptics(ratio: Float): Pair<Float, Float> {
        val r = ratio.coerceIn(3.40f, 4.30f)
        return (TELE_FOCAL * r / 3.40f) to (2.39f + (2.96f - 2.39f) * (r - 3.40f) / 0.90f)
    }
    const val TELE_FOCAL = 19.9f

    /**
     * Camera 5's telephoto in bright light (a 14-bit sensor mode) fills the RAW_SENSOR buffer
     * with MIPI RAW14 (4 pixels in 7 bytes, rows 64-byte aligned) instead of one 16-bit value
     * a pixel: the last eighth of the buffer stays empty and the "pixels" run past the 10-bit
     * white level. Found on the phone 2026-12-01 by unpacking a kept DNG.
     */
    fun packedRaw14(image: android.media.Image): Boolean = packedBits(image) == 14

    /**
     * The bits a pixel when the RAW_SENSOR buffer holds MIPI-packed rows (10, 12 or 14), else
     * null. Packed rows fill bits/16 of the buffer and leave the rest zero; the "pixels" read
     * as 16-bit values run past any sensor's white level. Seen on camera 5: RAW14 (telephoto
     * in bright light), RAW10 (main camera with Qualcomm's in-sensor zoom session key).
     */
    fun packedBits(image: android.media.Image): Int? {
        if (image.format != android.graphics.ImageFormat.RAW_SENSOR) return null
        val plane = image.planes[0]
        val shorts = plane.buffer.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val w = image.width; val h = image.height; val stride = plane.rowStride / 2
        fun zeroRow(y: Int): Boolean { for (x in 0 until minOf(w, 256)) if (shorts.get(y * stride + x) != 0.toShort()) return false; return true }
        if (!zeroRow(h - 1)) return null
        var lo = 0; var hi = h - 1 // the first zero row (binary search: rows fill from the top)
        while (lo < hi) { val m = (lo + hi) / 2; if (zeroRow(m)) hi = m else lo = m + 1 }
        var high = 0
        for (x in 0 until minOf(w, 2048)) if ((shorts.get((lo / 3) * stride + x).toInt() and 0xFFFF) > 4095) high++
        if (high < 200) return null
        val bits = 16.0 * lo / h
        return listOf(10, 12, 14).minBy { abs(it - bits) }.takeIf { abs(it - bits) < 0.8 }
    }

    /**
     * A RAW_SENSOR frame the camera handed over before it was written through: its last row is
     * still zero but it is not a packed frame (packed rows fill exactly bits/16 of the buffer).
     * Seen on the telephoto in daylight (2026-12-05): 12 % of the rows, or almost none, held the
     * picture; developed, the rest came out flat grey.
     */
    fun incomplete(image: android.media.Image): Boolean {
        if (image.format != android.graphics.ImageFormat.RAW_SENSOR) return false
        val plane = image.planes[0]
        val shorts = plane.buffer.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val stride = plane.rowStride / 2
        val y = image.height - 1
        for (x in 0 until minOf(image.width, 256)) if (shorts.get(y * stride + x) != 0.toShort()) return false
        return packedBits(image) == null
    }

    /** MIPI RAW10/12/14 to RAW16 (one little-endian value a pixel, width*2 a row). */
    fun unpack(image: android.media.Image, bits: Int): java.nio.ByteBuffer {
        val w = image.width; val h = image.height
        val src = image.planes[0].buffer.duplicate()
        val rowBytes = w * bits / 8
        val packedStride = (rowBytes + 63) / 64 * 64
        val row = ByteArray(rowBytes)
        val outRow = ShortArray(w)
        val out = java.nio.ByteBuffer.allocateDirect(w * h * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val shorts = out.asShortBuffer()
        for (y in 0 until h) {
            src.position(y * packedStride)
            src.get(row, 0, row.size)
            var i = 0; var x = 0
            when (bits) {
                10 -> while (x < w) {
                    val lowBits = row[i + 4].toInt() and 255
                    for (k in 0..3) outRow[x + k] = (((row[i + k].toInt() and 255) shl 2) or ((lowBits shr (2 * k)) and 3)).toShort()
                    i += 5; x += 4
                }
                12 -> while (x < w) {
                    val b2 = row[i + 2].toInt() and 255
                    outRow[x] = (((row[i].toInt() and 255) shl 4) or (b2 and 0x0F)).toShort()
                    outRow[x + 1] = (((row[i + 1].toInt() and 255) shl 4) or (b2 shr 4)).toShort()
                    i += 3; x += 2
                }
                else -> while (x < w) {
                    val b0 = row[i].toInt() and 255; val b1 = row[i + 1].toInt() and 255
                    val b2 = row[i + 2].toInt() and 255; val b3 = row[i + 3].toInt() and 255
                    val b4 = row[i + 4].toInt() and 255; val b5 = row[i + 5].toInt() and 255; val b6 = row[i + 6].toInt() and 255
                    outRow[x] = ((b0 shl 6) or (b4 and 0x3F)).toShort()
                    outRow[x + 1] = ((b1 shl 6) or (b4 shr 6) or ((b5 and 0x0F) shl 2)).toShort()
                    outRow[x + 2] = ((b2 shl 6) or (b5 shr 4) or ((b6 and 0x03) shl 4)).toShort()
                    outRow[x + 3] = ((b3 shl 6) or (b6 shr 2)).toShort()
                    i += 7; x += 4
                }
            }
            shorts.put(outRow)
        }
        out.rewind()
        return out
    }

    /** Black and white levels of a [bits]-bit RAW (this sensor's black is 64 at 10 bits). */
    fun levels(bits: Int): Pair<Double, Long> = (64.0 * (1 shl (bits - 10))) to ((1L shl bits) - 1)

    /**
     * 14-bit values in an ordinary 16-bit RAW buffer (camera 5 in Xiaomi's photo mode 0x8001):
     * the image is fine, but the DNG's levels from the capture result say 10-bit (64, 1023).
     */
    /** The share of 4096 sampled RAW16 values under [value] (a 14-bit frame has almost none under its black 1024). */
    fun belowShare(image: android.media.Image, value: Int): Float {
        if (image.format != android.graphics.ImageFormat.RAW_SENSOR) return 1f
        val plane = image.planes[0]
        val shorts = plane.buffer.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        var low = 0
        for (k in 0 until 4096) {
            val y = (k * 7919L % image.height).toInt(); val x = (k * 104729L % image.width).toInt()
            if ((shorts.get(y * plane.rowStride / 2 + x).toInt() and 0xFFFF) < value) low++
        }
        return low / 4096f
    }

    fun wide14(image: android.media.Image): Boolean {
        if (image.format != android.graphics.ImageFormat.RAW_SENSOR) return false
        val plane = image.planes[0]
        val shorts = plane.buffer.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        var high = 0; var over = 0
        for (k in 0 until 4096) {
            val y = (k * 7919L % image.height).toInt(); val x = (k * 104729L % image.width).toInt()
            val v = shorts.get(y * plane.rowStride / 2 + x).toInt() and 0xFFFF
            if (v > 1100) high++
            if (v > 16383) over++
        }
        return high > 400 && over == 0
    }

    /**
     * A DNG of a [w]x[h] RAW16 image ([data], little-endian, rows of w) through DngCreator, which
     * takes only the pixel-array size ([paW]x[paH]) and (on HyperOS) writes compressed tiles.
     * It writes one at that size from zeros (all its metadata, the image tiny); the real image
     * goes after it, uncompressed, and a new IFD 0 replaces the old: the tile tags swapped for one
     * strip, no compression, the size tags (ImageWidth/Length, ActiveArea, DefaultCropSize) w x h.
     */
    fun writeDngSized(creator: android.hardware.camera2.DngCreator, out: java.io.OutputStream,
                      data: java.nio.ByteBuffer, w: Int, h: Int, paW: Int, paH: Int,
                      patch: (java.io.OutputStream) -> java.io.OutputStream = { it }) {
        val bos = java.io.ByteArrayOutputStream(4 * 1024 * 1024)
        // the tags are corrected here, while they still sit at the front of the file
        patch(bos).use { creator.writeByteBuffer(it, android.util.Size(paW, paH), java.nio.ByteBuffer.wrap(ByteArray(paW * paH * 2)), 0) }
        val d = bos.toByteArray()
        val little = d[0] == 'I'.code.toByte()
        fun u16(o: Int) = if (little) (d[o].toInt() and 255) or ((d[o + 1].toInt() and 255) shl 8) else ((d[o].toInt() and 255) shl 8) or (d[o + 1].toInt() and 255)
        fun u32(o: Int): Long = if (little) (u16(o).toLong() or (u16(o + 2).toLong() shl 16)) else ((u16(o).toLong() shl 16) or u16(o + 2).toLong())
        fun b16(v: Int) = if (little) byteArrayOf(v.toByte(), (v shr 8).toByte()) else byteArrayOf((v shr 8).toByte(), v.toByte())
        fun b32(v: Long) = if (little) byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
            else byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
        fun p16(o: Int, v: Int) { b16(v).copyInto(d, o) }
        fun p32(o: Int, v: Long) { b32(v).copyInto(d, o) }
        // a SHORT/LONG/RATIONAL value of an entry, inline or at its offset (in the old bytes)
        class Entry(val tag: Int, val type: Int, val count: Long, val value: ByteArray, val at: Int)
        fun base(e: Entry): Int {
            val size = when (e.type) { 3 -> 2; 4 -> 4; 5 -> 8; else -> 1 } * e.count
            return if (size <= 4) e.at + 8 else u32(e.at + 8).toInt()
        }
        fun get(e: Entry, k: Int): Double = when (e.type) {
            3 -> u16(base(e) + 2 * k).toDouble(); 4 -> u32(base(e) + 4 * k).toDouble()
            5 -> u32(base(e) + 8 * k).toDouble() / maxOf(1L, u32(base(e) + 8 * k + 4)); else -> 0.0 }
        fun put(e: Entry, k: Int, v: Double) { when (e.type) {
            3 -> p16(base(e) + 2 * k, v.roundToInt()); 4 -> p32(base(e) + 4 * k, Math.round(v))
            5 -> { p32(base(e) + 8 * k, Math.round(v * 1000)); p32(base(e) + 8 * k + 4, 1000) } } }
        val ifd = u32(4).toInt()
        val n = u16(ifd)
        val entries = (0 until n).map { i -> val at = ifd + 2 + 12 * i
            Entry(u16(at), u16(at + 2), u32(at + 4), d.copyOfRange(at + 8, at + 12), at) }
        val next = u32(ifd + 2 + 12 * n)
        // values that live in the old bytes: changed there (ActiveArea, DefaultCropSize)
        for (e in entries) when (e.tag) {
            50829 -> { put(e, 0, 0.0); put(e, 1, 0.0); put(e, 2, h.toDouble()); put(e, 3, w.toDouble()) }
            50720 -> { put(e, 0, get(e, 0) * w / paW); put(e, 1, get(e, 1) * h / paH) }
        }
        val dataAt = (d.size + 1) / 2 * 2
        val bytes = w.toLong() * h * 2
        val ifdAt = dataAt + bytes
        fun inline32(v: Long) = b32(v)
        fun inline16(v: Int) = b16(v) + byteArrayOf(0, 0)
        val kept = entries.filter { it.tag !in setOf(256, 257, 259, 273, 278, 279, 322, 323, 324, 325) }
            .map { Triple(it.tag, it, null as ByteArray?) }
        val added = listOf(
            Triple(256, null, b16(4) + b32(1) + inline32(w.toLong())),
            Triple(257, null, b16(4) + b32(1) + inline32(h.toLong())),
            Triple(259, null, b16(3) + b32(1) + inline16(1)),
            Triple(273, null, b16(4) + b32(1) + inline32(dataAt.toLong())),
            Triple(278, null, b16(4) + b32(1) + inline32(h.toLong())),
            Triple(279, null, b16(4) + b32(1) + inline32(bytes)),
        )
        val all = (kept + added).sortedBy { it.first }
        val table = java.io.ByteArrayOutputStream(2 + 12 * all.size + 4)
        table.write(b16(all.size))
        for ((tag, e, body) in all) {
            table.write(b16(tag))
            if (body != null) table.write(body) else { table.write(b16(e!!.type)); table.write(b32(e.count)); table.write(e.value) }
        }
        table.write(b32(next))
        // the header's IFD 0: the new one, after the image
        p32(4, ifdAt)
        out.write(d)
        if (dataAt > d.size) out.write(0)
        val src = data.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN)
        src.position(0); src.limit(bytes.toInt())
        val chunk = ByteArray(256 * 1024)
        while (src.hasRemaining()) { val k = minOf(chunk.size, src.remaining()); src.get(chunk, 0, k); out.write(chunk, 0, k) }
        out.write(table.toByteArray())
        Log.i(TAG, "DNG ${w}x$h written over DngCreator's ${paW}x$paH (${entries.size} tags kept, ${d.size} bytes of it)")
    }

    /** The developed photo at most 12.6 MP: scaled to 4096 on its long side (35 mm from the 50 MP crop). */
    fun fit12(b: Bitmap): Bitmap {
        val long = maxOf(b.width, b.height)
        if (b.width.toLong() * b.height <= 12_700_000L || long <= 4096) return b
        val s = 4096f / long
        return Bitmap.createScaledBitmap(b, (b.width * s).roundToInt(), (b.height * s).roundToInt(), true)
    }

    const val RAW14_BLACK = 1024.0
    const val RAW14_WHITE = 16383L

    /**
     * An output stream that rewrites the DNG's FocalLength, FNumber and ApertureValue (in IFD 0,
     * its sub-IFDs and the EXIF IFD) as it passes: DngCreator copies them from the capture
     * result, which has the telephoto's wide end at every zoom. The tags sit in the first
     * part of the file, which is held back until patched.
     */
    class DngOptics(private val out: java.io.OutputStream, private val focal: Float?, private val fNumber: Float?,
                    private val black: Double? = null, private val white: Long? = null,
                    private val lensWhite: LensWhite? = null,
                    /** The image is the middle of the frame: its share of the width, and its size (see [cropShading]). */
                    private val crop: Float = 1f, private val cropW: Int = 0, private val cropH: Int = 0,
                    /** The NoiseProfile times this: the camera gives the binned pixels' for a full-size frame. */
                    private val noise: Double = 1.0) : java.io.OutputStream() {
        private val head = java.io.ByteArrayOutputStream(HEAD)
        private var passed = false

        override fun write(b: Int) { if (passed) out.write(b) else { head.write(b); if (head.size() >= HEAD) pass() } }
        override fun write(b: ByteArray, off: Int, len: Int) {
            if (passed) return out.write(b, off, len)
            val room = HEAD - head.size()
            head.write(b, off, minOf(room, len))
            if (head.size() >= HEAD) { pass(); if (len > room) out.write(b, off + room, len - room) }
        }
        override fun flush() { if (passed) out.flush() }
        override fun close() { if (!passed) pass(); out.flush() }

        private fun pass() {
            val bytes = head.toByteArray()
            runCatching { patch(bytes) }.onFailure { Log.w(TAG, "DNG optics patch", it) }
            out.write(bytes)
            passed = true
        }

        private fun patch(d: ByteArray) {
            val little = d[0] == 'I'.code.toByte()
            fun u16(o: Int) = if (little) (d[o].toInt() and 255) or ((d[o + 1].toInt() and 255) shl 8)
                else ((d[o].toInt() and 255) shl 8) or (d[o + 1].toInt() and 255)
            fun u32(o: Int): Long = if (little) (u16(o).toLong() or (u16(o + 2).toLong() shl 16)) else ((u16(o).toLong() shl 16) or u16(o + 2).toLong())
            fun put32(o: Int, v: Long) {
                val b = if (little) intArrayOf(0, 8, 16, 24) else intArrayOf(24, 16, 8, 0)
                for (i in 0..3) d[o + i] = (v shr b[i]).toByte()
            }
            fun rational(o: Int, v: Double) { if (o + 8 <= d.size) { put32(o, Math.round(v * 1000)); put32(o + 4, 1000) } }
            fun put16(o: Int, v: Int) { if (little) { d[o] = v.toByte(); d[o + 1] = (v shr 8).toByte() } else { d[o] = (v shr 8).toByte(); d[o + 1] = v.toByte() } }
            fun s32(o: Int) = u32(o).toInt()
            val seen = HashSet<Long>()
            var patched = 0
            // for the white: where AsShotNeutral sits, the forward matrices and their illuminants
            var neutralAt = -1
            val forward = HashMap<Int, DoubleArray>()
            val illuminant = HashMap<Int, Int>()
            fun ifd(at: Long) {
                if (at <= 0 || at + 2 > d.size || !seen.add(at)) return
                val n = u16(at.toInt())
                for (i in 0 until n) {
                    val e = at.toInt() + 2 + 12 * i
                    if (e + 12 > d.size) return
                    val tag = u16(e); val type = u16(e + 2); val count = u32(e + 4)
                    when (tag) {
                        0x920A -> if (type == 5 && focal != null) { rational(u32(e + 8).toInt(), focal.toDouble()); patched++ }
                        0x829D -> if (type == 5 && fNumber != null) { rational(u32(e + 8).toInt(), fNumber.toDouble()); patched++ }
                        0x9202 -> if (type == 5 && fNumber != null) rational(u32(e + 8).toInt(), 2 * Math.log(fNumber.toDouble()) / Math.log(2.0))
                        // BlackLevel: rationals, shorts or longs, inline when they fit in 4 bytes
                        50714 -> if (black != null) {
                            val size = when (type) { 5 -> 8; 4 -> 4; 3 -> 2; else -> 0 } * count.toInt()
                            val at = if (size <= 4) e + 8 else u32(e + 8).toInt()
                            for (k in 0 until count.toInt()) when (type) {
                                5 -> rational(at + 8 * k, black)
                                4 -> if (at + 4 * k + 4 <= d.size) put32(at + 4 * k, Math.round(black))
                                3 -> if (at + 2 * k + 2 <= d.size) put16(at + 2 * k, Math.round(black).toInt())
                            }
                            patched++
                        }
                        50717 -> if (white != null && count == 1L) { when (type) { 4 -> put32(e + 8, white); 3 -> put16(e + 8, white.toInt()) }; patched++ }
                        51009 -> if (crop < 0.999f && u32(e + 8) + count <= d.size) {
                            if (cropShading(d, u32(e + 8).toInt(), count.toInt(), crop, cropW, cropH)) patched++
                        }
                        51041 -> if (noise != 1.0 && type == 12 && u32(e + 8) + 8 * count <= d.size) {
                            val order = if (little) java.nio.ByteOrder.LITTLE_ENDIAN else java.nio.ByteOrder.BIG_ENDIAN
                            val b = java.nio.ByteBuffer.wrap(d).order(order)
                            for (k in 0 until count.toInt()) { val o = u32(e + 8).toInt() + 8 * k; b.putDouble(o, b.getDouble(o) * noise) }
                            patched++
                        }
                        50728 -> if (type == 5 && count == 3L) neutralAt = u32(e + 8).toInt()
                        50964, 50965 -> if (type == 10 && count == 9L) {
                            val at = u32(e + 8).toInt()
                            if (at + 72 <= d.size) forward[tag] = DoubleArray(9) { k -> s32(at + 8 * k).toDouble() / s32(at + 8 * k + 4) }
                        }
                        50778, 50779 -> if (type == 3 && count == 1L) illuminant[tag] = u16(e + 8)
                        0x8769 -> ifd(u32(e + 8))
                        0x014A -> if (count == 1L) ifd(u32(e + 8)) else for (k in 0 until count.toInt()) {
                            val p = u32(e + 8).toInt() + 4 * k; if (p + 4 <= d.size) ifd(u32(p))
                        }
                    }
                }
            }
            ifd(u32(4))
            // the forward matrix the develop uses (engine/src/dng.cpp): D65's if it is the first, else the second
            if (lensWhite != null && neutralAt > 0 && neutralAt + 24 <= d.size) {
                val use2 = illuminant[50778] != 21 && 50779 in illuminant
                val fm = forward[if (use2) 50965 else 50964] ?: forward[if (use2) 50964 else 50965]
                val n = DoubleArray(3) { k -> u32(neutralAt + 8 * k).toDouble() / u32(neutralAt + 8 * k + 4) }
                val m = fm?.let { matchNeutral(n, it, lensWhite) }
                if (m != null) {
                    for (k in 0..2) { put32(neutralAt + 8 * k, Math.round(m.first[k] * 1_000_000)); put32(neutralAt + 8 * k + 4, 1_000_000) }
                    patched++
                }
                Log.i(TAG, "DNG white: neutral %s -> %s (t %.2f)".format(java.util.Locale.US,
                    n.joinToString(" ") { "%.4f".format(java.util.Locale.US, it) },
                    m?.first?.joinToString(" ") { "%.4f".format(java.util.Locale.US, it) } ?: "unchanged", m?.second ?: -1.0))
            }
            Log.i(TAG, "DNG patch: focal %s f/%s black %s white %s (%d tags)".format(java.util.Locale.US, focal, fNumber, black, white, patched))
        }

        private companion object { const val HEAD = 256 * 1024 }
    }

    /**
     * The lens shading map of a DNG whose image is the middle [share] of the frame. The camera gives
     * the map for the whole sensor, its corners 5x on the main lens; left as it is it was laid over the
     * crop, and the corners of every 35 and 46 mm photo came out far too bright (a blue sky turned
     * white there; found 2026-12-14). Each GainMap opcode in [d] at [at] is read again at the points the
     * crop covers, in place (OpcodeList data is big-endian). False when there was none to change.
     */
    fun cropShading(d: ByteArray, at: Int, size: Int, share: Float, w: Int, h: Int): Boolean {
        val b = java.nio.ByteBuffer.wrap(d).order(java.nio.ByteOrder.BIG_ENDIAN)
        var p = at + 4
        var done = 0
        repeat(b.getInt(at).coerceIn(0, 64)) {
            if (p + 16 > at + size) return@repeat
            val id = b.getInt(p); val bytes = b.getInt(p + 12); val q = p + 16
            p = q + bytes
            if (id != 9 || bytes < 76 || p > at + size) return@repeat
            val mv = b.getInt(q + 32); val mh = b.getInt(q + 36); val planes = b.getInt(q + 72)
            val sv = b.getDouble(q + 40); val sh = b.getDouble(q + 48); val ov = b.getDouble(q + 56); val oh = b.getDouble(q + 64)
            if (mv < 2 || mh < 2 || planes != 1 || sv <= 0 || sh <= 0 || 76 + 4L * mv * mh > bytes) return@repeat
            val old = FloatArray(mv * mh) { k -> b.getFloat(q + 76 + 4 * k) }
            for (v in 0 until mv) for (u in 0 until mh) {
                val y = ((0.5 + (ov + v * sv - 0.5) * share - ov) / sv).coerceIn(0.0, mv - 1.0)
                val x = ((0.5 + (oh + u * sh - 0.5) * share - oh) / sh).coerceIn(0.0, mh - 1.0)
                val y0 = y.toInt().coerceAtMost(mv - 2); val x0 = x.toInt().coerceAtMost(mh - 2)
                val fy = (y - y0).toFloat(); val fx = (x - x0).toFloat()
                val top = old[y0 * mh + x0] * (1 - fx) + old[y0 * mh + x0 + 1] * fx
                val bottom = old[(y0 + 1) * mh + x0] * (1 - fx) + old[(y0 + 1) * mh + x0 + 1] * fx
                b.putFloat(q + 76 + 4 * (v * mh + u), top * (1 - fy) + bottom * fy)
            }
            // the area it covers: the image as it is now
            if (w > 0 && h > 0) { b.putInt(q + 8, h); b.putInt(q + 12, w) }
            done++
        }
        Log.i(TAG, "DNG shading map: $done planes read again for the middle %.3f".format(java.util.Locale.US, share))
        return done > 0
    }

    /** Vendor keys set on every request (testing what Xiaomi's camera sets): name to Float, Int, Byte or ByteArray. */
    val vendor = java.util.concurrent.ConcurrentHashMap<String, Any>()

    /** Vendor keys given as session parameters when the session is made (and on every request). */
    val sessionVendor = java.util.concurrent.ConcurrentHashMap<String, Any>()

    fun applyVendor(b: android.hardware.camera2.CaptureRequest.Builder, map: Map<String, Any> = vendor) {
        for ((k, v) in map) runCatching {
            when (v) {
                is Float -> b.set(android.hardware.camera2.CaptureRequest.Key(k, Float::class.javaObjectType), v)
                is Int -> b.set(android.hardware.camera2.CaptureRequest.Key(k, Int::class.javaObjectType), v)
                is Byte -> b.set(android.hardware.camera2.CaptureRequest.Key(k, Byte::class.javaObjectType), v)
                is Long -> b.set(android.hardware.camera2.CaptureRequest.Key(k, Long::class.javaObjectType), v)
                is ByteArray -> b.set(android.hardware.camera2.CaptureRequest.Key(k, ByteArray::class.java), v)
            }
        }.onFailure { Log.w(TAG, "vendor key $k", it) }
    }

    private val OPT_CURRENT = CaptureResult.Key("com.xiaomi.optical.zoom.opticalZoomCurrentRatio", Float::class.javaObjectType)
    private val OPT_TARGET = CaptureResult.Key("com.xiaomi.optical.zoom.opticalZoomTargetRatio", Float::class.javaObjectType)
    private val OPT_STATE = CaptureResult.Key("com.xiaomi.optical.zoom.opticalZoomState", Int::class.javaObjectType)

    /** Session type, which the camera HAL receives as its operating mode (0: regular). */
    @Volatile var opMode = 0

    /** RAW stream size forced over adb (--es rawsize 8192x6144; "auto" clears). */
    @Volatile var rawOverride: android.util.Size? = null

    /** Try a stream set the camera would not say yes or no to (isSessionConfigurationSupported null). */
    @Volatile var trustUnknown = false
    /** The physical lens every stream is locked to (no automatic switching); null: the camera chooses. */
    @Volatile var pinned: String? = null

    /**
     * The zoom ring. [onTurn] gets the zoom factor of each step (above 1 zooms in) on the main
     * thread; false from [start] when this phone has no such sensor.
     */
    class Ring(context: Context, private val onTurn: (Float) -> Unit) : SensorEventListener {
        private val manager = context.getSystemService(SensorManager::class.java)
        private val main = Handler(Looper.getMainLooper())
        private var last = Float.NaN
        val sensor: Sensor? = manager?.getSensorList(Sensor.TYPE_ALL)?.let { all ->
            all.firstOrNull { it.stringType == RING_SENSOR && !it.isWakeUpSensor } ?: all.firstOrNull { it.stringType == RING_SENSOR }
        }

        fun start(): Boolean {
            val s = sensor ?: return false
            last = Float.NaN
            val ok = manager.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME)
            Log.i(TAG, "ring sensor ${s.name} (${s.stringType}) registered: $ok")
            return ok
        }

        fun stop() = manager?.unregisterListener(this)

        override fun onSensorChanged(event: SensorEvent) {
            // values[0] counts one turn and drops back to about 0 when the ring stops (read as a
            // turn back, it sent the zoom home after every pause); values[2] is the ring's
            // position, continuous across pauses (about 16 a degree; values[4] is degrees mod 360)
            val count = event.values.getOrNull(2) ?: event.values.getOrNull(0) ?: return
            val before = last
            last = count
            if (before.isNaN()) return
            val delta = count - before
            // a jump far beyond a quick turn: the count was reset, not turned
            if (delta == 0f || abs(delta) > 4000f) return
            if (probe) Log.d(TAG, "ring %+.0f (count %.0f, v %s)".format(java.util.Locale.US, delta, count,
                event.values.take(6).joinToString(" ") { "%.0f".format(java.util.Locale.US, it) }))
            val sign = if (reversed) -1f else 1f
            val factor = Math.pow(2.0, (sign * delta / countsPerDoubling).toDouble()).toFloat()
            main.post { onTurn(factor) }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    /**
     * Debug control over adb, for testing on the phone without touching it:
     *   adb shell am broadcast -a org.photoall.film.x17u.DEBUG --ef zoom 3.4
     *   adb shell am broadcast -a org.photoall.film.x17u.DEBUG --ez shoot true
     *   adb shell am broadcast -a org.photoall.film.x17u.DEBUG --ez probe true
     *   adb shell am broadcast -a org.photoall.film.x17u.DEBUG --ef ring 1.25   (one ring step)
     *   adb shell am broadcast -a org.photoall.film.x17u.DEBUG --ef counts 900 --ez reversed false
     *   adb shell am broadcast -a org.photoall.film.x17u.DEBUG --ez multi false --ez cropped false  (then rebinds)
     *   adb shell am broadcast -a org.photoall.film.x17u.DEBUG --es pin 4      (lock to lens 4; "auto" unlocks; rebinds)
     *   adb shell am broadcast -a org.photoall.film.x17u.DEBUG --ef focal 26.5 (LENS_FOCAL_LENGTH; 0 clears)
     */
    class Debug(private val context: Context, private val handle: (Intent) -> Unit) : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            if (intent.hasExtra("probe")) probe = intent.getBooleanExtra("probe", false)
            if (intent.hasExtra("counts")) countsPerDoubling = intent.getFloatExtra("counts", countsPerDoubling).coerceAtLeast(10f)
            if (intent.hasExtra("reversed")) reversed = intent.getBooleanExtra("reversed", reversed)
            if (intent.hasExtra("multi")) multiRaw = intent.getBooleanExtra("multi", multiRaw)
            if (intent.hasExtra("cropped")) croppedRaw = intent.getBooleanExtra("cropped", croppedRaw)
            if (intent.hasExtra("opmode")) opMode = intent.getIntExtra("opmode", 0)
            if (intent.hasExtra("pmode")) probeMode = intent.getIntExtra("pmode", 0)
            if (intent.hasExtra("premo")) probeRemosaic = intent.getIntExtra("premo", 1)
            if (intent.hasExtra("pbinned")) probeBinned = intent.getBooleanExtra("pbinned", false)
            if (intent.hasExtra("fullres")) fullRes = intent.getBooleanExtra("fullres", false)
            if (intent.hasExtra("xmsizes")) xiaomiSizes = intent.getBooleanExtra("xmsizes", false)
            if (intent.hasExtra("zslring")) forceRing = intent.getBooleanExtra("zslring", false)
            if (intent.hasExtra("blob")) blobRaw = intent.getBooleanExtra("blob", false)
            if (intent.hasExtra("isz")) isz(intent.getBooleanExtra("isz", false))
            if (intent.hasExtra("noraw")) noRaw = intent.getBooleanExtra("noraw", false)
            if (intent.hasExtra("cropzoom")) cropZoom = intent.getFloatExtra("cropzoom", 0f).takeIf { it >= 1f }
            if (intent.hasExtra("keepdng")) keepDng = intent.getBooleanExtra("keepdng", false)
            if (intent.hasExtra("lensmatch")) lensMatch = intent.getBooleanExtra("lensmatch", false)
            if (intent.hasExtra("frontraw")) frontRaw = intent.getBooleanExtra("frontraw", true)
            if (intent.hasExtra("frontfull")) frontFull = intent.getBooleanExtra("frontfull", true)
            if (intent.hasExtra("telemode")) teleFullMode = intent.getIntExtra("telemode", 1)
            if (intent.hasExtra("teleremo")) teleRemosaic = intent.getIntExtra("teleremo", -1).takeIf { it >= 0 }
            if (intent.hasExtra("teleburst")) teleBurst = intent.getIntExtra("teleburst", 6).coerceIn(1, 8)
            if (intent.hasExtra("teledirect")) teleDirect = intent.getBooleanExtra("teledirect", true)
            if (intent.hasExtra("cam5")) hiddenBack = intent.getBooleanExtra("cam5", true)
            if (intent.hasExtra("fallback")) noTeleFallback = !intent.getBooleanExtra("fallback", false)
            if (intent.hasExtra("rawsize")) rawOverride = intent.getStringExtra("rawsize")?.split('x')
                ?.mapNotNull { it.trim().toIntOrNull() }?.takeIf { it.size == 2 }?.let { android.util.Size(it[0], it[1]) }
            if (intent.hasExtra("trust")) trustUnknown = intent.getBooleanExtra("trust", false)
            if (intent.hasExtra("insensor")) insensorKeys = intent.getBooleanExtra("insensor", false)
            if (intent.hasExtra("openid")) forceId = intent.getStringExtra("openid")?.trim()?.takeIf { it.isNotEmpty() && it != "auto" }
            if (intent.getBooleanExtra("vclear", false)) vendor.clear()
            intent.getStringExtra("vdel")?.let { vendor.remove(it) }
            intent.getStringExtra("vkey")?.let { k ->
                when {
                    intent.hasExtra("vf") -> vendor[k] = intent.getFloatExtra("vf", 0f)
                    intent.hasExtra("vi") -> vendor[k] = intent.getIntExtra("vi", 0)
                    intent.hasExtra("vb") -> vendor[k] = intent.getIntExtra("vb", 0).toByte()
                    intent.hasExtra("vl") -> vendor[k] = intent.getLongExtra("vl", 0L)
                }
            }
            if (intent.hasExtra("vkey") || intent.hasExtra("vdel") || intent.hasExtra("vclear")) Log.i(TAG, "vendor keys: $vendor")
            // session parameters: --es skey <name> with --es sstr <text> (bytes, 0-terminated), --ei si, --ef sf, --ei sb, --el sl
            if (intent.getBooleanExtra("sclear", false)) sessionVendor.clear()
            intent.getStringExtra("sdel")?.let { sessionVendor.remove(it) }
            intent.getStringExtra("skey")?.let { k ->
                when {
                    intent.hasExtra("sstr") -> sessionVendor[k] = (intent.getStringExtra("sstr") ?: "").toByteArray() + byteArrayOf(0)
                    intent.hasExtra("si") -> sessionVendor[k] = intent.getIntExtra("si", 0)
                    intent.hasExtra("sf") -> sessionVendor[k] = intent.getFloatExtra("sf", 0f)
                    intent.hasExtra("sb") -> sessionVendor[k] = intent.getIntExtra("sb", 0).toByte()
                    intent.hasExtra("sl") -> sessionVendor[k] = intent.getLongExtra("sl", 0L)
                }
            }
            if (intent.hasExtra("skey") || intent.hasExtra("sdel") || intent.hasExtra("sclear"))
                Log.i(TAG, "session keys: ${sessionVendor.mapValues { (_, v) -> if (v is ByteArray) String(v).trimEnd('\u0000') else v }}")
            if (intent.hasExtra("pin")) pinned = intent.getStringExtra("pin")?.trim()?.takeIf { it.isNotEmpty() && it != "auto" }
            Log.i(TAG, "debug ${intent.extras?.keySet()?.joinToString { "$it=${intent.extras?.get(it)}" }}")
            handle(intent)
        }

        fun register() {
            val filter = IntentFilter(DEBUG_ACTION)
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(this, filter, Context.RECEIVER_EXPORTED)
            else @Suppress("UnspecifiedRegisterReceiverFlag") context.registerReceiver(this, filter)
        }

        fun unregister() = runCatching { context.unregisterReceiver(this) }
    }

    private val MODE_NOW = CaptureResult.Key("org.codeaurora.qcamera3.sensor_meta_data.current_mode", Int::class.javaObjectType)
    /** The sensor mode a frame was read in (the index in the camera's SensorModeTable), where it is reported. */
    fun sensorMode(result: CaptureResult): Int? = runCatching { result.get(MODE_NOW) }.getOrNull()
    /** The full-size mode of a camera's stills. */
    fun fullMode(cameraId: String): Int = if (cameraId == TELE_ID) teleFullMode else 0

    /** One line of what the camera did with the zoom: the lens, its focal length and the crops. */
    fun probeLine(zoom: Float, result: TotalCaptureResult): String {
        val active = if (Build.VERSION.SDK_INT >= 29) result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) else null
        val physical = if (Build.VERSION.SDK_INT >= 31 && active != null) result.physicalCameraTotalResults[active] else null
        val focal = "${(physical ?: result).get(CaptureResult.LENS_FOCAL_LENGTH)} f/${(physical ?: result).get(CaptureResult.LENS_APERTURE)}" +
            " fd ${(physical ?: result).get(CaptureResult.LENS_FOCUS_DISTANCE)} af ${result.get(CaptureResult.CONTROL_AF_STATE)} lensState ${(physical ?: result).get(CaptureResult.LENS_STATE)} iso ${(physical ?: result).get(CaptureResult.SENSOR_SENSITIVITY)}"
        val physCrop = if (Build.VERSION.SDK_INT >= 33) result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_SENSOR_CROP_REGION) else null
        val rawCrop = if (Build.VERSION.SDK_INT >= 34) (physical?.get(CaptureResult.SCALER_RAW_CROP_REGION) ?: result.get(CaptureResult.SCALER_RAW_CROP_REGION)) else null
        val ratio = if (Build.VERSION.SDK_INT >= 30) result.get(CaptureResult.CONTROL_ZOOM_RATIO) else null
        val opt = runCatching { "opt %s→%s st %s".format(java.util.Locale.US, (physical ?: result).get(OPT_CURRENT) ?: result.get(OPT_CURRENT),
            (physical ?: result).get(OPT_TARGET) ?: result.get(OPT_TARGET), (physical ?: result).get(OPT_STATE) ?: result.get(OPT_STATE)) }.getOrDefault("opt ?")
        val mode = sensorMode(result)
        return "mode $mode zoom req %.3f res %s | lens %s focal %s | %s | physCrop %s | rawCrop %s | crop %s".format(java.util.Locale.US,
            zoom, ratio, active, focal, opt, physCrop?.flattenToString(), rawCrop?.flattenToString(),
            result.get(CaptureResult.SCALER_CROP_REGION)?.flattenToString())
    }

    /**
     * How much of a RAW frame the viewfinder showed, as a share of its width (1 = all of it),
     * from where the camera says it cropped the lens in use for the other outputs, against
     * where the RAW was read from (the whole sensor, or the in-sensor zoom's region).
     */
    fun viewShare(result: TotalCaptureResult, rawSource: String?, logical: CameraCharacteristics,
                  physicalChars: (String) -> CameraCharacteristics?): Float {
        val physical = if (Build.VERSION.SDK_INT >= 31 && rawSource != null) result.physicalCameraTotalResults[rawSource] else null
        val active = if (Build.VERSION.SDK_INT >= 29) result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) else null
        val chars = rawSource?.let(physicalChars) ?: logical
        val array = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return 1f
        val rawRegion: Rect = (if (Build.VERSION.SDK_INT >= 34)
            physical?.get(CaptureResult.SCALER_RAW_CROP_REGION) ?: result.get(CaptureResult.SCALER_RAW_CROP_REGION) else null)
            ?.takeIf { it.width() > 0 } ?: Rect(0, 0, array.width(), array.height())
        // the view's crop on the RAW's own lens (the camera's crop is only that when the lens matches)
        val physCrop = if (Build.VERSION.SDK_INT >= 33 && (rawSource == null || rawSource == active))
            result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_SENSOR_CROP_REGION)?.takeIf { it.width() > 0 } else null
        if (physCrop != null) {
            // The 17 Ultra gives this crop in the full-resolution grid of its quad-Bayer sensors
            // (8192 wide at 1x on a 4096-wide active array): the grid is the active array times
            // 1, 2 or 4, the smallest that holds the crop's right edge (a centred crop's right
            // edge lies past the middle of its grid).
            var k = 1
            while (k < 8 && physCrop.right > array.width() * k * 1.01f) k *= 2
            return (physCrop.width().toFloat() / (k * rawRegion.width())).coerceIn(0.05f, 1f)
        }
        val view = if (rawSource == null) result.get(CaptureResult.SCALER_CROP_REGION) ?: return 1f else return 1f
        return (view.width().toFloat() / rawRegion.width()).coerceIn(0.05f, 1f)
    }

    /** The middle [share] of [bitmap] (the same share of width and height), or the bitmap itself. */
    fun cropCentre(bitmap: Bitmap, share: Float): Bitmap {
        if (share >= 0.97f) return bitmap
        val w = (bitmap.width * share).roundToInt().coerceIn(1, bitmap.width)
        val h = (bitmap.height * share).roundToInt().coerceIn(1, bitmap.height)
        val out = Bitmap.createBitmap(bitmap, (bitmap.width - w) / 2, (bitmap.height - h) / 2, w, h)
        if (out !== bitmap) bitmap.recycle()
        return out
    }
}
