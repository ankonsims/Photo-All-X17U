package org.photoall.film.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ExifInterface
import android.hardware.camera2.params.MultiResolutionStreamInfo
import android.media.Image
import android.media.ImageReader
import android.hardware.camera2.MultiResolutionImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import org.photoall.film.engine.NativeDng
import java.util.concurrent.Executor
import kotlin.math.abs

/**
 * Zero-shutter-lag RAW bursts, the way HDR+ captures: a Camera2 session streams the
 * viewfinder, a small YUV stream for the meter and full-size RAW frames, keeping the
 * last [RING] RAW frames in memory. The shutter takes the frames already captured (no
 * lag, no files in between) and, for a bracket, one longer frame right after. The
 * sensor runs [FilmExposure.under] stops under the meter so the frames keep their
 * highlights; the viewfinder and the meter show it brighter by the same amount.
 */
class ZslCamera(
    context: Context,
    val cameraId: String,
    val characteristics: CameraCharacteristics,
    private val exposure: FilmExposure,
    private val meter: PreviewMeter,
    /** A failure, and whether it is the lens refusing these streams (true) or a passing one. */
    private val onError: (String, Boolean) -> Unit,
    /**
     * RAW on demand: the repeating request feeds only the viewfinder and the meter, and a
     * shot is one STILL_CAPTURE request for a RAW frame. For a single RAW on a camera that
     * cannot stream full-size RAW at the preview rate (a MediaTek HAL fails the device,
     * error 4, when RAW is in the repeating request).
     */
    val onDemand: Boolean = false,
    /**
     * X17U: every stream pinned to this physical lens of the logical camera (its own frames,
     * whatever the zoom, the light or the distance), instead of the camera switching lenses.
     */
    val pinned: String? = null,
    /** X17U: the camera the lens buttons belong to (0) when another is opened for it (2 or 5). */
    private val buttonId: String? = null,
) {
    /**
     * A burst: one DNG per frame in native memory (newest = reference first; the caller
     * releases them) and their exposures.
     */
    class Shot(val dngs: List<NativeDng>, val exposures: FloatArray, val reference: TotalCaptureResult,
               val long: Boolean,
               /** The physical lens the reference RAW came from (multi-resolution RAW), if known. */
               val source: String? = null,
               /** Share of the RAW's width the viewfinder showed (the zoom on that lens); 1 = all. */
               val viewShare: Float = 1f,
               /** The reference frame's own result: the physical lens's, else the logical camera's. */
               val sourceResult: android.hardware.camera2.CaptureResult = reference,
               /** The RAW was read from a part of the sensor (in-sensor zoom, CROPPED_RAW). */
               val rawCropped: Boolean = false) {
        fun release() = dngs.forEach { it.release() }
    }

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val keptDir: java.io.File? = context.getExternalFilesDir(null) // X17U: DNGs kept for testing
    /** The id the lens buttons know this session by. */
    val uiId: String get() = buttonId ?: cameraId
    // X17U (testing): a BLOB stream the size of the sensor readout, as Xiaomi's photo mode takes
    // its RAW (4096x3072, 1.5 bytes a pixel); whatever comes is saved as it is
    private val blobWanted = X17u.blobRaw
    private val blobReader: ImageReader? by lazy { if (!blobWanted) null else
        ImageReader.newInstance(4096, 3072, ImageFormat.JPEG, 3).apply {
            setOnImageAvailableListener({ r ->
                val img = runCatching { r.acquireNextImage() }.getOrNull() ?: return@setOnImageAvailableListener
                try {
                    val buf = img.planes[0].buffer
                    val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
                    var last = bytes.size - 1
                    while (last > 0 && bytes[last] == 0.toByte()) last--
                    val file = java.io.File(keptDir, "x17u_blob_${img.timestamp}.bin")
                    file.writeBytes(bytes)
                    Log.i(X17u.TAG, "BLOB frame ${bytes.size} bytes, data to ${last + 1}, head %02x %02x %02x %02x -> ${file.path}".format(
                        bytes[0], bytes[1], bytes[2], bytes[3]))
                } finally { img.close() }
            }, handler)
        } }
    // X17U (testing): the full-size RAW output (Rawr's recipe, see X17u.fullRes)
    private val teleAlone = cameraId == X17u.TELE_ID
    private val fullWanted = X17u.fullRes && Build.VERSION.SDK_INT >= 33 && (cameraId == X17u.MAIN_ID || teleAlone || (cameraId == X17u.FRONT_ID && X17u.frontFull))
    /** The zoom as this camera counts it: the app's is against the main lens, camera 4's against 3.2x. */
    private fun ownZoom(z: Float) = if (teleAlone) z / X17u.TELE_BASE else z
    /** The zoom range in the app's terms. Camera 4 on its own: from 75 mm (camera 5 takes over there) to 400. */
    val zoomRange: Pair<Float, Float>? get() = if (teleAlone) 3.4f to 17.2f else
        if (Build.VERSION.SDK_INT >= 30) characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { it.lower to it.upper } else null
    // on a logical camera (5), the main camera (2) is the lens of the full-size output
    private val fullPhysical: String? = if (pinned == null && Build.VERSION.SDK_INT >= 28 &&
        characteristics.physicalCameraIds.contains(X17u.MAIN_ID)) X17u.MAIN_ID else null
    val fullSize: Size get() = (fullPhysical?.let { physicalCharacteristics(it) } ?: streamChars)
        .get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)!!.let { Size(it.width * 2, it.height * 2) }
    @Volatile private var fullResult: TotalCaptureResult? = null
    @Volatile private var fullImage: android.media.Image? = null
    private val fullReader: ImageReader? by lazy { if (!fullWanted) null else
        ImageReader.newInstance(fullSize.width, fullSize.height, ImageFormat.RAW_SENSOR, if (teleAlone) 9 else 2, X17u.FULL_USAGE).apply {
            setOnImageAvailableListener({ r ->
                val img = runCatching { r.acquireNextImage() }.getOrNull() ?: return@setOnImageAvailableListener
                Log.i(X17u.TAG, "full frame mode ${X17u.probeMode} remosaic ${X17u.probeRemosaic}: ${X17u.imageStats(img)}")
                if (fullStill && pending != null && burstWanted > 1) { burst.addLast(img); takeBurst(false) }
                else if (fullStill && pending != null && stillImage == null) { stillImage = img; takeStill() }
                else { fullImage?.close(); fullImage = img; writeFull() }
            }, handler)
        } }

    /** One full-size still (testing): RAW to the full-size output and the YUV, the still keys on. */
    fun fullShot() = handler.post {
        val camera = device; val s = session; val r = fullReader
        if (camera == null || s == null || (r == null && !X17u.probeBinned)) { Log.w(X17u.TAG, "full shot: not ready (reader $r)"); return@post }
        try {
            val b = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            if (X17u.probeBinned) { b.addTarget(rawSurface); X17u.statsNext = 1 } else b.addTarget(r!!.surface)
            if (metering) b.addTarget(yuvReader!!.surface)
            settings(b)
            b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_OFF)
            runCatching { b.set(X17u.CURRENT_MODE, X17u.probeMode) }
            runCatching { b.set(X17u.REMOSAIC, X17u.probeRemosaic.toByte()) }
            fullResult = null
            s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, q: CaptureRequest, result: TotalCaptureResult) {
                    Log.i(X17u.TAG, "full shot result: ${X17u.probeLine(zoom, result)}")
                    fullResult = result; writeFull()
                }
                override fun onCaptureFailed(s: CameraCaptureSession, q: CaptureRequest, f: android.hardware.camera2.CaptureFailure) {
                    Log.w(X17u.TAG, "full shot failed: reason ${f.reason}")
                }
            }, handler)
            Log.i(X17u.TAG, "full shot requested mode ${X17u.probeMode} remosaic ${X17u.probeRemosaic} ${if (X17u.probeBinned) "binned" else "full"}")
        } catch (e: Exception) { Log.w(X17u.TAG, "full shot", e) }
    }

    /** The middle [cw]x[ch] of a full-size frame, as RAW16 (rows of cw). */
    private fun middleCrop(img: Image, bits: Int?, cw: Int, ch: Int): java.nio.ByteBuffer {
        val w = img.width; val h = img.height
        val x0 = (w - cw) / 4 * 2; val y0 = (h - ch) / 4 * 2
        val out = java.nio.ByteBuffer.allocateDirect(cw * ch * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val row = ByteArray(cw * 2)
        if (bits != null) {
            val plain = X17u.unpack(img, bits)
            for (y in 0 until ch) { plain.position(((y0 + y) * w + x0) * 2); plain.get(row); out.put(row) }
        } else {
            val plane = img.planes[0]; val src = plane.buffer.duplicate()
            for (y in 0 until ch) { src.position((y0 + y) * plane.rowStride + x0 * 2); src.get(row); out.put(row) }
        }
        out.rewind()
        return out
    }

    /** The middle quarter of a full-size frame (the 2x crop), as RAW16 for DngCreator.writeByteBuffer. */
    private fun middleQuarter(img: Image, bits: Int?): java.nio.ByteBuffer {
        val w = img.width; val h = img.height
        val plain: java.nio.ByteBuffer = if (bits != null) X17u.unpack(img, bits) else null ?: run {
            val plane = img.planes[0]; val src = plane.buffer.duplicate()
            val cw = w / 2; val ch = h / 2; val x0 = (w - cw) / 4 * 2; val y0 = (h - ch) / 4 * 2
            val out = java.nio.ByteBuffer.allocateDirect(cw * ch * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val row = ByteArray(cw * 2)
            for (y in 0 until ch) { src.position((y0 + y) * plane.rowStride + x0 * 2); src.get(row); out.put(row) }
            out.rewind()
            return out
        }
        val cw = w / 2; val ch = h / 2; val x0 = (w - cw) / 4 * 2; val y0 = (h - ch) / 4 * 2
        val out = java.nio.ByteBuffer.allocateDirect(cw * ch * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val row = ByteArray(cw * 2); val src = plain.duplicate()
        for (y in 0 until ch) { src.position(((y0 + y) * w + x0) * 2); src.get(row); out.put(row) }
        out.rewind()
        return out
    }

    // Handler thread: when the full-size frame and its result are both in: unpack if packed, then
    // keep the plane (.raw16, little-endian) and a DNG of the middle quarter (the 2x crop)
    private fun writeFull() {
        val img = fullImage ?: return; val result = fullResult ?: return
        fullImage = null; fullResult = null
        try {
            val w = img.width; val h = img.height
            val bits = runCatching { X17u.packedBits(img) }.getOrNull()
            val plain: java.nio.ByteBuffer = if (bits != null) X17u.unpack(img, bits) else {
                val plane = img.planes[0]; val src = plane.buffer.duplicate()
                val out = java.nio.ByteBuffer.allocateDirect(w * h * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                val row = ByteArray(w * 2)
                for (y in 0 until h) { src.position(y * plane.rowStride); src.get(row); out.put(row) }
                out.rewind(); out
            }
            val shorts = plain.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            var min = 65535; var max = 0; var sum = 0L; var n = 0
            var k = 0
            while (k < w * h) { val v = shorts.get(k).toInt() and 0xFFFF; if (v < min) min = v; if (v > max) max = v; sum += v; n++; k += 997 }
            Log.i(X17u.TAG, "full frame data: packed ${bits ?: "no"}, min $min max $max mean ${sum / maxOf(1, n)}")
            val stamp = img.timestamp
            java.io.FileOutputStream(java.io.File(keptDir, "x17u_full_${w}x${h}_$stamp.raw16")).channel.use { it.write(plain.duplicate()) }
            // the middle quarter: the 2x crop, the size of the binned RAW (whose calibration it shares)
            val cw = w / 2; val ch = h / 2; val x0 = (w - cw) / 4 * 2; val y0 = (h - ch) / 4 * 2
            val crop = java.nio.ByteBuffer.allocateDirect(cw * ch * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val row = ByteArray(cw * 2); val src = plain.duplicate()
            for (y in 0 until ch) { src.position(((y0 + y) * w + x0) * 2); src.get(row); crop.put(row) }
            crop.rewind()
            val file = java.io.File(keptDir, "x17u_2x_${cw}x${ch}_$stamp.dng")
            val levels = bits?.let { X17u.levels(it) }
            java.io.FileOutputStream(file).use { o ->
                DngCreator(fullPhysical?.let { physicalCharacteristics(it) } ?: streamChars, fullPhysical?.let { id -> if (Build.VERSION.SDK_INT >= 31) result.physicalCameraTotalResults[id] else null } ?: result).use { c ->
                    if (levels == null) c.writeByteBuffer(o, Size(cw, ch), crop, 0)
                    else X17u.DngOptics(o, null, null, levels.first, levels.second).use { c.writeByteBuffer(it, Size(cw, ch), crop, 0) }
                }
            }
            Log.i(X17u.TAG, "full shot kept: ${file.path}")
        } catch (e: Exception) {
            Log.w(X17u.TAG, "full shot write", e)
        } finally { img.close() }
    }

    // X17U (testing): Xiaomi's small 408x306 stream with its vendor stream use case 524549
    private val tinyReader: ImageReader? by lazy { if (!(blobWanted && X17u.xiaomiSizes)) null else
        ImageReader.newInstance(408, 306, ImageFormat.YUV_420_888, 3).apply {
            setOnImageAvailableListener({ r -> runCatching { r.acquireNextImage()?.close() } }, handler)
        } }
    private val thread = HandlerThread("zsl").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }
    // DNGs of a burst are written on several threads at once.
    private val writers = java.util.concurrent.Executors.newFixedThreadPool(4)
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var rawReader: ImageReader? = null
    private var yuvReader: ImageReader? = null
    private var preview: Surface? = null
    @Volatile private var closed = false

    /**
     * Where the session is on its way up (open, configure, first frame): the report's
     * answer when a shot finds no session, and the last step written down at each change.
     */
    @Volatile var state = "等取景画面"
        private set
    private fun step(what: String) {
        state = what
        org.photoall.film.CrashReport.stage("Camera2：$what")
        Log.i(TAG, "state: $what")
    }
    private var firstFrame = false

    /**
     * The RAW size streamed: the largest up to ~26 MP. Some phones (quad-Bayer 50 MP
     * sensors, often MediaTek) list the full-resolution RAW here too; a ring of those is
     * gigabytes and gets the app killed, so the binned size is taken when there is one.
     */
    // the pinned lens's own characteristics: its RAW size and preview sizes
    private val pinnedChars: CameraCharacteristics? =
        pinned?.let { runCatching { (context.getSystemService(Context.CAMERA_SERVICE) as CameraManager).getCameraCharacteristics(it) }.getOrNull() }
    private val streamChars: CameraCharacteristics get() = pinnedChars ?: characteristics

    // X17U: a RAW size forced over adb (the full-size RAW Xiaomi lists only in its own table)
    private val rawForced: Size? = X17u.rawOverride
    val rawSize: Size = rawForced ?: (pinnedChars ?: characteristics).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        .getOutputSizes(ImageFormat.RAW_SENSOR).let { sizes ->
            sizes.filter { it.width.toLong() * it.height <= MAX_RAW_PIXELS }.maxByOrNull { it.width.toLong() * it.height }
                ?: sizes.minBy { it.width.toLong() * it.height }
        }

    /**
     * X17U: RAW from whichever lens the logical camera is on, at that lens's own size
     * (Android 12 multi-resolution output), when every lens lists RAW for it. Each frame
     * comes from one lens's reader, so it is known which lens took it. Null: one RAW stream.
     */
    private val multiInfo: Collection<MultiResolutionStreamInfo>? =
        if (Build.VERSION.SDK_INT >= 31 && X17u.multiRaw && pinned == null) runCatching {
            characteristics.get(CameraCharacteristics.SCALER_MULTI_RESOLUTION_STREAM_CONFIGURATION_MAP)
                ?.getOutputInfo(ImageFormat.RAW_SENSOR)
                ?.filter { it.width.toLong() * it.height <= MAX_RAW_PIXELS }
                ?.takeIf { it.size > 1 }
        }.getOrNull() else null
    private var multiReader: MultiResolutionImageReader? = null
    /** The session runs the multi-resolution RAW (decided when it is configured). */
    @Volatile var multiRaw = false
        private set
    /** The session's RAW stream asks for the in-sensor-zoom RAW (CROPPED_RAW). */
    @Volatile var croppedRaw = false
        private set
    // Handler thread: which lens each RAW frame came from, by sensor timestamp.
    private val sourceOf = LinkedHashMap<Long, String>()
    private val physicalChars = HashMap<String, CameraCharacteristics?>()
    fun physicalCharacteristics(id: String): CameraCharacteristics? =
        synchronized(physicalChars) { physicalChars.getOrPut(id) { runCatching { manager.getCameraCharacteristics(id) }.getOrNull() } }

    private val croppedListed: Boolean = Build.VERSION.SDK_INT >= 34 &&
        characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_STREAM_USE_CASES)
            ?.contains(CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_CROPPED_RAW.toLong()) == true

    /** The surface RAW requests go to. */
    private val rawSurface: Surface get() = if (multiRaw) multiReader!!.surface else rawReader!!.surface

    /** Frames the ring keeps: [RING], fewer when the frames are large (about 600 MB of buffers at most). */
    val keep: Int = if (rawForced != null) 1 else run {
        val bytes = rawSize.width.toLong() * rawSize.height * 2
        ((600_000_000L / bytes - 4) / 2).toInt().coerceIn(2, RING)
    }

    // Handler thread only: the last frames, kept in the reader's own (native) buffers,
    // newest last; the results by sensor timestamp.
    private val ring = ArrayDeque<Image>()
    private val results = LinkedHashMap<Long, TotalCaptureResult>()
    private var longWanted: Long = -1   // sensor timestamp of the long frame being waited for
    private var longFrame: Image? = null

    /** The lens the logical camera says it is using now (LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID), if it says. */
    @Volatile var activePhysical: String? = null
        private set

    /** Zoom ratio (CONTROL_ZOOM_RATIO) and the tap-to-focus area. */
    @Volatile var zoom = 1f
        private set
    @Volatile var focusArea: MeteringRectangle? = null
    // AF-L: hold the focus found (AF_MODE_AUTO, no new trigger) instead of continuous AF.
    @Volatile private var focusLocked = false
    // Handler thread: a tap's AF scan being watched, and what to tell when it settles.
    private var focusDone: ((Boolean?) -> Unit)? = null
    private var focusDeadline = 0L
    private var focusStart = 0L

    /** Viewfinder buffer size (4:3, at most 1920 wide). */
    // X17U (testing): Xiaomi's photo-mode sizes (preview and analysis 1440x1080) when --ez xmsizes true
    val previewSize: Size = if (X17u.xiaomiSizes) Size(1440, 1080) else streamChars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        .getOutputSizes(SurfaceTexture::class.java)
        .filter { abs(it.width * 3 - it.height * 4) < 8 && it.width <= 1920 }
        .maxByOrNull { it.width } ?: Size(1440, 1080)

    @SuppressLint("MissingPermission")
    fun open(viewfinder: Surface) {
        preview = viewfinder
        // The ring, the frames of a burst being written out and a few for the camera.
        rawReader = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, if (onDemand || rawForced != null) 3 else 2 * keep + 4).apply {
            setOnImageAvailableListener({ onRaw(it) }, handler)
        }
        // one reader per lens; only the lens in use fills its own
        if (Build.VERSION.SDK_INT >= 31) multiInfo?.let { info ->
            multiReader = runCatching {
                MultiResolutionImageReader(info, ImageFormat.RAW_SENSOR, if (onDemand) 3 else keep + 4).apply {
                    setOnImageAvailableListener({ onRaw(it) }, executor)
                }
            }.onFailure { Log.w(TAG, "multi-resolution RAW reader", it) }.getOrNull()
        }
        yuvReader = (if (X17u.xiaomiSizes) ImageReader.newInstance(1440, 1080, ImageFormat.YUV_420_888, 3) else ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 3)).apply {
            setOnImageAvailableListener({ r -> r.acquireLatestImage()?.use { meter.analyzeYuv(it) } }, handler)
        }
        exposure.onSettings = { handler.post { repeat() } }
        step("正在打开相机 $cameraId")
        // a session that never comes up says where it stopped, instead of waiting forever
        handler.postDelayed({
            if (!closed && session == null) onError("Camera2 会话 12 秒没建好，停在：$state", false)
        }, 12000)
        openDevice(0)
    }

    /**
     * Opens the camera; one still held by the previous user (CameraX closes it a moment after
     * it is unbound: a Xiaomi with a Snapdragon 765G answered ERROR_CAMERA_IN_USE or
     * ERROR_MAX_CAMERAS_IN_USE) is asked again a little later, a few times, before it fails.
     */
    @SuppressLint("MissingPermission")
    private fun openDevice(attempt: Int) {
        if (closed) return
        try {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (closed) return camera.close()
                    step("相机已打开，配置会话")
                    device = camera
                    // a camera HAL may refuse the streams by throwing rather than by
                    // onConfigureFailed; thrown here (a camera thread) it would end the app
                    try {
                        configure(camera)
                    } catch (e: Exception) {
                        Log.w(TAG, "configure", e)
                        if (!closed) onError("这颗镜头不能同时连续输出 RAW 和预览：${e.message}", true)
                    }
                }
                override fun onDisconnected(camera: CameraDevice) {
                    step("相机被断开（别的应用或系统占用）"); camera.close(); device = null
                    // said, so the screen connects again instead of a dark viewfinder
                    if (!closed) onError("相机被断开：被占用", false)
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    step("相机报错 $error")
                    camera.close()
                    device = null
                    if (closed) return
                    val busy = error == ERROR_CAMERA_IN_USE || error == ERROR_MAX_CAMERAS_IN_USE
                    if (busy && attempt < RETRIES.size) {
                        step("相机还被占用（$error），${RETRIES[attempt]} ms 后重试第 ${attempt + 1} 次")
                        handler.postDelayed({ openDevice(attempt + 1) }, RETRIES[attempt])
                    } else onError("相机打开失败（$error${if (busy) "：被占用" else ""}）", false)
                }
            }, handler)
        } catch (e: Exception) {
            onError("相机打开失败：${e.message}", false)
        }
    }

    /** False when the meter's stream was left out (the camera would not take all three). */
    var metering = true
        private set

    /** Called (camera thread) when the session came up without the meter's stream. */
    @Volatile var onLean: (() -> Unit)? = null

    private fun configure(camera: CameraDevice) {
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (closed) return s.close()
                step("会话已配置${if (metering) "" else "（无测光流）"}，开始预览")
                session = s
                repeat()
                if (!metering) onLean?.invoke()
            }
            override fun onConfigureFailed(s: CameraCaptureSession) {
                step("会话配置失败")
                if (!closed) onError("这颗镜头不能同时输出 RAW 和预览", true)
            }
        }
        fun rawOutputs(multi: Boolean, cropped: Boolean): List<OutputConfiguration> {
            val raws = if (multi && Build.VERSION.SDK_INT >= 31) OutputConfiguration.createInstancesForMultiResolutionOutput(multiReader!!).toList()
                else listOf(OutputConfiguration(rawReader!!.surface))
            if (cropped && Build.VERSION.SDK_INT >= 34)
                raws.forEach { it.streamUseCase = CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_CROPPED_RAW.toLong() }
            return raws
        }
        // X17U: the session type is handed to the HAL as its operating mode (Xiaomi's camera uses
        // vendor modes such as 0x9008 Professional, 0x9004 SuperHD; plain apps get 0, "Thirdparty")
        fun config(withMeter: Boolean, multi: Boolean = multiRaw, cropped: Boolean = croppedRaw) = SessionConfiguration(X17u.opMode,
            (listOfNotNull(preview!!, yuvReader!!.surface.takeIf { withMeter }).map { OutputConfiguration(it) } + (if (X17u.noRaw) emptyList() else rawOutputs(multi, cropped)) + listOfNotNull(blobReader?.surface?.let { OutputConfiguration(it) }, tinyReader?.surface?.let { OutputConfiguration(it).apply { if (Build.VERSION.SDK_INT >= 33) runCatching { streamUseCase = 524549L } } }, fullReader?.surface?.let { OutputConfiguration(it).apply { if (Build.VERSION.SDK_INT >= 33) streamUseCase = X17u.FULL_USE_CASE; fullPhysical?.let { id -> setPhysicalCameraId(id) } } }))
                .onEach { o -> pinned?.let { o.setPhysicalCameraId(it) } }, // X17U: the lens locked
            executor, callback)
        // ask first (Android 12+): a set of streams the camera cannot run is changed before it is
        // tried, rather than left to a HAL that may never answer
        fun supported(c: SessionConfiguration): Boolean? =
            if (Build.VERSION.SDK_INT >= 31) runCatching { camera.isSessionConfigurationSupported(c) }.getOrNull() else null
        // X17U: RAW from every lens and the in-sensor zoom first, stepping down to one plain RAW stream
        val ladder = listOf(true to true, true to false, false to true, false to false)
            .filter { (m, c) -> (!m || multiReader != null) && (!c || (croppedListed && X17u.croppedRaw)) }
        val pick = ladder.firstOrNull { (m, c) ->
            val ok = runCatching { supported(config(true, m, c)) }.getOrElse { Log.w(TAG, "config m=$m c=$c", it); false }
            Log.i(X17u.TAG, "session opMode=0x${Integer.toHexString(X17u.opMode)} multiRaw=$m croppedRaw=$c supported=$ok")
            ok == true || (ok == null && X17u.trustUnknown)
        } ?: (false to false)
        multiRaw = pick.first
        croppedRaw = pick.second
        step("RAW：${if (multiRaw) "跟随镜头（${multiInfo?.joinToString { "${it.physicalCameraId} ${it.width}x${it.height}" }}）" else "单路 $rawSize"}" +
            (if (croppedRaw) " · 传感器内裁切" else "") + (pinned?.let { " · 锁定物理镜头 $it" } ?: ""))
        var chosen = config(true)
        // X17U: vendor session parameters (the in-sensor zoom switches, Xiaomi's session keys)
        fun withSessionParams(c: SessionConfiguration): SessionConfiguration {
            val auto = X17u.autoSession(cameraId)
            if (!(croppedRaw && X17u.insensorKeys) && X17u.sessionVendor.isEmpty() && auto.isEmpty()) return c
            runCatching {
                val p = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                if (croppedRaw && X17u.insensorKeys) { p.set(X17u.INSENSOR_ZOOM, 1); p.set(X17u.INSENSOR_SNAPSHOT, 1) }
                X17u.applyVendor(p, auto)
                X17u.applyVendor(p, X17u.sessionVendor)
                c.sessionParameters = p.build()
                Log.i(X17u.TAG, "session parameters: insensor=${croppedRaw && X17u.insensorKeys} auto=${auto.keys} vendor=${X17u.sessionVendor.keys}")
            }.onFailure { Log.w(X17u.TAG, "session parameters", it) }
            return c
        }
        chosen = withSessionParams(chosen)
        val all = supported(chosen)
        if (all == false) {
            val lean = config(false)
            val two = supported(lean)
            step("预览+测光+RAW 不支持，预览+RAW ${when (two) { true -> "支持"; false -> "也不支持"; null -> "未知" }}")
            if (two != false) { chosen = withSessionParams(lean); metering = false }
        } else step("会话组合：预览 ${previewSize} + 测光 + RAW $rawSize（${if (all == true) "支持" else "系统未答"}）")
        camera.createCaptureSession(chosen)
    }

    // Diagnosis: frame cadence and how often the repeating request was restarted.
    private var lastFrame = 0L
    private var frameCount = 0
    private var gaps = 0
    private var restarts = 0
    private var statsSince = 0L
    private var lastProbe = 0L
    @Volatile private var lastPreview: TotalCaptureResult? = null

    private val resultCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            exposure.captureCallback.onCaptureCompleted(s, request, result)
            if (!firstFrame) { firstFrame = true; step("预览已出帧") }
            val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            if (lastFrame > 0 && ts - lastFrame > 50_000_000L) gaps++
            lastFrame = ts
            frameCount++
            val now = android.os.SystemClock.uptimeMillis()
            if (statsSince == 0L) statsSince = now
            if (now - statsSince >= 5000) {
                Log.i(TAG, "%.1f fps, %d gaps over 50 ms, %d restarts in %.1f s, zoom %.2f, active lens %s".format(java.util.Locale.US,
                    frameCount * 1000.0 / (now - statsSince), gaps, restarts, (now - statsSince) / 1000.0, zoom, activePhysical))
                statsSince = now; frameCount = 0; gaps = 0; restarts = 0
            }
            results[ts] = result
            if (Build.VERSION.SDK_INT >= 29) result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)?.let { activePhysical = it }
            // X17U: the last preview frame's result: its crop says what the viewfinder shows (a
            // still's result on the 17 Ultra's telephoto gives the crop as if the lens were 1x)
            if (request.tag != STILL_TAG && request.tag != LONG_TAG) { lastPreview = result; watchMode(result) }
            if (X17u.probe && (now - lastProbe >= 300 || request.tag == STILL_TAG)) {
                lastProbe = now
                Log.i(X17u.TAG, (if (request.tag == STILL_TAG) "STILL " else "") + X17u.probeLine(zoom, result))
            }
            while (results.size > 3 * keep) results.remove(results.keys.first())
            if (request.tag == STILL_TAG) stillResult = ts
            if (request.tag == LONG_TAG) longWanted = ts
            takeLong()
            takeStill()
            takeBurst(false)
            watchFocus(result)
        }
        override fun onCaptureFailed(s: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
            if (request.tag == LONG_TAG) longWanted = 0 // give up on it
            if (request.tag == STILL_TAG) {
                Log.w(TAG, "still RAW failed: reason ${failure.reason}")
                stillFailed("拍摄请求失败（原因 ${failure.reason}）")
            }
        }
        override fun onCaptureStarted(s: CameraCaptureSession, request: CaptureRequest, timestamp: Long, frameNumber: Long) {
            if (request.tag == STILL_TAG) stillStarted?.invoke()
        }
    }

    /**
     * After a full-size still the sensor stays in its full-size mode, viewfinder and all, until another
     * mode is asked for. Autofocus reads wrong there (the telephoto settled at 0.36 dioptres on a subject
     * at 0.22 and called it focused: every shot after the first was blurred; 2026-12-14), and its gain ends
     * two stops early. So the viewfinder's own mode is asked for again until a frame reports it.
     */
    private var viewMode: Int? = null    // the mode the viewfinder ran in before the still
    private var askMode: Int? = null     // asked for on the repeating request until it is back
    private var askedSince = 0L

    // Handler thread, for each viewfinder frame.
    private fun watchMode(result: TotalCaptureResult) {
        if (fullReader == null) return
        val mode = X17u.sensorMode(result) ?: return
        val wanted = askMode
        if (wanted == null) { if (mode != X17u.fullMode(cameraId)) viewMode = mode; return }
        val waited = android.os.SystemClock.uptimeMillis() - askedSince
        if (mode == wanted || waited > 3000) {
            Log.i(X17u.TAG, "sensor mode $mode after the still (asked $wanted, $waited ms)")
            askMode = null
            repeat()
        }
    }

    private fun leaveFullMode() {
        askMode = viewMode ?: return
        askedSince = android.os.SystemClock.uptimeMillis()
        repeat()
    }

    // Handler thread: (re)start the repeating request with the current settings.
    private fun repeat() {
        val camera = device ?: return
        val s = session ?: return
        try {
            val b = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(preview!!)
            if (metering) b.addTarget(yuvReader!!.surface)
            if (!onDemand && !X17u.noRaw) b.addTarget(rawSurface)
            settings(b)
            askMode?.let { m -> runCatching { b.set(X17u.CURRENT_MODE, m) } }
            s.setRepeatingRequest(b.build(), resultCallback, handler)
            restarts++
        } catch (e: Exception) {
            Log.w(TAG, "repeat", e)
        }
    }

    private fun settings(b: CaptureRequest.Builder) {
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AF_MODE,
            if (focusLocked) CaptureRequest.CONTROL_AF_MODE_AUTO else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        focusArea?.let { b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(it)) }
        if (Build.VERSION.SDK_INT >= 30) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, ownZoom(zoom))
        if (teleAlone) X17u.holdTeleEnd(b)
        // X17U (testing): Xiaomi's photo-mode zoom: ratio 1, a crop region and its own zoom key
        X17u.cropZoom?.let { z ->
            if (Build.VERSION.SDK_INT >= 30) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, 1f)
            streamChars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.let { a ->
                val w = (a.width() / z).toInt(); val h = (a.height() / z).toInt()
                b.set(CaptureRequest.SCALER_CROP_REGION, android.graphics.Rect((a.width() - w) / 2, (a.height() - h) / 2, (a.width() + w) / 2, (a.height() + h) / 2))
            }
            runCatching { b.set(X17u.USER_ZOOM, z) }
        }
        // RAW frames for the merge: no noise reduction or sharpening they would not show anyway.
        b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
        exposure.fill(b) // exposure, white balance, tone curve, manual focus
        // X17U comparison: both shots of a pair at one lens position
        focusHold?.let {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, it)
        }
        // X17U: a focal length asked of the lens (a test of the telephoto's optical zoom)
        focalLength?.let { b.set(CaptureRequest.LENS_FOCAL_LENGTH, it) }
        X17u.applyVendor(b, X17u.autoSession(cameraId))
        X17u.applyVendor(b, X17u.autoRequest(cameraId))
        X17u.applyVendor(b)
        X17u.applyVendor(b, X17u.sessionVendor)
        if (croppedRaw && X17u.insensorKeys) runCatching { b.set(X17u.INSENSOR_ZOOM, 1); b.set(X17u.INSENSOR_SNAPSHOT, 1) }
        // X17U: where the RAW may be read from the middle of the sensor (in-sensor zoom), no
        // shading map: it is the whole sensor's and would brighten the crop's corners
        if (croppedRaw && insensorLikely(zoom))
            b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_OFF)
    }

    /**
     * Focus at [area] (sensor coordinates): one AF scan there, then continuous AF around
     * it, or with [lock] the focus held. [done] gets whether it focused (null: no answer).
     */
    fun focus(area: MeteringRectangle?, lock: Boolean, done: (Boolean?) -> Unit) {
        focusArea = area
        handler.post {
            focusLocked = false
            focusDone?.invoke(null)
            focusDone = { ok ->
                focusLocked = lock
                repeat() // continuous AF again, or AUTO holding the lens
                done(ok)
            }
            focusStart = android.os.SystemClock.uptimeMillis()
            focusDeadline = focusStart + 2500
            val camera = device ?: return@post
            val s = session ?: return@post
            try {
                val b = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                b.addTarget(preview!!)
                settings(b)
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                s.capture(b.build(), null, handler)
                // The repeating request keeps AUTO (no trigger) until the scan settles.
                val r = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                r.addTarget(preview!!)
                r.addTarget(yuvReader!!.surface)
                r.addTarget(rawSurface)
                settings(r)
                r.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                s.setRepeatingRequest(r.build(), resultCallback, handler)
            } catch (e: Exception) {
                Log.w(TAG, "focus", e)
                focusDone?.let { focusDone = null; it(null) }
            }
        }
    }

    /** Back to continuous AF (a focus mode change). */
    fun unlockFocus() {
        handler.post {
            focusLocked = false
            focusDone = null
            repeat()
        }
    }

    // Handler thread: a tap's AF scan settled (locked: in focus or not), or timed out.
    private fun watchFocus(result: TotalCaptureResult) {
        val done = focusDone ?: return
        // A lock left from the last tap may still be reported for a frame or two.
        if (android.os.SystemClock.uptimeMillis() - focusStart < 150) return
        val state = result.get(CaptureResult.CONTROL_AF_STATE)
        val ok = when (state) {
            CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> true
            CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> false
            else -> if (android.os.SystemClock.uptimeMillis() > focusDeadline) null else return
        }
        focusDone = null
        done(ok)
    }

    fun zoomTo(ratio: Float) {
        zoom = ratio
        handler.post { repeat() }
    }

    /** X17U comparison: the lens held at this focus distance (diopters), autofocus off; null: autofocus. */
    @Volatile var focusHold: Float? = null
        set(value) { field = value; handler.post { repeat() } }

    /** X17U: LENS_FOCAL_LENGTH for every request (null: the camera's own). */
    @Volatile var focalLength: Float? = null
        set(value) { field = value; handler.post { repeat() } }

    /**
     * Where the camera may read the RAW from the middle of the sensor (in-sensor zoom): about
     * 2x on the lens in use (main from 1.9x; telephoto, whose 1x is about 3.3x, from 6.3x).
     * The probe's rawCrop shows where it really does.
     */
    private fun insensorLikely(z: Float) = z in 1.9f..3.2f || z >= 6.3f

    // Handler thread: every new RAW frame joins the ring; the oldest goes back to the camera.
    private var rawLogged = 0
    private fun onRaw(reader: ImageReader) {
        val source = if (multiRaw && Build.VERSION.SDK_INT >= 31)
            runCatching { multiReader?.getStreamInfoForImageReader(reader)?.physicalCameraId }.getOrNull() else null
        while (true) {
            val image = try {
                reader.acquireNextImage()
            } catch (e: IllegalStateException) {
                null // all buffers held (a burst being written): the rest waits a moment
            } ?: return
            if (rawForced != null && rawLogged++ < 3) Log.i(X17u.TAG, "forced RAW frame ${image.width}x${image.height} ts ${image.timestamp}")
            if (X17u.statsNext > 0) { X17u.statsNext--; Log.i(X17u.TAG, "binned frame mode ${X17u.probeMode} remosaic ${X17u.probeRemosaic}: ${X17u.imageStats(image)}")
                if (X17u.keepDng) runCatching {
                    val pl = image.planes[0]; val src = pl.buffer.duplicate(); val row = ByteArray(image.width * 2)
                    java.io.FileOutputStream(java.io.File(keptDir, "x17u_mode${X17u.probeMode}_${image.width}x${image.height}.raw16")).use { o ->
                        for (y in 0 until image.height) { src.position(y * pl.rowStride); src.get(row); o.write(row) } }
                } }
            if (source != null) {
                sourceOf[image.timestamp] = source
                while (sourceOf.size > 4 * RING) sourceOf.remove(sourceOf.keys.first())
            }
            if (onDemand) {
                if (pending != null && stillImage == null) { stillImage = image; takeStill() } else image.close()
                continue
            }
            if (pending != null && image.timestamp == longWanted) {
                longFrame = image
                takeLong()
                continue
            }
            ring.addLast(image)
            while (ring.size > keep) ring.removeFirst().close()
        }
    }

    private var pending: ((Shot?) -> Unit)? = null
    private var pendingTaken: (() -> Unit)? = null
    private var pendingFrames: List<Image> = emptyList()
    private var pendingOrientation = 0

    /**
     * The burst: the [frames] newest ring frames (the newest is the reference) plus, when
     * [long] is given, one frame at that exposure taken now. [done] runs on the handler
     * thread with DNGs written in memory, or null if the frames were not there.
     */
    /** On demand: when the still's exposure starts, and what failed when it does not come. */
    @Volatile var stillStarted: (() -> Unit)? = null
    @Volatile var stillError: String? = null
    private var stillImage: Image? = null
    /** The still waited for is the full-size one (X17U). */
    @Volatile private var fullStill = false
    private var stillResult = -1L

    // Handler thread: a burst of full-size stills (200 mm), the first the reference. Done with all of
    // them in, or with what there is when [late].
    private val burst = ArrayDeque<Image>()
    private var burstWanted = 1
    private fun takeBurst(late: Boolean) {
        if (pending == null || burstWanted <= 1) return
        val ready = burst.filter { results[it.timestamp] != null }
        if (ready.size < burstWanted && !(late && ready.isNotEmpty())) return
        burst.filter { it !in ready }.forEach { it.close() }
        burst.clear()
        Log.i(X17u.TAG, "burst: ${ready.size} of $burstWanted full-size frames")
        burstWanted = 1
        pendingFrames = ready
        finish(null)
    }

    // Handler thread: the still's frame and its result both in: the shot.
    private fun takeStill() {
        if ((!onDemand && !fullStill) || pending == null || burstWanted > 1) return
        val image = stillImage ?: return
        // on demand the RAW stream is fed by the still request alone: its result is this
        // frame's even where the timestamps differ (a HAL that stamps them apart)
        val result = results[image.timestamp] ?: results[stillResult] ?: return
        results[image.timestamp] = result
        stillImage = null
        pendingFrames = listOf(image)
        finish(null)
    }

    /** The last still was never answered (not refused): the caller steps down. */
    @Volatile var stillTimedOut = false

    private fun stillFailed(why: String, timeout: Boolean = false) {
        val done = pending ?: return
        pending = null
        if (fullStill) leaveFullMode()
        burst.forEach { it.close() }; burst.clear(); burstWanted = 1
        stillError = why
        stillTimedOut = timeout
        stillImage?.close(); stillImage = null
        done(null)
    }

    /** On demand: one STILL_CAPTURE request for a RAW frame, at the exposure the meter holds. */
    private fun shootStill(orientationDegrees: Int, taken: () -> Unit, done: (Shot?) -> Unit) {
        handler.post {
            val camera = device
            val s = session
            if (camera == null || s == null) { stillError = "相机还没准备好（停在：$state）"; return@post done(null) }
            pendingTaken = taken
            pendingOrientation = orientationDegrees
            pending = done
            stillError = null
            stillTimedOut = false
            stillResult = -1L
            stillImage?.close(); stillImage = null
            try {
                val b = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                // X17U: at 2x and above on the main camera, the full-size (50 MP) RAW, of which
                // the middle quarter is the 2x frame at full resolution (Rawr's recipe)
                fullStill = fullFor(shotZoom)
                if (fullStill) {
                    b.addTarget(fullReader!!.surface)
                    if (metering) b.addTarget(yuvReader!!.surface)
                } else {
                    b.addTarget(preview!!)
                    if (!X17u.noRaw) b.addTarget(rawSurface)
                }
                blobReader?.let { b.addTarget(it.surface) }
                settings(b)
                if (Build.VERSION.SDK_INT >= 30 && X17u.cropZoom == null) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, ownZoom(shotZoom))
                if (!fullStill && X17u.dcgFor(exposure.live?.iso) && cameraId == X17u.MAIN_ID && !X17u.noRaw) {
                    // the main camera's 14-bit dual-gain binned mode for this frame only
                    runCatching { b.set(X17u.CURRENT_MODE, X17u.DCG_MODE) }
                    runCatching { b.set(X17u.REMOSAIC, 0.toByte()) }
                }
                if (fullStill) {
                    // the lens held where the viewfinder has it focused: autofocus goes on reading in the
                    // full-size mode and moved it during the exposure
                    if (focusHold == null && exposure.focusDiopters == null) lastPreview?.let { p ->
                        val at = p.get(CaptureResult.LENS_FOCUS_DISTANCE)
                        val af = p.get(CaptureResult.CONTROL_AF_STATE)
                        if (at != null && at > 0f && (af == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED || af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED)) {
                            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, at)
                        }
                    }
                    // (the shading map is the whole sensor's, asked for or not: cut to the crop in the DNG, X17u.cropShading)
                    if (teleAlone) {
                        runCatching { b.set(X17u.CURRENT_MODE, X17u.teleFullMode) }
                        X17u.teleRemosaic?.let { r -> runCatching { b.set(X17u.REMOSAIC, r.toByte()) } }
                    } else {
                        runCatching { b.set(X17u.CURRENT_MODE, 0) }
                        runCatching { b.set(X17u.REMOSAIC, 1.toByte()) }
                    }
                }
                b.setTag(STILL_TAG)
                burst.forEach { it.close() }; burst.clear()
                burstWanted = if (fullStill && teleAlone) X17u.teleBurst else 1
                val ms = (exposure.live?.timeNs ?: 50_000_000L) / 1_000_000
                if (burstWanted > 1) {
                    // one exposure for all of them: the merge wants equal frames
                    val live = exposure.live
                    if (live != null && exposure.held == null && exposure.manual == null) {
                        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, live.timeNs)
                        b.set(CaptureRequest.SENSOR_SENSITIVITY, live.iso)
                    }
                    val one = b.build()
                    s.captureBurst(List(burstWanted) { one }, resultCallback, handler)
                    handler.postDelayed({ if (pending === done) takeBurst(true) }, 1500 + burstWanted * (100 + ms))
                } else s.capture(b.build(), resultCallback, handler)
                handler.postDelayed({ if (pending === done) stillFailed("相机 ${5000 + 3 * ms} ms 内没有交回 RAW", timeout = true) }, 5000 + 3 * ms)
            } catch (e: Exception) {
                Log.w(TAG, "still RAW", e)
                stillFailed("拍摄请求被拒绝：${e.message}")
            }
        }
    }

    /**
     * The zoom the button was pressed at: the still is asked for and cut by it, wherever the ring
     * has gone by the time the frame is in (2026-12-13: a binned 23 mm frame was cut as a 46 mm one).
     */
    @Volatile private var shotZoom = 1f

    /**
     * The full-size still for this zoom: not where the meter asks for far more gain than its sensor
     * mode has (it tops out early and the rest is digital): there the binned frame's larger pixels win.
     */
    private fun fullFor(z: Float): Boolean = fullReader != null && z >= X17u.FULL_MIN_ZOOM &&
        (exposure.live?.iso ?: 0) <= X17u.fullMaxIso(cameraId)

    fun shoot(frames: Int, long: Exposure?, orientationDegrees: Int, taken: () -> Unit, done: (Shot?) -> Unit) {
        shotZoom = zoom
        if (onDemand || fullFor(shotZoom)) return shootStill(orientationDegrees, taken, done)
        handler.post {
            pendingTaken = taken
            val taken = ring.toList().takeLast(frames).reversed()
            ring.removeAll(taken.toSet())
            if (taken.isEmpty()) return@post done(null)
            pendingFrames = taken
            pendingOrientation = orientationDegrees
            pending = done
            if (long == null) return@post finish(null)
            longWanted = -1
            longFrame = null
            val camera = device
            val s = session
            if (camera == null || s == null) return@post finish(null)
            try {
                val b = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                b.addTarget(preview!!)
                b.addTarget(rawSurface)
                settings(b)
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, long.timeNs)
                b.set(CaptureRequest.SENSOR_SENSITIVITY, long.iso)
                b.set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(long.timeNs, 33_333_333L))
                b.setTag(LONG_TAG)
                s.capture(b.build(), resultCallback, handler)
                // Give up on the long frame after a while: the burst still merges.
                handler.postDelayed({ if (pending != null) { longWanted = 0; finish(null) } },
                    600 + 3 * long.timeNs / 1_000_000)
            } catch (e: Exception) {
                Log.w(TAG, "long frame", e)
                finish(null)
            }
        }
    }

    private fun takeLong() {
        if (pending == null || longWanted <= 0) return
        // The frame may have reached the ring before its result named it.
        if (longFrame == null) ring.firstOrNull { it.timestamp == longWanted }?.let { ring.remove(it); longFrame = it }
        val frame = longFrame ?: return
        if (frame.timestamp != longWanted) return
        longFrame = null
        finish(frame)
    }

    // Handler thread: DNGs for the frames (in memory), then report.
    /** X17U: stills taken again because the camera handed over an incomplete RAW (see X17u.incomplete). */
    private var retakes = 0

    private fun finish(long: Image?) {
        val done = pending ?: return
        pending = null
        if (fullStill) leaveFullMode()
        val zoom = shotZoom // not the ring's position now
        val frames = pendingFrames + listOfNotNull(long)
        pendingFrames = emptyList()
        // X17U: an incomplete RAW (written only partly, the photo came out grey): take it again, once
        if (long == null && frames.size == 1 && retakes < 1 && runCatching { X17u.incomplete(frames[0]) }.getOrDefault(false)) {
            Log.w(X17u.TAG, "incomplete RAW ${frames[0].width}x${frames[0].height} (zero rows past the data, not packed): taking it again")
            frames.forEach { it.close() }
            retakes++
            val taken = pendingTaken ?: {}
            handler.post { shootStill(pendingOrientation, taken, done) }
            return
        }
        retakes = 0
        val reference = results[frames.first().timestamp]
        if (reference == null) {
            Log.w(TAG, "no capture result for the reference frame")
            frames.forEach { it.close() }
            return done(null)
        }
        // The frames are secured: the shutter may go again while they are written.
        pendingTaken?.invoke()
        pendingTaken = null
        val orientation = pendingOrientation
        val exposures = FloatArray(frames.size)
        // X17U: the lens the reference came from, its own result, and how much of it the view showed
        val refSource = sourceOf[frames.first().timestamp] ?: pinned ?: cameraId.takeIf { teleAlone }
        val refPhysical = if (refSource != null && Build.VERSION.SDK_INT >= 31) reference.physicalCameraTotalResults[refSource] else null
        // a locked lens: the zoom crops its other streams (not the RAW) around the middle, by the
        // zoom itself (1 = the whole lens); against the RAW's own region (in-sensor zoom)
        val viewShare = if (pinned == null && refSource == null && (cameraId == X17u.MAIN_ID || cameraId == X17u.FRONT_ID)) {
            (1f / maxOf(1f, zoom)).coerceIn(0.05f, 1f) // one lens, its whole frame: the zoom itself
        } else if (pinned != null) runCatching {
            val array = streamChars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)!!
            val raw = (if (Build.VERSION.SDK_INT >= 34) refPhysical?.get(CaptureResult.SCALER_RAW_CROP_REGION)
                ?: reference.get(CaptureResult.SCALER_RAW_CROP_REGION) else null)?.takeIf { it.width() > 0 }
            val rawShare = (raw?.width() ?: array.width()).toFloat() / array.width()
            ((1f / maxOf(1f, zoom)) / rawShare).coerceIn(0.05f, 1f)
        }.getOrDefault(1f) else runCatching {
            // the viewfinder's crop from the last preview frame on the same lens at the same zoom
            val preview = lastPreview?.takeIf { p ->
                (Build.VERSION.SDK_INT < 29 || refSource == null ||
                    p.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) == refSource) &&
                    (Build.VERSION.SDK_INT < 30 || abs((p.get(CaptureResult.CONTROL_ZOOM_RATIO) ?: ownZoom(zoom)) - ownZoom(zoom)) < 0.01f)
            }
            X17u.viewShare(preview ?: reference, refSource, characteristics) { physicalCharacteristics(it) }
        }.getOrDefault(1f).let { share ->
            // X17U: a logical camera that fell back to the main lens past its tele threshold (camera 0 at
            // 3.4x in dim light): the main lens is the logical camera's 1x, so the view is 1/zoom of it
            // X17U: the telephoto's frame is its optical ratio over the zoom asked for (75 mm: all of
            // it; camera 0 at 100 mm: 3.4/4.3). The preview's crop region once said 1/3.4 at 75 mm
            // (2026-12-05, a daylight frame that also came out blank) and cropped the photo to a sliver.
            val opt = if (refSource == "4") X17u.teleRatio(refPhysical, reference) else null
            if (opt != null && zoom > 1f) {
                val fromOptics = (opt / zoom).coerceIn(0.05f, 1f)
                if (abs(fromOptics - share) > 0.05f) Log.w(X17u.TAG, "tele view share %.3f from the preview, %.3f from the optics (%.2f/%.2f): using the optics".format(java.util.Locale.US, share, fromOptics, opt, zoom))
                fromOptics
            } else if (share >= 0.97f && refSource == X17u.MAIN_ID && cameraId != X17u.MAIN_ID && zoom > 1.05f) {
                Log.i(X17u.TAG, "RAW from the main lens at %.2fx on camera $cameraId: cropped to 1/zoom".format(java.util.Locale.US, zoom))
                (1f / zoom).coerceIn(0.05f, 1f)
            } else share
        }
        val rawCropped = Build.VERSION.SDK_INT >= 34 && run {
            val r = refPhysical?.get(CaptureResult.SCALER_RAW_CROP_REGION) ?: reference.get(CaptureResult.SCALER_RAW_CROP_REGION)
            val a = (refSource?.let { physicalCharacteristics(it) } ?: characteristics).get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            r != null && a != null && r.width() < a.width() * 0.97f
        }
        // X17U: a full-size frame is written as its middle quarter: the view's share of that
        val fullFrame = fullReader != null && frames.first().width == fullSize.width
        // the full-size frame is cut to the zoom (up to 2x, where it is the pixel-array size)
        // (the telephoto's is its optical ratio over the zoom)
        val cropFactor = if (teleAlone) (1f / viewShare).coerceIn(1f, 4f).let { if (abs(it - 2f) < 0.02f) 2f else it } else zoom.coerceIn(1f, 2f)
        val cropW = (frames.first().width / cropFactor).toInt() / 2 * 2
        val cropH = (cropW.toLong() * frames.first().height / frames.first().width).toInt() / 2 * 2
        val shareOut = if (fullFrame) (viewShare * frames.first().width / cropW).coerceAtMost(1f) else viewShare
        Log.i(X17u.TAG, "shot: lens ${refSource ?: "(logical $cameraId)"} ${frames.first().width}x${frames.first().height}, " +
            "view share %.3f, raw cropped %s | %s".format(java.util.Locale.US, viewShare, rawCropped, X17u.probeLine(zoom, reference)))
        val jobs = frames.mapIndexed { i, f ->
            val result = results[f.timestamp] ?: reference
            val time = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
            exposures[i] = (time.toDouble() * iso).toFloat() // the RAW sees no post-RAW boost
            // a frame from one lens of the logical camera: that lens's calibration and result
            val source = sourceOf[f.timestamp] ?: pinned ?: cameraId.takeIf { teleAlone }
            val chars = source?.let { physicalCharacteristics(it) } ?: characteristics
            val physical = if (source != null && Build.VERSION.SDK_INT >= 31) result.physicalCameraTotalResults[source] else null
            writers.submit<NativeDng?> {
                val out = NativeDng(f.width.toLong() * f.height * 2 + 512 * 1024)
                try {
                    // the physical result first; some HALs leave keys DngCreator needs out of it
                    val creator = runCatching { DngCreator(chars, physical ?: result) }
                        .recoverCatching { DngCreator(chars, result) }.getOrThrow()
                    // X17U: the telephoto's real focal length and f-number at its lens position
                    val optics = if (source == "4") X17u.teleRatio(physical, result)?.let { X17u.teleOptics(it) } else null
                    // X17U: camera 5's telephoto in bright light hands over packed RAW14
                    val bits = runCatching { X17u.packedBits(f) }.getOrNull()
                    // or 14-bit values in the ordinary layout (photo mode 0x8001): only the levels
                    val wide = bits == null && runCatching { X17u.wide14(f) }.getOrDefault(false)
                    if (bits != null) Log.i(X17u.TAG, "frame $i: packed RAW$bits (${f.width}x${f.height}), unpacking")
                    val full = fullReader != null && f.width == fullSize.width
                    val crop = full
                    if (wide) Log.i(X17u.TAG, "frame $i: 14-bit RAW16 (${f.width}x${f.height}), levels 1024/16383")
                    // a dark 14-bit frame (black 1024, little above it) that the bright-sample test above
                    // misses: the result says 14-bit levels and almost nothing lies under 900. Without its
                    // levels the DNG kept white 1023 under black 1024 and could not be developed.
                    val resultBlack = (physical ?: result).get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.maxOrNull()
                    val dark14 = bits == null && !wide && resultBlack != null && resultBlack >= 1000f &&
                        runCatching { X17u.belowShare(f, 900) < 0.05f }.getOrDefault(false)
                    // the rarer case: 10-bit data under a 14-bit result (a still read before the mode switch)
                    val stale10 = bits == null && !wide && !dark14 && resultBlack != null && resultBlack >= 1000f
                    if (dark14) Log.i(X17u.TAG, "frame $i: dark 14-bit RAW16, levels 1024/16383")
                    if (stale10) Log.w(X17u.TAG, "frame $i: 10-bit data under a 14-bit result (black $resultBlack): levels 64/1023")
                    val levels = bits?.let { X17u.levels(it) } ?: if (wide || dark14) X17u.levels(14) else if (stale10) X17u.levels(10) else null
                    // X17U: the telephoto's and the ultra-wide's white brought to the main lens's
                    val lensWhite = X17u.lensWhite(source ?: cameraId)
                    creator.use { creator ->
                        creator.setOrientation(exifOrientation(orientation))
                        if (crop) {
                            fun patched(o: java.io.OutputStream) = X17u.DngOptics(o, optics?.first, optics?.second, black = levels?.first, white = levels?.second,
                                crop = cropW.toFloat() / f.width, cropW = cropW, cropH = cropH,
                                noise = if (full && teleAlone) X17u.TELE_FULL_NOISE else 1.0)
                            val pa = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)!!
                            val data = middleCrop(f, bits, cropW, cropH)
                            if (cropW == pa.width && cropH == pa.height) patched(out).use { creator.writeByteBuffer(it, Size(cropW, cropH), data, 0) }
                            else X17u.writeDngSized(creator, out, data, cropW, cropH, pa.width, pa.height) { patched(it) }
                        } else if (optics == null && levels == null && lensWhite == null) creator.writeImage(out, f)
                        else X17u.DngOptics(out, optics?.first, optics?.second,
                                black = levels?.first, white = levels?.second, lensWhite = lensWhite).use { patch ->
                            if (bits != null) creator.writeByteBuffer(patch, android.util.Size(f.width, f.height), X17u.unpack(f, bits), 0)
                            else creator.writeImage(patch, f)
                        }
                    }
                    out.flush()
                    // X17U (testing): keep the DNG as written (--ez keepdng true)
                    if (X17u.keepDng) runCatching {
                        val file = java.io.File(keptDir, "x17u_${f.timestamp}_${source ?: cameraId}.dng")
                        Log.i(X17u.TAG, "kept DNG ${file.path}: ${out.save(file)}")
                    }
                    out
                } catch (e: Exception) {
                    Log.e(TAG, "DNG $i", e)
                    out.release()
                    null
                } finally {
                    f.close() // back to the camera at once
                }
            }
        }
        writers.execute {
            val dngs = jobs.map { runCatching { it.get() }.getOrNull() }
            if (dngs.any { it == null }) {
                dngs.forEach { it?.release() }
                done(null)
            } else done(Shot(dngs.filterNotNull(), exposures, reference, long != null,
                source = refSource, viewShare = shareOut, sourceResult = refPhysical ?: reference, rawCropped = rawCropped))
        }
    }

    /**
     * Closes the camera on its thread. [wait]: until it is closed (up to 1.5 s), so the next
     * camera opened does not find this one still held: a phone that lets an app hold one
     * camera at a time (Xiaomi 14 Ultra, HyperOS) left a front / back switch hanging.
     */
    fun close(wait: Boolean = false) {
        val done = java.util.concurrent.CountDownLatch(1)
        closeAsync(done)
        if (wait && Thread.currentThread() !== thread) runCatching { done.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS) }
    }

    /**
     * Closes without blocking the caller: [then] runs (on the camera thread) once the camera is
     * released, the same moment close(wait = true) would return.
     */
    fun closeThen(then: () -> Unit) {
        val done = java.util.concurrent.CountDownLatch(1)
        closeAsync(done) { then() }
    }

    private fun closeAsync(done: java.util.concurrent.CountDownLatch, then: (() -> Unit)? = null) {
        closed = true
        exposure.onSettings = null
        handler.post {
            try { session?.close() } catch (_: Exception) {}
            device?.close()
            session = null
            device = null
            ring.forEach { runCatching { it.close() } }
            ring.clear()
            pendingFrames.forEach { runCatching { it.close() } }
            burst.forEach { runCatching { it.close() } }; burst.clear()
            longFrame?.close()
            rawReader?.close()
            multiReader?.close()
            yuvReader?.close()
            results.clear()
            writers.shutdown()
            done.countDown()
            then?.let { runCatching(it) }
            thread.quitSafely()
        }
    }

    companion object {
        private const val TAG = "ZslCamera"
        /** Frames kept for a burst. */
        const val RING = 6
        const val MAX_RAW_PIXELS = 26_000_000L
        /** Waits before asking again for a camera still held by its last user. */
        private val RETRIES = longArrayOf(300, 700, 1500, 2500, 4000)
        private const val LONG_TAG = "long"
        private const val STILL_TAG = "still"

        fun exifOrientation(degrees: Int) = when ((degrees % 360 + 360) % 360) {
            90 -> ExifInterface.ORIENTATION_ROTATE_90
            180 -> ExifInterface.ORIENTATION_ROTATE_180
            270 -> ExifInterface.ORIENTATION_ROTATE_270
            else -> ExifInterface.ORIENTATION_NORMAL
        }

        /** The lens streams full-size RAW next to a preview (the RAW capability). */
        fun supported(characteristics: CameraCharacteristics): Boolean =
            characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW) == true
    }
}
