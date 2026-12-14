package org.photoall.film.camera

import android.Manifest
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.view.OrientationEventListener
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.graphics.ImageFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.resolutionselector.ResolutionStrategy
import android.util.Size
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.DisplayOrientedMeteringPointFactory
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import org.photoall.film.MainActivity
import org.photoall.film.engine.DevelopOptions
import org.photoall.film.engine.Developed
import org.photoall.film.engine.FilmEngine
import org.photoall.film.engine.REFERENCE_EXPOSURE
import org.photoall.film.gallery.GalleryActivity
import org.photoall.film.gallery.Photos
import org.photoall.film.settings.LutLibrary
import org.photoall.film.settings.Setting
import org.photoall.film.gallery.Frames
import org.photoall.film.ui.CanisterView
import org.photoall.film.ui.LensWell
import org.photoall.film.ui.Roller
import org.photoall.film.ui.SlideSwitch
import org.photoall.film.ui.SoftKey
import org.photoall.film.ui.Toy
import org.photoall.film.ui.swapText
import org.photoall.film.ui.Haptics
import org.photoall.film.ui.Icon
import org.photoall.film.ui.LensButton
import org.photoall.film.ui.LookPicker
import org.photoall.film.ui.Swatch
import org.photoall.film.ui.RulerDial
import org.photoall.film.ui.Segmented
import org.photoall.film.ui.Sheet
import org.photoall.film.ui.Style
import org.photoall.film.settings.Settings
import org.photoall.film.settings.SettingsStore
import org.photoall.film.settings.Presets
import java.io.File
import org.photoall.film.gallery.ShotInfo
import org.photoall.film.gallery.later
import org.photoall.film.gallery.ShotLog
import java.io.ByteArrayInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Film camera. The viewfinder shows the film's per-pixel response live; the shutter
 * captures JPEG or RAW (DNG), develops it with the full spectral model and saves it.
 */
@OptIn(ExperimentalCamera2Interop::class)
class CameraActivity : ComponentActivity() {
    private val engineThread = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var store: SettingsStore
    private var engine: FilmEngine? = null
    private lateinit var viewfinder: FilmViewfinder
    private lateinit var overlay: ViewfinderOverlay
    private lateinit var status: TextView
    private lateinit var modeLabel: TextView
    private lateinit var recipeSummary: TextView // the film card's title
    private lateinit var recipeSub: TextView     // paper / LUT under it
    private lateinit var canister: CanisterView
    private lateinit var recipeCard: LinearLayout
    // Landscape: the toy camera body around the viewfinder.
    private lateinit var exposureRoller: Roller
    // landscape, manual exposure: two upright engraved wheels, ISO and shutter
    private lateinit var isoWheel: org.photoall.film.ui.ScaleWheel
    private lateinit var shutterWheel: org.photoall.film.ui.ScaleWheel
    private var exposureBlock: View? = null
    private var manualBlock: View? = null
    private var blocksManual: Boolean? = null
    private lateinit var lookRoller: Roller
    private lateinit var lensWell: LensWell
    private lateinit var amPill: TextView
    private lateinit var exposureReadout: TextView
    private lateinit var lookReadout: TextView
    private lateinit var counterReadout: TextView
    private val lookCaption by lazy { TextView(this) }
    // The look card pages through film, paper and LUT; a long press opens the picker strip.
    private var lookPage = 0
    private lateinit var swatch: Swatch
    private lateinit var cardContent: LinearLayout
    private lateinit var pageDots: LinearLayout
    private lateinit var pickerPanel: LinearLayout
    private lateinit var picker: LookPicker
    private lateinit var pickerTitle: TextView
    /** Under the strip: the families of the page shown (a tap jumps to its first). Film / paper / LUT is the card's swipe. */
    private lateinit var pickerTabs: LinearLayout       // the whole row (it fades as one)
    private lateinit var pickerGroupTabs: LinearLayout  // the families of the page shown
    private lateinit var pickerTabScroll: android.widget.HorizontalScrollView
    private var pickerGroups: List<Pair<String, Int>> = emptyList()
    private var pickerGroupOf: (Int) -> String? = { null }
    private var shownPickerGroup: String? = null
    private var pickerOpen = false
    private var pendingPick: Runnable? = null
    private val pickerBack = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = closePicker()
    }
    private val eyeBack = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = setEyepiece(false)
    }

    // ===== 旁轴 through the eyepiece ==============================================================

    /** The long press on the viewfinder: the controls gone, the screen black, the finder large, as to the eye. */
    private var eyepiece = false
    private val hiddenForEye = mutableListOf<Pair<View, Int>>()

    private fun setEyepiece(on: Boolean) {
        if (on == eyepiece) return
        eyepiece = on
        haptics.play(Haptics.Event.LOCKED)
        if (on) {
            showEyepiece()
            if (getSharedPreferences("coach", MODE_PRIVATE).getBoolean("eyepiece_told", false).not()) {
                getSharedPreferences("coach", MODE_PRIVATE).edit().putBoolean("eyepiece_told", true).apply()
                android.widget.Toast.makeText(this, "目镜：轻点拍摄，双击对焦，双指变焦；长按或返回键退出", android.widget.Toast.LENGTH_LONG).show()
            }
        } else {
            stopEyeMotion()
            android.view.Choreographer.getInstance().removeFrameCallback(eyeFrame)
            Rangefinder.releaseEye()
            restoreEyeHidden()
            overlay.eyepiece = false
            viewfinder.imageShift = floatArrayOf(0f, 0f)
            viewfinder.imageScale = 1f
            eyeBack.isEnabled = false
            window.insetsController?.show(android.view.WindowInsets.Type.systemBars())
            attachLayout()
        }
    }

    private fun restoreEyeHidden() {
        for ((v, vis) in hiddenForEye) v.visibility = vis
        hiddenForEye.clear()
    }

    /** The eyepiece layout: black, the finder as large as the screen lets it be. */
    private fun showEyepiece() {
        restoreEyeHidden()
        val landscape = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val slot = ViewfinderFrame(this).also { it.landscape = landscape }
        stage.show(slot, FrameLayout(this).apply {
            // the camera's back all round, veiled as the overlay veils it (near the eye, not in focus)
            background = android.graphics.drawable.LayerDrawable(arrayOf(
                org.photoall.film.ui.Skin.Backdrop(resources.displayMetrics.density, landscape),
                android.graphics.drawable.ColorDrawable(0x8a000000.toInt())))
            addView(slot, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        })
        startEyeMotion()
        android.view.Choreographer.getInstance().removeFrameCallback(eyeFrame)
        android.view.Choreographer.getInstance().postFrameCallback(eyeFrame)
        for (i in 0 until viewfinderFrame.childCount) {
            val v = viewfinderFrame.getChildAt(i)
            if (v === viewfinder || v === overlay || v === curtain || v === shotFx) continue
            if (v.visibility == View.VISIBLE) { hiddenForEye += v to v.visibility; v.visibility = View.INVISIBLE }
        }
        overlay.eyepiece = true
        eyeBack.isEnabled = true
        window.insetsController?.let {
            it.hide(android.view.WindowInsets.Type.systemBars())
            it.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    // ----- the eye behind the eyepiece: the phone's turning, as the eye's offset, springing back

    private val eyeSensors by lazy { getSystemService(android.hardware.SensorManager::class.java) }
    private var eyeAngleX = 0f // radians the camera has turned about the screen's vertical, decaying
    private var eyeAngleY = 0f // and about its horizontal
    private var eyeLastNs = 0L
    private var eyeX = 0f
    private var eyeY = 0f
    private val eyeMotion = object : android.hardware.SensorEventListener {
        override fun onSensorChanged(e: android.hardware.SensorEvent) {
            val ns = e.timestamp
            val dt = if (eyeLastNs == 0L) 0f else ((ns - eyeLastNs) / 1e9f).coerceIn(0f, 0.1f)
            eyeLastNs = ns
            // the device's rates into the screen's axes (the display may be turned)
            val rx = e.values[0]; val ry = e.values[1]
            val (up, right) = when (display?.rotation ?: android.view.Surface.ROTATION_0) {
                android.view.Surface.ROTATION_90 -> -rx to ry
                android.view.Surface.ROTATION_270 -> rx to -ry
                android.view.Surface.ROTATION_180 -> -ry to -rx
                else -> ry to rx
            }
            // turned right (about the vertical, clockwise from above), the eyepiece moves left of
            // the eye; tipped up, it moves down. The eye follows back to the axis within a second.
            // a gyroscope's resting bias (a few hundredths of a radian a second) is no turn
            fun still(v: Float) = if (abs(v) < 0.03f) 0f else v - 0.03f * kotlin.math.sign(v)
            val leak = kotlin.math.exp(-dt / 0.45f)
            eyeAngleX = (eyeAngleX + still(up) * dt) * leak
            eyeAngleY = (eyeAngleY + still(right) * dt) * leak
        }
        override fun onAccuracyChanged(s: android.hardware.Sensor?, a: Int) {}
    }

    private fun startEyeMotion() {
        eyeLastNs = 0L; eyeAngleX = 0f; eyeAngleY = 0f
        if (org.photoall.film.ui.Skin.calm) return
        eyeSensors.getDefaultSensor(android.hardware.Sensor.TYPE_GYROSCOPE)?.let {
            eyeSensors.registerListener(eyeMotion, it, android.hardware.SensorManager.SENSOR_DELAY_GAME)
        }
    }

    private fun stopEyeMotion() {
        eyeSensors.unregisterListener(eyeMotion)
        eyeAngleX = 0f; eyeAngleY = 0f; eyeX = 0f; eyeY = 0f
        Rangefinder.eyeX = 0f; Rangefinder.eyeY = 0f
    }

    /** Through the eyepiece the eye follows the phone at the screen's own rate (not the skin's 25 a second). */
    private val eyeFrame = object : android.view.Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!eyepiece) return
            updateEye()
            android.view.Choreographer.getInstance().postFrameCallback(this)
        }
    }

    /** Each frame through the eyepiece: the eye's offset, the far image moved with it. */
    private fun updateEye() {
        if (!eyepiece) return
        // about 6° of turn takes the eye to the edge of its play; the gravity's tilt adds a little
        // and an eye is never quite still: a slow small drift
        val t = org.photoall.film.ui.Skin.time
        val drift = if (org.photoall.film.ui.Skin.calm) 0f else 1f
        val tx = (eyeAngleX * 9f + drift * 0.04f * kotlin.math.sin(t * 0.7f)).coerceIn(-1f, 1f)
        val ty = (eyeAngleY * 9f + drift * 0.03f * kotlin.math.sin(t * 0.53f + 1f)).coerceIn(-1f, 1f)
        eyeX += (tx - eyeX) * 0.5f
        eyeY += (ty - eyeY) * 0.5f
        Rangefinder.eyeX = eyeX; Rangefinder.eyeY = eyeY
        val w = viewfinder.width.toFloat(); val h = viewfinder.height.toFloat()
        val short = minOf(w, h)
        // the image as the overlay draws it (Rangefinder.drawLevel), turned with the finder when upright
        val ix = eyeX * Rangefinder.IMAGE_SHIFT * short
        val iy = eyeY * Rangefinder.IMAGE_SHIFT * short
        viewfinder.imageShift = if (h > w) floatArrayOf(-iy, ix) else floatArrayOf(ix, iy)
        viewfinder.imageScale = Rangefinder.IMAGE_SCALE
        overlay.invalidate()
    }

    /** The lens's focus where the patch looks: the subject as the last focus found it (diopters). */
    private var rfSubject: Float? = null
    private var rfGhost = 0f

    /**
     * 旁轴: the patch's second image. A rangefinder's two images stand apart by how far the lens
     * is focused from the subject: here, the lens's focus now against where the autofocus last
     * found the subject. While it hunts they swing apart and come together as it settles; with
     * manual focus they part as the ring turns away and meet where it was sharp.
     */
    private fun updatePatch() {
        val w = viewfinder.width.toFloat(); val h = viewfinder.height.toFloat()
        if (!org.photoall.film.ui.Skin.rangefinder || w <= 0f || h <= 0f) {
            viewfinder.patch = floatArrayOf(0f, 0f, 0f, 0f)
            return
        }
        val short = minOf(w, h)
        val upright = h > w // the finder turned with the camera (see Rangefinder.draw)
        val pw = short * (if (upright) Rangefinder.PATCH_SHORT else Rangefinder.PATCH_LONG)
        val ph = short * (if (upright) Rangefinder.PATCH_LONG else Rangefinder.PATCH_SHORT)
        val inset = short * 0.008f // inside the patch's soft edge
        val k = if (eyepiece) Rangefinder.IMAGE_SCALE else 1f
        val sh = if (eyepiece) viewfinder.imageShift else floatArrayOf(0f, 0f)
        val cxp = w / 2 + sh[0]; val cyp = h / 2 + sh[1]
        viewfinder.patch = floatArrayOf(cxp - (pw / 2 - inset) * k, cyp - (ph / 2 - inset) * k, cxp + (pw / 2 - inset) * k, cyp + (ph / 2 - inset) * k)
        val c = exposure
        val f = c?.lensFocus
        val state = c?.afState ?: -1
        val found = state == android.hardware.camera2.CameraMetadata.CONTROL_AF_STATE_PASSIVE_FOCUSED ||
            state == android.hardware.camera2.CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED
        if (f != null && found) rfSubject = f
        val subject = rfSubject
        val target = if (f == null || subject == null) 0f else ((f - subject) * 0.5f).coerceIn(-0.7f, 0.7f)
        rfGhost += (target - rfGhost) * (if (found) 0.18f else 0.35f)
        if (abs(rfGhost) < 0.002f) rfGhost = 0f
        val along = rfGhost * short * Rangefinder.PATCH_LONG * (if (eyepiece) Rangefinder.IMAGE_SCALE else 1f)
        viewfinder.patchGhost = if (upright) floatArrayOf(0f, along) else floatArrayOf(along, 0f)
    }
    private lateinit var controls: LinearLayout
    private lateinit var viewfinderFrame: ViewfinderFrame
    // Top bar: flash, HDR, the frame counter, histogram, settings.
    private lateinit var topBar: LinearLayout
    private lateinit var flashIcon: ImageView
    private lateinit var histogramIcon: ImageView
    private lateinit var settingsIcon: ImageView
    private lateinit var frameCount: TextView
    private lateinit var frameNote: TextView
    // Beside the film card: the EV button, which opens the ruler dial below.
    private lateinit var evButton: LinearLayout
    private lateinit var evDial: RulerDial
    private lateinit var dialRow: LinearLayout
    private var evOpen = false
    // Manual exposure in the band: ISO / shutter chips and one ruler for the chosen one.
    private lateinit var manualRow: LinearLayout
    private lateinit var manualDial: RulerDial
    private lateinit var isoChip: TextView
    private lateinit var shutterChip: TextView
    private var manualKey = Settings.SHUTTER
    /** Portrait with height to spare under the controls: the EV ruler stays out, no empty band. */
    private var dialPinned = false
    private lateinit var quickButton: ImageView
    /** The shooting-settings sheet while open: rebuilds itself when a setting changes. */
    private var sheetRefresh: ((String) -> Unit)? = null
    private lateinit var rotateButton: org.photoall.film.ui.RotateHint
    // Orientation the rotate button would switch to (ActivityInfo.SCREEN_ORIENTATION_*).
    private var offeredOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    // The layout the user chose. Portrait-only screens opened over the camera (settings,
    // the album) and a rebuild for a new theme must not lose it.
    private var chosenOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    private val hideRotate = Runnable { rotateButton.dismiss() }
    private lateinit var orientationListener: OrientationEventListener
    // The creative LUT last sent to the engine (engine thread), to skip re-uploads.
    private var appliedLut: Pair<Int, Float>? = null
    private lateinit var evLabel: TextView
    private lateinit var zoomLabel: TextView
    private lateinit var lensRow: LinearLayout
    private lateinit var zoomBar: ZoomBar
    private lateinit var facingButton: ImageView
    private lateinit var peakButton: Button
    private lateinit var distanceLabel: TextView
    private lateinit var focusSeek: SeekBar
    /**
     * While the strip shows the LUTs and one is chosen, the shutter is also the LUT's
     * strength: a ring round it, turned by drawing circles on the shutter (clockwise for more). A
     * tap still takes the picture.
     */
    private val lutDial by lazy { org.photoall.film.ui.StrengthDial(resources.displayMetrics.density) }
    private var lutDialOn = false
    private var lutDialDragging = false
    private var lutDialAnim: android.animation.ValueAnimator? = null
    private var lutDialActiveAnim: android.animation.ValueAnimator? = null
    /** Landscape: manual focus as a rail on the picture's right edge (portrait has the row). */
    private lateinit var focusRail: org.photoall.film.ui.FocusRail
    private lateinit var mfRow: LinearLayout
    private lateinit var thumbnail: ImageView
    private lateinit var shutter: View
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var capture: ImageCapture? = null
    /** HDR: a zero-lag Camera2 session in place of CameraX (see ZslCamera). */
    private var zsl: ZslCamera? = null
    private var zslPaused = false
    /** The lens in use (CameraX lists it whether bound or not). */
    private var boundInfo: CameraInfo? = null
    private var lastUnderChange = 0L
    private var underWanted: Double? = null
    private var underWantedAt = 0L
    private var rawCapture = false
    private var front = false
    private var lensId: String? = null
    /** RAW from this physical lens of the bound logical camera (an ultra-wide, a telephoto); null: the camera's own. */
    /**
     * RAW only from the main camera (and its zoom stops, the main sensor cropped). A Galaxy
     * S23 Ultra handed a pinned telephoto's RAW stream the main sensor's data under the
     * telephoto's name (a finger over the main lens blacked out every focal length), and
     * phones hide their telephotos' RAW anyway: another lens's focal length shoots JPEG,
     * through the logical camera's zoom, and its record says which lens the camera reported.
     */
    private var lensJpeg = false
    /** The physical lens the chosen focal length should be on, to check against what the camera reports. */
    private var lensExpected: String? = null
    private val toldLens = mutableSetOf<String>()

    // 直出 or a LUT alone: the phone's own JPEG (its rendering, what its camera app gives),
    // not a RAW developed without film; a RAW to keep still asks for the RAW
    private fun rawWanted() = store.flag(Settings.RAW) && !lensJpeg &&
        (store.flag(Settings.FILM_ON) || store.flag(Settings.KEEP_RAW))
    private var pendingZoom: Float? = null // applied once a lens switch has bound
    private val analysisThread = Executors.newSingleThreadExecutor()
    private var exposure: FilmExposure? = null
    private var meter: PreviewMeter? = null
    @Volatile private var lastLut: ByteArray? = null // the viewfinder's film LUT, for the histogram
    private var evStops = 0.0
    // Settings live on their own screen; these decide what to redo on return.
    private var settingsOpen = false
    private var bindSnapshot = emptyList<Float>()
    private var developing = 0
    private var skinShown = 0f // the camera style the views were built in
    private val shotFx by lazy { org.photoall.film.ui.Skin.ShotFx(this) }
    private var skinTicker: Runnable? = null
    /** Gravity, smoothed, as the tilt the style's layers and lights follow. */
    private val tiltListener = object : android.hardware.SensorEventListener {
        override fun onSensorChanged(e: android.hardware.SensorEvent) {
            val (gx, gy) = when (display?.rotation) {
                android.view.Surface.ROTATION_90 -> -e.values[1] to e.values[0]
                android.view.Surface.ROTATION_270 -> e.values[1] to -e.values[0]
                else -> e.values[0] to e.values[1]
            }
            val skin = org.photoall.film.ui.Skin
            // held upright the phone leans back about 45 degrees: that is the rest position
            skin.tiltX += ((-gx / 5f).coerceIn(-1f, 1f) - skin.tiltX) * 0.12f
            skin.tiltY += (((gy - 6.5f) / 5f).coerceIn(-1f, 1f) - skin.tiltY) * 0.12f
        }
        override fun onAccuracyChanged(sensor: android.hardware.Sensor?, accuracy: Int) {}
    }

    /**
     * The style's motion: time and tilt, redrawn while the screen is in front. 25 times a
     * second, not at the display's rate: every vsync on a 120 Hz screen (Xiaomi 18 Pro) kept
     * the whole body redrawn 120 times a second and the phone hot. With the system's
     * animations off there is no motion and no tilt.
     */
    private fun runSkin(on: Boolean) {
        val sensors = getSystemService(android.hardware.SensorManager::class.java)
        sensors.unregisterListener(tiltListener)
        skinTicker?.let { main.removeCallbacks(it) }
        skinTicker = null
        if (!on || !org.photoall.film.ui.Skin.active) return
        // animations off: no motion, only the film body's meter kept current, four times a second
        val calm = org.photoall.film.ui.Skin.calm
        if (!calm) sensors.getDefaultSensor(android.hardware.Sensor.TYPE_GRAVITY)?.let {
            sensors.registerListener(tiltListener, it, android.hardware.SensorManager.SENSOR_DELAY_UI)
        }
        val start = android.os.SystemClock.uptimeMillis()
        skinTicker = object : Runnable {
            override fun run() {
                if (skinTicker !== this) return
                main.postDelayed(this, if (calm) 250 else 40)
                skinFrame(start)
            }
        }.also { main.post(it) }
    }

    private fun skinFrame(start: Long) {
            run {
                if (!org.photoall.film.ui.Skin.calm) org.photoall.film.ui.Skin.time = (android.os.SystemClock.uptimeMillis() - start) / 1000f
                if (::stage.isInitialized) stage.body?.background?.invalidateSelf()
                shutter.background?.invalidateSelf()
                if (!filmBodyActive() && org.photoall.film.ui.Skin.rangefinder) updateLightMeter() // the finder's display, upright too
                if (org.photoall.film.ui.Skin.rangefinder) { if (!eyepiece) updateEye(); updatePatch() }
                if (filmBodyActive()) {
                    updateLightMeter()
                    for (v in listOf(lensBarrel, rewindCrank, cartridge, speedDial, frameCounter, windLever)) v.invalidate()
                    val sx = -org.photoall.film.ui.Skin.tiltX * dp(3)
                    val sy = org.photoall.film.ui.Skin.tiltY * dp(2)
                    for (col in listOf(lensBarrel.parent as? View, speedDial.parent as? View)) col?.let {
                        it.background?.invalidateSelf()
                    }
                }
            }
    }

    private var themeShown = 0f // the theme the views were built in
    private lateinit var haptics: Haptics
    private val rebake = Runnable { engineThread.later { bakeLut() } }
    /**
     * A re-bake as soon as the engine is free, at most one waiting: while a value keeps
     * changing (a dial being turned) the preview follows it frame by frame and ends on the
     * last value, where the debounced [rebake] would wait for the change to stop.
     */
    @Volatile private var bakeWaiting = false
    private fun bakeSoon() {
        main.removeCallbacks(rebake)
        if (bakeWaiting) return
        bakeWaiting = true
        engineThread.later { bakeWaiting = false; bakeLut() }
    }

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) bindCamera() else status.text = "需要相机权限才能取景"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // X17U: the lens locked last time (kept across launches)
        X17u.pinned = getSharedPreferences("x17u", MODE_PRIVATE).getString("pinned", null)
        // adb: "am start ... --ei skin 2" picks a camera style (to look at each on a phone)
        // used once: the task keeps its first intent, and a rebuild (after a theme change) must not apply it again
        if (savedInstanceState == null) intent.getIntExtra("skin", -1).takeIf { it >= 1 }?.let {
            SettingsStore(this)[Settings.THEME] = (org.photoall.film.ui.Style.palettes.size + it - 1).toFloat()
        }
        intent.removeExtra("skin")
        org.photoall.film.ui.Style.apply(this)
        super.onCreate(savedInstanceState)
        // the first open after an install or an update: what this version brought, once
        if (savedInstanceState == null && !org.photoall.film.settings.WhatsNewActivity.seen(this))
            window.decorView.post { org.photoall.film.settings.WhatsNewActivity.open(this) }
        // 60 Hz is plenty for a viewfinder that runs at the camera's 30: a 120 Hz panel kept
        // at full rate the whole time the camera is open costs heat (Xiaomi 18 Pro)
        window.attributes = window.attributes.also { it.preferredRefreshRate = 60f }
        seenConfig = android.content.res.Configuration(resources.configuration)
        getSharedPreferences("camera_quirks", MODE_PRIVATE).let { q ->
            // once per install: what builds before 39 learnt from a stall (raw_no_analysis_*, no
            // longer written) is cleared. Marked done on every install's first start, so a
            // quirk learnt later (raw_camera2, raw_unusable_*) is never wiped by it.
            if (!q.contains("stall_reset_v39")) q.edit().apply {
                if (q.all.keys.any { it.startsWith("raw_no_analysis_") }) {
                    for (key in q.all.keys) if (key.startsWith("raw_no_analysis_") || key.startsWith("raw_unusable_")) remove(key)
                    remove("raw_camera2")
                    remove("zsl_blocked")
                }
                putBoolean("stall_reset_v39", true)
            }.apply()
        }
        getSystemService(android.hardware.camera2.CameraManager::class.java).registerAvailabilityCallback(availability, main)
        store = SettingsStore(this)
        themeShown = store[Settings.THEME]
        haptics = Haptics(window.decorView) { store[Settings.HAPTICS].toInt() }
        viewfinder = FilmViewfinder(this).apply {
            onPinch = { factor -> zoomBy(factor) }
            onPinchEnd = { settleZoomLens() }
            // through the eyepiece a tap is the release (the controls are gone); focus by a double tap
            onTap = { x, y -> if (eyepiece) shutter.performClick() else if (flashDock != null) closeFlashModes() else if (pickerOpen) closePicker() else focusAt(x, y) }
            onDoubleTap = { x, y -> focusAt(x, y, lock = true) }
            onLongPress = { if (org.photoall.film.ui.Skin.rangefinder) setEyepiece(!eyepiece) }
        }
        overlay = ViewfinderOverlay(this)

        // One grid for every control row: same side padding, same row height, and
        // each row split into equal cells, so columns line up from row to row.
        status = label(12f).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setTextColor(Style.TEXT_2) }
        // every status line also goes to the diagnostics' recent events (what the user saw)
        status.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { s?.toString()?.let { org.photoall.film.CrashReport.event(it) } }
        })
        modeLabel = label(12f).apply { gravity = Gravity.END; setTextColor(Style.TEXT_2); typeface = Style.medium }
        evLabel = label(15f).apply { gravity = Gravity.CENTER; typeface = android.graphics.Typeface.MONOSPACE; setTypeface(typeface, android.graphics.Typeface.BOLD) }
        zoomLabel = label(14f).apply { gravity = Gravity.CENTER; minWidth = dp(48) }
        distanceLabel = label(13f).apply { gravity = Gravity.CENTER; minWidth = dp(64) }
        // The lenses sit on the viewfinder's lower edge, as round focal-length buttons.
        // a slide along them (rather than a tap) turns them into the zoom ruler
        lensRow = object : LinearLayout(this) {
            private var downX = 0f
            private var downY = 0f
            private var sliding = false
            private val slop = android.view.ViewConfiguration.get(this@CameraActivity).scaledTouchSlop
            override fun onInterceptTouchEvent(e: android.view.MotionEvent): Boolean {
                when (e.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; sliding = false }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        val dx = e.rawX - downX
                        if (abs(dx) > slop && abs(dx) > abs(e.rawY - downY) && beginZoomBar()) {
                            sliding = true
                            parent?.requestDisallowInterceptTouchEvent(true)
                            downX = e.rawX // the ruler starts where the slide is recognised: no jump
                            return true
                        }
                    }
                }
                return false
            }
            @android.annotation.SuppressLint("ClickableViewAccessibility")
            override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
                when (e.actionMasked) {
                    // a touch in the gaps between the buttons stays the viewfinder's (focus), as before
                    android.view.MotionEvent.ACTION_DOWN -> return false
                    android.view.MotionEvent.ACTION_MOVE -> if (sliding) slideZoomBar(e.rawX - downX)
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> { if (sliding) endZoomBar(); sliding = false }
                }
                return true
            }
        }.apply { gravity = Gravity.CENTER_VERTICAL }
        zoomBar = ZoomBar(this).apply { visibility = View.GONE; alpha = 0f }
        facingButton = ImageView(this).apply {
            contentDescription = "切换前后镜头"
            setImageDrawable(Icon(Icon.Kind.FLIP, 0xfff2f0ea.toInt(), 1.8f))
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x80151515.toInt()) }
            Style.pressable(this)
            setOnClickListener { flipFacing() }
        }
        flashIcon = iconButton("闪光") { showFlashModes(flashIcon) }
        studioEntry = org.photoall.film.ui.StudioEntry(this).apply {
            setOnClickListener { haptics.play(Haptics.Event.SEGMENT); showStudio() }
            setOnTouchListener(presetPeekTouch)
        }
        histogramIcon = iconButton("直方图") {
            store[Settings.HISTOGRAM] = if (store.flag(Settings.HISTOGRAM)) 0f else 1f
            haptics.play(Haptics.Event.SEGMENT)
        }
        settingsIcon = iconButton("参数") { openSettings() }.apply { setImageDrawable(Icon(Icon.Kind.TUNE, Style.TEXT)) }
        frameCount = label(20f).apply { typeface = android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD) }
        frameNote = label(11f).apply { setTextColor(Style.TEXT_2); typeface = android.graphics.Typeface.MONOSPACE; letterSpacing = 0.06f }
        topBar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
        }
        quickButton = ImageView(this).apply {
            contentDescription = "拍摄设置"
            setImageDrawable(Icon(Icon.Kind.GRID, Style.TEXT))
            setPadding(dp(15), dp(15), dp(15), dp(15))
            background = Style.surface(this@CameraActivity, radiusDp = 26f)
            Style.pressable(this)
            setOnClickListener { showQuickSheet() }
        }
        peakButton = button("峰值") { store[Settings.PEAKING] = if (store.flag(Settings.PEAKING)) 0f else 1f }
        focusSeek = SeekBar(this).apply {
            max = 1000
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) store[Settings.FOCUS_DISTANCE] = progress / 1000f
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        }
        focusRail = org.photoall.film.ui.FocusRail(this).apply {
            visibility = View.GONE
            onChange = { v -> store[Settings.FOCUS_DISTANCE] = v }
            onPeak = { haptics.play(Haptics.Event.SEGMENT); store[Settings.PEAKING] = if (store.flag(Settings.PEAKING)) 0f else 1f }
            onDetent = { kind -> haptics.play(when (kind) { 2 -> Haptics.Event.LIMIT; 1 -> Haptics.Event.STOP; else -> Haptics.Event.TICK }) }
        }
        thumbnail = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = "相册"
            background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(Style.SURFACE); setStroke(1, Style.HAIRLINE) }
            clipToOutline = true
            setOnClickListener { coach?.event("album"); startActivity(Intent(this@CameraActivity, GalleryActivity::class.java)) }
            // long press: straight to the photo just taken (the newest, first in the viewer)
            setOnLongClickListener {
                haptics.play(Haptics.Event.SEGMENT)
                showLatestLarge()
                true
            }
        }
        shutter = View(this).apply {
            background = Style.shutter(this@CameraActivity)
            foreground = lutDial // drawn only while a LUT is being picked
            setOnClickListener { takePicture() }
            setOnTouchListener(lutDialTouch())
        }

        mfRow = gridRow(
            cell(label(13f).apply { text = "∞"; gravity = Gravity.CENTER; setTextColor(Style.TEXT_2) }, 0.6f),
            cell(focusSeek.also { Style.slider(it) }, 3.4f),
            cell(label(13f).apply { text = "近"; gravity = Gravity.CENTER; setTextColor(Style.TEXT_2) }, 0.6f),
            cell(distanceLabel, 1.2f),
            cell(peakButton, 1.2f),
        )
        // Film / paper / LUT: the film card (the stock's cartridge, its name, the paper and
        // LUT); tap to show the three switch rows, tap a name there for the full list.
        LutLibrary.load(this)
        // Bundled LUTs put ahead of the others shift every index after them: the LUT chosen
        // before follows. "leading" is the shift the stored choice already has (one build
        // had 22 such LUTs, marked by order 2).
        getSharedPreferences("luts", MODE_PRIVATE).let { prefs ->
            val applied = prefs.getInt("leading", if (prefs.getInt("order", 1) >= 2) 22 else 0)
            if (applied != LutLibrary.leading) {
                val chosen = store[Settings.LUT].toInt()
                if (chosen > applied) store[Settings.LUT] = (chosen - applied + LutLibrary.leading).toFloat()
                else if (chosen > 0) { store[Settings.LUT] = 0f; store[Settings.LUT_ON] = 0f }
            }
            prefs.edit().putInt("leading", LutLibrary.leading).putInt("order", 3).apply()
        }
        recipeSummary = label(15f).apply {
            ellipsize = android.text.TextUtils.TruncateAt.END
            typeface = Style.medium
            maxLines = 1
        }
        recipeSub = label(12f).apply {
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(Style.TEXT_2)
            maxLines = 1
        }
        canister = CanisterView(this)
        swatch = Swatch(this).apply { visibility = View.GONE }
        // three dots down the right edge: which of film / paper / LUT the card shows
        pageDots = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            repeat(3) {
                addView(View(this@CameraActivity), LinearLayout.LayoutParams(dp(4), dp(4)).apply { topMargin = dp(2); bottomMargin = dp(2) })
            }
        }
        cardContent = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(FrameLayout(this@CameraActivity).apply {
                addView(canister, FrameLayout.LayoutParams(-1, -1))
                addView(swatch, FrameLayout.LayoutParams(-1, -1))
            }, LinearLayout.LayoutParams(dp(30), dp(40)))
            addView(LinearLayout(this@CameraActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), 0, dp(6), 0)
                addView(recipeSummary, LinearLayout.LayoutParams(-1, -2))
                addView(recipeSub, LinearLayout.LayoutParams(-1, -2))
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        recipeCard = LinearLayout(this).apply {
            Style.pressable(this)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, dp(10), 0)
            background = Style.surface(this@CameraActivity, radiusDp = 14f)
            addView(cardContent, LinearLayout.LayoutParams(0, -1, 1f))
            addView(pageDots, LinearLayout.LayoutParams(dp(8), -2))
            contentDescription = "胶片、相纸、LUT：左右滑动切换，长按在取景框里挑选"
            setOnClickListener { if (lookPage == 2) showLutSheet() else showFilmSheet() }
            setOnLongClickListener { if (pickerOpen) closePicker() else openPicker(); true }
            setOnTouchListener(cardSwipe())
        }
        // The picker strip, over the viewfinder's lower edge in place of the lenses.
        pickerTitle = TextView(this).apply {
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(0xffe8e4dc.toInt())
            setShadowLayer(4f, 0f, 0f, 0xcc000000.toInt())
        }
        picker = LookPicker(this).apply {
            onHover = { i -> haptics.play(Haptics.Event.TICK); schedulePick(i); markPickerGroup(i) }
            onSettle = { i -> commitPick(i) }
        }
        pickerPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true // taps on its edges do not reach the viewfinder
            background = android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x00000000, 0x8c000000.toInt(), 0xcc000000.toInt()))
            setPadding(0, dp(22), 0, dp(6))
            addView(pickerTitle, LinearLayout.LayoutParams(-1, -2))
            addView(LookPicker.Marker(this@CameraActivity), LinearLayout.LayoutParams(-1, dp(4)).apply { topMargin = dp(6) })
            addView(picker, LinearLayout.LayoutParams(-1, dp(88)).apply { topMargin = dp(2) })
            pickerGroupTabs = LinearLayout(this@CameraActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), 0, dp(12), 0)
            }
            pickerTabScroll = android.widget.HorizontalScrollView(this@CameraActivity).apply { isHorizontalFadingEdgeEnabled = true; setFadingEdgeLength((28 * resources.displayMetrics.density).toInt());
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                isHorizontalFadingEdgeEnabled = true
                setFadingEdgeLength(dp(16))
                addView(pickerGroupTabs, android.widget.FrameLayout.LayoutParams(-2, -1))
            }
            pickerTabs = LinearLayout(this@CameraActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(pickerTabScroll, LinearLayout.LayoutParams(0, -1, 1f))
            }
            addView(pickerTabs, LinearLayout.LayoutParams(-1, dp(36)).apply { topMargin = dp(4) })
            visibility = View.GONE
        }
        onBackPressedDispatcher.addCallback(this, pickerBack)
        onBackPressedDispatcher.addCallback(this, flashBack)
        onBackPressedDispatcher.addCallback(this, eyeBack)
        // Landscape body: violet roller = exposure, amber roller = the look, a lens well, an HDR switch.
        val (eLight, eMid, eDark) = Toy.exposureRoller()
        val (lLight, lMid, lDark) = Toy.lookRoller()
        exposureRoller = Roller(this, eLight, eMid, eDark).apply {
            contentDescription = "曝光滚轮：左右滚动调整，点按切换或归零，长按切换自动 / 手动"
            onStep = { s -> if (store.flag(Settings.MANUAL)) stepManual(s) else changeEv(s) }
            onTap = {
                if (store.flag(Settings.MANUAL)) chooseManual(if (manualKey == Settings.ISO) Settings.SHUTTER else Settings.ISO)
                else if (evStops != 0.0) changeEv(-(evStops * 3).roundToInt())
            }
            onLongPress = { toggleManual() }
        }
        fun wheel(key: String, what: String) = org.photoall.film.ui.ScaleWheel(this).apply {
            val setting = Settings.byKey.getValue(key) as org.photoall.film.settings.Setting.Slider
            range = setting.min.toInt()..setting.max.toInt()
            value = store[key].toInt()
            labelOf = if (key == Settings.ISO) { t -> if (t % 3 == 0) "${Settings.iso(t.toFloat())}" else null }
                else { t -> if (t % 3 == 0) Settings.shutterLabel(t.toFloat()).replace("1/", "") else null }
            contentDescription = "$what：上下拨动调整，长按切换自动 / 手动"
            onStep = { s -> stepManual(s, key) }
            onLongPress = { toggleManual() }
        }
        isoWheel = wheel(Settings.ISO, "ISO")
        shutterWheel = wheel(Settings.SHUTTER, "快门")
        lookRoller = Roller(this, lLight, lMid, lDark).apply {
            contentDescription = "胶卷滚轮：左右滚动换片，点按换类别，长按在取景框里挑选"
            onStep = { s -> if (store.flag(Settings.SWIPE_PRESETS)) stepPreset(s) else stepLook(s) }
            onTap = {
                lookPage = (lookPage + 1) % 3
                haptics.play(Haptics.Event.SEGMENT)
                coach?.event("page")
                updateLabels()
                if (pickerOpen) fillPicker(animate = true)
            }
            onLongPress = { if (pickerOpen) closePicker() else openPicker() }
        }
        lensWell = LensWell(this).apply {
            contentDescription = "焦距：拖动旋钮选择镜头"
            onSelect = { i -> options.getOrNull(i)?.let { selectLens(it) } }
        }
        amPill = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 20f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            includeFontPadding = false
            setPadding(0, 0, 0, dp(5)) // the key's face sits above its side
            setOnClickListener { toggleManual() }
        }
        fun readout(color: Int) = TextView(this).apply {
            textSize = 13f
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
            setTextColor(color)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        exposureReadout = readout(eMid)
        lookReadout = readout(lMid)
        counterReadout = readout(Toy.INK).apply { textSize = 16f }
        // EV: a button that shows the bias and opens a ruler in thirds of a stop.
        evButton = LinearLayout(this).apply {
            Style.pressable(this)
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = Style.surface(this@CameraActivity, radiusDp = 14f)
            contentDescription = "曝光补偿"
            addView(evLabel, LinearLayout.LayoutParams(-2, -2))
            addView(label(11f).apply { text = "曝光"; setTextColor(Style.TEXT_2) }, LinearLayout.LayoutParams(-2, -2))
            setOnLongClickListener {
                // hold to switch between automatic and manual exposure
                val manual = !store.flag(Settings.MANUAL)
                store[Settings.MANUAL] = if (manual) 1f else 0f
                status.text = if (manual) "手动曝光：左右拖动刻度调 ISO 和快门（长按此键回到自动）" else "已回到自动曝光"
                haptics.play(Haptics.Event.LOCKED)
                true
            }
            setOnClickListener {
                if (store.flag(Settings.MANUAL)) {
                    if (dialPinned) status.text = "长按“曝光”回到自动曝光"
                    else { evOpen = !evOpen; haptics.play(Haptics.Event.SEGMENT); updateLabels() }
                    return@setOnClickListener
                }
                if (dialPinned) {
                    // the ruler is always out: the button returns the bias to zero
                    if (evStops != 0.0) changeEv(-(evStops * 3).roundToInt())
                    return@setOnClickListener
                }
                evOpen = !evOpen
                haptics.play(Haptics.Event.SEGMENT)
                updateLabels()
            }
        }
        evDial = RulerDial(this).apply {
            onHold = { toggleShutterHigh() }
            onStep = { changeEv(it) }
            onReset = { changeEv(-(evStops * 3).roundToInt()) }
        }
        dialRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Style.surface(this@CameraActivity, radiusDp = 14f)
            setPadding(0, 0, 0, 0)
            contentDescription = "曝光刻度：左右拖动按 1/3 档调整，双击归零"
            addView(evDial, LinearLayout.LayoutParams(-1, -2))
            visibility = View.GONE
        }
        manualDial = RulerDial(this).apply {
            onHold = { toggleShutterHigh() }
            onStep = { stepManual(it) }
            onReset = {
                // double tap: back to the settings' defaults (ISO 200, 1/125)
                store[manualKey] = Settings.byKey.getValue(manualKey).default
                haptics.play(Haptics.Event.STOP)
            }
        }
        isoChip = manualChip("ISO") { chooseManual(Settings.ISO) }
        shutterChip = manualChip("快门") { chooseManual(Settings.SHUTTER) }
        manualRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = Style.surface(this@CameraActivity, radiusDp = 14f)
            setPadding(dp(6), 0, 0, 0)
            contentDescription = "手动曝光：点 ISO 或快门选择，左右拖动刻度调整"
            // the two values as a little segmented pill; the ruler moves the raised one
            addView(LinearLayout(this@CameraActivity).apply {
                setPadding(dp(3), dp(3), dp(3), dp(3))
                background = GradientDrawable().apply { cornerRadius = dp(17).toFloat(); setColor(Style.BG) }
                addView(isoChip, LinearLayout.LayoutParams(-2, dp(28)))
                addView(shutterChip, LinearLayout.LayoutParams(-2, dp(28)).apply { marginStart = dp(2) })
            }, LinearLayout.LayoutParams(-2, -2))
            addView(manualDial, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(4) })
            visibility = View.GONE
        }
        controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(4))
            // the EV ruler and manual focus rows open and close smoothly
            layoutTransition = android.animation.LayoutTransition().apply {
                enableTransitionType(android.animation.LayoutTransition.CHANGING)
                setDuration(220)
            }
        }
        // Shown for a few seconds when the phone is turned; tapping it switches layout.
        rotateButton = org.photoall.film.ui.RotateHint(this).apply {
            setOnClickListener { haptics.play(Haptics.Event.LOCKED); rotateTo(offeredOrientation) }
        }
        viewfinderFrame = ViewfinderFrame(this).apply {
            addView(viewfinder, FrameLayout.LayoutParams(-1, -1))
            addView(curtain, FrameLayout.LayoutParams(-1, -1)) // under the corner mask
            addView(shotFx, FrameLayout.LayoutParams(-1, -1)) // the style's flash of a shot, over the curtain
            addView(this@CameraActivity.overlay, FrameLayout.LayoutParams(-1, -1)) // not View.overlay
            addView(lensRow, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(10) })
            addView(zoomBar, FrameLayout.LayoutParams(-1, dp(56 + ZoomBar.READOUT.toInt()), Gravity.BOTTOM).apply { bottomMargin = dp(6); marginStart = dp(14); marginEnd = dp(14) })
            addView(facingButton, FrameLayout.LayoutParams(dp(32), dp(32), Gravity.BOTTOM or Gravity.END).apply {
                bottomMargin = dp(12); marginEnd = dp(12)
            })
            addView(pickerPanel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            // landscape manual focus: along the right edge, below the histogram
            // its top clears the histogram (10 dp down, 56 dp tall), it runs to the bottom
            addView(focusRail, FrameLayout.LayoutParams(dp(120), -1, Gravity.END).apply {
                topMargin = dp(76); bottomMargin = dp(10); marginEnd = dp(6)
            })
            // the rotate offer: a quarter of glass in the picture's lower left corner
            addView(rotateButton, FrameLayout.LayoutParams(dp(96), dp(96), Gravity.BOTTOM or Gravity.START))
        }
        attachLayout()
        startOrientationWatch()
        sweepLeftovers()
        // adb: `am start ... --ei orientation 0` opens straight in landscape (layout checks).
        if (intent.hasExtra("orientation")) chosenOrientation = intent.getIntExtra("orientation", 1)
        savedInstanceState?.let { chosenOrientation = it.getInt("orientation", chosenOrientation) }
        if (chosenOrientation != ActivityInfo.SCREEN_ORIENTATION_PORTRAIT) requestedOrientation = chosenOrientation

        store.onChange { key -> onSettingChanged(key) }
        updateLabels()
        // the last launch ended badly: offer its report to send (nothing is sent by itself)
        // The last run ended badly: its report first, before the GPU engine and the camera
        // start (a phone that crashes in either would never show it otherwise), and with safe
        // settings already applied when the crashes repeat. The heavy start waits for the report.
        // X17U: a preset for every film with its recommended paper, once
        runCatching { Presets.seedBuiltins(this, FilmEngine.filmStocks, FilmEngine.papers) }
            .onFailure { android.util.Log.w(X17u.TAG, "built-in presets", it) }
        val report = org.photoall.film.CrashReport.pending(this)
        org.photoall.film.CrashReport.onRecovered = { thread, _ -> onThreadRecovered(thread) }
        if (report != null) showCrashReport(report) { startEngineAndCamera() } else startEngineAndCamera()
    }

    private var heavyStarted = false

    /** The GPU engine and the camera: what may crash on a phone we have not met. */
    private fun startEngineAndCamera() {
        if (heavyStarted || isFinishing || isDestroyed) return
        heavyStarted = true
        status.text = "正在启动胶片引擎…"
        // HDR+ was on when it was retired: said once
        getSharedPreferences("film-settings", MODE_PRIVATE).let { f ->
            if (f.getBoolean(SettingsStore.HDR_RETIRED_NOTICE, false)) {
                f.edit().remove(SettingsStore.HDR_RETIRED_NOTICE).apply()
                val text = "HDR+ 多帧合成已停用，现在每次拍单张；RAW 与其他功能不受影响"
                android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_LONG).show()
                org.photoall.film.CrashReport.event(text)
            }
        }
        // the system was updated: what was learnt about this phone was cleared (PhotoAllApp)
        getSharedPreferences("camera_quirks", MODE_PRIVATE).let { q ->
            if (q.getBoolean("quirks_reset_notice", false)) {
                q.edit().remove("quirks_reset_notice").apply()
                val text = "系统已更新，之前为这台手机做的兼容降级已全部重置，会重新检测；再遇到问题仍会自动处理并提示"
                android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_LONG).show()
                org.photoall.film.CrashReport.event(text)
            }
        }
        engineThread.later {
            try {
                Log.i(TAG, "engine: starting")
                engine = FilmEngine.create(assets)
                Log.i(TAG, "engine: ready (${engine?.deviceName})")
                val notice = FilmEngine.notice(this)
                runOnUiThread { status.text = "GPU：${engine?.deviceName}"; notice?.let { degraded(it) } }
                bakeLut()
            } catch (e: Throwable) {
                Log.e(TAG, "engine: failed to start", e)
                runOnUiThread { degraded("胶片引擎无法启动：${e.message}") }
            }
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) bindCamera()
        else permission.launch(Manifest.permission.CAMERA)
    }

    /**
     * Portrait (the design's 取景 board): the top bar, the 3:4 viewfinder, then the lens
     * chips, the film card with the EV button, and the thumbnail / shutter / settings row
     * in the thumb's reach. Landscape: viewfinder | scrolling column of the same controls
     * (top bar first) | shutter rail. The views are built once and re-parented.
     */
    private fun attachLayout() {
        flashDock?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        flashDock = null
        flashBack.isEnabled = false
        overlay.readoutAlpha = 1f
        overlay.histogramAlpha = 1f
        val landscape = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        fillTopBar(landscape)
        fillControls(landscape)
        if (provider != null) buildZoomButtons() // lens button widths follow the orientation
        if (eyepiece) restoreEyeHidden()
        (controls.parent as? android.view.ViewGroup)?.removeView(controls)
        (topBar.parent as? android.view.ViewGroup)?.removeView(topBar)
        viewfinderFrame.landscape = landscape
        // The live viewfinder never leaves the stage (taking a GL surface out of the window
        // ends it, and the camera with it); each layout holds an empty slot of its shape,
        // and the stage lays the viewfinder over the slot.
        if (!::stage.isInitialized) {
            stage = Stage()
            setContentView(stage)
        }
        val slot = ViewfinderFrame(this).also { it.landscape = landscape }
        val finderHost = FrameLayout(this).apply {
            // portrait: right under the top bar (spare height goes below, toward the controls)
            addView(slot, FrameLayout.LayoutParams(-2, -2,
                if (landscape) Gravity.CENTER else Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        }
        for (v in listOf(thumbnail, shutter, quickButton)) (v.parent as? android.view.ViewGroup)?.removeView(v)
        styleForBody(landscape)
        frameCount.setTextColor(if (landscape) 0xfff2f0ea.toInt() else Style.TEXT)
        frameCount.textSize = if (landscape) 16f else 20f
        frameNote.setTextColor(if (landscape) 0xffb4ada3.toInt() else Style.TEXT_2)
        status.setTextColor(if (landscape) 0xffd8d4cc.toInt() else Style.TEXT_2)
        modeLabel.setTextColor(if (landscape) 0xffb4ada3.toInt() else Style.TEXT_2)
        val skinned = org.photoall.film.ui.Skin.active
        overlay.frameAround = if (landscape) org.photoall.film.ui.Toy.SOCKET else Style.BG
        if (skinned) frameCount.typeface = org.photoall.film.ui.Skin.figures()
        stage.show(slot, LinearLayout(this).apply {
            orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            setBackgroundColor(Style.BG)
            if (skinned && !landscape) background = org.photoall.film.ui.Skin.Backdrop(resources.displayMetrics.density, false)
            if (landscape) {
                // the phone as a toy camera: the viewfinder sunk in the middle, controls either side
                background = if (skinned) org.photoall.film.ui.Skin.Backdrop(resources.displayMetrics.density, true)
                    else org.photoall.film.ui.ToyBackground(resources.displayMetrics.density)
                clipChildren = false
                val body = filmBodyActive()
                if (body) syncFilmBody()
                val side = if (body) bodyColumnWidth() else dp(158)
                addView(FitColumn(this@CameraActivity, if (body) filmSide(left = true) else toySide(left = true)), LinearLayout.LayoutParams(side, -1))
                // the well wraps the picture exactly (no bands either side); the space left over
                // is body, not black
                finderHost.removeView(slot)
                finderHost.clipChildren = false
                finderHost.addView(FrameLayout(this@CameraActivity).apply {
                    background = org.photoall.film.ui.Well(resources.displayMetrics.density, 22f)
                    setPadding(dp(5), dp(5), dp(5), dp(5))
                    addView(slot, FrameLayout.LayoutParams(-2, -2))
                }, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
                addView(finderHost, LinearLayout.LayoutParams(0, -1, 1f).apply { topMargin = dp(8); bottomMargin = dp(8) })
                addView(FitColumn(this@CameraActivity, if (body) filmSide(left = false) else toySide(left = false)), LinearLayout.LayoutParams(side, -1))
            } else {
                addView(topBar, LinearLayout.LayoutParams(-1, dp(52)))
                // viewfinder and controls together under the top bar; spare height goes
                // below them, toward the shutter
                finderHost.removeView(slot)
                val shutterRow = gridRow(
                    cell(thumbnail, 1f, dp(52)),
                    cell(shutter, 1f, dp(80)),
                    cell(quickButton, 1f, dp(52)),
                    height = dp(96),
                ).apply { setPadding(dp(20), 0, dp(20), dp(4)) }
                // the shutter's ring is never cut by a narrow cell (a large display size leaves a
                // third of the width under its 80 dp)
                shutterRow.clipChildren = false
                for (i in 0 until shutterRow.childCount) (shutterRow.getChildAt(i) as? android.view.ViewGroup)?.apply { clipChildren = false; clipToPadding = false }
                val high = shutterHigh()
                if (high) {
                    // inside the controls, which keep their own margins: no second pair
                    shutterRow.setPadding(0, 0, 0, dp(4))
                    controls.clipChildren = false
                    // the shutter, the album and the settings where the exposure bar was (in
                    // reach of a thumb); the exposure bar at the foot of the screen
                    // no animation: a row removed with one keeps its parent until it ends
                    val transition = controls.layoutTransition
                    controls.layoutTransition = null
                    val at = controls.indexOfChild(dialRow).takeIf { it >= 0 } ?: controls.childCount
                    for (v in listOf(dialRow, manualRow)) controls.removeView(v)
                    controls.addView(shutterRow, at.coerceAtMost(controls.childCount), LinearLayout.LayoutParams(-1, dp(96)).apply { topMargin = dp(4) })
                    controls.layoutTransition = transition
                }
                addView(FinderColumn(this@CameraActivity, slot, controls).apply {
                    onSpare = { spare, finder -> pinDial(spare, finder) }
                }, LinearLayout.LayoutParams(-1, 0, 1f))
                if (high) addView(LinearLayout(this@CameraActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(16), 0, dp(16), dp(10))
                    addView(dialRow, LinearLayout.LayoutParams(-1, -2))
                    addView(manualRow, LinearLayout.LayoutParams(-1, -2))
                })
                else addView(shutterRow)
            }
            setOnApplyWindowInsetsListener { view, insets ->
                // Keep clear of the navigation bar and the camera cutout; the status bar is hidden.
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                if (landscape) view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                else {
                    // Portrait: the top bar uses the band beside the camera hole instead of
                    // sitting under it; only a wide notch in the middle pushes it down.
                    val top = topBarClearance(insets)
                    view.setPadding(bars.left, top, bars.right, bars.bottom)
                }
                insets
            }
        })
        // 拍摄录屏 follows the screen's new shape
        windowManager.currentWindowMetrics.bounds.let {
            org.photoall.film.reel.Reel.screenChanged(it.width(), it.height(), resources.displayMetrics.densityDpi)
        }
        // the film body starts at the wall until a roll is loaded
        if (filmBodyActive()) { if (!bodyPrefs.getBoolean("loaded", false)) showFilmWall() } else hideFilmWall()
        updateFocusControls() // portrait shows the focus row, landscape the rail
        hideStatusBar()
    }

    // ----- landscape: the toy camera body ---------------------------------------------------------

    /**
     * Left hand: settings and flash, A/M and the HDR switch, the exposure roller, the album
     * and the settings sheet. Right hand: the frame counter and lens flip, the lens well,
     * the shutter, the look roller.
     */
    private fun toySide(left: Boolean): View {
        val density = resources.displayMetrics.density
        fun detach(vararg v: View) = v.forEach { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        fun caption(text: String) = TextView(this).apply {
            this.text = text
            textSize = 9.5f
            letterSpacing = 0.06f
            setTextColor(Toy.INK2)
            maxLines = 1
        }
        /** A key sitting in its socket: the socket a little larger, the key free to sink into it. */
        fun socket(v: View, key: Int, radiusDp: Float = -1f): View {
            detach(v)
            return FrameLayout(this).apply {
                clipChildren = false
                clipToPadding = false
                background = org.photoall.film.ui.Well(density, radiusDp)
                addView(v, FrameLayout.LayoutParams(key, key, Gravity.CENTER))
            }
        }
        fun row(vararg views: View) = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            views.forEachIndexed { i, v ->
                val lp = v.layoutParams as? LinearLayout.LayoutParams
                addView(v, (lp ?: LinearLayout.LayoutParams(-2, -2)).apply { if (i > 0) marginStart = dp(10) })
            }
        }
        val keySize = dp(50)
        val sock = dp(58)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        if (left) {
            detach(exposureReadout, exposureRoller, isoWheel, shutterWheel)
            val settings = socket(settingsIcon, keySize).apply { layoutParams = LinearLayout.LayoutParams(sock, sock) }
            val flash = socket(flashIcon, keySize).apply { layoutParams = LinearLayout.LayoutParams(sock, sock) }
            val am = socket(amPill, keySize).apply { layoutParams = LinearLayout.LayoutParams(sock, sock) }
            val album = socket(thumbnail, keySize, 16f).apply { layoutParams = LinearLayout.LayoutParams(sock, sock) }
            val sheet = socket(quickButton, keySize).apply { layoutParams = LinearLayout.LayoutParams(sock, sock) }
            col.addView(row(settings, flash))
            (studioEntry.parent as? android.view.ViewGroup)?.removeView(studioEntry)
            col.addView(studioEntry, LinearLayout.LayoutParams(dp(126), keySize).apply { topMargin = dp(8); gravity = Gravity.START })
            (recButton.parent as? android.view.ViewGroup)?.removeView(recButton)
            col.addView(recButton, LinearLayout.LayoutParams(-1, dp(30)).apply { topMargin = dp(8) })
            col.addView(row(am), LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(10) })
            col.addView(caption("A / M"), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })
            // auto: the exposure roller; manual: ISO and shutter wheels side by side, in the same place
            val auto = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                clipChildren = false
                addView(exposureReadout, LinearLayout.LayoutParams(-1, -2))
                addView(exposureRoller, LinearLayout.LayoutParams(-1, dp(62)).apply { topMargin = dp(3) })
                addView(caption("曝光 · 长按切 A/M"), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })
            }
            // the value is read off the wheel at its index mark: no figures above it
            fun wheelColumn(wheel: View, name: String) = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                clipChildren = false
                addView(wheel, LinearLayout.LayoutParams(-1, 0, 1f))
                addView(caption(name).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })
            }
            val manual = LinearLayout(this).apply {
                clipChildren = false
                addView(wheelColumn(isoWheel, "ISO"), LinearLayout.LayoutParams(0, -1, 1f))
                addView(wheelColumn(shutterWheel, "快门 S"), LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = dp(6) })
            }
            val block = FrameLayout(this).apply {
                clipChildren = false
                addView(auto, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_VERTICAL))
                addView(manual, FrameLayout.LayoutParams(-1, -1).apply { marginStart = -dp(6); marginEnd = -dp(6) })
            }
            exposureBlock = auto
            manualBlock = manual
            blocksManual = null
            col.addView(block, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(4) })
            col.addView(row(album, sheet), LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(10) })
            syncExposureBlocks(animate = false)
        } else {
            detach(counterReadout, lensWell, lookReadout, lookRoller, lookCaption)
            lookCaption.textSize = 9.5f
            lookCaption.letterSpacing = 0.06f
            lookCaption.setTextColor(Toy.INK2)
            lookCaption.maxLines = 1
            val flip = socket(facingButton, dp(38)).apply { layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)) }
            col.addView(LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                clipChildren = false
                addView(counterReadout, LinearLayout.LayoutParams(0, -2, 1f))
                addView(flip)
            })
            col.addView(caption("焦距"), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
            col.addView(lensWell, LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(3) })
            // the shutter: a matte white disc in a dark ring
            col.addView(FrameLayout(this).apply {
                clipChildren = false
                addView(socket(shutter, dp(96)), FrameLayout.LayoutParams(dp(106), dp(106), Gravity.CENTER))
            }, LinearLayout.LayoutParams(-1, dp(114)).apply { topMargin = dp(8) })
            col.addView(lookReadout, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
            col.addView(lookRoller, LinearLayout.LayoutParams(-1, dp(62)).apply { topMargin = dp(3) })
            col.addView(lookCaption, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })
        }
        return col
    }

    /** Raised keys, the chrome shutter and light ink on the body; the flat look in portrait. */
    private fun styleForBody(body: Boolean) {
        val density = resources.displayMetrics.density
        for (v in listOf(settingsIcon, flashIcon, quickButton, amPill)) {
            v.background = if (body) SoftKey(density, depth = 5f) else when (v) {
                quickButton -> Style.surface(this, radiusDp = 26f)
                else -> Style.surface(this, fill = Color.TRANSPARENT, radiusDp = 24f)
            }
            if (body) Toy.press(v, 2.5f * density) else v.stateListAnimator = null
        }
        if (!body) Style.pressable(quickButton)
        // portrait: the front / back switch goes back onto the picture's lower right
        if (!body && facingButton.parent !== viewfinderFrame) {
            (facingButton.parent as? android.view.ViewGroup)?.removeView(facingButton)
            viewfinderFrame.addView(facingButton, FrameLayout.LayoutParams(dp(32), dp(32), Gravity.BOTTOM or Gravity.END).apply {
                bottomMargin = dp(12); marginEnd = dp(12)
            })
        }
        facingButton.background = if (body) SoftKey(density, depth = 4f) else
            GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x80151515.toInt()) }
        if (body) Toy.press(facingButton, 2 * density) else Style.pressable(facingButton)
        // its icon in the body's ink (dark on a light theme's keys), light on the picture in portrait
        facingButton.setImageDrawable(Icon(Icon.Kind.FLIP, if (body) Toy.INK else 0xfff2f0ea.toInt(), 1.8f))
        // icons sit a little higher on a raised key (its face is above its side)
        for (v in listOf(settingsIcon, flashIcon, quickButton))
            if (body) v.setPadding(dp(15), dp(14), dp(15), dp(16)) else v.setPadding(dp(13), dp(13), dp(13), dp(13))
        quickButton.setImageDrawable(Icon(Icon.Kind.GRID, if (body) Toy.INK else Style.TEXT))
        settingsIcon.setImageDrawable(Icon(Icon.Kind.TUNE, if (body) Toy.INK else Style.TEXT))
        shutter.background = if (body) SoftKey(density, depth = 7f,
            face = intArrayOf(0xfff6f5f2.toInt(), 0xffe4e3df.toInt(), 0xffc7c6c1.toInt())) else Style.shutter(this)
        if (body) Toy.press(shutter, 3 * density) else shutter.stateListAnimator = null
        // the thumbnail in its socket: inset a little, rounded like it
        thumbnail.background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(Style.SURFACE); if (!body) setStroke(1, Style.HAIRLINE) }
        if (body) Toy.press(thumbnail, 2 * density) else thumbnail.stateListAnimator = null
        // in landscape the lens well replaces the lens buttons on the picture
        lensRow.visibility = if (body) View.GONE else View.VISIBLE
        // the status line rides on the picture's lower left in landscape
        (status.parent as? android.view.ViewGroup)?.removeView(status)
        status.background = null
        status.setPadding(0, 0, 0, 0)
        // landscape: the picture's corners follow the well's (the overlay masks the GL
        // surface; the frame's own children are clipped to the same shape)
        overlay.cornerRadius = if (body) dp(17).toFloat() else 0f
        overlay.cornerColor = Toy.SOCKET
        viewfinderFrame.outlineProvider = if (body) object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) =
                outline.setRoundRect(0, 0, view.width, view.height, dp(17).toFloat())
        } else android.view.ViewOutlineProvider.BACKGROUND
        viewfinderFrame.clipToOutline = body
        if (org.photoall.film.ui.Skin.active) {
            // the style's own shutter and keys, in both layouts
            val face = org.photoall.film.ui.Skin.Shutter(density)
            shutter.background = face
            shotFx.onFire = { face.shotAt = org.photoall.film.ui.Skin.time }
            for (v in listOf(settingsIcon, flashIcon, quickButton, amPill)) v.background = org.photoall.film.ui.Skin.Key(density)
            facingButton.background = org.photoall.film.ui.Skin.Key(density)
            val ink = Style.TEXT
            facingButton.setImageDrawable(Icon(Icon.Kind.FLIP, ink, 1.8f))
            quickButton.setImageDrawable(Icon(Icon.Kind.GRID, ink))
            settingsIcon.setImageDrawable(Icon(Icon.Kind.TUNE, ink))
        }
    }

    private fun toggleManual() {
        haptics.play(Haptics.Event.LOCKED)
        if (store.flag(Settings.MANUAL)) leaveManual() else enterManual()
    }

    /** The look roller: one step through films, papers or LUTs (the card's category). */
    private fun stepLook(step: Int) {
        val count = when (lookPage) { 0 -> FilmEngine.filmStocks.size + 1; 1 -> FilmEngine.papers.size + 1; else -> LutLibrary.count }
        val now = lookIndex(lookPage)
        val next = now + step
        if (next < 0 || next >= count) { haptics.play(Haptics.Event.LIMIT); return }
        haptics.play(Haptics.Event.TICK)
        applyPick(lookPage, next)
    }

    /** Where the look in use sits in the picker's list for [page] (0 = straight / scan / none). */
    private fun lookIndex(page: Int) = when (page) {
        0 -> if (store.flag(Settings.FILM_ON)) store["film"].toInt() + 1 else 0
        1 -> if (store.flag(Settings.PRINT_ON)) store["paper"].toInt() + 1 else 0
        else -> if (store.flag(Settings.LUT_ON)) chosenLut() else 0
    }

    /**
     * Manual exposure starts from what the meter reads now, so nothing jumps when it begins.
     */
    private fun enterManual() {
        if (store.flag(Settings.MANUAL)) return
        exposure?.live?.let { live ->
            val iso = (3 * ln(live.iso / 100.0) / ln(2.0)).roundToInt().coerceIn(0, 18)
            val shutter = (3 * ln(live.timeNs / 1e9 * 8000) / ln(2.0)).roundToInt().coerceIn(0, 39)
            store[Settings.ISO] = iso.toFloat()
            store[Settings.SHUTTER] = shutter.toFloat()
        }
        store[Settings.MANUAL] = 1f
    }

    private fun leaveManual() {
        if (store.flag(Settings.MANUAL)) store[Settings.MANUAL] = 0f
    }

    /** The body's readouts, switch and A/M key follow the settings. */
    private fun showBody(manual: Boolean, hdrOn: Boolean) {
        amPill.text = if (manual) "M" else "A"
        amPill.setTextColor(if (manual) Toy.AMBER else Toy.INK)
        amPill.contentDescription = if (manual) "手动曝光（点按回到自动）" else "自动曝光（点按切到手动）"
        syncExposureBlocks()
        exposureReadout.swapText(if (manual) {
            if (manualKey == Settings.ISO) "ISO ${Settings.iso(store[Settings.ISO])}" else Settings.shutterLabel(store[Settings.SHUTTER])
        } else if (evStops == 0.0) "EV ±0.0" else "EV %+.1f".format(evStops))
        val name = when (lookPage) {
            0 -> if (store.flag(Settings.FILM_ON)) CanisterView.displayName(filmName()) else "直出"
            1 -> if (store.flag(Settings.PRINT_ON)) paperName(FilmEngine.papers[store["paper"].toInt().coerceIn(0, FilmEngine.papers.lastIndex)]) else "直接扫描"
            else -> if (store.flag(Settings.LUT_ON) && chosenLut() != 0) LutLibrary.name(chosenLut()) else "无 LUT"
        }
        lookReadout.swapText(name)
        lookCaption.text = "${lookNames[lookPage]} · 点按换类"
        counterReadout.swapText("${rollFrame() + 1}/$ROLL_LENGTH")
    }

    // ----- the look card and its picker -------------------------------------------------------

    private val lookNames = listOf("胶卷", "相纸", "LUT")

    /** The card's page: its picture, name, and a line naming the category in the accent. */
    private fun fillCard(filmOn: Boolean, printOn: Boolean, paper: String, lut: Pair<Int, Float>) {
        canister.visibility = if (lookPage == 0) View.VISIBLE else View.GONE
        swatch.visibility = if (lookPage == 0) View.GONE else View.VISIBLE
        val detail = when (lookPage) {
            0 -> {
                recipeSummary.text = if (filmOn) CanisterView.displayName(filmName()) else "直出（无胶片）"
                if (filmOn) Regex("(\\d+)[a-z]?$").find(filmName())?.groupValues?.get(1)?.let { "ISO $it" } ?: "" else "不套胶片"
            }
            1 -> {
                swatch.show(if (printOn) Swatch.Kind.PAPER else Swatch.Kind.SCAN, paper)
                recipeSummary.text = if (printOn) paperName(paper) else "直接扫描"
                if (!filmOn) "直出时不用" else if (printOn) "印放" else "不印放，扫描底片"
            }
            else -> {
                val chosen = lut.first
                swatch.show(if (chosen == 0) Swatch.Kind.NONE else Swatch.Kind.LUT, LutLibrary.name(chosen))
                recipeSummary.text = if (chosen == 0) "无 LUT" else LutLibrary.name(chosen)
                if (chosen == 0) "不套 LUT" else "${LutLibrary.group(chosen)} · %.0f%%".format(lut.second * 100)
            }
        }
        recipeSub.text = android.text.SpannableStringBuilder().apply {
            append(lookNames[lookPage])
            setSpan(android.text.style.ForegroundColorSpan(Style.ACCENT), 0, length, 0)
            if (detail.isNotEmpty()) append("  ").append(detail)
        }
        for (i in 0 until pageDots.childCount) pageDots.getChildAt(i).background =
            GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(if (i == lookPage) Style.ACCENT else Style.TEXT_3) }
    }

    /** Sideways drags on the card turn its page; taps and long presses stay the card's. */
    private fun cardSwipe() = object : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var dragging = false
        private val slop = android.view.ViewConfiguration.get(this@CameraActivity).scaledTouchSlop

        override fun onTouch(v: View, e: android.view.MotionEvent): Boolean {
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; dragging = false }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    if (!dragging && abs(dx) > slop && abs(dx) > abs(e.rawY - downY)) {
                        dragging = true
                        v.cancelLongPress()
                        v.isPressed = false
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    if (dragging) {
                        cardContent.translationX = dx * 0.6f
                        cardContent.alpha = 1f - (abs(dx) / v.width).coerceAtMost(0.6f)
                        return true
                    }
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> if (dragging) {
                    dragging = false
                    val dx = e.rawX - downX
                    val step = if (e.actionMasked == android.view.MotionEvent.ACTION_UP && abs(dx) > dp(44)) (if (dx < 0) 1 else -1) else 0
                    // X17U: the swipe steps through the presets (a tap on the card still turns the page)
                    if (step != 0 && store.flag(Settings.SWIPE_PRESETS)) swipePreset(step) else turnPage(step)
                    // the card must not take the end of a drag as a tap
                    val cancel = android.view.MotionEvent.obtain(e).apply { action = android.view.MotionEvent.ACTION_CANCEL }
                    v.onTouchEvent(cancel)
                    cancel.recycle()
                    return true
                }
            }
            return false
        }
    }

    /**
     * X17U: the next (1) or previous (-1) preset (工具 → 预设, in their order, round the end).
     * False when there are none to step to.
     */
    private var lastPresetCreated = -1L

    private fun stepPreset(step: Int): Boolean {
        val presets = Presets.swipeable(this)
        if (presets.isEmpty()) {
            haptics.play(Haptics.Event.LIMIT)
            android.util.Log.i(X17u.TAG, "preset step $step: none saved")
            android.widget.Toast.makeText(this, "还没有预设：在「工具 → 预设」里把喜欢的胶卷、相纸与风格存成预设，之后左右滑动即可切换", android.widget.Toast.LENGTH_LONG).show()
            return false
        }
        // the one last stepped to while it still holds (two presets alike would loop otherwise)
        val here = presets.indexOfFirst { it.created == lastPresetCreated && Presets.matches(it, store) }
            .takeIf { it >= 0 } ?: presets.indexOfFirst { Presets.matches(it, store) }
        val next = if (here < 0) (if (step > 0) 0 else presets.lastIndex) else ((here + step) % presets.size + presets.size) % presets.size
        val preset = presets[next]
        Presets.apply(preset, store)
        lastPresetCreated = preset.created
        haptics.play(Haptics.Event.TICK)
        status.text = "预设「${preset.name}」（${next + 1}/${presets.size}）"
        android.util.Log.i(X17u.TAG, "preset step $step: ${preset.name} (${next + 1}/${presets.size})")
        updateLabels()
        return true
    }

    /** The card slides the way of the swipe while the preset changes under it. */
    private fun swipePreset(step: Int) {
        val w = recipeCard.width.toFloat()
        cardContent.animate().translationX(-step * w * 0.5f).alpha(0f).setDuration(110)
            .setInterpolator(android.view.animation.AccelerateInterpolator()).withEndAction {
                stepPreset(step)
                cardContent.translationX = step * w * 0.35f
                cardContent.animate().translationX(0f).alpha(1f).setDuration(220)
                    .setInterpolator(android.view.animation.DecelerateInterpolator(2f)).start()
            }.start()
    }

    /** The next (1) or previous (-1) page slides in; 0 springs the card back. */
    private fun turnPage(step: Int) {
        if (step == 0) {
            cardContent.animate().translationX(0f).alpha(1f).setDuration(180)
                .setInterpolator(android.view.animation.OvershootInterpolator(1.2f)).start()
            return
        }
        haptics.play(Haptics.Event.SEGMENT)
        coach?.event("page")
        val w = recipeCard.width.toFloat()
        cardContent.animate().translationX(-step * w * 0.5f).alpha(0f).setDuration(110)
            .setInterpolator(android.view.animation.AccelerateInterpolator()).withEndAction {
                lookPage = (lookPage + step + 3) % 3
                updateLabels()
                cardContent.translationX = step * w * 0.35f
                cardContent.animate().translationX(0f).alpha(1f).setDuration(220)
                    .setInterpolator(android.view.animation.DecelerateInterpolator(2f)).start()
                if (pickerOpen) fillPicker(animate = true)
            }.start()
    }

    /** Long press: the lenses step aside and the looks of the card's category rise in their place. */
    private fun openPicker() {
        pickerOpen = true
        pickerBack.isEnabled = true
        haptics.play(Haptics.Event.LOCKED)
        fillPicker(animate = false)
        val portraitNow = resources.configuration.orientation != android.content.res.Configuration.ORIENTATION_LANDSCAPE
        for (v in if (portraitNow) listOf(lensRow, facingButton) else emptyList())
            v.animate().alpha(0f).translationY(dp(10).toFloat()).scaleX(0.9f).scaleY(0.9f).setStartDelay(0).setDuration(140)
                .setInterpolator(android.view.animation.AccelerateInterpolator()).withEndAction { v.visibility = View.INVISIBLE }.start()
        // The shade rises first; the title, the looks (from the middle outwards) and the
        // tabs follow it in turn, each landing softly.
        val ease = LookPicker.EASE
        pickerPanel.animate().cancel()
        pickerPanel.visibility = View.VISIBLE
        pickerPanel.alpha = 0f
        pickerPanel.translationY = dp(28).toFloat()
        pickerPanel.animate().alpha(1f).translationY(0f).setStartDelay(40).setDuration(320).setInterpolator(ease).start()
        fun rise(v: View, delay: Long, by: Int) {
            v.animate().cancel()
            v.alpha = 0f
            v.translationY = dp(by).toFloat()
            v.animate().alpha(1f).translationY(0f).setStartDelay(delay).setDuration(340).setInterpolator(ease).start()
        }
        rise(pickerTitle, 90, 10)
        picker.bloom(dp(26).toFloat())
        rise(pickerTabs, 200, 14)
        coach?.event("picker_open")
    }

    private fun closePicker() {
        if (!pickerOpen) return
        pickerOpen = false
        coach?.event("picker_close")
        main.removeCallbacks(fadePickerHint)
        syncLutDial()
        pickerBack.isEnabled = false
        pendingPick?.let { main.removeCallbacks(it); it.run() }
        pendingPick = null
        // the reverse, quicker: tabs and title go first, the looks drop, the shade sinks last
        val accel = android.view.animation.AccelerateInterpolator(1.4f)
        pickerTabs.animate().cancel()
        pickerTabs.animate().alpha(0f).translationY(dp(10).toFloat()).setStartDelay(0).setDuration(120).setInterpolator(accel).start()
        pickerTitle.animate().cancel()
        pickerTitle.animate().alpha(0f).translationY(dp(6).toFloat()).setStartDelay(0).setDuration(120).setInterpolator(accel).start()
        picker.sink(dp(22).toFloat(), 150)
        pickerPanel.animate().cancel()
        pickerPanel.animate().alpha(0f).translationY(dp(24).toFloat()).setStartDelay(70).setDuration(190)
            .setInterpolator(accel).withEndAction { pickerPanel.visibility = View.GONE }.start()
        val portrait = resources.configuration.orientation != android.content.res.Configuration.ORIENTATION_LANDSCAPE
        for (v in if (portrait) listOf(lensRow, facingButton) else emptyList()) {
            v.visibility = View.VISIBLE
            v.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f).setStartDelay(170).setDuration(300)
                .setInterpolator(LookPicker.EASE).start()
        }
    }

    /** The strip for the card's category, with the look in use in the middle. */
    private fun fillPicker(animate: Boolean) {
        val (items, selected) = when (lookPage) {
            0 -> (listOf(LookPicker.Item("直出") { c -> CanisterView(c) }) + FilmEngine.filmStocks.map { stock ->
                LookPicker.Item(CanisterView.displayName(stock)) { c -> CanisterView(c).apply { this.stock = stock } }
            }) to (if (store.flag(Settings.FILM_ON)) store["film"].toInt() + 1 else 0)
            1 -> (listOf(LookPicker.Item("直接扫描") { c -> Swatch(c).apply { show(Swatch.Kind.SCAN) } }) + FilmEngine.papers.map { paper ->
                LookPicker.Item(paperName(paper)) { c -> Swatch(c).apply { show(Swatch.Kind.PAPER, paper) } }
            }) to (if (store.flag(Settings.PRINT_ON)) store["paper"].toInt() + 1 else 0)
            else -> (0 until LutLibrary.count).map { i ->
                LookPicker.Item(LutLibrary.name(i)) { c -> Swatch(c).apply { show(if (i == 0) Swatch.Kind.NONE else Swatch.Kind.LUT, LutLibrary.name(i)) } }
            } to (if (store.flag(Settings.LUT_ON)) chosenLut() else 0)
        }
        pickerTitle.text = if (lookPage == 2) "LUT · 左右滑动挑选 · 在快门上画圈调强度" else "${lookNames[lookPage]} · 左右滑动挑选 · 点画面收起"
        showPickerHint()
        // the families of this page, each with its first look
        pickerGroupOf = when (lookPage) {
            0 -> { i -> FilmEngine.filmStocks.getOrNull(i - 1)?.let { org.photoall.film.settings.LookFamilies.film(it) } }
            1 -> { i -> FilmEngine.papers.getOrNull(i - 1)?.let { org.photoall.film.settings.LookFamilies.paper(it) } }
            else -> { i -> if (i == 0) null else LutLibrary.group(i).ifEmpty { null } }
        }
        val firsts = LinkedHashMap<String, Int>()
        for (i in items.indices) pickerGroupOf(i)?.let { g -> if (g !in firsts) firsts[g] = i }
        pickerGroups = (if (lookPage == 2) firsts.entries.sortedBy { if (it.key == LutLibrary.USER_GROUP) 0 else 1 } else firsts.entries)
            .map { it.key to it.value }
        shownPickerGroup = null
        fillPickerTabs()
        picker.show(items, selected)
        markPickerGroup(selected)
        syncLutDial()
        if (animate) {
            // the new page slides in
            picker.animate().cancel()
            picker.alpha = 0f
            picker.translationX = dp(36).toFloat()
            picker.animate().alpha(1f).translationX(0f).setStartDelay(0).setDuration(260).setInterpolator(LookPicker.EASE).start()
            picker.bloom(dp(10).toFloat(), quick = true)
        }
    }

    /** The strip's how-to line: shown as the strip opens or changes page, gone after four seconds. */
    private val fadePickerHint = Runnable {
        pickerTitle.animate().alpha(0f).setStartDelay(0).setDuration(600)
            .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
    }

    private fun showPickerHint() {
        main.removeCallbacks(fadePickerHint)
        if (pickerTitle.alpha < 1f) pickerTitle.animate().alpha(1f).setStartDelay(0).setDuration(200).start()
        main.postDelayed(fadePickerHint, 4000)
    }

    /** The shutter's strength ring comes in (a LUT being picked) or goes, sweeping. */
    private fun syncLutDial() {
        val want = pickerOpen && lookPage == 2 && store.flag(Settings.LUT_ON) && chosenLut() != 0
        if (!lutDialDragging) lutDial.strength = store[Settings.LUT_STRENGTH]
        if (want == lutDialOn) return
        lutDialOn = want
        lutDialAnim?.cancel()
        lutDialAnim = android.animation.ValueAnimator.ofFloat(lutDial.reveal, if (want) 1f else 0f).apply {
            duration = if (want) 460 else 240
            interpolator = if (want) LookPicker.EASE else android.view.animation.AccelerateInterpolator(1.4f)
            addUpdateListener { lutDial.reveal = it.animatedValue as Float; shutter.invalidate() }
            start()
        }
        if (want) {
            // the ring's glow reaches past the button: its holders must not clip it
            var holder = shutter.parent as? android.view.ViewGroup
            repeat(3) { holder?.clipChildren = false; holder?.clipToPadding = false; holder = holder?.parent as? android.view.ViewGroup }
            // the button gives a small turn as it becomes a dial
            shutter.animate().cancel()
            shutter.rotation = -20f
            shutter.animate().rotation(0f).setDuration(460).setInterpolator(android.view.animation.OvershootInterpolator(1.6f)).start()
        }
    }

    private fun animateDialActive(to: Float) {
        lutDialActiveAnim?.cancel()
        lutDialActiveAnim = android.animation.ValueAnimator.ofFloat(lutDial.active, to).apply {
            duration = if (to > 0f) 180 else 320
            addUpdateListener { lutDial.active = it.animatedValue as Float; shutter.invalidate() }
            start()
        }
    }

    /**
     * Circles drawn on the shutter turn the strength ring while it is out: clockwise for
     * more, anticlockwise for less, a whole turn for the whole range, so the arc's end
     * follows the finger round. The finger may wander past the button; near its centre
     * nothing turns (the angle there is noise). A tap is still the shutter.
     */
    private fun lutDialTouch() = object : View.OnTouchListener {
        var downX = 0f
        var downY = 0f
        var cx = 0f
        var cy = 0f
        var lastAngle: Double? = null
        var turned = 0.0 // degrees, clockwise positive
        var start = 0f
        var lastStep = 0
        override fun onTouch(v: View, e: android.view.MotionEvent): Boolean {
            if (!lutDialOn && !lutDialDragging) return false
            val slop = android.view.ViewConfiguration.get(v.context).scaledTouchSlop
            fun angle(): Double? {
                val rx = e.rawX - cx
                val ry = e.rawY - cy
                return if (Math.hypot(rx.toDouble(), ry.toDouble()) < dp(10)) null
                else Math.toDegrees(Math.atan2(ry.toDouble(), rx.toDouble())) // screen y down: + is clockwise
            }
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    val at = IntArray(2).also { v.getLocationOnScreen(it) }
                    cx = at[0] + v.width / 2f
                    cy = at[1] + v.height / 2f
                    downX = e.rawX; downY = e.rawY
                    turned = 0.0
                    lastAngle = angle()
                    start = store[Settings.LUT_STRENGTH]
                    lastStep = (start * 20).roundToInt()
                    v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(90).start()
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val a = angle()
                    val prev = lastAngle
                    if (a != null && prev != null) {
                        var d = a - prev
                        if (d > 180) d -= 360
                        if (d < -180) d += 360
                        turned += d
                    }
                    lastAngle = a
                    val moved = Math.hypot((e.rawX - downX).toDouble(), (e.rawY - downY).toDouble())
                    if (!lutDialDragging && (Math.abs(turned) > 6 || moved > slop * 2)) {
                        lutDialDragging = true
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                        animateDialActive(1f)
                    }
                    if (lutDialDragging) {
                        val strength = (start + turned / 360.0).toFloat().coerceIn(0f, 1f)
                        lutDial.strength = strength
                        shutter.invalidate()
                        val step = (strength * 20).roundToInt() // a click every 5 %
                        if (step != lastStep) {
                            haptics.play(if (step == 0 || step == 20) Haptics.Event.LIMIT else if (step % 2 == 0) Haptics.Event.STOP else Haptics.Event.TICK)
                            lastStep = step
                        }
                        // past an end the turn does not pile up: turning back moves at once
                        if (start + turned / 360.0 > 1.0) turned = (1.0 - start) * 360.0
                        if (start + turned / 360.0 < 0.0) turned = -start * 360.0
                        val q = (strength * 100).roundToInt() / 100f
                        if (store[Settings.LUT_STRENGTH] != q) store[Settings.LUT_STRENGTH] = q
                    }
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(200)
                        .setInterpolator(android.view.animation.OvershootInterpolator(2f)).start()
                    if (lutDialDragging) {
                        lutDialDragging = false
                        animateDialActive(0f)
                        status.text = "LUT 强度 ${(store[Settings.LUT_STRENGTH] * 100).roundToInt()}%"
                        coach?.event("lut_strength")
                    } else if (e.actionMasked == android.view.MotionEvent.ACTION_UP) v.performClick()
                }
            }
            return true
        }
    }

    /** The page's families; a page without them keeps the row's room, empty (no jump in height). */
    private fun fillPickerTabs() {
        pickerGroupTabs.removeAllViews()
        pickerTabScroll.scrollTo(0, 0)
        pickerTabScroll.visibility = if (pickerGroups.size < 2) View.INVISIBLE else View.VISIBLE
        fun tab(text: String, on: Boolean, strong: Boolean, onClick: () -> Unit) = TextView(this).apply {
            this.text = text
            tag = text
            textSize = if (strong) 12.5f else 12f
            gravity = Gravity.CENTER
            maxLines = 1
            includeFontPadding = false
            setPadding(dp(11), 0, dp(11), 0)
            setOnClickListener { onClick() }
            styleTab(this, on, strong)
        }
        if (pickerGroups.size < 2) return
        for ((g, first) in pickerGroups)
            pickerGroupTabs.addView(tab(g, false, false) {
                haptics.play(Haptics.Event.SEGMENT)
                picker.jumpTo(first)
            }, LinearLayout.LayoutParams(-2, dp(28)).apply { marginEnd = dp(4) })
    }

    private fun styleTab(v: TextView, on: Boolean, strong: Boolean) {
        v.setTextColor(if (on) 0xff1a1712.toInt() else if (strong) 0xfff2f0ea.toInt() else 0xffd8d4cc.toInt())
        v.typeface = if (on || strong) Style.medium else android.graphics.Typeface.DEFAULT
        v.setShadowLayer(if (on) 0f else 4f, 0f, 0f, 0xcc000000.toInt())
        v.background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            if (on) setColor(0xfff2f0ea.toInt()) else { setColor(0x33000000); setStroke(1, 0x40f2f0ea) }
        }
    }

    /** The family of the look in the middle lights up, and its tab comes into view. */
    private fun markPickerGroup(index: Int) {
        val g = pickerGroupOf(index)
        if (g == shownPickerGroup) return
        shownPickerGroup = g
        for (i in 0 until pickerGroupTabs.childCount) {
            val v = pickerGroupTabs.getChildAt(i) as? TextView ?: continue
            styleTab(v, v.tag == g, false)
            if (v.tag == g) pickerTabScroll.post {
                pickerTabScroll.smoothScrollTo((v.left - (pickerTabScroll.width - v.width) / 2).coerceAtLeast(0), 0)
            }
        }
    }

    /** While scrolling: the look in the middle goes to the viewfinder after a short pause. */
    private fun schedulePick(index: Int) {
        pendingPick?.let { main.removeCallbacks(it) }
        val page = lookPage
        pendingPick = Runnable { pendingPick = null; applyPick(page, index) }.also { main.postDelayed(it, 160) }
    }

    private var lastFilmTap = -1
    private var lastFilmTapAt = 0L

    private fun commitPick(index: Int) {
        pendingPick?.let { main.removeCallbacks(it) }
        pendingPick = null
        // X17U: the same film tapped twice: back to that film's defaults
        val now = android.os.SystemClock.uptimeMillis()
        if (lookPage == 0 && index > 0 && index == lastFilmTap && now - lastFilmTapAt < 400) {
            lastFilmTap = -1
            resetFilm(index - 1)
            return
        }
        if (lookPage == 0) { lastFilmTap = index; lastFilmTapAt = now }
        applyPick(lookPage, index)
    }

    /** X17U: film [i] as it comes: on, its default paper, the development parameters at their defaults. */
    private fun resetFilm(i: Int) {
        val film = FilmEngine.filmStocks.getOrNull(i) ?: return
        if (store["film"] != i.toFloat()) store["film"] = i.toFloat()
        if (!store.flag(Settings.FILM_ON)) store[Settings.FILM_ON] = 1f
        Presets.applyDefaultPaper(store, film, FilmEngine.papers)
        Presets.resetDevelop(store)
        haptics.play(Haptics.Event.LOCKED)
        status.text = "已恢复 ${CanisterView.displayName(film)} 的默认"
        android.widget.Toast.makeText(this, "已恢复 ${CanisterView.displayName(film)} 的默认：推荐相纸、冲洗参数默认", android.widget.Toast.LENGTH_SHORT).show()
        updateLabels()
    }

    /** Item [index] of the picker for [page] (0 is always "none": straight out, scan, no LUT). */
    private fun applyPick(page: Int, index: Int) {
        coach?.event("pick")
        fun set(key: String, value: Float) { if (store[key] != value) store[key] = value }
        when (page) {
            0 -> if (index == 0) set(Settings.FILM_ON, 0f) else {
                val changed = store["film"] != (index - 1).toFloat()
                set("film", (index - 1).toFloat()); set(Settings.FILM_ON, 1f)
                // X17U: a film comes with its own paper (the one its notes recommend)
                if (changed) Presets.applyDefaultPaper(store, FilmEngine.filmStocks[index - 1], FilmEngine.papers)
            }
            1 -> if (index == 0) set(Settings.PRINT_ON, 0f) else { set("paper", (index - 1).toFloat()); set(Settings.PRINT_ON, 1f) }
            else -> if (index == 0) set(Settings.LUT_ON, 0f) else if (!store.flag(Settings.LUT_ON) || chosenLut() != index) pickLut(index)
        }
    }

    /** One half of the ISO / shutter pill: its name and value on one line. */
    private fun manualChip(title: String, onClick: () -> Unit) = TextView(this).apply {
        tag = title
        includeFontPadding = false
        gravity = Gravity.CENTER
        maxLines = 1
        setPadding(dp(10), 0, dp(10), 0)
        Style.pressable(this)
        setOnClickListener { onClick() }
    }

    private fun chooseManual(key: String) {
        if (manualKey == key) return
        manualKey = key
        haptics.play(Haptics.Event.SEGMENT)
        showManual()
    }

    /** The chips' values and the ruler for the chosen one (ISO 100..6400, 1/8000..1 s in thirds). */
    private fun showManual() {
        val iso = store[Settings.ISO].toInt()
        val shutter = store[Settings.SHUTTER].toInt()
        for ((chip, key, text) in listOf(Triple(isoChip, Settings.ISO, "${Settings.iso(iso.toFloat())}"),
            Triple(shutterChip, Settings.SHUTTER, Settings.shutterLabel(shutter.toFloat())))) {
            val on = key == manualKey
            chip.background = Style.surface(this, fill = if (on) Style.SURFACE_2 else Color.TRANSPARENT, radiusDp = 14f)
            // sizes in dp: the pill stays one line at any system font size
            chip.text = android.text.SpannableStringBuilder().apply {
                append(chip.tag as String, android.text.style.AbsoluteSizeSpan(10, true), 0)
                setSpan(android.text.style.ForegroundColorSpan(Style.TEXT_2), 0, length, 0)
                append(" ")
                val start = length
                append(text)
                setSpan(android.text.style.AbsoluteSizeSpan(13, true), start, length, 0)
                setSpan(android.text.style.ForegroundColorSpan(if (on) Style.ACCENT else Style.TEXT), start, length, 0)
                setSpan(android.text.style.TypefaceSpan("monospace"), start, length, 0)
                setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), start, length, 0)
            }
        }
        val setting = Settings.byKey.getValue(manualKey) as org.photoall.film.settings.Setting.Slider
        manualDial.range = setting.min.toInt()..setting.max.toInt()
        manualDial.labelOf = if (manualKey == Settings.ISO) { t -> if (t % 3 == 0) "${Settings.iso(t.toFloat())}" else null }
            else { t -> if (t % 3 == 0) Settings.shutterLabel(t.toFloat()).replace("1/", "") else null }
        manualDial.thirds = store[manualKey].toInt()
    }

    /** One third of a stop on the manual ruler; past an end, the end-stop feel. */
    private fun stepManual(step: Int, key: String = manualKey) {
        val setting = Settings.byKey.getValue(key) as org.photoall.film.settings.Setting.Slider
        val wanted = store[key].toInt() + step
        if (wanted < setting.min.toInt() || wanted > setting.max.toInt()) {
            haptics.play(Haptics.Event.LIMIT)
            return
        }
        haptics.play(if (wanted % 3 == 0) Haptics.Event.STOP else Haptics.Event.TICK)
        store[key] = wanted.toFloat()
    }

    /**
     * Landscape: the exposure roller in auto, the ISO and shutter wheels in manual; on a
     * switch the one goes down into the body and the other comes up out of it.
     */
    private fun syncExposureBlocks(animate: Boolean = true) {
        val auto = exposureBlock ?: return
        val manual = manualBlock ?: return
        val on = store.flag(Settings.MANUAL)
        isoWheel.value = store[Settings.ISO].toInt()
        shutterWheel.value = store[Settings.SHUTTER].toInt()
        if (blocksManual == on) return
        blocksManual = on
        val show = if (on) manual else auto
        val hide = if (on) auto else manual
        show.animate().cancel(); hide.animate().cancel()
        if (!animate || !auto.isAttachedToWindow) {
            show.visibility = View.VISIBLE; show.alpha = 1f; show.translationY = 0f; show.scaleY = 1f
            hide.visibility = View.INVISIBLE
            return
        }
        val d = dp(26).toFloat()
        hide.animate().alpha(0f).translationY(d).scaleY(0.9f).setStartDelay(0).setDuration(150)
            .setInterpolator(android.view.animation.AccelerateInterpolator())
            .withEndAction { hide.visibility = View.INVISIBLE; hide.translationY = 0f; hide.scaleY = 1f }.start()
        show.visibility = View.VISIBLE
        show.alpha = 0f; show.translationY = d; show.scaleY = 0.9f
        show.animate().alpha(1f).translationY(0f).scaleY(1f).setStartDelay(110).setDuration(300)
            .setInterpolator(android.view.animation.OvershootInterpolator(1.2f)).start()
    }

    /**
     * The EV ruler stays out under the controls whenever it fits: in the height left empty
     * there, or by letting the viewfinder give up at most a seventh of its height (a tall
     * screen at a large display size has no band to spare). Decided on the height without
     * the ruler, so showing it does not flip the decision back.
     */
    private fun pinDial(spare: Int, finder: Int) {
        val dial = listOf(dialRow, manualRow).filter { it.visibility == View.VISIBLE }.sumOf { it.height + dp(4) }
        val short = dp(48) - spare - dial
        val room = short <= 0 || short <= (finder + dial) / 7
        if (room == dialPinned) return
        dialPinned = room
        main.post { updateLabels() }
    }

    /**
     * Flash and HDR on the left; the frame counter and settings on the right. The middle
     * stays free for a centred camera hole (the histogram switch is in the settings sheet).
     */
    private fun fillTopBar(landscape: Boolean) {
        for (v in listOf(flashIcon, frameCount, frameNote, histogramIcon, settingsIcon))
            (v.parent as? android.view.ViewGroup)?.removeView(v)
        (frameCount.parent as? android.view.ViewGroup)?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        topBar.removeAllViews()
        val icon = dp(if (landscape) 40 else 48)
        topBar.addView(flashIcon, LinearLayout.LayoutParams(icon, icon))
        (studioEntry.parent as? android.view.ViewGroup)?.removeView(studioEntry)
        topBar.addView(studioEntry, LinearLayout.LayoutParams(dp(if (landscape) 84 else 96), icon).apply { marginStart = dp(4) })
        (recButton.parent as? android.view.ViewGroup)?.removeView(recButton)
        if (!landscape) topBar.addView(recButton, LinearLayout.LayoutParams(-2, dp(28)).apply { marginStart = dp(6) })
        topBar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        topBar.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            if (landscape) {
                // a frame counter window in the top plate
                background = org.photoall.film.ui.GlassWindow(resources.displayMetrics.density)
                setPadding(dp(10), 0, dp(10), 0)
            }
            addView(frameCount)
            addView(frameNote, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(5) })
        }, LinearLayout.LayoutParams(-2, if (landscape) dp(32) else -1).apply { marginEnd = dp(4) })
        topBar.addView(settingsIcon, LinearLayout.LayoutParams(icon, icon))
    }

    /**
     * Portrait: how far down the screen content starts. The top bar shares the status
     * band with a camera hole at the side or in the middle (its items step around a side
     * hole); a wide notch in the middle would cover the bar, so then it moves below.
     */
    private fun topBarClearance(insets: WindowInsets): Int {
        val cut = insets.displayCutout ?: return 0
        val width = window.decorView.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        var left = dp(4)
        var right = dp(4)
        var below = 0
        for (r in cut.boundingRects) {
            if (r.top > dp(8)) continue // not at the top edge
            when {
                r.right < width * 0.4f -> left = maxOf(left, r.right + dp(4))
                r.left > width * 0.6f -> right = maxOf(right, width - r.left + dp(4))
                r.width() > width * 0.2f -> below = maxOf(below, r.bottom) // a wide notch
            }
        }
        topBar.setPadding(left, 0, right, 0)
        return below
    }

    /**
     * The control rows under the viewfinder: status, lenses, the film card with EV, the
     * film / paper / LUT rows when the card is open, the EV ruler, manual focus.
     */
    private fun fillControls(landscape: Boolean) {
        // No animation while the layout is rebuilt: a row removed with an animation keeps its
        // old parent until the animation ends, and could not be placed anywhere else.
        val transition = controls.layoutTransition
        controls.layoutTransition = null
        try { fillControlsNow(landscape) } finally { controls.layoutTransition = transition }
    }

    private fun fillControlsNow(landscape: Boolean) {
        // Rows wrap each view in a fresh cell: release the views from the old ones.
        val shared = listOf(status, modeLabel, recipeCard, evButton, dialRow, manualRow, mfRow)
        for (v in shared) (v.parent as? android.view.ViewGroup)?.removeView(v)
        controls.removeAllViews()
        if (landscape) return // the camera body holds them
        controls.setPadding(dp(if (landscape) 6 else 16), dp(4), dp(if (landscape) 6 else 16), dp(4))
        controls.apply {
            if (landscape) { // the column is narrow: status and mode get a line each
                addView(gridRow(cell(status, 1f), height = dp(24)))
                addView(gridRow(cell(modeLabel, 1f), height = dp(24)))
            } else addView(gridRow(cell(status, 1f), cell(modeLabel, 1f), height = dp(24)))
            addView(LinearLayout(this@CameraActivity).apply {
                addView(recipeCard, LinearLayout.LayoutParams(0, -1, 1f))
                addView(evButton, LinearLayout.LayoutParams(dp(if (landscape) 72 else 84), -1).apply { marginStart = dp(8) })
            }, LinearLayout.LayoutParams(-1, dp(56)).apply { topMargin = dp(4); bottomMargin = dp(4) })
            addView(dialRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
            addView(manualRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
            addView(mfRow)
        }
    }

    /** An icon in a 48dp touch target, with a ripple. */
    /** The way into the studio, beside the flash key (StudioEntry). */
    private lateinit var studioEntry: org.photoall.film.ui.StudioEntry

    private fun iconButton(description: String, onClick: () -> Unit) = ImageView(this).apply {
        contentDescription = description
        setPadding(dp(13), dp(13), dp(13), dp(13))
        background = Style.surface(this@CameraActivity, fill = Color.TRANSPARENT, radiusDp = 24f)
        setOnClickListener { onClick() }
    }

    /**
     * Landscape: the viewfinder gets the full height (4:3, so 4/3 of it in width) and the
     * control column what is left beside it and the shutter rail, within 196-280 dp.
     */
    private fun landscapeColumnWidth(): Int {
        val dm = resources.displayMetrics
        val long = maxOf(dm.widthPixels, dm.heightPixels)
        val short = minOf(dm.widthPixels, dm.heightPixels)
        val finder = short * 4 / 3
        val spare = long - finder - dp(LANDSCAPE_RAIL_DP) - dp(40) // cutout and gaps
        return spare.coerceIn(dp(196), dp(280))
    }

    /** Full screen at the top: status bar hidden, swipe down to peek at it. */
    private fun hideStatusBar() {
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            // The turn animates itself (a frosted still flies into the new viewfinder): the
            // screen must change at once underneath. SEAMLESS falls back to the system's
            // crossfade or spin whenever a skin decides it cannot rotate seamlessly (RedMagic
            // does); JUMPCUT is a plain cut everywhere. Set ahead of any turn, so it has
            // reached the window manager when the orientation is requested.
            rotationAnimation = android.view.WindowManager.LayoutParams.ROTATION_ANIMATION_JUMPCUT
        }
        window.insetsController?.apply {
            hide(WindowInsets.Type.statusBars())
            systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        val before = seenConfig
        seenConfig = android.content.res.Configuration(newConfig)
        if (before != null && lookChanged(before, newConfig)) {
            if (capturing) recreatePending = true else recreate()
            return
        }
        val generation = viewfinder.surfaceGeneration
        attachLayout()
        coach?.event("turn")
        // The viewfinder kept its surface and the camera keeps running: only the turn from
        // sensor to screen (preview, stills, metering) changes.
        applyDisplayRotation()
        if (turning) turnIn()
        // should the GL surface have been made anew on the way, the camera needs it handed over
        main.postDelayed({ if (viewfinder.surfaceGeneration != generation) bindCamera() }, 400)
    }

    /** The screen turned: the running camera's pictures turn with it, without a rebind. */
    private fun applyDisplayRotation() {
        val rotation = viewfinder.display?.rotation ?: android.view.Surface.ROTATION_0
        zsl?.let { session ->
            val r = zslRotation(session.characteristics)
            viewfinder.setDirectRotation(r)
            exposure?.sensorRotation = r
            return
        }
        previewCase?.targetRotation = rotation
        capture?.targetRotation = rotation
        analysisCase?.targetRotation = rotation
        camera?.let { exposure?.sensorRotation = it.cameraInfo.getSensorRotationDegrees(rotation) }
    }

    // ----- orientation: the layout only turns when asked ----------------------

    /**
     * The screen stays put when the phone turns; instead a small button appears in the
     * viewfinder corner for three seconds, upright for the way the phone is held, and
     * switches the layout when tapped. Turning back offers the way back.
     */
    /** The snapped device orientation last acted on (-1: act on the next reading). */
    private var orientationHeld = -1
    /** The tour waits for the phone to be turned: the rotate offer stays out. */
    private var coachTurn = false

    /** X17U: the orientation offered, taken without a tap (still held after the wait). */
    private val autoRotate = Runnable {
        if (isFinishing || isDestroyed || pickerOpen) return@Runnable
        val held = when (orientationHeld) {
            270 -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            90 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        if (held == offeredOrientation && held != currentOrientation()) rotateTo(held)
    }

    private fun startOrientationWatch() {
        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(degrees: Int) {
                if (degrees == ORIENTATION_UNKNOWN) return
                // Snap with a margin so a phone held near 45 degrees does not flicker.
                val snapped = when (degrees) {
                    in 300..360, in 0..60 -> 0
                    in 70..110 -> 90
                    in 250..290 -> 270
                    else -> return
                }
                if (snapped == orientationHeld) return
                orientationHeld = snapped
                // Device 270 (right side up) is LANDSCAPE, 90 (left side up) REVERSE_LANDSCAPE.
                val wanted = when (snapped) {
                    270 -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                    90 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
                    else -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                }
                if (wanted == currentOrientation()) {
                    main.removeCallbacks(hideRotate)
                    rotateButton.dismiss()
                    return
                }
                offeredOrientation = wanted
                // X17U: turned over by itself once the phone has stayed so a moment
                if (store.flag(Settings.AUTO_ROTATE) && !coachTurn) {
                    main.removeCallbacks(autoRotate)
                    main.postDelayed(autoRotate, 600)
                    return
                }
                rotateButton.label = if (wanted == ActivityInfo.SCREEN_ORIENTATION_PORTRAIT) "竖屏" else "横屏"
                rotateButton.toLandscape = wanted != ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                // Upright for the user: undo both how the phone is held and how the UI is turned.
                val display = (viewfinder.display?.rotation ?: android.view.Surface.ROTATION_0) * 90
                rotateButton.contentRotation = ((360 - snapped - display) % 360 + 360) % 360f
                // the tour's turn step holds the offer out until it is taken
                val ms = if (coachTurn) 120_000L else 3000L
                rotateButton.appear(ms)
                main.removeCallbacks(hideRotate)
                main.postDelayed(hideRotate, ms)
            }
        }
    }

    /**
     * Files a shot leaves behind when it never finishes (the app closed or killed while
     * developing, a capture that failed half way): the burst's DNGs in the cache, 20-30 MB
     * each, and the JPEG being written. Anything there older than ten minutes is such a
     * leftover. Earlier builds' debug burst copies go too.
     */
    private fun sweepLeftovers() = Thread {
        val old = System.currentTimeMillis() - 10 * 60_000L
        cacheDir.listFiles()?.filter { f ->
            f.isFile && f.lastModified() < old && (f.name.endsWith(".dng") || (f.name.startsWith("save") && f.name.endsWith(".jpg")))
        }?.forEach { it.delete() }
        // the debug burst copies of earlier builds
        getExternalFilesDir("bursts")?.takeIf { it.exists() }?.deleteRecursively()
    }.apply { priority = Thread.MIN_PRIORITY; start() }

    private fun currentOrientation() = when (viewfinder.display?.rotation) {
        android.view.Surface.ROTATION_90 -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        android.view.Surface.ROTATION_270 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
        else -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    }

    private fun rotateTo(orientation: Int) {
        main.removeCallbacks(hideRotate)
        rotateButton.dismiss()
        chosenOrientation = orientation
        Log.i(TAG, "turn to $orientation (turning $turning)")
        // a turn that never finished (a callback a skin never delivered, the screen left
        // mid-way) must not block every later one
        if (turning && android.os.SystemClock.uptimeMillis() - turnStarted < 2500) return
        turning = true
        turnStarted = android.os.SystemClock.uptimeMillis()
        // A still of the picture frosts over it while the controls draw back; the screen
        // turns at once (no system animation) under the frost; the frosted still flies
        // from where it was on the glass into the new viewfinder, and clears to the live
        // picture there. The live viewfinder itself never moves (no stutter, no flash).
        val at = IntArray(2)
        viewfinderFrame.getLocationOnScreen(at)
        turnFrom = android.graphics.Rect(at[0], at[1], at[0] + viewfinderFrame.width, at[1] + viewfinderFrame.height)
        turnFromRotation = viewfinder.display?.rotation ?: android.view.Surface.ROTATION_0
        turnFromScreen = screenSize()
        turnFromCorner = overlay.cornerRadius
        (stage.body as? android.view.ViewGroup)?.let { turnParts(it, out = true) }
        fun frostAndTurn(still: android.graphics.Bitmap?) {
            turnStill = still?.let { frosted(it) }
            overlay.frost = turnStill
            android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                duration = TURN_OUT
                addUpdateListener { overlay.frostAlpha = it.animatedValue as Float }
            }.start()
            main.postDelayed({ requestedOrientation = orientation }, TURN_OUT + 20) // fixed until the next tap
            // a half turn (landscape to landscape) brings no configuration change
            main.postDelayed(turnStuck, TURN_OUT + 900)
        }
        val vw = viewfinder.width
        val vh = viewfinder.height
        // The still is a nicety: some skins never answer PixelCopy on a camera surface, so
        // the turn goes ahead without it after a short wait.
        var went = false
        fun go(still: android.graphics.Bitmap?) {
            if (went) return
            went = true
            Log.i(TAG, "turn: still ${if (still != null) "copied" else "skipped"}")
            frostAndTurn(still)
        }
        if (vw > 0 && vh > 0) {
            val still = android.graphics.Bitmap.createBitmap(maxOf(1, vw / 4), maxOf(1, vh / 4), android.graphics.Bitmap.Config.ARGB_8888)
            main.postDelayed({ go(null) }, 200)
            runCatching {
                android.view.PixelCopy.request(viewfinder, still, { result ->
                    go(if (result == android.view.PixelCopy.SUCCESS) still else null)
                }, main)
            }.onFailure { go(null) }
        } else go(null)
    }

    private var turnStill: android.graphics.Bitmap? = null

    /**
     * Frosted glass: the still shrunk to ~72 pixels across, box-blurred three times (close
     * to a gaussian), misted a little; drawn back up with filtering it is smooth frost.
     */
    private fun frosted(still: android.graphics.Bitmap): android.graphics.Bitmap {
        val w = 72
        val h = maxOf(1, (still.height * w.toFloat() / still.width).roundToInt())
        val small = android.graphics.Bitmap.createScaledBitmap(still, w, h, true)
        if (small !== still) still.recycle()
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        val tmp = IntArray(w * h)
        repeat(3) {
            boxBlur(px, tmp, w, h, 3, horizontal = true)
            boxBlur(tmp, px, w, h, 3, horizontal = false)
        }
        // mist: lift toward white a little
        val mist = if (Style.palette.light) 0.20f else 0.12f
        for (i in px.indices) {
            val c = px[i]
            fun ch(v: Int) = (v + (255 - v) * mist).toInt().coerceIn(0, 255)
            px[i] = (0xff shl 24) or (ch((c shr 16) and 0xff) shl 16) or (ch((c shr 8) and 0xff) shl 8) or ch(c and 0xff)
        }
        val out = android.graphics.Bitmap.createBitmap(px, w, h, android.graphics.Bitmap.Config.ARGB_8888)
        small.recycle()
        return out
    }

    /** One pass of a box blur of [radius] along rows or columns, edges clamped. */
    private fun boxBlur(src: IntArray, dst: IntArray, w: Int, h: Int, radius: Int, horizontal: Boolean) {
        val lines = if (horizontal) h else w
        val len = if (horizontal) w else h
        val n = 2 * radius + 1
        for (line in 0 until lines) {
            fun at(i: Int): Int {
                val k = i.coerceIn(0, len - 1)
                return if (horizontal) src[line * w + k] else src[k * w + line]
            }
            var r = 0; var g = 0; var b = 0
            for (i in -radius..radius) {
                val c = at(i)
                r += (c shr 16) and 0xff; g += (c shr 8) and 0xff; b += c and 0xff
            }
            for (i in 0 until len) {
                val o = if (horizontal) line * w + i else i * w + line
                dst[o] = (0xff shl 24) or ((r / n) shl 16) or ((g / n) shl 8) or (b / n)
                val add = at(i + radius + 1)
                val sub = at(i - radius)
                r += ((add shr 16) and 0xff) - ((sub shr 16) and 0xff)
                g += ((add shr 8) and 0xff) - ((sub shr 8) and 0xff)
                b += (add and 0xff) - (sub and 0xff)
            }
        }
    }

    private fun rotateStill(b: android.graphics.Bitmap, degrees: Float): android.graphics.Bitmap =
        if (degrees % 360f == 0f) b
        else android.graphics.Bitmap.createBitmap(b, 0, 0, b.width, b.height,
            android.graphics.Matrix().apply { postRotate(degrees) }, true)

    @Suppress("DEPRECATION")
    private fun screenSize() = android.graphics.Point().also { windowManager.defaultDisplay.getRealSize(it) }

    private var turnFrom: android.graphics.Rect? = null
    private var turnFromRotation = 0
    private var turnFromScreen = android.graphics.Point()
    private var turnFromCorner = 0f

    /**
     * Where a rectangle of the glass, in the screen's coordinates at rotation [from] on a
     * screen [size] (as it was), lies in the coordinates at rotation [to].
     */
    private fun mapAcrossTurn(r: android.graphics.Rect, from: Int, to: Int, size: android.graphics.Point): android.graphics.RectF {
        val w = size.x.toFloat()
        val h = size.y.toFloat()
        fun map(x: Float, y: Float): Pair<Float, Float> = when ((to - from + 4) % 4) {
            1 -> y to (w - x)
            2 -> (w - x) to (h - y)
            3 -> (h - y) to x
            else -> x to y
        }
        val a = map(r.left.toFloat(), r.top.toFloat())
        val b = map(r.right.toFloat(), r.bottom.toFloat())
        return android.graphics.RectF(minOf(a.first, b.first), minOf(a.second, b.second), maxOf(a.first, b.first), maxOf(a.second, b.second))
    }

    /**
     * What went wrong last time, to copy and send to the developer. After repeated crashes
     * the camera has already been put on safe settings, and says which.
     */
    private fun showCrashReport(report: org.photoall.film.CrashReport.Report, then: () -> Unit = {}) {
        if (report.safeMode) {
            // the heavy paths off: zero-lag HDR (RAW kept in memory), flash, a large develop
            store[Settings.HDR] = 0f
            store[Settings.FLASH] = 0f
            store[Settings.LONG_EDGE] = 1f
        }
        org.photoall.film.ui.CrashReportSheet.show(this, report,
            onCopied = { status.text = "报告已复制" }, onClosed = then)
    }

    /** A thread died and the app went on: start again what it was running. */
    private fun onThreadRecovered(thread: String) {
        if (isFinishing || isDestroyed) return
        when {
            // the viewfinder's GL thread is gone: only a new screen brings it back
            thread.startsWith("GLThread") -> recreate()
            // a camera thread (the zero-lag session's, CameraX's): the camera again
            thread == "zsl" || thread.contains("camera", ignoreCase = true) -> {
                zsl?.close(wait = true); zsl = null
                bindCamera()
            }
        }
    }

    // ----- the tour -----------------------------------------------------------------------

    private var coach: org.photoall.film.ui.Coach? = null

    /** The hands-on tour over the real controls; shown once by itself, again from the quick sheet. */
    private fun startCoach() {
        if (coach != null || isFinishing || isDestroyed) return
        if (pickerOpen) closePicker()
        closeFlashModes()
        // the card starts on the paper page: one swipe left reaches the styles, where the tour goes on
        if (lookPage != 1) { lookPage = 1; updateLabels() }
        val c = org.photoall.film.ui.Coach(this, coachSteps(), onAdvance = { haptics.play(Haptics.Event.SEGMENT) }) { _ ->
            coach = null
            coachFlashDemo = false
            getSharedPreferences("coach", MODE_PRIVATE).edit().putBoolean("camera", true).apply()
        }
        coach = c
        addContentView(c, android.view.ViewGroup.LayoutParams(-1, -1))
        c.start()
    }

    private fun openGithub() {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(org.photoall.film.settings.GuideActivity.GITHUB))) }
    }

    private var coachPage = -1
    /** The tour's flash step is showing: the modes may be picked, the light never comes on. */
    private var coachFlashDemo = false
    private var coachLutWas: Pair<Float, Float>? = null

    /** The tour's LUT step: the strip turns to the LUT page with a look on, so the ring is out. */
    private fun coachShowLut() {
        coachPage = lookPage
        coachLutWas = if (store.flag(Settings.LUT_ON) && chosenLut() != 0) null else store[Settings.LUT] to store[Settings.LUT_ON]
        if (!pickerOpen) openPicker()
        if (lookPage == 2 && coachLutWas == null) return // already a style on, the ring is out
        lookPage = 2
        coachLutWas?.let { pickLut(1.coerceAtMost(LutLibrary.count - 1)) }
        updateLabels()
        fillPicker(animate = true)
    }

    /** Back as it was: the page, and no LUT if there was none before the tour put one on. */
    private fun coachRestoreLut() {
        coachLutWas?.let { (lut, on) -> store[Settings.LUT] = lut; store[Settings.LUT_ON] = on }
        coachLutWas = null
        if (coachPage >= 0 && lookPage != coachPage) {
            lookPage = coachPage
            updateLabels()
            if (pickerOpen) fillPicker(animate = true)
        }
        coachPage = -1
    }

    private fun coachSteps(): List<org.photoall.film.ui.Coach.Step> {
        fun step(title: String, body: String, target: (() -> View?)? = null, waitFor: String? = null,
                 gesture: org.photoall.film.ui.Coach.Gesture = org.photoall.film.ui.Coach.Gesture.NONE, button: String? = null,
                 anchor: (() -> View?)? = null, through: Boolean = waitFor != null, pad: Float = 6f,
                 onEnter: (() -> Unit)? = null, onLeave: (() -> Unit)? = null, action: (() -> Unit)? = null,
                 dwell: Long = 320, place: org.photoall.film.ui.Coach.Place = org.photoall.film.ui.Coach.Place.AUTO) =
            org.photoall.film.ui.Coach.Step(title, body, target, waitFor, gesture, button, anchor, through, pad, onEnter, onLeave,
                action, dwell, place)
        val landscape = { resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE }
        val card = { if (landscape()) lookRoller as View else recipeCard }
        return listOf(
            step("一卷胶片，从这里装上",
                "每一张照片，都循着负片感光、相纸印放的旧工序冲洗而成。\n花一分钟，认识几个手势。",
                button = "开始"),
            step("轻拨卡片",
                "一卡三页：胶卷、相纸、风格。\n此刻停在相纸，向左轻拨，翻到风格。",
                target = card, waitFor = "page", gesture = org.photoall.film.ui.Coach.Gesture.SWIPE),
            step("长按，展开",
                "长按卡片，四百余种风格\n便在取景框里一字排开。",
                target = card, waitFor = "picker_open", gesture = org.photoall.film.ui.Coach.Gesture.HOLD,
                // swiped the other way: the styles all the same, so the strip that opens is theirs
                onEnter = { if (lookPage != 2) { lookPage = 2; updateLabels() } }),
            step("滑动挑选，看画面",
                "左右滑动，取景框随之换色。\n多试几种，挑一种合眼缘的。",
                target = { pickerPanel }, anchor = { picker }, gesture = org.photoall.film.ui.Coach.Gesture.SWIPE,
                button = "选好了", through = true, place = org.photoall.film.ui.Coach.Place.BELOW),
            step("画圈，调浓淡",
                "此刻快门化作旋钮。\n顺时针渐浓，逆时针渐淡，画面边转边变。",
                target = { shutter }, waitFor = "lut_strength", gesture = org.photoall.film.ui.Coach.Gesture.CIRCLE, pad = 10f,
                dwell = 900, onEnter = { coachShowLut() }, onLeave = { coachRestoreLut(); closePicker() }),
            step("滑动焦距，拉出变焦尺",
                "下沿的圆钮是各颗镜头的焦距，点一下切换。\n按住它们左右滑动，便拉出一条变焦尺：往左更长，往右更广，经过镜头时轻轻一震。",
                target = { lensRow.takeIf { it.isShown } ?: zoomBar.takeIf { it.isShown } }, waitFor = "zoom_bar",
                gesture = org.photoall.film.ui.Coach.Gesture.SWIPE, pad = 8f, dwell = 1600),
            step("拨动刻度",
                "零点居中，一格三分之一档；\n正数更亮，负数更暗，双击归零。",
                target = { dialRow.takeIf { it.isShown } ?: evButton }, waitFor = "ev", gesture = org.photoall.film.ui.Coach.Gesture.DRAG,
                dwell = 900),
            step("择一种光",
                "轻点闪电，四种光贴边浮现，光只在快门落下的一瞬亮起。\n此处只作演示，选哪一种都不会真的闪。",
                target = { flashDock ?: flashIcon }, waitFor = "flash_close", gesture = org.photoall.film.ui.Coach.Gesture.TAP, pad = 2f,
                // a tour in a quiet room must not end in a flash: nothing lights while it is shown,
                // and whatever was tried goes back off
                onEnter = { coachFlashDemo = true },
                onLeave = { closeFlashModes(); coachFlashDemo = false; if (store[Settings.FLASH] != 0f) store[Settings.FLASH] = 0f else applyCameraOptions() }),
            step("工具：预设与更多",
                "闪光旁的「工具」里有预设、观片台与胶卷架。\n把喜欢的胶卷、相纸与风格存成预设；之后长按「工具」，滑到预设上松开，即刻换上。试着长按一下。",
                target = { studioEntry.takeIf { it.isShown } }, waitFor = "tools", gesture = org.photoall.film.ui.Coach.Gesture.HOLD,
                pad = 2f, dwell = 1200),
            step("横过来，换一台相机",
                "把手机横过来，取景框左下角会浮起一片发光的扇形。\n轻点它，便是一台带拨轮与刻度的机身。",
                target = { rotateButton.takeIf { it.alpha > 0.5f } }, waitFor = "turn", gesture = org.photoall.film.ui.Coach.Gesture.TAP,
                pad = 0f, dwell = 900,
                // the phone may already be sideways: read it afresh so the offer comes up now
                onEnter = { coachTurn = true; orientationHeld = -1 },
                onLeave = { coachTurn = false; main.removeCallbacks(hideRotate); main.postDelayed(hideRotate, 1500) }),
            step("按下快门",
                "咔嚓一声，底片便在后台显影，\n数秒之后，左下角见分晓。",
                target = { shutter }, waitFor = "shot", gesture = org.photoall.film.ui.Coach.Gesture.TAP),
            step("余下的，在参数里",
                "第一栏是使用指南，按板块分好，第二个板块就是常见问题。\n放大机滤色默认「自动中性」；想留住胶卷本来的底色，改为「保留胶片本色」。",
                target = { settingsIcon }, waitFor = "settings", gesture = org.photoall.film.ui.Coach.Gesture.TAP, button = "下一步", pad = 2f),
            step("写在最后",
                "数码仿胶，终究只是模仿。它学得来颗粒与色彩，却给不了三十六张的克制、等待冲洗的那几天，和取回底片时对着灯光辨认往事的惊喜。\n\n若有机会，去买一台真正的胶片相机吧。你对胶片懂得越多，在这里便越能尝出趣味。",
                button = "下一张"),
            step("点一颗星",
                "Photo All 免费使用，源码公开在 GitHub。若它曾让你会心一笑，点一颗 Star，便是最温柔的支持。\n\n新版本与新玩法，会发在小红书与抖音的作品和群聊里，欢迎关注。\n\ngithub.com/YZH2006517/Photo-All-Android",
                button = "前往点 Star", action = { openGithub() }),
        )
    }

    // adb: `am start ... --ei turn 0|1` switches the layout the animated way (no phone to turn).
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // adb, debug builds only: `--es crashtest main|thread` throws there (the recovery's test)
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0)
            when (intent.getStringExtra("crashtest")) {
                "main" -> main.post { throw IllegalStateException("crash test: main thread") }
                "thread" -> Thread({ throw IllegalStateException("crash test: background thread") }, "crash-test").start()
                "report" -> org.photoall.film.CrashReport.latestNative(this)?.let { showCrashReport(it) }
            }
        // adb: `--ez coach true` starts the tour again
        if (intent.getBooleanExtra("coach", false)) main.postDelayed({ startCoach() }, 600)
        // adb: `--ez hint true` shows the rotate offer (no phone to turn)
        if (intent.getBooleanExtra("hint", false)) main.postDelayed({
            offeredOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            rotateButton.label = "横屏"
            rotateButton.toLandscape = true
            rotateButton.contentRotation = 0f
            rotateButton.appear(3000)
            main.removeCallbacks(hideRotate)
            main.postDelayed(hideRotate, 3000)
        }, 400)
        if (intent.hasExtra("turn")) {
            val to = intent.getIntExtra("turn", ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
            main.postDelayed({ rotateTo(to) }, 400) // once resumed again, as from a tap
        }
    }

    private var shownFlash = -1

    /** A control whose state just changed gives a small spring (the flash bolt also tilts). */
    private fun pop(v: View, tilt: Boolean = false) {
        if (!v.isAttachedToWindow) return
        v.animate().cancel()
        v.scaleX = 0.72f; v.scaleY = 0.72f
        if (tilt) v.rotation = -24f
        v.animate().scaleX(1f).scaleY(1f).rotation(0f).setStartDelay(0).setDuration(320)
            .setInterpolator(android.view.animation.OvershootInterpolator(2.4f)).start()
    }

    private var turning = false
    private var turnStarted = 0L
    private val curtain by lazy { org.photoall.film.ui.ShutterCurtain(this) }
    private val turnStuck = Runnable { if (turning) { applyDisplayRotation(); turnIn() } }
    private lateinit var stage: Stage
    private var previewCase: Preview? = null
    private var analysisCase: ImageAnalysis? = null

    /**
     * The new layout: its viewfinder shows as an empty slot; the frosted still, kept the
     * right way up for the world, flies from where the picture was on the glass into it,
     * then clears to the live picture. The controls come in from the edges.
     */
    private fun turnIn() {
        main.removeCallbacks(turnStuck)
        val root = stage.body as? android.view.ViewGroup
        root?.let { turnParts(it, out = false, start = false) }
        val finder = viewfinderFrame
        val cornerTo = overlay.cornerRadius
        val from = turnFrom
        val fromRotation = turnFromRotation
        val fromScreen = turnFromScreen
        val still = turnStill
        turnStill = null
        // the new viewfinder: an empty slot until the still lands
        overlay.frost = null
        overlay.frostAlpha = 1f
        var landed: android.graphics.Bitmap? = null
        stage.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                stage.viewTreeObserver.removeOnPreDrawListener(this)
                val at = IntArray(2)
                finder.getLocationOnScreen(at)
                val toRotation = finder.display?.rotation ?: android.view.Surface.ROTATION_0
                if (from == null || still == null || finder.width == 0 || finder.height == 0) return true
                val m = mapAcrossTurn(from, fromRotation, toRotation, fromScreen)
                // upright for the world in the new screen's coordinates
                val turned = rotateStill(still, -90f * ((toRotation - fromRotation + 4) % 4))
                landed = turned
                val ghost = android.widget.ImageView(this@CameraActivity).apply {
                    setImageBitmap(turned)
                    scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                    clipToOutline = true
                }
                var radius = turnFromCorner
                ghost.outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: android.graphics.Outline) =
                        outline.setRoundRect(0, 0, view.width, view.height, radius)
                }
                stage.ghost = ghost
                ghost.measure(View.MeasureSpec.makeMeasureSpec(finder.width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(finder.height, View.MeasureSpec.EXACTLY))
                ghost.layout(finder.left, finder.top, finder.right, finder.bottom)
                ghost.pivotX = 0f; ghost.pivotY = 0f
                ghost.translationX = m.left - at[0]
                ghost.translationY = m.top - at[1]
                ghost.scaleX = m.width() / finder.width
                ghost.scaleY = m.height() / finder.height
                ghost.tag = android.animation.ValueAnimator.ofFloat(turnFromCorner, cornerTo).apply {
                    addUpdateListener { radius = it.animatedValue as Float; ghost.invalidateOutline() }
                }
                return true
            }
        })
        whenSmooth {
            root?.let { turnParts(it, out = false, start = true) }
            val ghost = stage.ghost
            fun clear() {
                // the still has landed: it becomes the frost on the live picture, which clears
                landed?.let { overlay.frost = it }
                overlay.frostAlpha = 1f
                stage.ghost = null
                android.animation.ValueAnimator.ofFloat(1f, 0f).apply {
                    duration = 300
                    startDelay = 40
                    interpolator = android.view.animation.DecelerateInterpolator()
                    addUpdateListener { overlay.frostAlpha = it.animatedValue as Float }
                    addListener(object : android.animation.AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: android.animation.Animator) {
                            overlay.frost = null
                            overlay.frostAlpha = 0f
                            turning = false
                        }
                    })
                }.start()
            }
            if (ghost == null) { clear(); return@whenSmooth }
            (ghost.tag as? android.animation.ValueAnimator)?.apply { duration = TURN_IN + 160 }?.start()
            ghost.animate().translationX(0f).translationY(0f).scaleX(1f).scaleY(1f)
                .setStartDelay(0).setDuration(TURN_IN + 160)
                .setInterpolator(android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f))
                .withEndAction { clear() }.start()
        }
    }

    /**
     * The activity's content: the layout of the moment, and over its empty viewfinder slot
     * the one live viewfinder, which stays put in the window through every relayout.
     */
    private inner class Stage : android.view.ViewGroup(this@CameraActivity) {
        var body: View? = null
            private set
        private var slot: View? = null
        /** The frosted still in flight during a turn, drawn above everything. */
        var ghost: View? = null
            set(value) {
                field?.let { removeView(it) }
                field = value
                value?.let { addView(it) }
            }

        init {
            clipChildren = false
            addView(viewfinderFrame)
        }

        fun show(slot: View, layout: View) {
            body?.let { removeView(it) }
            body = layout
            this.slot = slot
            addView(layout, 0)
            requestApplyInsets()
        }

        private fun exactly(size: Int) = View.MeasureSpec.makeMeasureSpec(maxOf(0, size), View.MeasureSpec.EXACTLY)

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = View.MeasureSpec.getSize(widthMeasureSpec)
            val h = View.MeasureSpec.getSize(heightMeasureSpec)
            body?.measure(exactly(w), exactly(h))
            viewfinderFrame.measure(exactly(slot?.measuredWidth ?: 0), exactly(slot?.measuredHeight ?: 0))
            setMeasuredDimension(w, h)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            body?.layout(0, 0, width, height)
            val s = slot ?: return
            var x = 0
            var y = 0
            var v: View? = s
            while (v != null && v !== this) {
                val parent = v.parent as? View
                x += v.left - (parent?.scrollX ?: 0)
                y += v.top - (parent?.scrollY ?: 0)
                v = parent
            }
            if (viewfinderFrame.measuredWidth != s.width || viewfinderFrame.measuredHeight != s.height)
                viewfinderFrame.measure(exactly(s.width), exactly(s.height))
            viewfinderFrame.layout(x, y, x + s.width, y + s.height)
            ghost?.let {
                it.measure(exactly(s.width), exactly(s.height))
                it.layout(x, y, x + s.width, y + s.height)
            }
        }
    }

    /**
     * Runs [action] once two frames in a row arrive on time (the new layout is built on
     * this thread), and not before ~100 ms have passed; at most ~1 s from now.
     */
    private fun whenSmooth(action: () -> Unit) {
        val choreographer = android.view.Choreographer.getInstance()
        val begun = System.nanoTime()
        choreographer.postFrameCallback(object : android.view.Choreographer.FrameCallback {
            var last = 0L
            var steady = 0
            override fun doFrame(now: Long) {
                steady = if (last != 0L && now - last < 34_000_000L) steady + 1 else 0
                last = now
                if ((steady >= 2 && now - begun > 100_000_000L) || now - begun > 1_000_000_000L) action()
                else choreographer.postFrameCallback(this)
            }
        })
    }

    /**
     * The edge parts of the layout (portrait: top bar above, shutter row below; landscape:
     * the two hands of the body) move [out] toward their edges, or come in from them.
     */
    private fun turnParts(root: android.view.ViewGroup, out: Boolean, start: Boolean = true) {
        val landscape = (root as? LinearLayout)?.orientation == LinearLayout.HORIZONTAL
        val d = dp(44).toFloat()
        val last = root.childCount - 1
        for (i in 0..last) {
            val v = root.getChildAt(i)
            val edge = when (i) { 0 -> -1f; last -> 1f; else -> 0f }
            if (edge == 0f) continue
            v.animate().cancel()
            val far = edge * d
            if (out) {
                v.animate().setStartDelay(0).setDuration(TURN_OUT).alpha(0f)
                    .translationX(if (landscape) far else 0f).translationY(if (landscape) 0f else far)
                    .setInterpolator(android.view.animation.AccelerateInterpolator()).start()
            } else if (!start) {
                v.alpha = 0f // waiting at the edge
                if (landscape) v.translationX = far else v.translationY = far
            } else {
                v.animate().setStartDelay(i * 50L).setDuration(TURN_IN + 80).alpha(1f)
                    .translationX(0f).translationY(0f)
                    .setInterpolator(android.view.animation.OvershootInterpolator(0.8f)).start()
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideStatusBar() // dialogs and other screens may have shown it again
    }

    private fun stepLut(step: Int) {
        val count = LutLibrary.count
        pickLut((store[Settings.LUT].toInt() + step + count) % count)
    }

    /** Choosing a LUT while it is switched off switches it back on. */
    private fun pickLut(index: Int) {
        if (!store.flag(Settings.LUT_ON)) store[Settings.LUT_ON] = 1f
        store[Settings.LUT] = index.toFloat()
    }

    private var lutSheet: Sheet? = null

    /** A .cube file picked: read and resampled off the main thread, then put in use. */
    /** A sound of one's own for the shutter, picked from the phone. */
    private val pickShutterSound = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val why = ShutterSound.importCustom(this, uri)
        if (why != null) { android.widget.Toast.makeText(this, why, android.widget.Toast.LENGTH_LONG).show(); return@registerForActivityResult }
        ShutterSound.play(this, ShutterSound.Kind.CUSTOM)
        status.text = "快门声：${ShutterSound.customName(this) ?: "自定义"}"
        soundSheetRefresh?.invoke()
    }
    private var soundSheetRefresh: (() -> Unit)? = null

    /**
     * The shutter's sound: each choice a row (tap to choose it and hear it), the user's own sound
     * last, and the volume. Silence is not offered where the law wants every shot heard.
     */
    private fun showShutterSounds() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, dp(8)) }
        fun render() {
            root.removeAllViews()
            val chosen = ShutterSound.kind(this)
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = Style.surface(this@CameraActivity, fill = Style.SURFACE, radiusDp = 16f, stroke = Style.HAIRLINE)
            }
            for ((i, k) in ShutterSound.Kind.values().withIndex()) {
                val custom = k == ShutterSound.Kind.CUSTOM
                val name = if (custom) ShutterSound.customName(this) else null
                if (box.childCount > 0) box.addView(Style.hairline(this), LinearLayout.LayoutParams(-1, 1).apply { marginStart = dp(16) })
                box.addView(LinearLayout(this).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(56)
                    setPadding(dp(16), dp(8), dp(12), dp(8))
                    Style.pressable(this)
                    // the mark of the one in use
                    addView(View(this@CameraActivity).apply {
                        background = android.graphics.drawable.GradientDrawable().apply {
                            shape = android.graphics.drawable.GradientDrawable.OVAL
                            if (k == chosen) { setColor(Style.ACCENT) } else setStroke((1.5f * resources.displayMetrics.density).toInt(), Style.TEXT_3)
                        }
                    }, LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(14) })
                    addView(LinearLayout(this@CameraActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(TextView(this@CameraActivity).apply {
                            text = k.label; textSize = 15f; setTextColor(if (k == chosen) Style.ACCENT else Style.TEXT); typeface = Style.medium
                        })
                        addView(TextView(this@CameraActivity).apply {
                            text = if (custom) (name ?: "选择手机里的一段音频（5 秒以内）") else k.about
                            textSize = 12f; setTextColor(Style.TEXT_2); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                            setPadding(0, dp(2), 0, 0)
                        })
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                    if (custom && name != null) addView(TextView(this@CameraActivity).apply {
                        text = "更换"; textSize = 13f; setTextColor(Style.ACCENT); typeface = Style.medium
                        setPadding(dp(10), dp(8), dp(4), dp(8))
                        setOnClickListener { pickShutterSound.launch(arrayOf("audio/*")) }
                    })
                    if (k != ShutterSound.Kind.OFF && !(custom && name == null)) addView(TextView(this@CameraActivity).apply {
                        text = "▶"; textSize = 13f; setTextColor(Style.TEXT_2); gravity = Gravity.CENTER
                        contentDescription = "试听"
                        background = Style.surface(this@CameraActivity, fill = Style.SURFACE_2, radiusDp = 16f)
                        setOnClickListener { ShutterSound.play(this@CameraActivity, k) }
                    }, LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginStart = dp(8) })
                    setOnClickListener {
                        if (custom && name == null) { pickShutterSound.launch(arrayOf("audio/*")); return@setOnClickListener }
                        ShutterSound.setKind(this@CameraActivity, k)
                        haptics.play(Haptics.Event.SEGMENT)
                        ShutterSound.play(this@CameraActivity, k)
                        render()
                    }
                })
            }
            root.addView(box, LinearLayout.LayoutParams(-1, -2))
            // the volume
            root.addView(LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(10), dp(12), dp(10))
                background = Style.surface(this@CameraActivity, fill = Style.SURFACE, radiusDp = 16f, stroke = Style.HAIRLINE)
                addView(TextView(this@CameraActivity).apply { text = "音量"; textSize = 15f; setTextColor(Style.TEXT); typeface = Style.medium },
                    LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(12) })
                addView(SeekBar(this@CameraActivity).apply {
                    max = 100
                    progress = (ShutterSound.volume(this@CameraActivity) * 100).toInt()
                    progressTintList = android.content.res.ColorStateList.valueOf(Style.ACCENT)
                    thumbTintList = android.content.res.ColorStateList.valueOf(Style.ACCENT)
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                            if (fromUser) ShutterSound.setVolume(this@CameraActivity, value / 100f)
                        }
                        override fun onStartTrackingTouch(bar: SeekBar?) {}
                        override fun onStopTrackingTouch(bar: SeekBar?) {
                            ShutterSound.play(this@CameraActivity, ShutterSound.kind(this@CameraActivity).let { if (it == ShutterSound.Kind.OFF) ShutterSound.Kind.SYSTEM else it })
                        }
                    })
                }, LinearLayout.LayoutParams(0, -2, 1f))
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        }
        render()
        soundSheetRefresh = { render() }
        org.photoall.film.ui.Sheet(this, "快门声", root, dimmed = false).apply {
            setOnDismissListener { soundSheetRefresh = null }
            show()
        }
    }

    private val importLut = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val name = runCatching {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()?.substringBeforeLast('.') ?: "导入的 LUT"
        val inputs = LutLibrary.Input.entries
        var choice = LutLibrary.Input.guess(name).ordinal
        android.app.AlertDialog.Builder(this)
            .setTitle("这个 LUT 的输入是？")
            .setSingleChoiceItems(inputs.map { it.label }.toTypedArray(), choice) { _, which -> choice = which }
            .setNegativeButton("取消", null)
            .setPositiveButton("导入") { _, _ -> importLutAs(uri, name, inputs[choice]) }
            .show()
    }

    private fun importLutAs(uri: android.net.Uri, name: String, input: LutLibrary.Input) {
        status.text = "正在导入 $name…"
        engineThread.later {
            val result = runCatching { LutLibrary.importCube(this, uri, name, input) }
            runOnUiThread {
                result.onSuccess { index ->
                    pickLut(index)
                    haptics.play(Haptics.Event.DEVELOPED)
                    status.text = "已导入 ${LutLibrary.name(index)}，在 LUT 的“${LutLibrary.USER_GROUP}”里"
                }.onFailure {
                    haptics.play(Haptics.Event.ERROR)
                    status.text = "导入失败：${it.message ?: "不是 3D LUT（.cube）文件"}"
                }
            }
        }
    }

    /** Full list to pick from, current entry checked. */
    private fun pickFrom(title: String, items: List<String>, current: Int, onPick: (Int) -> Unit) {
        android.app.AlertDialog.Builder(this)
            .setTitle(title)
            .setSingleChoiceItems(items.toTypedArray(), current.coerceIn(0, items.lastIndex)) { dialog, which ->
                onPick(which)
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("orientation", chosenOrientation)
    }

    override fun onResume() {
        if (eyepiece) startEyeMotion()
        runCatching { ShutterSound.prepare(this) }
        org.photoall.film.ui.CartridgeSprites.attach(this) // the 3D cartridges are drawn in this screen's window
        super.onResume()
        // back from a portrait-only screen: return to the layout the user had
        if (requestedOrientation != chosenOrientation) requestedOrientation = chosenOrientation
        viewfinder.onResume()
        applyFinderTone()
        // 拍摄录屏 stopping by itself (the system, an encoder that can't do 2K): say why
        org.photoall.film.reel.Reel.listener = { st ->
            syncRecButton()
            if (!st.running && st.detail.isNotEmpty()) status.text = st.detail
        }
        syncRecButton()
        if (orientationListener.canDetectOrientation()) orientationListener.enable()
        startX17u()
        loadLatestThumbnail()
        // the first time, the tour (once the camera may run and the layout has settled)
        if (coach == null && !getSharedPreferences("coach", MODE_PRIVATE).getBoolean("camera", false) &&
            checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            main.postDelayed({ if (coach == null && !isFinishing && hasWindowFocus() &&
                !getSharedPreferences("coach", MODE_PRIVATE).getBoolean("camera", false)) startCoach() }, 900)
        // The zero-lag session closed with the screen: open it again (the settings
        // screen too may have changed what it should be).
        val reopen = zslPaused
        zslPaused = false
        if (reopen && !settingsOpen) bindCamera()
        // the system's "remove animations": no ambient motion, no transitions
        org.photoall.film.ui.Skin.calm = android.provider.Settings.Global.getFloat(contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        runSkin(true)
        // after a change of theme: the old screen leaves in the new theme's manner
        org.photoall.film.ui.Skin.lastFrame?.let { old ->
            org.photoall.film.ui.Skin.lastFrame = null
            // the new viewfinder starts as the same frosted glass the old one left as
            overlay.frost = org.photoall.film.ui.Skin.lastFinder
            overlay.frostAlpha = 1f
            org.photoall.film.ui.Skin.lastFinder = null
            var revealed = false
            var framed = false
            fun clear() {
                if (!revealed || !framed) return
                android.animation.ValueAnimator.ofFloat(1f, 0f).apply {
                    duration = 520
                    startDelay = 60
                    interpolator = android.view.animation.DecelerateInterpolator(1.4f)
                    addUpdateListener { overlay.frostAlpha = it.animatedValue as Float }
                    addListener(object : android.animation.AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: android.animation.Animator) { overlay.frost = null; overlay.frostAlpha = 0f }
                    })
                }.start()
            }
            viewfinder.onFrame = { main.postDelayed({ framed = true; clear() }, 120) }
            main.postDelayed({ if (!framed) { framed = true; clear() } }, 3000) // no camera: don't stay frosted
            val reveal = org.photoall.film.ui.ThemeReveal(this, old)
            addContentView(reveal, android.view.ViewGroup.LayoutParams(-1, -1))
            reveal.play {
                (reveal.parent as? android.view.ViewGroup)?.removeView(reveal)
                revealed = true
                clear()
            }
        }
        if (settingsOpen && store[Settings.THEME] != themeShown) {
            // Every view was built in the old colours: build the screen again.
            settingsOpen = false
            captureForTheme { recreate() }
            return
        }
        if (settingsOpen) {
            // The settings screen wrote straight to storage; catch up with everything.
            settingsOpen = false
            applyFinderTone()
            if (reopen || bindKeys() != bindSnapshot) bindCamera() else applyCameraOptions()
            main.post(rebake)
            updateLabels()
        }
    }

    override fun onPause() {
        stopX17u()
        closeFlashModes()
        if (eyepiece) stopEyeMotion() // the gyroscope only while the screen is shown
        zsl?.let {
            it.close()
            zsl = null
            zslPaused = true
        }
        runSkin(false)
        orientationListener.disable()
        main.removeCallbacks(hideRotate)
        rotateButton.dismiss()
        viewfinder.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        org.photoall.film.ui.CartridgeSprites.detach(this)
        runCatching { getSystemService(android.hardware.camera2.CameraManager::class.java).unregisterAvailabilityCallback(availability) }
        if (org.photoall.film.CrashReport.onRecovered != null) org.photoall.film.CrashReport.onRecovered = null
        analysisThread.shutdown()
        engineThread.execute { engine?.close() } // before shutdown: always accepted
        engineThread.shutdown()
        super.onDestroy()
    }

    /** Settings that need the camera rebound rather than just new request options. */
    private fun bindKeys() = listOf(store[Settings.RAW], store[Settings.SOFT_3A], if (zslWanted()) 1f else 0f,
        if (zslWanted()) store[Settings.HDR] else 0f) // the Camera2 session streams RAW for HDR, asks for it otherwise

    private fun openSettings() {
        coach?.event("settings")
        settingsOpen = true
        bindSnapshot = bindKeys()
        startActivity(Intent(this, org.photoall.film.settings.SettingsActivity::class.java))
    }

    // ----- settings ---------------------------------------------------------

    private fun onSettingChanged(key: String) {
        if (key == Settings.GRIP_DIRECT) grip?.direct = store.flag(key)
        applyFinderTone()
        updateLabels()
        sheetRefresh?.invoke(key)
        when {
            key == Settings.RAW || key == Settings.SOFT_3A -> bindCamera()
            // HDR (and a flash that rules it out) switch between CameraX and the zero-lag session
            (key == Settings.HDR || key == Settings.FLASH) && zslWanted() != (zsl != null || zslPaused) -> bindCamera()
            key in exposureKeys -> applyCameraOptions()
            // the filter mode and the creative LUT change the look too
            key.startsWith("app.") &&
                key !in setOf(Settings.BALANCE, Settings.LUT, Settings.LUT_ON, Settings.LUT_STRENGTH,
                    Settings.FILM_ON, Settings.PRINT_ON) -> {}
            // the strength dial turning: the viewfinder follows as it turns, not after
            key == Settings.LUT_STRENGTH && lutDialDragging -> bakeSoon()
            else -> {
                if (key == "film") applyCameraOptions() // film-matched balance and film ISO
                main.removeCallbacks(rebake)
                main.postDelayed(rebake, 120)
            }
        }
        // film on / off: RAW or the phone's own JPEG, the plain curve or the phone's own
        if (key == Settings.FILM_ON) {
            if (store.flag(Settings.RAW) && rawWanted() != rawCapture) bindCamera()
            else exposure?.let { it.systemTone = !store.flag(Settings.FILM_ON); applyCameraOptions() }
        }
        if (key.isEmpty()) { // reset all
            bindCamera()
            main.post(rebake)
        }
    }

    private fun stepSetting(key: String, step: Int) {
        val setting = Settings.byKey.getValue(key) as org.photoall.film.settings.Setting.Choice
        val count = setting.options.size
        store[key] = ((store[key].toInt() + step + count) % count).toFloat()
    }

    /** The LUT picked in the selector, whether or not it is switched on. */
    private fun chosenLut() = store[Settings.LUT].toInt().coerceIn(0, LutLibrary.count - 1)

    /** The creative LUT in effect (0 = none, also when switched off) and its strength. */
    private fun currentLut() = (if (store.flag(Settings.LUT_ON)) chosenLut() else 0) to store[Settings.LUT_STRENGTH]

    // Engine thread: hand the engine this creative LUT unless it already has it.
    private fun applyLut(lut: Pair<Int, Float>) {
        if (appliedLut == lut) return
        engine().setCreativeLut(LutLibrary.table(this, lut.first), LutLibrary.size, lut.second)
        appliedLut = lut
    }

    // Engine thread.
    private fun bakeLut() {
        val engine = engine ?: return
        val start = System.nanoTime()
        val lut = try {
            applyLut(currentLut())
            engine.previewLut(store.filmParams())
        } catch (e: Throwable) {
            runOnUiThread { status.text = "预览失败：${e.message}" }
            return
        }
        lastLut = lut // the histogram reads the film's look; the viewfinder shows it when chosen
        runOnUiThread { applyFinderTone() }
        meter?.setLut(lut, 33)
        Log.i(TAG, "preview lut: %.1f ms".format((System.nanoTime() - start) / 1e6))
    }

    // ----- camera -----------------------------------------------------------

    /** Cameras of the current facing that apps can open. */
    private fun lenses(provider: ProcessCameraProvider): List<CameraInfo> {
        val facing = if (front) CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
        return provider.availableCameraInfos.filter { it.lensFacing == facing }.sortedBy { equivalentMm(it) }
    }

    /** A lens the user can pick: which camera to bind and the zoom ratio that selects it. */
    private class LensOption(val camera: CameraInfo, val zoom: Float, val ratio: Float, val physicalId: String? = null)

    /**
     * Every real lens, as a magnification of the main camera. Phones like the Galaxy
     * S23 Ultra hide their 3x and 10x telephotos inside one logical camera that
     * switches lens by zoom ratio; their physical cameras give the real focal lengths.
     * Phones that expose each lens as its own camera are listed camera by camera.
     */
    private fun lensOptions(provider: ProcessCameraProvider): List<LensOption> {
        val cameras = lenses(provider)
        val main = mainCamera(cameras) ?: return emptyList()
        val reference = equivalentMm(main).takeIf { it > 0f } ?: return emptyList()
        val options = mutableListOf<LensOption>()
        for (camera in cameras) {
            val physical = runCatching { camera.physicalCameraInfos }.getOrDefault(emptySet())
            val zoom = camera.zoomState.value
            if (physical.size > 1 && zoom != null) {
                // The logical camera's own focal length is its 1x lens.
                val base = equivalentMm(camera).takeIf { it > 0f } ?: continue
                val scale = base / reference
                // X17U: Xiaomi's optical zoom stretch (UI 3.2–4.3x is the camera's 3.4–4.3x)
                val opt = xiaomiOptZoom(camera)
                for (lens in physical) {
                    val mm = equivalentMm(lens)
                    if (mm <= 0f) continue
                    // X17U: the lens's own focal length, not snapped to a printed stop (a 75 mm
                    // telephoto, 3.27x, was snapped to 3.5x and shown as 81 mm)
                    val exact = mm / base
                    var z = exact.coerceIn(zoom.minZoomRatio, zoom.maxZoomRatio)
                    if (opt != null && Math.abs(exact / opt.first - 1f) < 0.1f) z = opt.second
                    options += LensOption(camera, z, (exact * scale * 100).roundToInt() / 100f, runCatching { Camera2CameraInfo.from(lens).cameraId }.getOrNull())
                }
                options += LensOption(camera, 1f, snapRatio(scale))
            } else {
                val ratio = snapRatio(equivalentMm(camera) / reference)
                if (camera !== main && lensDeadIds().contains(Camera2CameraInfo.from(camera).cameraId)) {
                    // a lens this phone would not open: the same focal length by the main camera's zoom
                    val range = main.zoomState.value
                    val z = range?.let { ratio.coerceIn(it.minZoomRatio, it.maxZoomRatio) } ?: continue
                    if (Math.abs(z / ratio - 1f) < 0.1f) options += LensOption(main, z, ratio)
                } else options += LensOption(camera, 1f, ratio)
            }
        }
        // One button per magnification; prefer the logical camera (zooms smoothly between lenses).
        val unique = options.sortedBy { it.ratio }.fold(mutableListOf<LensOption>()) { acc, o ->
            val last = acc.lastOrNull()
            if (last != null && Math.abs(last.ratio / o.ratio - 1) < 0.08f) {
                val more = o.camera.physicalCameraInfosOrEmpty().size - last.camera.physicalCameraInfosOrEmpty().size
                // the logical camera first; on it, the main camera's own stop over a lens at the same ratio
                if (more > 0 || (more == 0 && o.camera === last.camera && o.physicalId == null && last.physicalId != null))
                    acc[acc.lastIndex] = o
            } else acc += o
            acc
        }
        // The usual stops up to the main camera's reach where no lens is listed: many phones keep
        // their telephoto out of the lists apps see, yet switch to it by zoom ratio.
        // Only when no telephoto is listed at all: a phone that lists its lenses keeps just them.
        val max = main.zoomState.value?.maxZoomRatio ?: 1f
        if (unique.none { it.ratio > 1.5f })
            for (r in listOf(2f, 3f, 5f, 10f))
                if (r <= max && unique.none { Math.abs(it.ratio / r - 1) < 0.15f }) unique += LensOption(main, r, r)
        unique.sortBy { it.ratio }
        return unique
    }

    /**
     * X17U: Xiaomi's optical zoom stretch on a logical camera (vendor keys of the 17 Ultra):
     * the zoom the UI shows where it starts, and the zoom ratio to ask for it. Null elsewhere.
     */
    private fun xiaomiOptZoom(camera: CameraInfo): Pair<Float, Float>? = runCatching {
        val c = Camera2CameraInfo.from(camera)
        fun key(name: String) = CameraCharacteristics.Key(name, FloatArray::class.java)
        val ui = c.getCameraCharacteristic(key("com.xiaomi.camera.smoothTransition.optUiZoomRange")) ?: return null
        val real = c.getCameraCharacteristic(key("com.xiaomi.camera.smoothTransition.optRealZoomRange")) ?: return null
        if (ui.isEmpty() || real.isEmpty() || ui[0] <= 0f || real[0] <= 0f) null else ui[0] to real[0]
    }.getOrNull()

    private fun CameraInfo.physicalCameraInfosOrEmpty(): Set<CameraInfo> =
        runCatching { physicalCameraInfos }.getOrDefault(emptySet())

    /** Snap to the magnifications phones print on their lenses (0.6x, 3x, 10x...). */
    private fun snapRatio(r: Float): Float {
        val nice = floatArrayOf(0.5f, 0.6f, 0.7f, 1f, 1.5f, 2f, 2.5f, 3f, 3.5f, 4f, 5f, 6f, 10f)
        val near = nice.minByOrNull { Math.abs(it / r - 1) } ?: r
        return if (Math.abs(near / r - 1) < 0.1f) near else (r * 10).roundToInt() / 10f
    }

    /** The main camera: a logical one spanning lenses, else the highest resolution sensor. */
    private fun mainCamera(cameras: List<CameraInfo>): CameraInfo? =
        cameras.firstOrNull { it.physicalCameraInfosOrEmpty().size > 1 } ?: cameras.maxByOrNull { info ->
            Camera2CameraInfo.from(info).getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                ?.let { it.width().toLong() * it.height() } ?: 0L
        }

    /** 35 mm equivalent focal length from the physical sensor diagonal. */
    private fun equivalentMm(info: CameraInfo): Float {
        val c = Camera2CameraInfo.from(info)
        val focal = c.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return 0f
        val sensor = c.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return focal
        val diagonal = Math.hypot(sensor.width.toDouble(), sensor.height.toDouble())
        return (focal * 43.27 / diagonal).toFloat()
    }

    /**
     * [option] is the main camera at 1x (RAW); every other focal length shoots JPEG: other
     * lenses, and the 2/3/5/10x stops (where a phone may switch to a telephoto it hides).
     */
    private fun onMain(option: LensOption): Boolean {
        val main = provider?.let { mainCamera(lenses(it)) } ?: return true
        // X17U: a logical camera giving RAW from whichever lens it is on: every focal length on it
        if (option.camera === main && multiRawCapable(main)) return true
        return option.camera === main && option.physicalId == null && Math.abs(option.zoom - 1f) < 0.05f
    }

    /**
     * X17U: the logical camera lists RAW among the multi-resolution outputs of more than one
     * lens, so the session can take RAW from whichever lens the zoom is on (ZslCamera.multiRaw).
     */
    private fun multiRawCapable(info: CameraInfo?): Boolean {
        if (info == null || !X17u.multiRaw || android.os.Build.VERSION.SDK_INT < 31) return false
        return runCatching {
            Camera2CameraInfo.from(info).getCameraCharacteristic(CameraCharacteristics.SCALER_MULTI_RESOLUTION_STREAM_CONFIGURATION_MAP)
                ?.getOutputInfo(android.graphics.ImageFormat.RAW_SENSOR)?.size ?: 0
        }.getOrDefault(0) > 1
    }

    /** Lenses that refused the zero-lag RAW session on this phone (kept across launches). */
    private val zslBlocked: MutableSet<String> by lazy {
        getSharedPreferences("camera_quirks", MODE_PRIVATE).getStringSet("zsl_blocked", emptySet())!!.toMutableSet()
    }

    private var zslBusyTries = 0
    /** The zero-lag session is letting go of the camera; a bind follows it. */
    private var zslClosing = false
    private var zslReleasedAt = 0L

    private var flipping = false

    /**
     * Front / back: the picture turns over like a card. The still of this camera turns away,
     * its back (frosted, the other camera not yet seen) turns in, and stays until the first
     * frame of the new camera has arrived: the switch underneath (a frame or two with the
     * old picture and the new camera's turn, a black one) is never seen. Animations off:
     * the frosted still only, then it clears.
     */
    private fun flipFacing() {
        if (flipping) return
        flipping = true
        haptics.play(Haptics.Event.SEGMENT)
        var revealed = false
        fun reveal() {
            if (revealed) return
            revealed = true
            viewfinder.onSessionFrame = null
            android.animation.ValueAnimator.ofFloat(overlay.frostAlpha, 0f).apply {
                duration = 280
                interpolator = android.view.animation.DecelerateInterpolator()
                addUpdateListener { overlay.frostAlpha = it.animatedValue as Float }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        overlay.flipDegrees = 0f
                        overlay.frost = null
                        flipping = false
                    }
                })
                start()
            }
        }
        fun switchNow() {
            front = !front; lensId = null; lastBoundId = null; lensWaits = 0; lensJpeg = false; lensExpected = null; pendingZoom = null
            zslBusyTries = 0; reopenTries = 0
            viewfinder.onSessionFrame = { main.postDelayed({ reveal() }, 90) }
            main.postDelayed({ reveal() }, 3000) // a camera slow to come: uncovered all the same
            bindCamera()
        }
        var went = false
        fun go(still: android.graphics.Bitmap?) {
            if (went) return
            went = true
            val frost = runCatching { still?.let { frosted(it.copy(android.graphics.Bitmap.Config.ARGB_8888, false)) } }.getOrNull()
            overlay.frostAlpha = 1f
            if (still == null || org.photoall.film.ui.Skin.calm) {
                overlay.frost = frost
                switchNow()
                return
            }
            overlay.frost = still
            android.animation.ValueAnimator.ofFloat(0f, 90f).apply {
                duration = 170
                interpolator = android.view.animation.AccelerateInterpolator(1.4f)
                addUpdateListener { overlay.flipDegrees = it.animatedValue as Float }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        overlay.frost = frost ?: still
                        switchNow()
                        android.animation.ValueAnimator.ofFloat(-90f, 0f).apply {
                            duration = 240
                            interpolator = android.view.animation.DecelerateInterpolator(1.4f)
                            // a whisker past zero keeps the well drawn round it until revealed
                            addUpdateListener { overlay.flipDegrees = (it.animatedValue as Float).let { d -> if (d == 0f) 0.001f else d } }
                            start()
                        }
                    }
                })
                start()
            }
        }
        val vw = viewfinder.width
        val vh = viewfinder.height
        if (vw > 0 && vh > 0) {
            val still = android.graphics.Bitmap.createBitmap(maxOf(1, vw / 2), maxOf(1, vh / 2), android.graphics.Bitmap.Config.ARGB_8888)
            main.postDelayed({ go(null) }, 150)
            runCatching { android.view.PixelCopy.request(viewfinder, still, { r -> go(if (r == android.view.PixelCopy.SUCCESS) still else null) }, main) }
                .onFailure { go(null) }
        } else go(null)
    }

    /**
     * A step down this phone needed: always told, not left to the status line (written over
     * a moment later). A long toast, the status line, and the diagnostics' recent events;
     * each wording once per screen, so a lens without RAW is not announced on every bind.
     */
    private fun degraded(text: String) {
        status.text = text
        if (!toldDegraded.add(text)) return
        android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_LONG).show()
        org.photoall.film.CrashReport.event("自动降级：$text")
    }
    private val toldDegraded = mutableSetOf<String>()

    private fun blockZsl(id: String) {
        zslBlocked += id
        getSharedPreferences("camera_quirks", MODE_PRIVATE).edit().putStringSet("zsl_blocked", zslBlocked.toSet()).apply()
    }

    private fun zslWanted(): Boolean {
        val flash = store[Settings.FLASH].toInt()
        if (!rawWanted() || !(flash == 0 || flash == Settings.FLASH_STEADY)) return false
        // X17U: a logical camera giving RAW from every lens goes through the Camera2 session,
        // which takes it (CameraX's RAW capture stays on the main lens)
        return store.flag(Settings.HDR) || rawByCamera2() ||
            (!front && provider?.let { multiRawCapable(mainCamera(lenses(it))) } == true) ||
            // X17U: the front camera's RAW too (CameraX asks it for a JPEG)
            (front && X17u.frontRaw)
    }

    /**
     * RAW straight from Camera2 (the zero-lag session, one frame) instead of CameraX's
     * still capture: on a phone where CameraX's RAW request never reached the camera.
     */
    private fun rawByCamera2() = getSharedPreferences("camera_quirks", MODE_PRIVATE).getBoolean("raw_camera2", false)

    /**
     * HDR: the lens through a zero-lag Camera2 session (RAW frames kept in memory), the
     * sensor held under the meter and the viewfinder shown as metered.
     */
    private fun bindZsl(provider: ProcessCameraProvider, id: String, full: CameraCharacteristics, controller: FilmExposure, buttonId: String? = null) {
        provider.unbindAll()
        camera = null
        rawCapture = true
        val previewMeter = PreviewMeter().also { m ->
            meter = m
            m.onHighlights = { clipped -> controller.onPreviewHighlights(clipped); main.post { adaptUnder() } }
            m.setLut(lastLut, 33)
            applyHistogram(m)
        }
        lateinit var session: ZslCamera
        // HDR merges the ring of streamed frames; a single RAW asks for one still on demand
        session = ZslCamera(this, id, full, controller, previewMeter, onError = { message, refused ->
            main.post {
                if (zsl !== session) return@post
                org.photoall.film.CrashReport.note(this@CameraActivity, "零延迟 RAW 会话失败（镜头 $id）", IllegalStateException(message))
                if (!refused) {
                    status.text = message
                    // still held by the camera before it, or taken away: connected again, twice
                    if (message.contains("被占用") && zslBusyTries++ < 2) {
                        trail("零延迟会话：$message，重新连接（$zslBusyTries）")
                        main.postDelayed({ if (zsl === session && !isFinishing) bindCamera() }, 1000)
                    }
                    return@post
                }
                // this lens will not stream RAW beside the preview: remembered, and HDR goes
                // through the ordinary capture path instead of a black viewfinder
                blockZsl(id)
                degraded("这颗镜头不能连续输出 RAW，HDR+ 已自动改用普通连拍")
                bindCamera()
            }
        }, onDemand = !store.flag(Settings.HDR) && !X17u.forceRing,
            // X17U: a lens locked (only a lens of this logical camera)
            pinned = X17u.pinned?.takeIf { p -> runCatching { full.physicalCameraIds.contains(p) }.getOrDefault(false) },
            buttonId = buttonId)
        zsl = session
        session.onLean = { main.post { if (zsl === session) degraded("这颗镜头不能同时输出预览、RAW 和测光画面，已去掉测光（直方图、高光保护暂不可用）") } }
        org.photoall.film.CrashReport.stage(this, "打开零延迟 RAW 相机 $id · ${session.rawSize} × ${session.keep} 帧")
        val sensor = full.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val rotation = zslRotation(full)
        viewfinder.sensorRotation = sensor
        viewfinder.frontFacing = full.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        controller.sensorRotation = rotation
        setUnder(if (store.flag(Settings.HDR)) store[Settings.HDR_UNDER].toDouble().coerceAtMost(1.0) else 0.0)
        viewfinder.provideDirect(session.previewSize, rotation) { surface -> session.open(surface) }
        main.postDelayed({
            if (zsl === session && session.state == "等取景画面") org.photoall.film.CrashReport.note(this,
                "零延迟 RAW 会话失败（镜头 $id）", IllegalStateException("取景画面 6 秒没交给 Camera2"))
        }, 6000)
        pendingZoom?.let { session.zoomTo(it) }
        pendingZoom = null
        overlay.hideFocus()
        buildZoomButtons()
        applyCameraOptions()
        updateLabels()
    }

    /** Sensor to upright for the screen as it is turned (CameraX's target rotation). */
    private fun zslRotation(full: CameraCharacteristics): Int {
        val sensor = full.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val front = full.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        val display = (viewfinder.display?.rotation ?: android.view.Surface.ROTATION_0) * 90
        return if (front) (sensor + display) % 360 else (sensor - display + 360) % 360
    }

    /** The zero-lag sensor exposure: [stops] under the meter, shown as metered. */
    private fun setUnder(stops: Double) {
        val gain = Math.pow(2.0, stops).toFloat()
        exposure?.under = stops
        meter?.gain = gain
        viewfinder.gain = gain
        exposure?.push()
    }

    /**
     * Zero-lag HDR: the brightest 0.5% of the sensor at about 80% of white (the merge and
     * the tone mapping bring the rest back), at most HDR_UNDER stops under the meter.
     */
    private fun adaptUnder() {
        val m = meter ?: return
        val c = exposure ?: return
        if (zsl == null || !store.flag(Settings.HDR)) return
        val now = SystemClock.uptimeMillis()
        // Every change restarts the camera's repeating request (a hitch in the viewfinder):
        // only for a third of a stop or more, at most every 1.5 s.
        if (now - lastUnderChange < 1500) return
        val most = store[Settings.HDR_UNDER].toDouble()
        val target = when {
            m.clipped > 0.005f -> c.under + 0.5
            m.highlight > 0f -> c.under + ln(m.highlight / 0.8) / ln(2.0) + 0.3
            else -> c.under
        }.coerceIn(0.3, maxOf(0.3, most))
        val step = Math.round(target * 3) / 3.0
        if (abs(step - c.under) < 0.33) {
            underWanted = null
            return
        }
        // Only a change the scene keeps asking for: the same step for 0.6 s (a still
        // scene then stays put; panning across a lamp does not pump).
        if (underWanted != step) {
            underWanted = step
            underWantedAt = now
            return
        }
        if (now - underWantedAt < 600) return
        underWanted = null
        lastUnderChange = now
        setUnder(step)
    }

    private fun pickCamera(provider: ProcessCameraProvider): CameraInfo? {
        val all = lenses(provider)
        // The remembered lens, else the main camera (not a macro or depth helper).
        all.firstOrNull { Camera2CameraInfo.from(it).cameraId == lensId }?.let { return it }
        // the lens in use just left the system's list (its driver restarting): wait for it a
        // few seconds rather than take another lens
        // (looked for among every camera: after a switch to the other side it is simply not
        // on this side, which once read as a driver restart and held every switch up 8 s)
        val gone = lastBoundId
        if (gone != null && provider.availableCameraInfos.none { Camera2CameraInfo.from(it).cameraId == gone } && lensWaits < 8) {
            lensWaits++
            trail("镜头 $gone 不在系统列表里，等它回来（$lensWaits）")
            status.text = "相机驱动正在重启，稍等…"
            main.postDelayed({ if (!isFinishing) bindCamera() }, 1000)
            return null
        }
        lensWaits = 0
        return mainCamera(all)
    }
    private var lastBoundId: String? = null
    private var lensWaits = 0

    /**
     * The camera as it really is, not as bound. On an OPPO (MediaTek, Android 17) the main
     * camera left the system's list at start and came back a moment later; CameraX made a
     * new camera for it while our use cases stayed on the old one, which never opened, and
     * a shot then waited forever ("useCaseCamera is null"). So: the state is written down,
     * a camera not open a few seconds after binding is bound again, and so is one that
     * comes back into the system's list while ours is not open.
     */
    private val CAMERA_REMOVED = 8
    private var boundAt = 0L
    private var reopenTries = 0
    private var lastStateText = ""

    private fun describe(state: CameraState?): String {
        if (state == null) return "未知"
        val type = when (state.type) {
            CameraState.Type.PENDING_OPEN -> "等待可用"
            CameraState.Type.OPENING -> "正在打开"
            CameraState.Type.OPEN -> "已打开"
            CameraState.Type.CLOSING -> "正在关闭"
            CameraState.Type.CLOSED -> "已关闭"
        }
        val error = state.error?.let { e ->
            when (e.code) {
                CameraState.ERROR_CAMERA_IN_USE -> "被其他应用占用"
                CameraState.ERROR_MAX_CAMERAS_IN_USE -> "同时打开的相机太多"
                CameraState.ERROR_OTHER_RECOVERABLE_ERROR -> "可恢复的错误"
                CameraState.ERROR_STREAM_CONFIG -> "输出流配置失败"
                CameraState.ERROR_CAMERA_DISABLED -> "相机被系统禁用"
                CameraState.ERROR_CAMERA_FATAL_ERROR -> "相机致命错误"
                CameraState.ERROR_DO_NOT_DISTURB_MODE_ENABLED -> "勿扰模式"
                CAMERA_REMOVED -> "相机从系统里消失：驱动重启"
                else -> "错误 ${e.code}"
            }
        }
        return type + (error?.let { "（$it）" } ?: "")
    }

    private var shutterAt = 0L
    private var shutterRaw = false
    private var crashSeen = false

    /**
     * The camera vanished from the system right after a RAW request (CameraState error 8,
     * the list of cameras empty, the lens back seconds later): the driver restarted on it.
     * Once: the plainest request (no shading map, no tone curve) next time. Twice: this lens
     * cannot take RAW on this phone, and shoots JPEG. Either way the shot ends now.
     */
    private fun rawCrashed(id: String) {
        if (crashSeen) return
        crashSeen = true
        val quirks = getSharedPreferences("camera_quirks", MODE_PRIVATE)
        val plain = quirks.getBoolean("raw_plain_$id", false)
        trail(if (plain) "最简参数的 RAW 也让驱动重启了：这颗镜头改 JPEG" else "RAW 让相机驱动重启：下次用最简参数")
        if (!plain) quirks.edit().putBoolean("raw_plain_$id", true).apply()
        else quirks.edit().putBoolean("raw_unusable_$id", true).apply()
        org.photoall.film.CrashReport.note(this, "拍 RAW 时相机驱动重启（镜头 $id）", IllegalStateException(trailText()))
        degraded(if (!plain) "相机驱动在拍 RAW 时重启了，已自动改用最简拍摄参数，等相机回来后再按一次快门"
            else "这台手机的相机驱动拍 RAW 会重启，这颗镜头已自动改用 JPEG")
        activeWatch?.fireNow()
    }

    private fun cameraOpen() = camera?.cameraInfo?.cameraState?.value?.type == CameraState.Type.OPEN

    private var openedAt = 0L

    /**
     * The driver died within seconds of opening, before any shot (Huawei Kirin phones, LIMITED
     * HAL: opened, then a fatal error 0.3 s later, every time). The streams asked for are what
     * it fails on: once, this lens gets plain streams (smaller stills, no metering stream),
     * remembered; the rebinding that follows uses them.
     */
    private val fatalAtOpen = mutableMapOf<String, Int>()

    private fun fatalAfterOpen(id: String) {
        val now = SystemClock.uptimeMillis()
        // died while still opening (never open since this binding: a Huawei Kirin, Android 16,
        // three fatal errors 3 s into OPENING, one after another), or within 4 s of opening
        val opening = openedAt < boundAt && now - boundAt < 8000
        if ((!opening && now - openedAt > 4000) || now - shutterAt < 4000) return
        // once can be chance (the driver busy with something else): a step down, kept for
        // good, only when it happens again on this lens
        val count = (fatalAtOpen[id] ?: 0) + 1
        fatalAtOpen[id] = count
        if (count < 2) { trail("相机 $id 打开时出错一次，先照常重连"); return }
        fatalAtOpen.remove(id)
        val quirks = getSharedPreferences("camera_quirks", MODE_PRIVATE)
        // a step down each time, kept for this lens: plain streams first, then no RAW
        val step = when {
            !quirks.getBoolean("plain_streams_$id", false) -> {
                quirks.edit().putBoolean("plain_streams_$id", true).apply()
                "简化输出流"
            }
            !quirks.getBoolean("strict_requests_$id", false) -> {
                quirks.edit().putBoolean("strict_requests_$id", true).apply()
                "最简拍摄参数"
            }
            rawCapture && !quirks.getBoolean("raw_unusable_$id", false) -> {
                quirks.edit().putBoolean("raw_unusable_$id", true).apply()
                "JPEG（不取 RAW）"
            }
            else -> return
        }
        trail("${if (opening) "打开时" else "打开后"}驱动出错：这颗镜头改用$step")
        org.photoall.film.CrashReport.note(this, "相机${if (opening) "打开时" else "打开后"}驱动出错，改用$step（镜头 $id）", IllegalStateException(trailText()))
        degraded("相机驱动出错，已自动改用更稳的设置（$step）重新连接")
        reopenTries = 0 // a new setting: its own tries
        main.postDelayed({ if (!isFinishing) bindCamera() }, 800)
    }

    private fun watchCameraState(bound: androidx.camera.core.Camera, id: String) {
        boundAt = SystemClock.uptimeMillis()
        bound.cameraInfo.cameraState.observe(this) { state ->
            if (camera !== bound) return@observe
            val text = "相机 $id ${describe(state)}"
            if (text != lastStateText) {
                lastStateText = text
                trail(text)
                Log.i(TAG, "camera state: $text")
                org.photoall.film.CrashReport.stage(this, text)
            }
            if (state.error?.code == CAMERA_REMOVED && shutterRaw && SystemClock.uptimeMillis() - shutterAt < 3000) rawCrashed(id)
            else if (state.error?.code == CameraState.ERROR_CAMERA_FATAL_ERROR || state.error?.code == CAMERA_REMOVED)
                fatalAfterOpen(id)
            if (state.type == CameraState.Type.OPEN) { reopenTries = 0; openedAt = SystemClock.uptimeMillis() }
            else if (state.error?.code == CameraState.ERROR_CAMERA_IN_USE || state.error?.code == CameraState.ERROR_MAX_CAMERAS_IN_USE)
                status.text = "相机被其他应用或系统占用，空出来后会自动接上"
        }
        // not open a while after binding: bound again (the camera it waits for may be a stale
        // one). A camera still OPENING is on its way (some phones take seconds the first time,
        // a nubia Red Magic among them): it is given up to 12 s before anything is done.
        checkOpened(bound, id, 0)
    }

    /** Lenses that would not open: for this run, and those that failed twice (kept). */
    private val lensDeadNow = mutableSetOf<String>()
    private fun lensDeadIds(): Set<String> {
        val quirks = getSharedPreferences("camera_quirks", MODE_PRIVATE)
        return lensDeadNow + quirks.all.keys.filter { it.startsWith("lens_dead_") }.map { it.removePrefix("lens_dead_") }
    }

    /**
     * A lens other than the main camera that does not open (a vivo telephoto, picked from the
     * buttons, left the picture frozen): its focal length is taken by the main camera's zoom
     * instead, at once and said. Once is kept for this run; a second time, for good.
     */
    private fun lensWontOpen(id: String): Boolean {
        val provider = provider ?: return false
        val main = mainCamera(lenses(provider)) ?: return false
        val mainId = Camera2CameraInfo.from(main).cameraId
        if (id == mainId || id in lensDeadNow) return false
        val option = lensButtons.map { it.first }
            .firstOrNull { Camera2CameraInfo.from(it.camera).cameraId == id && it.physicalId == null } ?: return false
        lensDeadNow += id
        val quirks = getSharedPreferences("camera_quirks", MODE_PRIVATE)
        val fails = quirks.getInt("lens_fail_$id", 0) + 1
        quirks.edit().putInt("lens_fail_$id", fails).apply {
            if (fails >= 2) putBoolean("lens_dead_$id", true)
        }.apply()
        val mm = focalOf(option.ratio)
        trail("镜头 $id（${mm}mm）打不开：改用主摄变焦")
        org.photoall.film.CrashReport.note(this, "镜头打不开，改用主摄变焦（镜头 $id，${mm}mm，第 $fails 次）",
            IllegalStateException(trailText()))
        degraded("这台手机的 ${mm}mm 镜头打不开，已自动改用主摄变焦拍这个焦段")
        val range = main.zoomState.value
        lensId = mainId
        pendingZoom = range?.let { option.ratio.coerceIn(it.minZoomRatio, it.maxZoomRatio) } ?: 1f
        reopenTries = 0
        buildZoomButtons()
        bindCamera()
        return true
    }

    private fun checkOpened(bound: androidx.camera.core.Camera, id: String, waited: Int) {
        main.postDelayed({
            // a screen in the background has its camera closed on purpose: nothing to check
            if (camera !== bound || isFinishing || cameraOpen() ||
                !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return@postDelayed
            val now = bound.cameraInfo.cameraState.value
            val state = describe(now)
            // a lens other than the main camera gets less time: a frozen picture after a tap is
            // what the user sees meanwhile, and the main camera's zoom can stand in for it
            val other = provider?.let { p -> mainCamera(lenses(p))?.let { Camera2CameraInfo.from(it).cameraId != id } } == true
            if (now?.type == CameraState.Type.OPENING && now.error == null && waited < (if (other) 1 else 2)) {
                trail("相机 $id 还在打开，再等 4 秒")
                return@postDelayed checkOpened(bound, id, waited + 1)
            }
            if (other && lensWontOpen(id)) return@postDelayed
            if (reopenTries++ < 3) {
                org.photoall.film.CrashReport.note(this, "相机绑定后 ${4 * (waited + 1)} 秒没打开（$state），重新连接",
                    IllegalStateException(trailText()))
                bindCamera()
            } else status.text = "相机打不开（$state），请关掉其他用相机的应用后重开本应用"
        }, 4000)
    }

    /** The system's list of cameras: a camera back in it while ours is not open is bound again. */
    private val availability = object : android.hardware.camera2.CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(id: String) {
            main.post {
                val ours = boundInfo?.let { Camera2CameraInfo.from(it).cameraId } ?: return@post
                if (id != ours || zsl != null || isFinishing ||
                    !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return@post
                if (cameraOpen() || SystemClock.uptimeMillis() - boundAt < 1500) return@post
                // our own zero-lag session letting go of it, with the next bind already on its way
                if (zslClosing || SystemClock.uptimeMillis() - zslReleasedAt < 1500) return@post
                Log.i(TAG, "camera $id available again while ours is ${describe(camera?.cameraInfo?.cameraState?.value)}: rebind")
                org.photoall.film.CrashReport.stage(this@CameraActivity, "相机 $id 重新可用，重新连接")
                bindCamera()
            }
        }
    }

    /** The camera's recent story (binds and why, state changes, shots), for the reports. */
    private val camTrail = ArrayDeque<String>()
    private fun trail(what: String) {
        camTrail.addLast(SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date()) + " " + what)
        while (camTrail.size > 16) camTrail.removeFirst()
    }
    private fun trailText() = "相机时间线：\n" + camTrail.joinToString("\n")
    private var rebindPending: String? = null

    /**
     * Binds the camera again, unless a shot is in flight: a rebind closes the camera under
     * it (ImageCaptureException: Camera is closed, OPPO). Then it waits for the shot to
     * end. Each one is written down with where it came from.
     */
    private fun bindCamera() {
        val from = Throwable().stackTrace.getOrNull(1)?.let { "${it.methodName.substringBefore('$')}:${it.lineNumber}" } ?: "?"
        if (capturing) {
            rebindPending = from
            trail("重连推迟到拍完（来自 $from）")
            return
        }
        trail("重连（来自 $from）")
        bindCameraNow()
    }

    private fun bindCameraNow() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({ try {
            val provider = future.get().also { provider = it }
            val info = pickCamera(provider) ?: run { if (lensWaits == 0) status.text = "没有可用的相机"; return@addListener }
            lensWaits = 0
            // The zero-lag session goes first, as before (released before any camera opens), but
            // the screen does not wait for it: binding goes on once it has let go, at most 1.5 s.
            zsl?.let { old ->
                zsl = null
                zslClosing = true
                var went = false
                val go = Runnable {
                    if (went) return@Runnable
                    went = true
                    zslClosing = false
                    zslReleasedAt = SystemClock.uptimeMillis()
                    if (isFinishing || isDestroyed) return@Runnable
                    // the screen went away meanwhile: opened again when it comes back
                    if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) { zslPaused = true; return@Runnable }
                    bindCameraNow()
                }
                old.closeThen { main.post(go) }
                main.postDelayed(go, 1500)
                return@addListener
            }
            // another bind while the last session is still closing: the one queued will do
            if (zslClosing) return@addListener
            val fourThree = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY).build()
            // Stills: the largest 4:3 size up to ~26 MP. Many phones (Xiaomi, vivo, OPPO
            // with 50 MP sensors) offer the full-resolution size here; a burst of those, or one
            // decoded and turned, is gigabytes, and the develop works at 4096 px or less anyway.
            // a lens whose driver died just after opening (Huawei Kirin): plain streams, i.e.
            // stills up to ~12 MP and no metering stream beside them
            val plainStreams = getSharedPreferences("camera_quirks", MODE_PRIVATE)
                .getBoolean("plain_streams_${Camera2CameraInfo.from(info).cameraId}", false)
            val stillCap = if (plainStreams) 12_600_000L else MAX_STILL_PIXELS
            val stillSize = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionFilter { sizes, _ ->
                    sizes.filter { it.width.toLong() * it.height <= stillCap }
                        .ifEmpty { listOfNotNull(sizes.minByOrNull { it.width.toLong() * it.height }) }
                }
                .build()
            val chars = Camera2CameraInfo.from(info)
            val capabilities = chars.getCameraCharacteristic(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            // Calibrated white balance needs to write the colour matrix ourselves.
            val calibration = Calibration { key -> chars.getCameraCharacteristic(key) }.takeIf {
                it.valid && CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING in capabilities
            }
            val view = object : Characteristics {
                override fun <T> get(key: CameraCharacteristics.Key<T>): T? = chars.getCameraCharacteristic(key)
            }
            val controller = FilmExposure(view, calibration) { options ->
                camera?.let { Camera2CameraControl.from(it.cameraControl).setCaptureRequestOptions(options) }
            }.also { c -> c.onLive = { e -> main.post { showLive(e) } } }
            exposure = controller
            getSharedPreferences("camera_quirks", MODE_PRIVATE).let { q ->
                // a lens whose driver died at opening: only the settings it lists, and the plain ones
                controller.strict = q.getBoolean("strict_requests_${chars.cameraId}", false)
                controller.plain = controller.strict || q.getBoolean("raw_plain_${chars.cameraId}", false)
                controller.systemTone = !store.flag(Settings.FILM_ON)
            }
            boundInfo = info
            lastBoundId = chars.cameraId
            // a phone whose metered flash came back unfired: the LED way from then on (this lens)
            val quirks = getSharedPreferences("camera_quirks", MODE_PRIVATE)
            if (quirks.getBoolean("flash_torch_${chars.cameraId}", false)) controller.flashByTorch = true
            controller.onFlashMissed = { state ->
                main.post {
                    if (!controller.flashByTorch) {
                        controller.flashByTorch = true
                        quirks.edit().putBoolean("flash_torch_${chars.cameraId}", true).apply()
                        org.photoall.film.CrashReport.note(this, "闪光未触发，已改用常亮方式",
                            IllegalStateException("lens ${chars.cameraId}: FLASH_STATE $state after AE_MODE_ON_ALWAYS_FLASH"))
                        degraded("这台手机的闪光没有亮，已自动改用常亮方式，下一张起生效")
                    }
                }
            }
            val zoomBefore = zsl?.zoom // X17U: which camera the zoom wants (main on its own, or 5)
            zsl?.close(wait = true) // released before any camera opens
            zsl = null
            // HDR on a lens that streams RAW: the zero-lag session instead of CameraX.
            // a lens whose RAW this app cannot develop (an unreadable DNG format): JPEG
            val rawUnusable = getSharedPreferences("camera_quirks", MODE_PRIVATE).getBoolean("raw_unusable_${chars.cameraId}", false)
            if (zslWanted() && chars.cameraId !in zslBlocked && !rawUnusable) {
                val manager = getSystemService(CAMERA_SERVICE) as android.hardware.camera2.CameraManager
                // X17U (testing): a physical lens opened on its own, as Xiaomi's Pro mode does
                // X17U: the hidden back camera 5 (optical telephoto zoom) in place of 0
                val openId = X17u.forceId?.takeIf { !front } ?: X17u.openId(manager, chars.cameraId, pendingZoom ?: zoomBefore ?: 1f)
                val full = runCatching { manager.getCameraCharacteristics(openId) }.getOrElse { manager.getCameraCharacteristics(chars.cameraId) }
                if (ZslCamera.supported(full)) {
                    bindZsl(provider, openId, full, controller, chars.cameraId)
                    return@addListener
                }
            }
            viewfinder.gain = 1f

            // The phone's 3A meters; its per-frame results drive the live readout and stills.
            val previewBuilder = Preview.Builder().setResolutionSelector(fourThree)
            Camera2Interop.Extender(previewBuilder).setSessionCaptureCallback(controller.captureCallback)
            val preview = previewBuilder.build()
            preview.surfaceProvider = viewfinder
            previewCase = preview
            // Low-res analysis stream: the preview meter (RAW develops match its brightness,
            // highlight protection reads its clipping).
            val previewMeter = PreviewMeter().also { m ->
                meter = m
                m.onHighlights = { clipped -> controller.onPreviewHighlights(clipped) }
                m.setLut(lastLut, 33)
                applyHistogram(m)
            }
            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(ResolutionStrategy(Size(640, 480),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                    .build())
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build().also { it.setAnalyzer(analysisThread, previewMeter); analysisCase = it }
            // flash shots through CameraX that never answered with RAW here (rawStalled)
            val flashJpeg = getSharedPreferences("camera_quirks", MODE_PRIVATE).getBoolean("raw_flash_jpeg_${chars.cameraId}", false) &&
                store[Settings.FLASH].toInt().let { it != 0 && it != Settings.FLASH_STEADY }
            val wantRaw = rawWanted() && !rawUnusable && !flashJpeg
            val rawSupported = ImageCapture.getImageCaptureCapabilities(info).supportedOutputFormats
                .contains(ImageCapture.OUTPUT_FORMAT_RAW)
            rawCapture = wantRaw && rawSupported
            val builder = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setResolutionSelector(stillSize)
            if (rawCapture) builder.setOutputFormat(ImageCapture.OUTPUT_FORMAT_RAW)
            val imageCapture = builder.build()
            provider.unbindAll()
            // Not every phone runs preview + capture (RAW) + analysis at once; CameraX then
            // throws here, on the main thread, which would end the app. Step down instead:
            // without the analysis stream, then JPEG instead of RAW.
            var finalCapture = imageCapture
            val bound = try {
                org.photoall.film.CrashReport.stage(this, "绑定相机 ${chars.cameraId}${if (rawCapture) " RAW" else ""}${if (plainStreams) " 简化流" else ""}")
                if (plainStreams) {
                    analysisCase = null
                    provider.bindToLifecycle(cameraLife, info.cameraSelector, preview, imageCapture)
                } else provider.bindToLifecycle(cameraLife, info.cameraSelector, preview, imageCapture, analysis)
            } catch (e: Exception) {
                Log.w(TAG, "bind: preview + capture + analysis", e)
                org.photoall.film.CrashReport.note(this, "相机绑定降级：去掉测光分析流（${if (rawCapture) "RAW" else "JPEG"}）", e)
                provider.unbindAll()
                analysisCase = null
                degraded("这颗镜头不能同时输出预览、照片和测光画面，已去掉测光（直方图、高光保护暂不可用）")
                try {
                    provider.bindToLifecycle(cameraLife, info.cameraSelector, preview, imageCapture)
                } catch (e2: Exception) {
                    Log.w(TAG, "bind: preview + capture", e2)
                    org.photoall.film.CrashReport.note(this, "相机绑定降级：RAW 改为 JPEG", e2)
                    provider.unbindAll()
                    rawCapture = false
                    finalCapture = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                        .setResolutionSelector(stillSize).build()
                    try {
                        provider.bindToLifecycle(cameraLife, info.cameraSelector, preview, finalCapture).also {
                            degraded("这颗镜头不支持 RAW 与预览同时输出，已自动改用 JPEG")
                        }
                    } catch (e3: Exception) {
                        Log.e(TAG, "bind failed", e3)
                        org.photoall.film.CrashReport.note(this, "相机绑定失败", e3)
                        status.text = "相机启动失败：${e3.message}"
                        return@addListener
                    }
                }
            }
            camera = bound
            capture = finalCapture
            watchCameraState(bound, chars.cameraId)
            viewfinder.sensorRotation = bound.cameraInfo.sensorRotationDegrees
            viewfinder.frontFacing = bound.cameraInfo.lensFacing == CameraSelector.LENS_FACING_FRONT
            // Metering regions map from the viewfinder as currently rotated (landscape too).
            controller.sensorRotation = bound.cameraInfo.getSensorRotationDegrees(
                viewfinder.display?.rotation ?: android.view.Surface.ROTATION_0)
            bound.cameraInfo.zoomState.observe(this) { updateZoom() }
            pendingZoom?.let { bound.cameraControl.setZoomRatio(it) }
            pendingZoom = null
            overlay.hideFocus()
            buildZoomButtons()
            applyCameraOptions()
            updateLabels()
            if (wantRaw && !rawSupported) degraded("这颗镜头不支持 RAW，已自动改用 JPEG")
            if (!rawCapture && rawWanted() && store[Settings.FLASH].toInt() == Settings.FLASH_OVERPOWER && !flashJpeg)
                degraded("这颗镜头现在拍不了 RAW，压光暂不可用（需要 RAW），闪光已关闭")
        } catch (e: Exception) {
            // a camera stack that throws where others do not: say so, keep the app alive
            Log.e(TAG, "bindCamera", e)
            org.photoall.film.CrashReport.note(this, "相机启动失败", e)
            status.text = "相机启动失败：${e.message}"
        } }, mainExecutor)
    }

    private val exposureKeys = setOf(
        Settings.MANUAL, Settings.ISO, Settings.SHUTTER, Settings.WHITE_BALANCE,
        Settings.METERING, Settings.HIGHLIGHT, Settings.FLICKER, Settings.FILM_ISO,
        Settings.FOCUS, Settings.FOCUS_DISTANCE, Settings.PEAKING, Settings.FLASH, Settings.FLASH_FILL,
    )

    // ----- focus ------------------------------------------------------------

    private fun focusMode() = store[Settings.FOCUS].toInt().coerceIn(0, 2)

    /** Closest focus in diopters (1 / metres); 0 means a fixed-focus lens. */
    private fun minFocusDiopters(): Float = boundInfo?.let {
        Camera2CameraInfo.from(it).getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
    } ?: 0f

    /** Manual focus distance in diopters, or null when autofocus runs. */
    private fun manualFocusDiopters(): Float? =
        if (focusMode() == 2 && minFocusDiopters() > 0f) store[Settings.FOCUS_DISTANCE] * minFocusDiopters() else null

    private fun focusLabel(): String {
        val d = manualFocusDiopters() ?: return ""
        val calibrated = boundInfo?.let {
            Camera2CameraInfo.from(it).getCameraCharacteristic(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION)
        } != CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED
        return when {
            d < 0.02f -> "∞"
            !calibrated -> "%.0f%%".format(store[Settings.FOCUS_DISTANCE] * 100) // no real distance scale
            1 / d >= 1f -> "%.1f m".format(1 / d)
            else -> "%.0f cm".format(100 / d)
        }
    }

    private fun updateFocusControls() {
        val mode = focusMode()
        val adjustable = minFocusDiopters() > 0f
        mfRow.visibility = if (mode == 2) View.VISIBLE else View.GONE
        val landscape = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        focusRail.visibility = if (landscape && mode == 2) View.VISIBLE else View.GONE
        focusRail.isEnabled = adjustable
        focusRail.value = store[Settings.FOCUS_DISTANCE]
        focusRail.label = if (adjustable) focusLabel() else "定焦镜头"
        focusRail.peaking = store.flag(Settings.PEAKING)
        focusSeek.isEnabled = adjustable
        focusSeek.progress = (store[Settings.FOCUS_DISTANCE] * 1000).roundToInt()
        distanceLabel.text = if (adjustable) focusLabel() else "定焦镜头"
        Style.active(peakButton, store.flag(Settings.PEAKING))
        viewfinder.peaking = mode == 2 && store.flag(Settings.PEAKING)
    }

    private fun cycleFocusMode() {
        camera?.cameraControl?.cancelFocusAndMetering() // drop any AF lock before switching
        zsl?.unlockFocus()
        overlay.hideFocus()
        store[Settings.FOCUS] = ((focusMode() + 1) % 3).toFloat()
    }

    private fun recipeText(filmOn: Boolean, printOn: Boolean, stock: String, paper: String, lut: Int) =
        org.photoall.film.settings.LookFamilies.recipeText(filmOn, printOn, stock, paper, lut)

    private fun filmName() = FilmEngine.filmStocks[store["film"].toInt().coerceIn(0, FilmEngine.filmStocks.lastIndex)]

    private fun manualExposure(chars: Camera2CameraInfo): Exposure {
        val isoRange = chars.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val timeRange = chars.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        var iso = Settings.iso(store[Settings.ISO])
        var ns = (Settings.shutterSeconds(store[Settings.SHUTTER]) * 1e9).toLong()
        if (isoRange != null) iso = iso.coerceIn(isoRange.lower, isoRange.upper)
        if (timeRange != null) ns = ns.coerceIn(timeRange.lower, timeRange.upper)
        return Exposure(ns, iso)
    }

    // ----- the shutter up: a long hold on the exposure bar swaps the two rows ---------------

    private val layoutPrefs by lazy { getSharedPreferences("camera_layout", MODE_PRIVATE) }
    private fun shutterHigh() = layoutPrefs.getBoolean("shutter_high", false)

    /**
     * Upright, the shutter sat at the very foot of the screen, out of easy reach for some
     * hands: three seconds' hold on the exposure bar puts the shutter row where the bar was
     * and the bar at the foot; another hold puts them back. Kept.
     */
    private fun toggleShutterHigh() {
        if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) return
        val now = !shutterHigh()
        layoutPrefs.edit().putBoolean("shutter_high", now).apply()
        haptics.play(Haptics.Event.LOCKED)
        android.widget.Toast.makeText(this,
            if (now) "快门已上移，曝光条在最下面；再长按曝光条 3 秒换回" else "快门已回到最下面",
            android.widget.Toast.LENGTH_SHORT).show()
        attachLayout()
        updateLabels()
    }

    /** Live readout from the phone's 3A (every few frames). */
    private fun showLive(e: Exposure) {
        if (store.flag(Settings.MANUAL)) return // updateLabels shows the fixed values
        overlay.rfSeconds = e.timeNs / 1e9
        overlay.rfMeter = null
        val film = exposure?.let { it.filmRules && it.filmIso > 0 } == true
        overlay.info = "ISO %d · %s".format(e.iso, Settings.secondsLabel(e.timeNs / 1e9)) +
            if (film) " · 胶片 ISO ${exposure?.filmIso}" else ""
    }

    /**
     * Exposure, white balance and focus requests, all through [FilmExposure]: the phone's
     * own 3A meters, film rules (when on) steer it. Always a known sRGB tone curve and
     * the lens shading map the DNG needs.
     */
    private fun applyCameraOptions() {
        val info = boundInfo ?: return
        val controller = exposure ?: return
        val chars = Camera2CameraInfo.from(info)
        updateFocusControls()
        val wb = store[Settings.WHITE_BALANCE].toInt()
        controller.filmRules = store.flag(Settings.SOFT_3A)
        controller.metering = store[Settings.METERING].toInt()
        controller.highlightProtect = store.flag(Settings.HIGHLIGHT)
        controller.antibanding = store[Settings.FLICKER].toInt()
        controller.evStops = sensorEv()
        syncFinderEv()
        controller.filmIso = if (store.flag(Settings.FILM_ISO)) Settings.filmIso(filmName()) else 0
        controller.manual = if (store.flag(Settings.MANUAL)) manualExposure(chars) else null
        controller.fixedKelvin = Settings.whiteBalanceKelvin(wb, filmName())
        controller.awbPreset = when (wb) {
            1 -> if (Settings.whiteBalanceKelvin(1, filmName())!! < 4000) CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT
                else CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT
            2 -> CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT
            3 -> CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
            4 -> CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT
            5 -> CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT
            6 -> CaptureRequest.CONTROL_AWB_MODE_SHADE
            else -> CaptureRequest.CONTROL_AWB_MODE_AUTO
        }
        controller.focusDiopters = manualFocusDiopters()
        // in the tour's flash step the modes are only shown: the fill light stays dark
        controller.steadyLight = if (flashMode() == Settings.FLASH_STEADY && !coachFlashDemo) store[Settings.FLASH_FILL] else null
        controller.push()
        updateLabels()
    }

    private var options: List<LensOption> = emptyList()
    private val lensButtons = mutableListOf<Pair<LensOption, LensButton>>()
    /** The main lens's 35 mm equivalent: lens buttons show focal lengths from it. */
    private var referenceMm = 0f

    /** One round button per real lens, labelled with its 35 mm equivalent focal length. */
    private fun buildZoomButtons() {
        lensRow.removeAllViews()
        lensButtons.clear()
        val provider = provider ?: return
        referenceMm = mainCamera(lenses(provider))?.let { equivalentMm(it) } ?: 0f
        // the phone's lenses, the user's own focal lengths among them, less the ones unticked (焦段)
        options = runCatching { shownOptions(lensOptions(provider)) }.getOrElse { lensOptions(provider) }
        for (option in options) {
            val b = LensButton(this).apply {
                setOnClickListener { selectLens(option) }
                // X17U: a long press locks this lens (no automatic switching), or unlocks it
                setOnLongClickListener { toggleLock(option) }
                locked = X17u.pinned != null && lockIdFor(option) == X17u.pinned
            }
            // small enough to leave the picture alone, still a fair touch target with the gaps
            lensRow.addView(b, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginStart = dp(3); marginEnd = dp(3) })
            lensButtons += option to b
        }
        facingButton.contentDescription = if (front) "切换到后置镜头" else "切换到前置镜头"
        updateZoom()
    }

    // ===== focal lengths: the phone's lenses, the user's own, which show =========================

    /** How far [o]'s camera can zoom, as a magnification of the main lens. */
    private fun reachOf(o: LensOption): Float {
        val max = o.camera.zoomState.value?.maxZoomRatio ?: o.zoom
        return max * o.ratio / o.zoom
    }

    /**
     * The format a focal length shoots: RAW only from the main camera at 1x with RAW on (and the
     * phone giving it); every other focal length JPEG.
     */
    private fun formatOf(o: LensOption, main: CameraInfo?): String {
        if (!store.flag(Settings.RAW)) return "JPEG"
        val anyLens = o.camera === main && multiRawCapable(main) // X17U: RAW from every lens
        if (!anyLens && (o.camera !== main || o.physicalId != null || abs(o.zoom - 1f) >= 0.05f)) return "JPEG"
        val id = Camera2CameraInfo.from(o.camera).cameraId
        if (getSharedPreferences("camera_quirks", MODE_PRIVATE).getBoolean("raw_unusable_$id", false)) return "JPEG"
        // bound on it now: what the camera really gives
        val bound = zsl?.uiId ?: camera?.let { Camera2CameraInfo.from(it.cameraInfo).cameraId }
        if (bound == id && !lensJpeg) return if (rawCapture) "RAW" else "JPEG"
        return "RAW"
    }

    /** What a detected lens is, in a word. */
    private fun lensKind(o: LensOption, main: CameraInfo?): String = when {
        o.ratio < 0.85f -> "超广角"
        o.camera === main && o.physicalId == null && abs(o.zoom - 1f) < 0.05f -> "主摄"
        o.camera === main && o.physicalId == null -> "主摄变焦"
        o.ratio > 1.4f -> "长焦"
        else -> "镜头"
    }

    /**
     * The user's focal lengths as lens options: each by the nearest lens at or below it, zoomed
     * (a 50 by the main camera at 2.1x, an 85 by a 3x telephoto at 1.2x). One out of this phone's
     * reach (another phone's list, a damaged pref) is skipped, never clamped onto a wrong button.
     */
    private fun customOptions(detected: List<LensOption>): List<Pair<Int, LensOption?>> {
        if (referenceMm <= 0f) return emptyList()
        return FocalLengths.custom(this).map { mm ->
            val r = mm / referenceMm
            val base = detected.filter { it.ratio <= r * 1.001f && reachOf(it) >= r * 0.999f }.maxByOrNull { it.ratio }
            mm to base?.let { b ->
                // X17U: a focal length just past the telephoto's optical end (100 at 4.30): the end
                // itself, the lens's whole frame, rather than a few percent of crop
                val z = b.zoom * r / b.ratio
                LensOption(b.camera, if (b.physicalId == "4" && z > 4.30f && z < 4.6f) 4.30f
                    // and one at twice it (200): the 50 MP frame's middle quarter exactly
                    else if (b.physicalId == "4" && z > 8.4f && z < 9.4f) 2 * X17u.TELE_END else z, r)
            }
        }
    }

    /** The row under the viewfinder: detected lenses and the user's own, less the hidden; never empty. */
    private fun shownOptions(detected: List<LensOption>): List<LensOption> {
        if (front || detected.isEmpty()) return detected
        val all = detected.toMutableList()
        for ((_, o) in customOptions(detected)) {
            if (o == null || all.any { abs(it.ratio / o.ratio - 1f) < FocalLengths.SAME }) continue
            all += o
        }
        val hidden = FocalLengths.hidden(this)
        val shown = all.filter { focalOf(it.ratio) !in hidden }.sortedBy { it.ratio }
        if (shown.isNotEmpty()) return shown
        // everything hidden (a damaged pref): the main camera at least
        val provider = provider ?: return detected
        val main = mainCamera(lenses(provider))
        return listOfNotNull(detected.firstOrNull { it.camera === main && abs(it.zoom - 1f) < 0.05f } ?: detected.firstOrNull())
    }

    /**
     * 焦段: the lenses this phone has, ticked to show under the viewfinder; the user's own focal
     * lengths, added by typing (checked: a number, within the phone's reach, not one already
     * there, at most eight) or from the usual ones; each ticked, or taken off.
     */
    private fun showFocalLengths() {
        val provider = provider ?: return
        if (front) {
            android.widget.Toast.makeText(this, "先切换到后置镜头，再设置焦段", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, dp(12)) }
        val main = mainCamera(lenses(provider))
        var draft = ""
        var error: String? = null

        fun apply() { buildZoomButtons() }

        fun render() {
            root.removeAllViews()
            val detected = lensOptions(provider)
            if (detected.isEmpty() || referenceMm <= 0f) {
                root.addView(TextView(this).apply {
                    text = "读不出这台手机的镜头焦距，暂时不能设置。"; textSize = 14f; setTextColor(Style.TEXT_2)
                })
                return
            }
            val hidden = FocalLengths.hidden(this).toMutableSet()
            val custom = customOptions(detected)
            val lo = detected.minOf { focalOf(it.ratio) }
            val hi = (referenceMm * detected.maxOf { reachOf(it) }).roundToInt().coerceAtMost(1000)
            // ticked: what the row really shows (a damaged pref that hid everything still shows the main)
            val visible = shownOptions(detected).map { focalOf(it.ratio) }.toSet()
            val shownCount = visible.size

            fun caption(t: String) = TextView(this).apply {
                text = t; textSize = 13f; setTextColor(Style.TEXT_2); typeface = Style.medium
                setPadding(dp(4), dp(14), 0, dp(8))
            }
            fun box() = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = Style.surface(this@CameraActivity, fill = Style.SURFACE, radiusDp = 16f, stroke = Style.HAIRLINE)
            }
            /** A focal length's row: its tick, the number, what makes it, and (the user's own) a delete. */
            fun row(box: LinearLayout, mm: Int, detail: String, reachable: Boolean, format: String?, onDelete: (() -> Unit)?) {
                if (box.childCount > 0) box.addView(Style.hairline(this), LinearLayout.LayoutParams(-1, 1).apply { marginStart = dp(16) })
                val on = reachable && mm in visible
                box.addView(LinearLayout(this).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(54)
                    setPadding(dp(16), dp(6), dp(8), dp(6))
                    Style.pressable(this)
                    addView(TextView(this@CameraActivity).apply {
                        text = if (on) "✓" else ""
                        gravity = Gravity.CENTER; textSize = 13f; typeface = Style.medium
                        setTextColor(Style.ON_ACCENT)
                        background = android.graphics.drawable.GradientDrawable().apply {
                            cornerRadius = dp(6).toFloat()
                            if (on) setColor(Style.ACCENT) else setStroke(dp(1).coerceAtLeast(1) + 1, Style.TEXT_3)
                        }
                    }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(14) })
                    addView(TextView(this@CameraActivity).apply {
                        text = "$mm"; textSize = 18f; typeface = Style.medium
                        setTextColor(if (reachable) Style.TEXT else Style.TEXT_3)
                        Style.numeric(this)
                    }, LinearLayout.LayoutParams(dp(52), -2))
                    addView(TextView(this@CameraActivity).apply {
                        text = detail; textSize = 12.5f; setTextColor(Style.TEXT_2)
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                    // the format this focal length shoots
                    if (format != null) addView(TextView(this@CameraActivity).apply {
                        text = format; textSize = 10.5f; typeface = Style.medium; gravity = Gravity.CENTER
                        letterSpacing = 0.06f
                        val raw = format == "RAW"
                        setTextColor(if (raw) Style.ON_ACCENT else Style.TEXT_2)
                        background = android.graphics.drawable.GradientDrawable().apply {
                            cornerRadius = dp(6).toFloat()
                            if (raw) setColor(Style.ACCENT) else setStroke(dp(1), Style.TEXT_3)
                        }
                        setPadding(dp(7), dp(2), dp(7), dp(2))
                    }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8); marginEnd = if (onDelete == null) dp(8) else 0 })
                    if (onDelete != null) addView(TextView(this@CameraActivity).apply {
                        text = "✕"; textSize = 14f; setTextColor(Style.TEXT_2); gravity = Gravity.CENTER
                        contentDescription = "删除 $mm mm"
                        setOnClickListener { onDelete() }
                    }, LinearLayout.LayoutParams(dp(40), dp(40)))
                    setOnClickListener {
                        if (!reachable) return@setOnClickListener
                        if (on) {
                            if (shownCount <= 1) {
                                error = "至少留一个焦段在取景框下方"
                                return@setOnClickListener render()
                            }
                            hidden += mm
                        } else hidden -= mm
                        error = null
                        FocalLengths.setHidden(this@CameraActivity, hidden)
                        haptics.play(Haptics.Event.SEGMENT)
                        apply(); render()
                    }
                })
            }

            root.addView(TextView(this).apply {
                text = "勾选的焦段会显示在取景框下方。自定义的焦段用离它最近、比它广的镜头变焦得到。右边标着每个焦段拍出来是 RAW 还是 JPEG：RAW 只来自主摄 1 倍。"
                textSize = 13f; setTextColor(Style.TEXT_2); setLineSpacing(0f, 1.2f)
                setPadding(dp(4), 0, dp(4), 0)
            })

            root.addView(caption("这台手机的镜头"))
            val lensBox = box()
            for (o in detected) {
                val z = if (abs(o.zoom - 1f) < 0.05f) "" else " · ${zoomText(o.zoom)}"
                row(lensBox, focalOf(o.ratio), lensKind(o, main) + z, true, formatOf(o, main), null)
            }
            root.addView(lensBox, LinearLayout.LayoutParams(-1, -2))

            root.addView(caption("自定义焦段"))
            if (custom.isNotEmpty()) {
                val customBox = box()
                for ((mm, o) in custom) {
                    val base = o?.let { opt -> detected.filter { it.camera === opt.camera && it.ratio <= opt.ratio * 1.001f }.maxByOrNull { it.ratio } }
                    val detail = when {
                        o == null -> "这台手机拍不到这个焦段"
                        detected.any { it !== o && abs(it.ratio / o.ratio - 1f) < FocalLengths.SAME } -> "和手机自带的镜头重合"
                        else -> (base?.let { lensKind(it, main) } ?: "变焦") + " · 变焦到 ${zoomText(o.zoom)}"
                    }
                    row(customBox, mm, detail, o != null, o?.let { formatOf(it, main) }, onDelete = {
                        FocalLengths.setCustom(this, FocalLengths.custom(this).filter { it != mm })
                        error = null
                        haptics.play(Haptics.Event.SEGMENT)
                        apply(); render()
                    })
                }
                root.addView(customBox, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
            }

            // typing one in
            fun add(text: String) {
                val taken = detected.map { focalOf(it.ratio) } + FocalLengths.custom(this)
                val result = FocalLengths.check(text, lo, hi, taken, FocalLengths.custom(this).size)
                val mm = result.mm
                if (mm == null) { error = result.error; draft = text; haptics.play(Haptics.Event.LIMIT); return render() }
                FocalLengths.setCustom(this, FocalLengths.custom(this) + mm)
                FocalLengths.setHidden(this, FocalLengths.hidden(this) - mm)
                error = null; draft = ""
                haptics.play(Haptics.Event.SEGMENT)
                apply(); render()
            }
            val field = android.widget.EditText(this).apply {
                setText(draft)
                setSelection(draft.length)
                hint = "如 50"
                textSize = 16f
                setTextColor(Style.TEXT); setHintTextColor(Style.TEXT_3)
                inputType = android.text.InputType.TYPE_CLASS_NUMBER
                filters = arrayOf(android.text.InputFilter.LengthFilter(4))
                isSingleLine = true
                imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                background = Style.surface(this@CameraActivity, fill = Style.SURFACE, radiusDp = 12f, stroke = Style.HAIRLINE)
                setPadding(dp(14), 0, dp(14), 0)
                setOnEditorActionListener { v, _, _ -> add(v.text.toString()); true }
                // after a refusal the field keeps the finger's place: focus and keyboard stay
                if (error != null) post {
                    requestFocus()
                    getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                        ?.showSoftInput(this, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                }
            }
            root.addView(LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(field, LinearLayout.LayoutParams(0, dp(46), 1f))
                addView(TextView(this@CameraActivity).apply {
                    text = "mm"; textSize = 14f; setTextColor(Style.TEXT_2); setPadding(dp(10), 0, dp(10), 0)
                })
                addView(TextView(this@CameraActivity).apply {
                    text = "添加"; textSize = 14f; typeface = Style.medium; gravity = Gravity.CENTER
                    setTextColor(Style.ON_ACCENT)
                    background = Style.surface(this@CameraActivity, fill = Style.ACCENT, radiusDp = 12f)
                    Style.pressable(this)
                    setOnClickListener { add(field.text.toString()) }
                }, LinearLayout.LayoutParams(dp(72), dp(46)))
            }, LinearLayout.LayoutParams(-1, -2))
            root.addView(TextView(this).apply {
                text = error ?: "可以填 $lo–$hi mm，最多 ${FocalLengths.MAX_CUSTOM} 个"
                textSize = 12.5f
                setTextColor(if (error != null) 0xffe5534b.toInt() else Style.TEXT_3)
                setPadding(dp(4), dp(8), 0, 0)
            })
            // the usual ones, one tap each
            val taken = detected.map { focalOf(it.ratio) } + FocalLengths.custom(this)
            val usual = listOf(28, 35, 40, 50, 58, 75, 85, 105, 135).filter { mm -> mm in lo..hi && taken.none { FocalLengths.same(it, mm) } }
            if (usual.isNotEmpty() && FocalLengths.custom(this).size < FocalLengths.MAX_CUSTOM) {
                root.addView(android.widget.HorizontalScrollView(this).apply {
                    isHorizontalScrollBarEnabled = false
                    addView(LinearLayout(this@CameraActivity).apply {
                        for (mm in usual) addView(TextView(this@CameraActivity).apply {
                            text = "+ $mm"; textSize = 13f; setTextColor(Style.TEXT); gravity = Gravity.CENTER
                            Style.numeric(this)
                            background = Style.surface(this@CameraActivity, fill = Style.SURFACE_2, radiusDp = 16f)
                            setPadding(dp(14), 0, dp(14), 0)
                            Style.pressable(this)
                            setOnClickListener { add("$mm") }
                        }, LinearLayout.LayoutParams(-2, dp(34)).apply { marginEnd = dp(8) })
                    })
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
            }
        }
        render()
        org.photoall.film.ui.Sheet(this, "焦段", android.widget.ScrollView(this).apply { addView(root) }, fixedHeight = 0.78f).show()
    }

    /** A magnification of the main lens as a 35 mm focal length (0.6x of 23 mm is 14). */
    private fun focalOf(ratio: Float) = if (referenceMm > 0f) (referenceMm * ratio).roundToInt() else (ratio * 24).roundToInt()

    /** The tapped lens lights at once; the camera's own report (updateZoom) follows. */
    private fun markLens(option: LensOption) {
        for ((o, b) in lensButtons) b.show(focalOf(o.ratio), o === option)
        lensWell.show(lensButtons.map { focalOf(it.first.ratio).toString() },
            lensButtons.indexOfFirst { it.first === option }.coerceAtLeast(0), focalOf(option.ratio).toString())
    }

    /**
     * A lens switch that opens the camera again: the picture frosts over (a still of it), and
     * clears with the first frame of the new lens, instead of freezing and jumping. Without a
     * still (PixelCopy unanswered) the bind goes ahead as before.
     */
    private fun rebindForLens() {
        if (flipping || turning || overlay.frost != null) { bindCamera(); return }
        var done = false
        var revealed = false
        fun reveal() {
            if (revealed) return
            revealed = true
            viewfinder.onSessionFrame = null
            android.animation.ValueAnimator.ofFloat(overlay.frostAlpha, 0f).apply {
                duration = 260
                interpolator = android.view.animation.DecelerateInterpolator()
                addUpdateListener { overlay.frostAlpha = it.animatedValue as Float }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        if (!flipping && !turning) { overlay.frost = null; overlay.frostAlpha = 0f }
                    }
                })
                start()
            }
        }
        fun go(still: android.graphics.Bitmap?) {
            if (done) return
            done = true
            val frost = runCatching { still?.let { frosted(it) } }.getOrNull()
            if (frost != null) {
                overlay.frost = frost
                overlay.frostAlpha = 1f
                viewfinder.onSessionFrame = { main.postDelayed({ reveal() }, 60) }
                main.postDelayed({ reveal() }, 3000) // a lens slow to come: uncovered all the same
            }
            bindCamera()
        }
        val vw = viewfinder.width
        val vh = viewfinder.height
        if (vw <= 0 || vh <= 0) return go(null)
        val still = android.graphics.Bitmap.createBitmap(maxOf(1, vw / 4), maxOf(1, vh / 4), android.graphics.Bitmap.Config.ARGB_8888)
        main.postDelayed({ go(null) }, 120)
        runCatching {
            android.view.PixelCopy.request(viewfinder, still, { result ->
                go(if (result == android.view.PixelCopy.SUCCESS) still else null)
            }, main)
        }.onFailure { go(null) }
    }

    private fun selectLens(option: LensOption) {
        haptics.play(Haptics.Event.SEGMENT)
        // X17U: while a lens is locked, another lens's button moves the lock to it
        if (X17u.pinned != null && !front) {
            val id = lockIdFor(option)
            if (id != null && id != X17u.pinned) { setLock(id, option); return }
            if (id == X17u.pinned) { zoomTo(1f); updateZoom(); return }
        }
        markLens(option)
        // RAW from the lens itself, not the main sensor cropped: pin it (or unpin) and bind again
        // another lens than the main camera: JPEG (see lensJpeg); a change of format binds again
        val jpeg = !onMain(option)
        // the lens to compare with what the camera reports: a listed lens, not a zoom stop
        val mainCam = provider?.let { mainCamera(lenses(it)) }
        lensExpected = option.physicalId ?: Camera2CameraInfo.from(option.camera).cameraId.takeIf { option.camera !== mainCam }
        if (jpeg && store.flag(Settings.RAW) && toldLens.add("jpeg"))
            android.widget.Toast.makeText(this, "RAW 只用主摄（1 倍）拍；其他焦段拍 JPEG", android.widget.Toast.LENGTH_LONG).show()
        if (jpeg != lensJpeg && store.flag(Settings.RAW)) {
            lensJpeg = jpeg
            lensId = Camera2CameraInfo.from(option.camera).cameraId
            pendingZoom = option.zoom
            rebindForLens()
            return
        }
        lensJpeg = jpeg
        zsl?.let { session ->
            val id = Camera2CameraInfo.from(option.camera).cameraId
            // X17U: the same buttons' camera, and the same camera opened for this zoom (main or 5)
            val cm = getSystemService(CAMERA_SERVICE) as android.hardware.camera2.CameraManager
            if (id == session.uiId && (X17u.forceId != null || X17u.openId(cm, id, option.zoom) == session.cameraId)) {
                session.zoomTo(option.zoom)
                updateZoom()
            } else {
                lensId = id
                pendingZoom = option.zoom
                rebindForLens()
            }
            return
        }
        val camera = camera ?: return
        val id = Camera2CameraInfo.from(option.camera).cameraId
        if (id == Camera2CameraInfo.from(camera.cameraInfo).cameraId) camera.cameraControl.setZoomRatio(option.zoom)
        else {
            lensId = id
            pendingZoom = option.zoom
            rebindForLens()
        }
    }

    /** The bound camera's zoom now and its range: from the session's camera, or CameraX's. */
    private fun zoomNow(): Triple<Float, Float, Float>? {
        zsl?.let { session ->
            // Android 11+ only (CONTROL_ZOOM_RATIO); before it the session does not zoom
            val range = session.zoomRange
            return Triple(session.zoom, range?.first ?: 1f, range?.second ?: 1f)
        }
        val state = camera?.cameraInfo?.zoomState?.value ?: return null
        return Triple(state.zoomRatio, state.minZoomRatio, state.maxZoomRatio)
    }

    private fun zoomTo(z: Float) {
        zsl?.let { session -> session.zoomTo(z); updateZoom(); return }
        camera?.cameraControl?.setZoomRatio(z)
    }

    private var zoomBarFrom = 1f
    private var zoomBarStop = -1
    private val hideZoomBar = Runnable {
        zoomBar.animate().alpha(0f).setDuration(180).withEndAction { zoomBar.visibility = View.GONE }.start()
        for (v in listOf(lensRow, facingButton)) { v.visibility = View.VISIBLE; v.animate().alpha(1f).setDuration(220).start() }
    }

    /** The lens buttons give way to the ruler; false when there is nothing to zoom. */
    private fun beginZoomBar(): Boolean {
        if (pickerOpen) return false
        val (z, lo, hi) = zoomNow() ?: return false
        if (hi <= lo * 1.01f) return false
        val id = zsl?.uiId ?: camera?.let { Camera2CameraInfo.from(it.cameraInfo).cameraId } ?: return false
        val mine = lensButtons.map { it.first }.filter { Camera2CameraInfo.from(it.camera).cameraId == id }
        // millimetres per unit of this camera's zoom: its lenses' ratios over their zooms
        val scale = mine.firstOrNull()?.let { it.ratio / it.zoom } ?: 1f
        val mmPerZoom = if (referenceMm > 0f) referenceMm * scale else 24f * scale
        main.removeCallbacks(hideZoomBar)
        zoomBar.animate().cancel()
        zoomBar.lo = lo
        // past the longest lens, a doubling more is enough on the ruler
        zoomBar.hi = minOf(hi, maxOf((mine.maxOfOrNull { it.zoom } ?: 1f) * 2f, lo * 4f))
        zoomBar.stops = mine.map { it.zoom to focalOf(it.ratio) }
        zoomBar.mmPerZoom = mmPerZoom
        // X17U: a locked lens: from its whole frame to 4x of it (2x is the in-sensor zoom)
        zsl?.pinned?.let { p -> lensButtons.firstOrNull { lockIdFor(it.first) == p }?.first }?.let { o ->
            zoomBar.lo = 1f
            zoomBar.hi = minOf(hi, 4f)
            zoomBar.stops = listOf(1f to focalOf(o.ratio), 2f to focalOf(o.ratio * 2f))
            zoomBar.mmPerZoom = if (referenceMm > 0f) referenceMm * o.ratio else 24f * o.ratio
            if (zoomBar.zoom < 1f) zoomBar.zoom = 1f
        }
        zoomBar.zoom = z
        zoomBarFrom = zoomBar.zoom
        zoomBarStop = -1
        zoomBar.visibility = View.VISIBLE
        zoomBar.animate().alpha(1f).setDuration(140).start()
        coach?.event("zoom_bar")
        for (v in listOf(lensRow, facingButton)) v.animate().alpha(0f).setDuration(120).withEndAction { v.visibility = View.INVISIBLE }.start()
        haptics.play(Haptics.Event.SEGMENT)
        return true
    }

    /** The finger [dx] pixels from where the slide began: the zoom follows, a tick at each lens. */
    private fun slideZoomBar(dx: Float) {
        val z = zoomBar.dragged(zoomBarFrom, dx)
        val near = zoomBar.stops.indexOfFirst { abs(it.first / z - 1f) < 0.02f }
        if (near >= 0 && near != zoomBarStop) haptics.play(Haptics.Event.TICK)
        zoomBarStop = near
        zoomBar.zoom = z
        zoomTo(z)
    }

    private fun endZoomBar() {
        main.removeCallbacks(hideZoomBar)
        main.postDelayed(hideZoomBar, 1500)
        settleZoomLens()
    }

    /**
     * After the ruler or a pinch, on the main camera: zoomed to a telephoto's reach (or wider
     * than the main lens) the shot goes over to JPEG, as the focal-length buttons do, so the
     * phone itself can switch to the lens for it; back near 1x, RAW again. Before this the
     * RAW session stayed on the main sensor and only cropped it, whatever the zoom.
     * Done when the fingers lift (a change of format binds the camera again, about a second).
     */
    private fun settleZoomLens() {
        // X17U: zoomed across 3.3x: the other camera (the main on its own below, 5 above)
        zsl?.let { s ->
            val z = s.zoom
            val cm = getSystemService(CAMERA_SERVICE) as android.hardware.camera2.CameraManager
            if (!front && X17u.forceId == null && X17u.openId(cm, s.uiId, z) != s.cameraId) {
                lensId = s.uiId; lensExpected = null; pendingZoom = z
                rebindForLens()
                return
            }
        }
        if (front || !store.flag(Settings.RAW)) return
        val (z, _, _) = zoomNow() ?: return
        val provider = provider ?: return
        val mainCam = mainCamera(lenses(provider)) ?: return
        val mainId = Camera2CameraInfo.from(mainCam).cameraId
        val id = zsl?.uiId ?: camera?.let { Camera2CameraInfo.from(it.cameraInfo).cameraId } ?: return
        if (id != mainId) return // another lens: JPEG already, by its button
        // X17U: RAW follows the lens the zoom is on: no change of format at any zoom
        val jpeg = !multiRawCapable(mainCam) && (z >= TELE_FROM || z <= 0.9f)
        if (jpeg == lensJpeg) return
        if (jpeg && toldLens.add("jpeg"))
            android.widget.Toast.makeText(this, "RAW 只用主摄（1 倍）拍；变焦到其他焦段拍 JPEG，由手机自己切换镜头", android.widget.Toast.LENGTH_LONG).show()
        lensJpeg = jpeg
        lensExpected = null
        lensId = id
        pendingZoom = z
        rebindForLens()
    }

    // ===== X17U: the zoom ring, adb control, the photo cropped to the view =====================

    private var ring: X17u.Ring? = null
    private var debugReceiver: X17u.Debug? = null
    private val ringIdle = Runnable { endZoomBar() }

    // X17U: the ring's turn gathered into steps (focal-length stops, or 1/3 EV)
    private var ringAcc = 0f
    private var ringHoldUntil = 0L

    /** One step of the zoom ring: the ruler shows, the zoom follows, a tick at each lens. */
    private fun onRingTurn(factor: Float) {
        if (front || pickerOpen || isFinishing) return
        val mode = store[Settings.RING_MODE].toInt()
        if (mode == 8) return
        if (mode != 2) {
            // ~16 counts a degree; the factor is 2^(counts / countsPerDoubling)
            val counts = (Math.log(factor.toDouble()) / Math.log(2.0)).toFloat() * X17u.countsPerDoubling
            // turned back: what was left of the other way does not hold the first step up
            if (counts * ringAcc < 0f) ringAcc = 0f
            ringAcc += counts
            val step = store[Settings.RING_STEP].coerceIn(4f, 60f) * 16f
            val now = android.os.SystemClock.uptimeMillis()
            while (abs(ringAcc) >= step) {
                val dir = if (ringAcc > 0) 1 else -1
                ringAcc -= dir * step
                if (now < ringHoldUntil) continue // a camera switch in progress: steps past it are dropped
                gripTurn(Settings.ringAsGrip[mode.coerceIn(0, 8)], dir)
            }
            return
        }
        runZoom(factor)
    }

    /** The zoom moved by [factor] with the ruler showing (the ring's continuous mode, the grip's lever held). */
    private fun runZoom(factor: Float) {
        if (zoomBar.visibility != View.VISIBLE || zoomBar.alpha < 0.5f) { if (!beginZoomBar()) return }
        val z = (zoomBar.zoom * factor).coerceIn(zoomBar.lo, zoomBar.hi)
        if (z == zoomBar.zoom) return
        val near = zoomBar.stops.indexOfFirst { abs(it.first / z - 1f) < 0.02f }
        if (near >= 0 && near != zoomBarStop) haptics.play(Haptics.Event.TICK)
        zoomBarStop = near
        zoomBar.zoom = z
        zoomTo(z)
        main.removeCallbacks(ringIdle)
        main.postDelayed(ringIdle, 700)
    }

    /** The focal length in use, as a magnification of the main lens (the buttons' scale). */
    private fun currentRatio(): Float? {
        val session = zsl ?: return null
        val stop = lensButtons.map { it.first }.filter { Camera2CameraInfo.from(it.camera).cameraId == session.uiId }
            .lastOrNull { it.zoom <= session.zoom * 1.01f } ?: return null
        return session.zoom * stop.ratio / stop.zoom
    }

    /** The ring's focal-length mode: the next button's focal length ([dir] 1 longer, -1 wider). */
    private fun stepFocal(dir: Int) {
        val options = lensButtons.map { it.first }.sortedBy { it.ratio }
        if (options.isEmpty()) return
        val now = currentRatio() ?: 1f
        val here = options.indices.minByOrNull { abs(options[it].ratio / now - 1f) } ?: 0
        val next = here + dir
        if (next !in options.indices) { haptics.play(Haptics.Event.LIMIT); return }
        val before = zsl?.cameraId
        selectLens(options[next])
        // the other camera (main on its own, or 5) opens: hold the ring until it is there
        if (zsl?.cameraId != before || zsl == null) ringHoldUntil = android.os.SystemClock.uptimeMillis() + 700
        status.text = "${focalOf(options[next].ratio)} mm"
    }

    // ===== the photography grip ===================================================================

    private var grip: Grip? = null
    private val gripActions = object : Grip.Actions {
        override fun shutter() { if (!isFinishing && hasWindowFocus()) takePicture() }

        /** Half way down: focus once in the middle (or where the last tap was) and hold it; let go: as before. */
        override fun halfPress(down: Boolean) {
            if (focusMode() == 2) return // manual focus stays the user's
            if (down) focusAt(viewfinder.width / 2f, viewfinder.height / 2f, lock = true)
            else if (focusMode() == 0) {
                // after the shot has its frame: the lens is the frame's until then
                main.postDelayed({
                    if (capturing) { halfPress(false); return@postDelayed }
                    camera?.cameraControl?.cancelFocusAndMetering()
                    zsl?.let { it.focusArea = null; it.unlockFocus() }
                    overlay.hideFocus()
                }, 250)
            }
        }

        override fun lever(dir: Int) = gripTurn(store[Settings.GRIP_LEVER].toInt(), dir)

        override fun leverRun(dir: Int, tick: Int) {
            when (val f = store[Settings.GRIP_LEVER].toInt()) {
                1, 3 -> if (!pickerOpen && !isFinishing) runZoom(if (dir > 0) GRIP_RUN else 1f / GRIP_RUN) // focal lengths: held, the zoom runs
                else -> if (tick % 5 == 0) gripTurn(f, dir)
            }
        }

        override fun leverEnd() {
            if (store[Settings.GRIP_LEVER].toInt().let { it == 1 || it == 3 }) { main.removeCallbacks(ringIdle); endZoomBar() }
        }

        override fun dial(dir: Int) =
            gripTurn(store[Settings.GRIP_DIAL].toInt(), if (store.flag(Settings.GRIP_DIAL_REVERSED)) -dir else dir)

        override fun video() {
            when (store[Settings.GRIP_VIDEO].toInt()) {
                0 -> nextJob(Settings.GRIP_DIAL, "拨轮", Settings.gripFunctions)
                6 -> nextJob(Settings.RING_MODE, "镜头环", Settings.ringFunctions)
                7 -> nextJob(Settings.GRIP_LEVER, "变焦杆", Settings.gripFunctions)
                1 -> flipFacing()
                2 -> changeEv(-(evStops * 3).roundToInt())
                3 -> stepPreset(1)
                4 -> toggleManual()
                5 -> shutter()
            }
        }

        override fun seen(text: String) { if (store.flag(Settings.GRIP_SHOW)) status.text = "手柄：$text" }
    }

    /** The next job of a control (its last, "off", left out), said large: which control, which job, what comes next. */
    private fun nextJob(key: String, control: String, jobs: List<String>) {
        val n = jobs.size - 1
        val next = (store[key].toInt() + 1) % n
        store[key] = next.toFloat()
        haptics.play(Haptics.Event.SEGMENT)
        hint("$control：${jobs[next]}", "${next + 1}/$n · 再按：${jobs[(next + 1) % n]}", 1800)
    }

    // What a control just did, over the middle of the viewfinder for a moment: the hands are on the
    // grip or the ring, the status line is not looked at.
    private var hintView: android.widget.TextView? = null
    private val hideHint = Runnable { hintView?.animate()?.alpha(0f)?.setDuration(220)?.start() }
    private fun hint(text: String, small: String? = null, ms: Long = 900) {
        status.text = text
        val v = hintView ?: android.widget.TextView(this).also { t ->
            t.setTextColor(0xfff2f0ea.toInt())
            t.gravity = Gravity.CENTER
            t.setPadding(dp(18), dp(10), dp(18), dp(10))
            t.background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(0xb3101010.toInt()) }
            t.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            viewfinderFrame.addView(t, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            hintView = t
        }
        v.text = android.text.SpannableStringBuilder(text).apply {
            setSpan(android.text.style.AbsoluteSizeSpan(20, true), 0, length, 0)
            if (small != null) {
                val at = length
                append("\n").append(small)
                setSpan(android.text.style.AbsoluteSizeSpan(12, true), at, length, 0)
                setSpan(android.text.style.ForegroundColorSpan(0xffb9b6ae.toInt()), at, length, 0)
            }
        }
        v.bringToFront()
        v.animate().cancel()
        v.alpha = 1f
        main.removeCallbacks(hideHint)
        main.postDelayed(hideHint, ms)
    }

    /** One step of the grip's dial or lever at the job chosen for it ([Settings.gripFunctions]). */
    private fun gripTurn(function: Int, dir: Int) {
        if (isFinishing || pickerOpen) return
        when (function) {
            0 -> if (store.flag(Settings.MANUAL)) hint("手动曝光中，曝光补偿不起作用") else {
                changeEv(dir); hint("曝光 %+.1f EV".format(Locale.US, evStops))
            }
            1 -> { stepFocal(dir); hint(status.text.toString()) }
            2 -> if (stepPreset(dir)) hint(Presets.swipeable(this).firstOrNull { it.created == lastPresetCreated }?.name ?: "预设", status.text.toString().substringAfter("（", "").removeSuffix("）"))
            3 -> { runZoom(if (dir > 0) 1.06f else 1f / 1.06f); main.removeCallbacks(ringIdle); main.postDelayed(ringIdle, 700) }
            4 -> {
                if (minFocusDiopters() <= 0f) { hint("这颗镜头不能手动对焦"); return }
                // from where autofocus has it, so nothing jumps when it begins
                if (focusMode() != 2) {
                    exposure?.lensFocus?.let { store[Settings.FOCUS_DISTANCE] = (it / minFocusDiopters()).coerceIn(0f, 1f) }
                    store[Settings.FOCUS] = 2f
                }
                // finer far away, where a little of the lens is a lot of distance
                val at = store[Settings.FOCUS_DISTANCE]
                store[Settings.FOCUS_DISTANCE] = (at + dir * (0.004f + 0.05f * at)).coerceIn(0f, 1f)
                haptics.play(Haptics.Event.TICK)
                hint("手动对焦 ${focusLabel()}")
            }
            5, 6 -> {
                enterManual()
                manualKey = if (function == 5) Settings.SHUTTER else Settings.ISO
                // the dial up is brighter: a slower shutter, a higher ISO
                stepManual(dir)
                hint(if (function == 5) "快门 ${Settings.shutterLabel(store[Settings.SHUTTER])}" else "ISO ${Settings.iso(store[Settings.ISO])}", "手动曝光")
            }
            7 -> {
                val n = Settings.whiteBalances.size
                store[Settings.WHITE_BALANCE] = (((store[Settings.WHITE_BALANCE].toInt() + dir) % n + n) % n).toFloat()
                haptics.play(Haptics.Event.TICK)
                hint("白平衡：${Settings.whiteBalances[store[Settings.WHITE_BALANCE].toInt()]}")
            }
        }
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean =
        grip?.key(event) == true || super.dispatchKeyEvent(event)

    override fun dispatchGenericMotionEvent(event: android.view.MotionEvent): Boolean =
        grip?.scroll(event) == true || super.dispatchGenericMotionEvent(event)

    private fun startX17u() {
        grip = Grip(this, gripActions).also { it.direct = store.flag(Settings.GRIP_DIRECT); it.start() }
        ring = X17u.Ring(this) { onRingTurn(it) }.takeIf { it.start() }
        debugReceiver = X17u.Debug(this) { i -> main.post { onDebug(i) } }.also { it.register() }
    }

    private fun stopX17u() {
        grip?.stop(); grip = null
        ring?.stop(); ring = null
        debugReceiver?.unregister(); debugReceiver = null
        main.removeCallbacks(ringIdle)
    }

    private fun onDebug(i: android.content.Intent) {
        // a pending crash report holds the engine and camera back until it is closed; a debug
        // command would otherwise open the camera with no engine to develop (「引擎未就绪」)
        if (!heavyStarted) startEngineAndCamera()
        if (i.hasExtra("zoom")) { zoomTo(i.getFloatExtra("zoom", 1f)); updateZoom() }
        if (i.hasExtra("focal")) zsl?.focalLength = i.getFloatExtra("focal", 0f).takeIf { it > 0f }
        if (i.hasExtra("ring")) onRingTurn(i.getFloatExtra("ring", 1f))
        if (i.hasExtra("multi") || i.hasExtra("cropped") || i.hasExtra("pin") || i.hasExtra("trust") || i.hasExtra("insensor") ||
            i.hasExtra("openid") || i.hasExtra("skey") || i.hasExtra("sdel") || i.hasExtra("sclear") || i.hasExtra("opmode") || i.hasExtra("rawsize") || i.hasExtra("cam5") || i.hasExtra("fallback") || i.hasExtra("noraw") || i.hasExtra("isz") || i.hasExtra("blob") || i.hasExtra("xmsizes") || i.hasExtra("zslring") || i.hasExtra("fullres") || i.hasExtra("teledirect")) bindCamera()
        // vendor keys: on the next request
        if (i.hasExtra("vkey") || i.hasExtra("vdel") || i.hasExtra("vclear")) zsl?.let { it.zoomTo(it.zoom) }
        if (i.getBooleanExtra("flip", false)) flipFacing()
        // a grip's key or dial made up: --ei key 27 --ei act 0 (0 down, 1 up); --ef dial 1
        if (i.hasExtra("key")) i.getIntExtra("act", 0).let { act -> // 2: a short press
            for (one in if (act == 2) listOf(0, 1) else listOf(act)) dispatchKeyEvent(android.view.KeyEvent(one, i.getIntExtra("key", 0)))
        }
        // a HID report descriptor and reports, in hex: what the grip's reader makes of them
        i.getStringExtra("hid")?.let { hex ->
            fun bytes(h: String) = h.filter { it.isLetterOrDigit() }.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val d = bytes(hex); val f = HidReport.parse(d, d.size); val r = HidReport(f)
            android.util.Log.i(X17u.TAG, "hid ${f.size} fields: " + i.getStringExtra("rep").orEmpty().split(',').joinToString(" | ") { x ->
                val b = bytes(x); r.read(b, b.size).joinToString { "%08x=%d".format(it.first, it.second) } })
        }
        if (i.hasExtra("gripdo")) gripTurn(i.getIntExtra("gripdo", 0), i.getIntExtra("dir", 1))
        if (i.hasExtra("dial")) {
            val props = arrayOf(android.view.MotionEvent.PointerProperties().apply { id = 0 })
            val coords = arrayOf(android.view.MotionEvent.PointerCoords().apply { setAxisValue(android.view.MotionEvent.AXIS_SCROLL, i.getFloatExtra("dial", 1f)) })
            val now = android.os.SystemClock.uptimeMillis()
            val e = android.view.MotionEvent.obtain(now, now, android.view.MotionEvent.ACTION_SCROLL, 1, props, coords, 0, 0, 1f, 1f, 0, 0,
                android.view.InputDevice.SOURCE_ROTARY_ENCODER, 0)
            dispatchGenericMotionEvent(e); e.recycle()
        }
        // focus (diopters, negative: back to autofocus) and exposure held: --ef fd 1.1 --ei hiso 320 --el hns 50000000 (hiso 0: released)
        if (i.hasExtra("fd")) zsl?.focusHold = i.getFloatExtra("fd", -1f).takeIf { it >= 0f }
        if (i.hasExtra("hiso")) i.getIntExtra("hiso", 0).let { iso -> if (iso > 0) exposure?.hold(Exposure(i.getLongExtra("hns", 10_000_000L), iso)) else exposure?.release() }
        if (i.getBooleanExtra("shoot", false)) takePicture()
        if (i.getBooleanExtra("fullshot", false)) zsl?.fullShot()
        // a setting changed (--es setk app.ringmode --ef setv 1)
        i.getStringExtra("setk")?.let { k -> store[k] = i.getFloatExtra("setv", 0f); android.util.Log.i(X17u.TAG, "setting $k = ${store[k]}") }
        // a focal-length button pressed (--ei lens 46)
        if (i.hasExtra("lens")) { val mm = i.getIntExtra("lens", 0); lensButtons.firstOrNull { focalOf(it.first.ratio) == mm }?.let { selectLens(it.first) }
            ?: android.util.Log.w(X17u.TAG, "no $mm mm button: ${lensButtons.joinToString { focalOf(it.first.ratio).toString() }}") }
        if (i.getBooleanExtra("state", false)) android.util.Log.i(X17u.TAG, "state: zsl=${zsl?.cameraId} multiRaw=${zsl?.multiRaw} " +
            "croppedRaw=${zsl?.croppedRaw} zoom=${zoomNow()} lensJpeg=$lensJpeg rawCapture=$rawCapture ring=${ring?.sensor?.name} " +
            "buttons=${lensButtons.joinToString { "%.2f@%.2f/%s".format(Locale.US, it.first.ratio, it.first.zoom, it.first.physicalId) }}")
    }

    /**
     * The physical lens behind a focal-length button of a logical camera: its own, or (the
     * logical camera's 1x) the lens whose focal length the logical camera has. Null: none to lock.
     */
    private fun lockIdFor(option: LensOption): String? {
        option.physicalId?.let { return it }
        if (Math.abs(option.zoom - 1f) > 0.05f) return null
        val base = equivalentMm(option.camera).takeIf { it > 0f } ?: return null
        return option.camera.physicalCameraInfosOrEmpty()
            .minByOrNull { Math.abs(equivalentMm(it) / base - 1f) }
            ?.takeIf { Math.abs(equivalentMm(it) / base - 1f) < 0.05f }
            ?.let { runCatching { Camera2CameraInfo.from(it).cameraId }.getOrNull() }
    }

    /** The LensOption of the locked lens, if a button shows it. */
    private fun lockedOption(): LensOption? =
        X17u.pinned?.let { id -> lensButtons.firstOrNull { lockIdFor(it.first) == id }?.first }

    /** Long press on a lens: lock it (or, locked already, back to the camera choosing). */
    private fun toggleLock(option: LensOption): Boolean {
        if (front) return false
        val id = lockIdFor(option) ?: run {
            android.widget.Toast.makeText(this, "这个焦段不是一颗独立镜头，不能锁定", android.widget.Toast.LENGTH_SHORT).show()
            return true
        }
        haptics.play(Haptics.Event.SEGMENT)
        if (X17u.pinned == id) setLock(null, option) else setLock(id, option)
        return true
    }

    private fun setLock(id: String?, option: LensOption) {
        X17u.pinned = id
        getSharedPreferences("x17u", MODE_PRIVATE).edit().putString("pinned", id).apply()
        android.widget.Toast.makeText(this,
            if (id != null) "已锁定 ${focalOf(option.ratio)}mm 镜头：不再自动切换，近处或暗处也用它（长按解锁）"
            else "已解锁：恢复由相机自动选镜头", android.widget.Toast.LENGTH_LONG).show()
        // locked: the zoom is the lens's own (1 = all of it); unlocked: this lens's stop
        pendingZoom = if (id != null) 1f else option.zoom
        for ((o, b) in lensButtons) b.locked = id != null && lockIdFor(o) == id
        bindCamera()
    }

    /** The developed photo cut to what the viewfinder showed (a zoom on the lens the RAW came from). */
    private fun cropToView(d: org.photoall.film.engine.Developed, share: Float): org.photoall.film.engine.Developed {
        val cut = if (share >= 0.97f) d.bitmap else X17u.cropCentre(d.bitmap, share)
        // X17U: every photo at most 12.6 MP (35 mm develops from a 22 MP crop of the 50 MP frame)
        val fitted = X17u.fit12(cut)
        return if (fitted === d.bitmap) d else org.photoall.film.engine.Developed(fitted, d.passes, d.peakImageBytes, d.gpuMs, d.info)
    }

    private fun zoomBy(factor: Float) {
        zsl?.let { session ->
            // Android 11+ only (CONTROL_ZOOM_RATIO); before it the session does not zoom
            val range = session.zoomRange
            val lo = range?.first ?: 1f
            val hi = range?.second ?: 1f
            session.zoomTo((session.zoom * factor).coerceIn(lo, hi))
            updateZoom()
            return
        }
        val camera = camera ?: return
        val state = camera.cameraInfo.zoomState.value ?: return
        camera.cameraControl.setZoomRatio((state.zoomRatio * factor).coerceIn(state.minZoomRatio, state.maxZoomRatio))
    }

    /** Shows the current magnification and highlights the lens it sits on. */
    private fun updateZoom() {
        val session = zsl
        val camera = camera
        if (session == null && camera == null) return
        val zoom = session?.zoom ?: camera!!.cameraInfo.zoomState.value?.zoomRatio ?: 1f
        val id = session?.uiId ?: Camera2CameraInfo.from(camera!!.cameraInfo).cameraId
        val mine = lensButtons.filter { Camera2CameraInfo.from(it.first.camera).cameraId == id }
        // X17U: a locked lens: its zoom is its own (1 = the whole lens)
        val lockedPair = session?.pinned?.let { p -> lensButtons.firstOrNull { lockIdFor(it.first) == p } }
        val active = lockedPair ?: mine.lastOrNull { it.first.zoom <= zoom * 1.01f } ?: mine.firstOrNull()
        val scale = if (lockedPair != null) lockedPair.first.ratio else active?.let { it.first.ratio / it.first.zoom } ?: 1f
        zoomLabel.text = zoomText(zoom * scale)
        overlay.rfFocal = focalOf(zoom * scale)
        // the lens in use shows where the zoom really is (pinching between lenses)
        for ((option, b) in lensButtons) {
            val inUse = option === active?.first
            b.show(focalOf(if (inUse) zoom * scale else option.ratio), inUse)
        }
        lensWell.show(lensButtons.map { focalOf(it.first.ratio).toString() },
            lensButtons.indexOfFirst { it.first === active?.first }.coerceAtLeast(0), focalOf(zoom * scale).toString())
    }

    private fun zoomText(ratio: Float) =
        if (ratio < 0.995f || (ratio * 10).roundToInt() % 10 != 0) "%.1f×".format(ratio) else "%.0f×".format(ratio)

    /** Focus (and meter) at view point (x, y); [lock] holds the focus found (a double tap). */
    private fun focusAt(x: Float, y: Float, lock: Boolean = false) {
        zsl?.let { session ->
            val controller = exposure ?: return
            val u = (x / viewfinder.width).toDouble()
            val v = (y / viewfinder.height).toDouble()
            if (controller.filmRules && controller.metering != 0) {
                controller.focusX = u
                controller.focusY = v
                controller.push()
            }
            val mode = if (lock) 1 else focusMode()
            if (mode == 2) return overlay.showFocus(x, y, ViewfinderOverlay.Focus.Metering)
            overlay.showFocus(x, y, ViewfinderOverlay.Focus.Focusing)
            // AF-L holds the focus found until the next tap or a mode change.
            session.focus(controller.regionAt(u, v), lock = mode == 1) { ok ->
                main.post {
                    showFocusResult(x, y, when {
                        ok != true -> ViewfinderOverlay.Focus.Failed
                        mode == 1 -> ViewfinderOverlay.Focus.Locked
                        else -> ViewfinderOverlay.Focus.Focused
                    })
                }
            }
            return
        }
        val camera = camera ?: return
        val factory = DisplayOrientedMeteringPointFactory(viewfinder.display, camera.cameraInfo,
            viewfinder.width.toFloat(), viewfinder.height.toFloat())
        val controller = exposure
        val filmMetering = controller != null && controller.filmRules && controller.metering != 0
        if (filmMetering) {
            // Film rules set the metering pattern; spot metering follows the tap.
            controller!!.focusX = (x / viewfinder.width).toDouble()
            controller.focusY = (y / viewfinder.height).toDouble()
            controller.push()
        }
        val mode = if (lock) 1 else focusMode()
        // With a film metering pattern the HAL only gets the AF part of the tap; manual
        // focus gets no AF at all.
        var flags = if (filmMetering) FocusMeteringAction.FLAG_AF
        else FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE or FocusMeteringAction.FLAG_AWB
        if (mode == 2) flags = flags and FocusMeteringAction.FLAG_AF.inv()
        if (flags and FocusMeteringAction.FLAG_AF == 0) {
            overlay.showFocus(x, y, ViewfinderOverlay.Focus.Metering)
            if (flags == 0) return
        } else overlay.showFocus(x, y, ViewfinderOverlay.Focus.Focusing)
        val builder = FocusMeteringAction.Builder(factory.createPoint(x, y), flags)
        if (mode == 1) builder.disableAutoCancel() // AF-L: hold until the next tap or mode change
        val result = camera.cameraControl.startFocusAndMetering(builder.build())
        if (flags and FocusMeteringAction.FLAG_AF == 0) return
        result.addListener({
            // A newer tap cancels this one: its future fails, and its mark has moved on.
            val ok = runCatching { result.get().isFocusSuccessful }.getOrNull() ?: return@addListener
            showFocusResult(x, y, when {
                !ok -> ViewfinderOverlay.Focus.Failed
                mode == 1 -> ViewfinderOverlay.Focus.Locked
                else -> ViewfinderOverlay.Focus.Focused
            })
        }, mainExecutor)
    }

    /** A tap's focus scan settled: the mark, and a short confirmation in the hand. */
    private fun showFocusResult(x: Float, y: Float, state: ViewfinderOverlay.Focus) {
        overlay.showFocus(x, y, state)
        haptics.play(when (state) {
            ViewfinderOverlay.Focus.Failed -> Haptics.Event.FOCUS_FAILED
            ViewfinderOverlay.Focus.Locked -> Haptics.Event.LOCKED
            else -> Haptics.Event.FOCUSED
        })
    }

    /** Live histogram on the viewfinder when enabled (computed by the preview meter). */
    private fun applyHistogram(m: PreviewMeter) {
        if (store.flag(Settings.HISTOGRAM)) m.onHistogram = { h -> main.post { overlay.histogram = h } }
        else {
            m.onHistogram = null
            overlay.histogram = null
        }
    }

    /** Exposure bias in thirds of a stop, sent as the phone AE's compensation. */
    private fun changeEv(step: Int) {
        coach?.event("ev")
        val controller = exposure ?: return
        if (store.flag(Settings.MANUAL)) return
        val wanted = (evStops * 3).roundToInt() + step
        val thirds = wanted.coerceIn(-9, 9)
        haptics.play(when {
            thirds != wanted -> Haptics.Event.LIMIT
            thirds % 3 == 0 -> Haptics.Event.STOP
            else -> Haptics.Event.TICK
        })
        if (thirds != wanted) return
        evStops = thirds / 3.0
        controller.evStops = sensorEv()
        controller.push()
        syncFinderEv()
        if (evOnFilm() && evStops != 0.0 && !layoutPrefs.getBoolean("ev_film_told", false)) {
            layoutPrefs.edit().putBoolean("ev_film_told", true).apply()
            android.widget.Toast.makeText(this, "拍 RAW 时，EV 调的是胶片曝光：冲洗时加减，高光不会因此被切掉",
                android.widget.Toast.LENGTH_LONG).show()
        }
        updateLabels()
    }

    /**
     * Where the EV dial acts. A RAW is developed at the reference's own exposure (its meter
     * brings every frame to mid-grey), which undid a compensation given to the sensor and kept
     * only its harm (a frame pushed brighter had its highlights clipped, and came out no
     * brighter): for a RAW, the dial is the film's exposure, added in the develop, the sensor
     * left as metered. A JPEG, already a finished picture, keeps it on the sensor. Manual
     * exposure has its own rule (manualKept).
     */
    private fun evOnFilm() = rawCapture && !store.flag(Settings.MANUAL)
    private fun sensorEv() = if (evOnFilm()) 0.0 else evStops
    /** The EV the develop adds for the dial, at the shot. */
    private fun filmEv() = if (evOnFilm()) evStops.toFloat() else 0f

    /** The viewfinder shows what the photo will be: its own setting, plus the dial when it acts on the film. */
    private fun syncFinderEv() {
        viewfinder.exposure = store[Settings.FINDER_EV]
        viewfinder.filmEv = filmEv()
    }

    private fun updateLabels() {
        if (::shutter.isInitialized) syncLutDial()
        val filmOn = store.flag(Settings.FILM_ON)
        val printOn = store.flag(Settings.PRINT_ON)
        val paper = FilmEngine.papers[store["paper"].toInt().coerceIn(0, FilmEngine.papers.lastIndex)]
        val lut = currentLut()
        // The card: the page in view (film, paper or LUT).
        val shownStock = if (filmOn) filmName() else null
        if (lookPage == 0 && canister.stock != shownStock && canister.isAttachedToWindow) {
            // a new roll goes in: the cartridge drops in with a small bounce
            canister.scaleX = 0.7f; canister.scaleY = 0.7f; canister.alpha = 0.2f; canister.translationY = -dp(6).toFloat()
            canister.animate().scaleX(1f).scaleY(1f).alpha(1f).translationY(0f).setDuration(340)
                .setInterpolator(android.view.animation.OvershootInterpolator(2.2f)).start()
        }
        canister.stock = shownStock
        fillCard(filmOn, printOn, paper, lut)
        val guides = store[Settings.GUIDES].toInt().coerceIn(0, Settings.guideNames.lastIndex)
        overlay.guides = guides
        meter?.let { applyHistogram(it) }
        val manual = store.flag(Settings.MANUAL)
        evLabel.text = if (manual) "手动" else if (evStops == 0.0) "±0.0" else "%+.1f".format(evStops)
        evLabel.setTextColor(if (manual || evStops != 0.0) Style.ACCENT else Style.TEXT)
        evDial.thirds = (evStops * 3).roundToInt()
        // with the shutter moved up, the bar at the foot is always there
        val always = shutterHigh() && resources.configuration.orientation != android.content.res.Configuration.ORIENTATION_LANDSCAPE
        dialRow.visibility = if (!manual && (evOpen || dialPinned || always)) View.VISIBLE else View.GONE
        manualRow.visibility = if (manual && (evOpen || dialPinned || always)) View.VISIBLE else View.GONE
        showBody(manual, store.flag(Settings.HDR))
        if (manual) showManual()
        val flashMode = flashMode()
        val hdr = store.flag(Settings.HDR) && rawCapture && (flashMode == 0 || flashMode == Settings.FLASH_STEADY)
        // Top bar: the flash icon, histogram (HDR+ is set in the settings only).
        val onBody = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        if (shownFlash != -1 && shownFlash != flashMode) pop(flashIcon, tilt = true)
        shownFlash = flashMode
        flashIcon.setImageDrawable(Icon(if (flashMode == 0) Icon.Kind.FLASH_OFF else Icon.Kind.FLASH,
            if (flashMode != 0) (if (onBody) Toy.AMBER else Style.ACCENT) else if (onBody) Toy.INK else Style.TEXT))
        flashIcon.contentDescription = "闪光：${Settings.flashModes[flashMode]}"
        val histogramOn = store.flag(Settings.HISTOGRAM)
        histogramIcon.setImageDrawable(Icon(Icon.Kind.HISTOGRAM, if (histogramOn) Style.ACCENT else Style.TEXT))
        histogramIcon.contentDescription = if (histogramOn) "直方图：开" else "直方图：关"
        val roll = rollFrame()
        frameCount.swapText("${roll + 1}") // the counter rolls on, like a film counter
        val landscapeNow = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        // the counter window on the body is small: just the roll length there
        frameNote.text = if (landscapeNow) "/$ROLL_LENGTH" else "/ $ROLL_LENGTH · ${if (rawCapture) "RAW" else "JPEG"}"
        modeLabel.text = buildString {
            if (flashMode == Settings.FLASH_STEADY) append("补光常亮 · ")
            if (flashMode != 0 && flashMode != Settings.FLASH_STEADY) append(Settings.flashModes[flashMode])
            else if (hdr) {
                // Same frame split as takePicture: shorts, plus one longer frame when bracketing.
                val bracket = store[Settings.HDR_LONG] >= 0.1f
                val shorts = store[Settings.HDR_FRAMES].toInt().coerceIn(2, if (bracket) 5 else 6)
                append(if (bracket) "HDR 包围 $shorts+1" else "HDR $shorts 帧")
            } else append(if (rawCapture) "RAW" else "JPEG")
            if (rawCapture && !store.flag(Settings.KEEP_RAW)) append("→JPG")
            if (store.flag(Settings.SOFT_3A)) append(" · 胶片测光")
            val wb = store[Settings.WHITE_BALANCE].toInt().coerceIn(0, Settings.whiteBalances.lastIndex)
            if (wb != 0) append(" · ${Settings.whiteBalances[wb]}") // auto is the norm; show only a choice
        }
        // Manual exposure has no live meter; show the fixed values (auto shows them via showLive).
        if (store.flag(Settings.MANUAL))
            overlay.info = "ISO ${Settings.iso(store[Settings.ISO])} · ${Settings.shutterLabel(store[Settings.SHUTTER])} · 手动"
    }

    // ----- capture ----------------------------------------------------------

    /** A capture (single frame or burst) is running; the shutter waits for it. */
    private var capturing = false
        set(value) {
            if (field == value) return
            field = value
            if (value) cameraLife.hold() else cameraLife.release()
            // a change of look that came during the shot (dark mode, display size, font):
            // the screen is made anew now that the shot is safe
            if (!value && recreatePending) main.post { if (!isFinishing && !isDestroyed) recreate() }
            if (!value) rebindPending?.let { from ->
                rebindPending = null
                main.post { if (!isFinishing && !isDestroyed && !capturing) { trail("拍完，执行推迟的重连（来自 $from）"); bindCameraNow() } }
            }
        }

    /**
     * Changes the system would relaunch the screen for (dark mode, display size, font size,
     * language, a fold): handled here instead, so a relaunch never closes the camera on a
     * shot still being taken (ImageCaptureException: Camera is closed, OPPO). The screen is
     * recreated by hand, at once, or once the shot in flight is saved.
     */
    private var seenConfig: android.content.res.Configuration? = null
    private var recreatePending = false

    private fun lookChanged(old: android.content.res.Configuration, new: android.content.res.Configuration): Boolean {
        val c = old.diff(new)
        val look = android.content.pm.ActivityInfo.CONFIG_UI_MODE or android.content.pm.ActivityInfo.CONFIG_DENSITY or
            android.content.pm.ActivityInfo.CONFIG_FONT_SCALE or android.content.pm.ActivityInfo.CONFIG_LOCALE or
            android.content.pm.ActivityInfo.CONFIG_LAYOUT_DIRECTION or android.content.pm.ActivityInfo.CONFIG_COLOR_MODE
        return c and look != 0
    }

    /**
     * CameraX's lifecycle: the activity's, except that it stays started while a shot is still
     * being taken. Leaving the app (or the screen) mid-shot then lets the shot finish and be
     * saved, instead of the camera closing on it (ImageCaptureException: Camera is closed).
     */
    private inner class CameraLife : androidx.lifecycle.LifecycleOwner {
        private val registry = androidx.lifecycle.LifecycleRegistry(this)
        override val lifecycle: androidx.lifecycle.Lifecycle get() = registry
        private var holds = 0
        private var wanted = androidx.lifecycle.Lifecycle.State.INITIALIZED

        init {
            this@CameraActivity.lifecycle.addObserver(androidx.lifecycle.LifecycleEventObserver { _, event ->
                wanted = event.targetState
                apply()
            })
        }

        fun hold() { holds++ }

        fun release() {
            holds = maxOf(0, holds - 1)
            apply()
        }

        private fun apply() {
            if (registry.currentState == androidx.lifecycle.Lifecycle.State.DESTROYED) return
            val target = if (holds > 0 && wanted != androidx.lifecycle.Lifecycle.State.DESTROYED &&
                !wanted.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) androidx.lifecycle.Lifecycle.State.STARTED else wanted
            if (target != androidx.lifecycle.Lifecycle.State.INITIALIZED) registry.currentState = target
        }
    }

    private val cameraLife by lazy { CameraLife() }

    private fun takePicture() {
        trail("按快门（相机${describe(camera?.cameraInfo?.cameraState?.value)}${if (rawCapture) " · RAW" else ""}${if (exposure?.plain == true) " · 最简参数" else ""}）")
        shutterAt = SystemClock.uptimeMillis()
        shutterRaw = rawCapture && zsl == null
        if (zsl == null && camera != null && !cameraOpen()) {
            val state = describe(camera?.cameraInfo?.cameraState?.value)
            status.text = "相机还没连上（$state），正在重新连接，请稍后再按"
            haptics.play(Haptics.Event.LIMIT)
            org.photoall.film.CrashReport.note(this, "按快门时相机没打开（$state）", IllegalStateException(lastStateText))
            bindCamera()
            return
        }
        if (filmBodyActive()) {
            if (!bodyPrefs.getBoolean("loaded", false)) { showFilmWall(); return }
            if (bodyPrefs.getInt("frame", 1) > 36) { haptics.play(Haptics.Event.LIMIT); status.text = "这卷拍完了：摇三圈倒片摇把"; return }
            if (!bodyPrefs.getBoolean("cocked", true)) {
                haptics.play(Haptics.Event.LIMIT)
                status.text = "快门未上弦：把过片扳手拖到底"
                return
            }
            bodyPrefs.edit().putBoolean("cocked", false).apply()
            syncFilmBody()
        }
        if (pickerOpen) closePicker()
        coach?.event("shot")
        ShutterSound.shot(this)
        zsl?.let { return takeZsl(it) }
        val capture = capture ?: return
        if (capturing) {
            status.text = "上一张还在拍摄…"
            return
        }
        // A hold left on the sensor would make this shot meter from a frozen exposure.
        exposure?.held?.let { stale ->
            Log.w(TAG, "stale hold ${stale.label()} before a shot: released")
            exposure?.release()
            status.text = "曝光已恢复自动测光，请再按一次快门"
            return
        }
        capturing = true
        shotClacked = false
        shutter.animate().scaleX(0.85f).scaleY(0.85f).setDuration(70).withEndAction {
            shutter.animate().scaleX(1f).scaleY(1f).setDuration(120)
        }
        // The curtain waits for the sensor (and for a flash's metering pre-flash): it closes
        // when the exposure really starts. See exposureStarted.
        // Freeze the recipe at the moment of the shot.
        val params = store.filmParams() // engine parameters only
        val recipe = params + (LUT_KEY to currentLut().first.toFloat()) + (LUT_STRENGTH_KEY to currentLut().second)
        val options = DevelopOptions(maxLongEdge = store.longEdge, seed = Random.nextInt(), displayP3 = false)
        val quality = store[Settings.JPEG_QUALITY].toInt()
        val rawEv = store[Settings.RAW_EV]
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        developing++
        status.text = "${work()}中（$developing 张）…"
        // The still's exposure: as metered, unless an HDR burst is held darker (highlights
        // survive; merging cleans the shadows; the develop lifts them back) or the film ISO
        // re-splits the metered exposure. A held exposure needs a few frames to land.
        val controller = exposure
        // Flash: 1 is a real flash in one frame (the HAL meters it with a pre-flash); 2 a
        // steady fill light, already lit in the viewfinder, so the shot is an ordinary one;
        // 3 mixes an ambient frame and one lit by the flash LED, both held 1.5 stops under.
        val flashMode = flashMode()
        val manualEv = manualKept(controller, flashMode != 0, hdr = store.flag(Settings.HDR) && rawCapture)
        val dialEv = filmEv()
        val singleFlash = flashMode == 1
        // Manual exposure turns the phone's AE off, and its flash pulse only fires through AE
        // (a pre-flash to meter it): with manual, the flash LED lights at full strength for
        // the frame instead, exposed at the manual ISO and shutter.
        // ... and on phones whose metered flash does not fire, the LED the same way (auto exposure)
        val manualFlash = singleFlash && (controller?.manual != null || controller?.flashByTorch == true)
        val steadyLight = flashMode == Settings.FLASH_STEADY
        val flashPair = flashMode == Settings.FLASH_OVERPOWER
        val flashWhiteChoice = store[Settings.FLASH_WHITE].toInt()
        // A single RAW flash with auto white: an ambient frame first, only to see where the
        // flash lit (it steers a smooth white map; the pixels are the flash frame's).
        val ambientNeutral = controller?.ambientNeutral
        val flashNeutral = controller?.flashNeutral()
        val whiteMap = if (singleFlash && !manualFlash && rawCapture && flashWhiteChoice == 0 && ambientNeutral != null && flashNeutral != null)
            floatArrayOf(*ambientNeutral, *flashNeutral) else null
        val hdr = rawCapture && store.flag(Settings.HDR) && (flashMode == 0 || steadyLight)
        val metered = controller?.live
        // 35 mm equivalent of the lens at the current zoom, for the photo's EXIF.
        val focal35 = camera?.cameraInfo?.let { info ->
            (equivalentMm(info) * (info.zoomState.value?.zoomRatio ?: 1f)).roundToInt().takeIf { it > 0 }
        }
        val under = when {
            flashPair -> 1.5 // headroom for what the flash adds: a flash frame clipping loses its colour
            hdr -> hdrUnder(store[Settings.HDR_UNDER].toDouble())
            else -> 0.0
        }
        // A single flash leaves the exposure to the HAL's flash metering: nothing is held.
        val still = if (singleFlash) null else controller?.stillExposure(under, raw = rawCapture)
        if (still != null) controller?.hold(still)
        // Without an ambient frame first the flash is armed now, else just before its frame.
        val armFlash = {
            controller?.armFlash(true)
            runCatching { capture.flashMode = ImageCapture.FLASH_MODE_ON }.onFailure { Log.w(TAG, "flash mode", it) }
            Unit
        }
        if (singleFlash && whiteMap == null && !manualFlash) armFlash()
        // Exposure bracket: one longer frame after the short ones lifts the shadows; the
        // merge brings it to the short frames' exposure and drops what it clipped.
        val longStops = if (hdr) store[Settings.HDR_LONG].toDouble() else 0.0
        // The flash mix: [ambient gain, flash target, flash->ambient white r g b].
        val flashMix = if (flashPair && still != null) {
            // Per light (auto), or one white for the whole frame: the flash's or the room's.
            val white = (if (flashWhiteChoice == 0) controller?.flashWhite() else null) ?: floatArrayOf(1f, 1f, 1f)
            floatArrayOf(Math.pow(2.0, -store[Settings.FLASH_UNDER].toDouble()).toFloat(), 0.35f, *white)
        } else null
        val bracketBase = still ?: metered
        val longExposure = if (longStops >= 0.1 && bracketBase != null && controller != null)
            controller.longExposure(bracketBase, longStops) else null
        Log.i(TAG, "shot $stamp ${if (hdr) "hdr" else if (rawCapture) "raw" else "jpeg"} still ${still?.label() ?: "auto"}" +
            " long ${longExposure?.label() ?: "-"} (${controller?.describe() ?: "no meter"})")
        // The photo's record: camera, capture plan, live exposure / white balance / focus,
        // recipe and every setting at the shot; the develop and the result are added later.
        val log = ShotLog()
        log.put("拍摄", "时间", stamp)
        log.put("拍摄", "格式", if (rawCapture) "RAW（DNG）冲洗" else "JPEG 冲洗")
        log.put("拍摄", "模式", when {
            manualFlash -> if (controller?.manual != null) "单张闪光（手动曝光：闪光灯全功率常亮一帧）"
                else "单张闪光（这台手机的测光闪光不可用：闪光灯常亮一帧）"
            singleFlash -> "单张闪光"
            flashPair -> "闪光${Settings.flashModes[flashMode]}（两帧合成）"
            hdr -> if (steadyLight) "HDR · 补光常亮" else "HDR"
            steadyLight -> "补光常亮"
            else -> "普通"
        })
        if (steadyLight) log.put("拍摄", "补光亮度", "%.2f".format(Locale.US, store[Settings.FLASH_FILL]))
        log.put("拍摄", "拍摄前压暗", if (under > 0) "%.1f 档".format(Locale.US, under) else "无")
        if (hdr) meter?.let { m ->
            log.put("拍摄", "取景器高光 (99.5%) / 过曝比例",
                "%.3f / %.2f%%".format(Locale.US, m.highlight, 100 * m.clipped))
        }
        log.put("拍摄", "锁定曝光", still?.label() ?: "无（自动曝光）")
        log.put("拍摄", "长曝光帧", longExposure?.label())
        log.put("拍摄", "取景器亮度 key", meter?.key)
        recordCamera(log, focal35)
        controller?.record(log)
        recordRecipe(log, recipe)
        haptics.quiet = true
        val release = {
            main.post {
                capturing = false
                if (!shotClacked) clack() // no start was reported: close the shot here
                if (singleFlash) runCatching { capture.flashMode = ImageCapture.FLASH_MODE_OFF }
                if (still != null || longExposure != null || singleFlash) controller?.release()
                if (manualFlash) controller?.lightTorch(false)
            }
        }
        val settle = if (still != null) 250L else 0L
        if (rawCapture) {
            val shorts = when {
                whiteMap != null -> 1 // the ambient frame; the flash frame follows
                flashMix != null -> 1 // one ambient frame: the less time between the two, the less ghosting
                hdr -> store[Settings.HDR_FRAMES].toInt().coerceIn(2, if (longExposure != null) 5 else 6)
                else -> 1
            }
            val count = shorts + if (longExposure != null || flashMix != null || whiteMap != null) 1 else 0
            val flashFrame = if (whiteMap != null) count - 1 else -1
            val developed = if (whiteMap != null) count - 1 else 0 // the frame whose pixels are kept
            val exposures = List<Exposure?>(shorts) { i -> if (manualFlash && i == 0) controller?.manual else null } +
                listOfNotNull(longExposure ?: if (flashMix != null) still else null)
            val torchFrame = if (flashMix != null) count - 1 else if (manualFlash) 0 else -1
            val keepRaw = store.flag(Settings.KEEP_RAW)
            val files = (0 until count).map { File(cacheDir, "FILM_${stamp}_$it.dng") }
            // brightness: the develop meters the frame itself (REFERENCE_EXPOSURE), which also
            // undoes any darker hold
            // The DNG headers CameraX writes repeat an old capture result (exposure, white
            // balance, noise model); take them from the live camera state at the shot instead.
            // A single flash: its exposure and colour are the flash's (HAL-metered); the
            // white is the calibrated flash light, the noise model the file's own.
            val (neutral, noiseS, noiseO) = when {
                singleFlash -> Triple(if (flashWhiteChoice == 2) ambientNeutral else flashNeutral, 0f, 0f)
                flashPair && flashWhiteChoice == 1 -> Triple(flashNeutral, 0f, 0f).let { (n, _, _) ->
                    val m = controller?.stillMetadata(still); Triple(n ?: m?.first, m?.second ?: 0f, m?.third ?: 0f)
                }
                else -> controller?.stillMetadata(still) ?: Triple(null, 0f, 0f)
            }
            val developOptions = options.copy(
                exposureEv = rawEv + manualEv + dialEv,
                // the reference spektrafilm's exposure (its centre-weighted meter, its print):
                // matching the viewfinder's brightness instead lifted every frame half a stop
                // and flattened the film's shadows into the phone's own look
                matchKey = REFERENCE_EXPOSURE,
                localTone = if (hdr) store[Settings.HDR_TONE] else 0f,
                chromaDenoise = store[Settings.CHROMA_NR],
                rawDenoise = store[Settings.RAW_DENOISE],
                neutral = neutral,
                noiseScale = noiseS,
                noiseOffset = noiseO,
                flash = flashMix,
                flashWhite = whiteMap,
                // An HDR burst: the held exposures, so equal frames skip the CPU measurement.
                frameExposure = if (hdr && flashMix == null && whiteMap == null && still != null)
                    FloatArray(count) { i -> (exposures.getOrNull(i) ?: still).total.toFloat() } else null,
            )
            for (i in 0 until count) {
                val what = when (i) {
                    torchFrame -> "闪光帧（LED 常亮），锁定 ${exposures.getOrNull(i)?.label() ?: still?.label() ?: "自动"}"
                    flashFrame -> "闪光帧（真闪光，曝光由手机预闪测光决定）"
                    else -> exposures.getOrNull(i)?.label()?.let { "锁定 $it" } ?: still?.label()?.let { "锁定 $it" } ?: "自动曝光"
                }
                log.put("每帧（拍摄计划）", "帧 $i", what + if (i == developed) "（成片取自这一帧）" else "")
            }
            val dev = "冲洗参数（传给引擎）"
            log.put(dev, "曝光补偿 (RAW EV)", "%+.2f EV".format(Locale.US, developOptions.exposureEv))
            if (dialEv != 0f) log.put(dev, "EV 刻度（胶片曝光）", "%+.1f EV（冲洗时加减，传感器按测光）".format(Locale.US, dialEv))
            log.put(dev, "曝光方式", if (manualEv != 0f) "原版测光，保留手动曝光 %+.2f EV".format(Locale.US, manualEv) else "原版（中央重点测光）")
            log.put(dev, "白平衡中性点", developOptions.neutral ?: "用 DNG 自带")
            log.put(dev, "噪声模型 (s o)", if (developOptions.noiseScale > 0) "%.4g %.4g".format(Locale.US, developOptions.noiseScale, developOptions.noiseOffset) else "用 DNG 自带")
            log.put(dev, "RAW 降噪 / 彩色降噪", "%.2f / %.2f".format(Locale.US, developOptions.rawDenoise, developOptions.chromaDenoise))
            log.put(dev, "HDR 影调压缩", developOptions.localTone)
            log.put(dev, "闪光合成 [环境增益 目标 白R G B]", developOptions.flash)
            log.put(dev, "分区白平衡 [环境R G B 闪光R G B]", developOptions.flashWhite)
            log.put(dev, "工作尺寸长边", developOptions.maxLongEdge)
            log.put(dev, "颗粒种子", developOptions.seed)
            lateinit var landed: (ImageCaptureException?) -> Unit
            val watch = ShotWatch { last -> landed(timedOut(last)); rawStalled(last) }
            val shoot = {
                captureBurst(capture, files, exposures, 0, torchFrame, flashFrame, armFlash, watch) { error ->
                    if (watch.end()) landed(error)
                }
            }
            landed = done@{ error ->
                    release()
                    if (error != null) {
                        files.forEach { it.delete() }
                        failed(error)
                        return@done
                    }
                    engineThread.later {
                        // What each frame really got, against what was asked (the diagnosis
                        // for exposures that do not land).
                        Log.i(TAG, "shot $stamp metadata neutral ${neutral?.joinToString(" ") ?: "dng"} noise $noiseS $noiseO")
                        // Shooting data from the reference DNG (and the long frame's exposure).
                        // Lens data from the DNG; the exposure from what was held or metered.
                        val taken = still ?: metered
                        val shot = ShotInfo.fromDng(files[developed].path)?.let {
                            // a flash frame's exposure is the HAL's own: the one the DNG records
                            // (what the frame really got), not what was metered or held
                            if (singleFlash) it.copy(focal35 = it.focal35 ?: focal35)
                            else it.copy(focal35 = it.focal35 ?: focal35,
                                exposureNs = taken?.timeNs ?: it.exposureNs, iso = taken?.iso ?: it.iso)
                        }
                        val kind = when {
                            singleFlash -> if (whiteMap != null) "闪光 · 分区白平衡" else "闪光"
                            flashMix != null -> "闪光${Settings.flashModes[flashMode]}"
                            longExposure != null -> (if (steadyLight) "补光 · " else "") + "HDR 包围 $shorts+1 帧 · 长曝光 ${longExposure.label().replace("ISO", "· ISO")}" 
                            count > 1 -> (if (steadyLight) "补光 · " else "") + "HDR $count 帧"
                            steadyLight -> "RAW · 补光"
                            else -> "RAW"
                        }
                        handTuneShot { files[developed].copyTo(it, overwrite = true) }
                        finish(stamp, recipe, quality, kind, shot, log) {
                            try {
                                engine().developDng(files.map { it.path },
                                    if (singleFlash) params + ("stage match lift" to 1f) else params, developOptions).also {
                                    if (keepRaw) Photos.saveDng(this@CameraActivity, files[developed], "FILM_$stamp.dng", store.flag(Settings.PRIVATE_PHOTOS))
                                }
                            } finally {
                                files.forEach { it.delete() }
                            }
                        }
                    }
            }
            main.postDelayed(shoot, settle)
        } else {
            // manual flash: the LED lights first and gets a couple of frames to reach full strength
            val torchWait = if (manualFlash) controller?.manual?.let { 200 + 2 * it.timeNs / 1_000_000 } ?: 600L else 0L
            if (manualFlash) controller?.lightTorch(true)
            val watch = ShotWatch { last -> release(); failed(timedOut(last)); bindCamera() }
            val wait = 8000L + 3 * frameMs(controller?.manual)
            main.postDelayed({
                watch.step("拍摄：请求 JPEG", wait)
                capture.takePicture(engineThread, object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureStarted() {
                        main.post { watch.step("拍摄：JPEG 开始曝光", wait) }
                        exposureStarted(frameMs(controller?.manual), last = true)
                    }
                    override fun onCaptureSuccess(image: ImageProxy) {
                        // posted to the main thread, where the guard lives
                        val mine = java.util.concurrent.CountDownLatch(1)
                        var ours = false
                        main.post { ours = watch.end(); mine.countDown() }
                        mine.await()
                        if (!ours) { image.close(); return }
                        release()
                        val shot = jpegShot(image)?.let { it.copy(focal35 = it.focal35 ?: focal35) }
                        finish(stamp, recipe, quality, if (singleFlash) "JPEG · 闪光" else if (steadyLight) "JPEG · 补光" else "JPEG", shot, log) {
                            engine().develop(upright(image), params, options)
                        }
                    }
                    override fun onError(exception: ImageCaptureException) {
                        main.post {
                            if (!watch.end()) return@post
                            release()
                            failed(exception)
                        }
                    }
                })
            }, settle + torchWait)
        }
    }

    /**
     * Zero-lag HDR: the frames the session already holds (the newest the reference) and,
     * with HDR_LONG, one longer frame right after; developed from memory.
     */
    private fun takeZsl(session: ZslCamera) {
        if (capturing) {
            status.text = "上一张还在拍摄…"
            return
        }
        // Each burst waiting to develop holds ~180 MB: two at most.
        if (developing >= 2) {
            status.text = "还在${work()}前两张，稍等…"
            return
        }
        capturing = true
        shotClacked = false
        shutter.animate().scaleX(0.85f).scaleY(0.85f).setDuration(70).withEndAction {
            shutter.animate().scaleX(1f).scaleY(1f).setDuration(120)
        }
        val params = store.filmParams()
        val recipe = params + (LUT_KEY to currentLut().first.toFloat()) + (LUT_STRENGTH_KEY to currentLut().second)
        val options = DevelopOptions(maxLongEdge = store.longEdge, seed = Random.nextInt(), displayP3 = false)
        val quality = store[Settings.JPEG_QUALITY].toInt()
        val rawEv = store[Settings.RAW_EV]
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        developing++
        status.text = "${work()}中（$developing 张）…"
        val controller = exposure
        val ring = controller?.live // the frames' exposure (under the meter)
        val hdr = store.flag(Settings.HDR)
        val longStops = store[Settings.HDR_LONG].toDouble()
        val long = if (hdr && longStops >= 0.1 && ring != null && controller != null) controller.longExposure(ring, longStops) else null
        val key = meter?.key ?: 0f // as the viewfinder showed it
        val manualEv = manualKept(controller, false, hdr)
        val dialEv = filmEv()
        // X17U: a locked lens: its own focal length times its own zoom
        val lockedRatio = session.pinned?.let { lockedOption()?.ratio }
        // X17U: the focal length the buttons call it (the telephoto's 3.40 is its own 75 mm, not 3.4 x 23)
        val stop = lensButtons.map { it.first }.filter { Camera2CameraInfo.from(it.camera).cameraId == session.uiId }
            .lastOrNull { it.zoom <= session.zoom * 1.01f }
        val focal35 = if (lockedRatio != null && referenceMm > 0f) (referenceMm * lockedRatio * maxOf(1f, session.zoom)).roundToInt()
            else if (stop != null && referenceMm > 0f) focalOf(session.zoom * stop.ratio / stop.zoom)
            else boundInfo?.let { (equivalentMm(it) * session.zoom).roundToInt().takeIf { mm -> mm > 0 } }
        val log = ShotLog()
        log.put("拍摄", "时间", stamp)
        log.put("拍摄", "格式", "RAW（DNG）冲洗")
        log.put("拍摄", "模式", if (hdr) "HDR（零延迟连拍）" else "单张（Camera2 直接取 RAW）")
        log.put("拍摄", "拍摄前压暗", "%.2f 档（取景器提亮同样多）".format(Locale.US, controller?.under ?: 0.0))
        meter?.let { m -> log.put("拍摄", "取景器高光 (99.5%) / 过曝比例", "%.3f / %.2f%%".format(Locale.US, m.highlight, 100 * m.clipped)) }
        log.put("拍摄", "连拍帧曝光", ring?.label())
        log.put("拍摄", "长曝光帧", long?.label())
        log.put("拍摄", "取景器亮度 key", key)
        recordCamera(log, focal35)
        controller?.record(log)
        recordRecipe(log, recipe)
        val orientation = zslRotation(session.characteristics)
        val started = SystemClock.uptimeMillis()
        // The burst length set in the settings; at most six frames reach the merge (five
        // from the ring when a long one follows).
        // (fewer on a phone whose RAW frames are large: the ring keeps fewer)
        val frames = if (!hdr) 1 else store[Settings.HDR_FRAMES].toInt().coerceIn(2, maxOf(2, if (long != null) session.keep - 1 else session.keep))
        haptics.quiet = long != null // the ring frames are already taken; the long one is not
        // Zero lag: the frames were exposed as the button went down. The curtain shuts now
        // and opens after the reference frame's exposure, or after the long frame's.
        if (session.onDemand) session.stillStarted = { main.post { exposureStarted(frameMs(ring), last = true) } }
        else exposureStarted(frameMs(ring), last = long == null)
        // X17U: said once a press, or a softer 200 mm photo looks like a fault
        if (session.cameraId != X17u.FRONT_ID && session.tooDarkForFull) hint("光线较暗", "改用大像素拍，细节会少一些", 1400)
        session.shoot(frames, long, orientation, taken = { main.post { capturing = false; if (!shotClacked) clack() } }) { shot ->
            main.post { capturing = false; if (!shotClacked) clack() }
            if (shot == null) {
                val why = session.stillError
                if (why != null) org.photoall.film.CrashReport.note(this, "Camera2 RAW 拍摄失败", IllegalStateException(why))
                val stalled = session.stillTimedOut
                runOnUiThread {
                    developing--
                    status.text = if (why != null) "拍摄失败：$why" else "拍摄失败：连拍帧还没准备好，请再按一次"
                    haptics.play(Haptics.Event.ERROR)
                    if (stalled) zslStillStalled(session)
                }
                return@shoot
            }
            log.put("拍摄", "取帧用时", "%d ms（%d 帧%s）".format(Locale.US, SystemClock.uptimeMillis() - started,
                shot.dngs.size, if (shot.long) "，含长曝光" else ""))
            // X17U: which lens the RAW came from, whether the sensor cropped it, and the view's share
            log.put("拍摄", "RAW 来源镜头", shot.source?.let { "物理镜头 $it" + (shot.sourceResult.get(android.hardware.camera2.CaptureResult.LENS_FOCAL_LENGTH)
                ?.let { f -> "（%.2f mm）".format(Locale.US, f) } ?: "") } ?: "组合相机 ${session.cameraId}")
            log.put("拍摄", "RAW 读出", if (shot.rawCropped) "传感器内裁切（CROPPED_RAW）" else "整幅")
            log.put("拍摄", "按取景裁切", if (shot.viewShare >= 0.97f) "不裁" else "保留中间 %.1f%%（%.2f 倍）".format(Locale.US, 100 * shot.viewShare, 1 / shot.viewShare))
            for (i in shot.dngs.indices)
                log.put("每帧（拍摄计划）", "帧 $i", (if (i == shot.dngs.size - 1 && shot.long) "长曝光 " else "连拍 ") +
                    "曝光量 %.0f".format(Locale.US, shot.exposures[i] / 1e6) + if (i == 0) "（参考帧，最接近按快门的一帧）" else "")
            val developOptions = options.copy(
                exposureEv = rawEv + manualEv + dialEv,
                matchKey = REFERENCE_EXPOSURE, // see takePhoto
                localTone = if (hdr) store[Settings.HDR_TONE] else 0f,
                chromaDenoise = store[Settings.CHROMA_NR],
                rawDenoise = store[Settings.RAW_DENOISE],
                frameExposure = shot.exposures,
            )
            val dev = "冲洗参数（传给引擎）"
            log.put(dev, "曝光补偿 (RAW EV)", "%+.2f EV".format(Locale.US, developOptions.exposureEv))
            if (dialEv != 0f) log.put(dev, "EV 刻度（胶片曝光）", "%+.1f EV（冲洗时加减，传感器按测光）".format(Locale.US, dialEv))
            log.put(dev, "曝光方式", if (manualEv != 0f) "原版测光，保留手动曝光 %+.2f EV".format(Locale.US, manualEv) else "原版（中央重点测光）")
            log.put(dev, "RAW 降噪 / 彩色降噪", "%.2f / %.2f".format(Locale.US, developOptions.rawDenoise, developOptions.chromaDenoise))
            log.put(dev, "HDR 影调压缩", developOptions.localTone)
            engineThread.later {
                val ref = shot.sourceResult // X17U: the lens the RAW came from (its aperture, focal length)
                // X17U: the telephoto's real focal length and f-number at its lens position
                val optics = if (shot.source == "4") X17u.teleRatio(ref, shot.reference)?.let { X17u.teleOptics(it) } else null
                val info = ShotInfo(
                    exposureNs = ref.get(android.hardware.camera2.CaptureResult.SENSOR_EXPOSURE_TIME),
                    iso = ref.get(android.hardware.camera2.CaptureResult.SENSOR_SENSITIVITY),
                    fNumber = optics?.second?.toDouble() ?: ref.get(android.hardware.camera2.CaptureResult.LENS_APERTURE)?.toDouble(),
                    focalMm = optics?.first?.toDouble() ?: ref.get(android.hardware.camera2.CaptureResult.LENS_FOCAL_LENGTH)?.toDouble(),
                    focal35 = focal35,
                    make = android.os.Build.MANUFACTURER,
                    model = android.os.Build.MODEL,
                    takenMs = System.currentTimeMillis(),
                )
                handTuneShot { shot.dngs[0].save(it) }
                if (store.flag(Settings.KEEP_RAW)) runCatching {
                    val file = File(cacheDir, "FILM_$stamp.dng")
                    shot.dngs[0].save(file)
                    Photos.saveDng(this@CameraActivity, file, "FILM_$stamp.dng", store.flag(Settings.PRIVATE_PHOTOS))
                    file.delete()
                }
                val kind = (if (!hdr) (if (shot.dngs.size > 1) "RAW · ${shot.dngs.size} 张合成" else "RAW · Camera2") else "HDR 零延迟 ${shot.dngs.size} 帧" + if (shot.long) "（含长曝光）" else "")
                finish(stamp, recipe, quality, kind, info, log) {
                    try {
                        try {
                            cropToView(engine().developDng(shot.dngs.map { it.handle }, params, developOptions), shot.viewShare)
                        } catch (e: RuntimeException) {
                            if (shot.dngs.size < 2) throw e
                            // the merge failed on the GPU (an Adreno 619 lost its device on a 6-frame
                            // burst): the photo is still kept, from the reference frame alone, on a
                            // fresh engine if the old one's device is gone
                            org.photoall.film.CrashReport.stage("多帧合成失败，改用单帧：${e.message}")
                            log.put("冲洗结果", "多帧合成失败", "${e.message}；改用第 1 帧单独冲洗")
                            if (e.message.orEmpty().let { "VkResult -4" in it || "DEVICE_LOST" in it }) {
                                runCatching { engine?.close() }
                                engine = FilmEngine.create(assets)
                            }
                            cropToView(engine().developDng(listOf(shot.dngs[0].handle), params, developOptions), shot.viewShare)
                        }
                    } finally {
                        shot.release()
                    }
                }
            }
        }
    }

    /**
     * Captures DNGs one after another into [files], then reports (null = success). A
     * non-null [exposures] entry is held on the sensor first, and the frame is taken once
     * the viewfinder reports it (or after a timeout).
     */
    /**
     * One shot's guard. Each step of the shot (frame asked for, exposure started, frame
     * saved) is written down as the report's last step and re-arms a timer; a camera that
     * never answers (seen on an OPPO with a MediaTek chip: the shutter moved, no picture
     * came and every later press was refused) ends the shot after the timer instead of
     * holding the shutter forever. Whatever comes back from the camera after that is ignored.
     */
    private var activeWatch: ShotWatch? = null

    private inner class ShotWatch(private val onTimeout: (String) -> Unit) {
        private var over = false

        /** The camera is known gone: no point waiting out the timer. */
        fun fireNow() { main.removeCallbacks(timeout); timeout.run() }
        private var last = ""
        private val timeout = Runnable {
            if (over) return@Runnable
            over = true
            org.photoall.film.CrashReport.stage("拍摄超时：$last")
            onTimeout(last)
        }

        fun step(what: String, waitMs: Long) {
            if (over) return
            activeWatch = this
            crashSeen = false
            last = what
            org.photoall.film.CrashReport.stage(what)
            main.removeCallbacks(timeout)
            main.postDelayed(timeout, waitMs)
        }

        val live get() = !over

        /** True the first time: the shot is this caller's to finish. */
        fun end(): Boolean {
            main.removeCallbacks(timeout)
            if (over) return false
            over = true
            return true
        }
    }

    /**
     * A RAW shot the camera never answered (an OPPO with a MediaTek chip, Android 17: the
     * request sat there, the exposure never started). Stepped down on this lens, kept for
     * next time: first without the metering stream beside the RAW one (three streams at
     * once is what some phones drop a RAW request over), then JPEG. Rebinds either way,
     * which also clears the stuck request.
     */
    private fun rawStalled(last: String) {
        if (crashSeen) { zsl?.close(wait = true); zsl = null; bindCamera(); return } // said and handled in rawCrashed
        val trail = trailText()
        val state = describe(camera?.cameraInfo?.cameraState?.value)
        val open = cameraOpen()
        // what the camera stack said meanwhile: the cause, not just the symptom
        Thread {
            val tail = cameraLogTail()
            org.photoall.film.CrashReport.note(this, "拍摄无回应 · 相机$state · 相机日志（$last）",
                IllegalStateException(trail + "\n" + if (tail.isEmpty()) "（读不到相机日志）" else tail))
        }.start()
        val quirks = getSharedPreferences("camera_quirks", MODE_PRIVATE)
        val lens = boundInfo?.let { runCatching { Camera2CameraInfo.from(it).cameraId }.getOrNull() }
        if (open && rawByCamera2() && lens != null && store.flag(Settings.RAW) && !zslWanted()) {
            // RAW goes through Camera2 on this phone, but a flash shot has to go through CameraX,
            // which already did not answer: flash shots on this lens are JPEG; RAW without the
            // flash keeps working
            quirks.edit().putBoolean("raw_flash_jpeg_$lens", true).apply()
            degraded("这台手机带闪光拍 RAW 没有回应，闪光时已自动改用 JPEG（压光需要 RAW，暂不可用），请再按一次快门")
        } else if (open && quirks.getBoolean("raw_camera2", false) && lens != null) {
            // Camera2 did not answer either (Xiaomi 14 Pro, HyperOS: RAW listed, never delivered
            // to an app): two paths, no RAW. This lens shoots JPEG from now on, said plainly.
            quirks.edit().putBoolean("raw_unusable_$lens", true).apply()
            degraded("这台手机没有把 RAW 交给应用，这颗镜头已自动改用 JPEG，请再按一次快门")
        } else if (open) {
            // the camera was open and still did not answer a RAW request: RAW through Camera2
            quirks.edit().putBoolean("raw_camera2", true).apply()
            degraded("相机没有交回 RAW，已自动改用另一种方式取 RAW，请再按一次快门")
        } else status.text = "相机没有真正打开（$state），已重新连接，请再按一次快门"
        zsl?.close(wait = true); zsl = null
        bindCamera()
    }

    /**
     * A Camera2 RAW still never answered (the same request again and again, 5 s each). The
     * camera's own RAW, already the step down from CameraX, goes to JPEG on this lens. Kept
     * for next time, said once, rebound.
     */
    private fun zslStillStalled(session: ZslCamera) {
        if (zsl !== session) return
        getSharedPreferences("camera_quirks", MODE_PRIVATE).edit().putBoolean("raw_unusable_${session.cameraId}", true).apply()
        degraded("这台手机没有把 RAW 交给应用，这颗镜头已自动改用 JPEG，请再按一次快门")
        trail("RAW 无回应 → 镜头 ${session.cameraId} 改 JPEG")
        zsl?.close(wait = true); zsl = null
        bindCamera()
    }

    /** This process's last camera lines from the system log (CameraX, camera-pipe, the HAL's replies). */
    private fun cameraLogTail(): String = runCatching {
        val proc = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-t", "4000", "--pid=${android.os.Process.myPid()}"))
        val tags = listOf("Camera", "camera", "CXCP", "Capture", "Request", "Stream", "Session", "Hal", "HAL", "Oplus", "Mtk", "MTK")
        val ours = listOf("FilmCamera", "CrashReport", "AndroidRuntime", "\tat ", ": at ", "  at ")
        proc.inputStream.bufferedReader().readLines()
            .filter { line -> tags.any { line.contains(it) } && ours.none { line.contains(it) } }
            .takeLast(28)
            .joinToString("\n") { line -> line.drop(6).take(170) } // the date off; time, tag and message kept
    }.getOrDefault("")

    /** A camera that did not answer: the stuck request goes with a fresh binding. */
    private fun timedOut(last: String) = ImageCaptureException(ImageCapture.ERROR_CAPTURE_FAILED,
        "相机超时没有交回照片（最后一步：$last），已重新连接相机", null)

    private fun captureBurst(capture: ImageCapture, files: List<File>, exposures: List<Exposure?>, index: Int,
                             torchFrame: Int, flashFrame: Int = -1, armFlash: () -> Unit = {},
                             watch: ShotWatch? = null,
                             done: (ImageCaptureException?) -> Unit) {
        if (index == flashFrame) armFlash()
        if (index >= files.size) return done(null)
        if (files.size > 1) status.text = (if (torchFrame >= 0) "闪光 " else "HDR 连拍 ") + "${index + 1}/${files.size}…"
        val frame = "第 ${index + 1}/${files.size} 帧 RAW"
        val wait = 8000L + 3 * frameMs(exposures.getOrNull(index))
        val shoot = {
            watch?.step("拍摄：请求$frame", wait)
            capture.takePicture(ImageCapture.OutputFileOptions.Builder(files[index]).build(), mainExecutor,
                object : ImageCapture.OnImageSavedCallback {
                    override fun onCaptureStarted() {
                        watch?.step("拍摄：$frame 开始曝光", wait)
                        exposureStarted(frameMs(exposures.getOrNull(index)), last = index == files.size - 1)
                    }
                    override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                        if (watch?.live == false) return // given up on: no more frames
                        watch?.step("拍摄：$frame 已保存", wait)
                        if (index == torchFrame) exposure?.lightTorch(false)
                        captureBurst(capture, files, exposures, index + 1, torchFrame, flashFrame, armFlash, watch, done)
                    }
                    override fun onError(exception: ImageCaptureException) = done(exception)
                })
        }
        val target = exposures.getOrNull(index)
        val controller = exposure ?: return shoot()
        if (index == torchFrame) {
            // The LED needs a couple of frames to light fully at the held exposure; without
            // one (the LED as the flash, auto exposure) the meter gets time to settle on it.
            val before = meter?.key ?: 0f
            controller.lightTorch(true)
            main.postDelayed({ awaitTorch(before, SystemClock.uptimeMillis(), shoot) },
                if (target != null) 200 + 2 * target.timeNs / 1_000_000 else 600L)
            return
        }
        if (target == null) return shoot()
        controller.hold(target)
        // A few frames at the new exposure: the time it takes to land plus margin.
        val deadline = SystemClock.uptimeMillis() + 400 + 4 * target.timeNs / 1_000_000
        awaitExposure(controller, target, deadline, shoot)
    }

    /**
     * The flash frame waits for the LED's light in the viewfinder. On most phones it is up
     * within the usual couple of frames: the frame is taken at once, as before. Some take
     * longer (a Xiaomi 14 Ultra: the overpowering flash's frame came out dark and blue, the
     * LED not yet lit): waited for, up to 1.2 s, then a moment to settle. A flash that never
     * brightens the picture (the scene too far) is shot all the same, and said.
     */
    private fun awaitTorch(before: Float, started: Long, shoot: () -> Unit) {
        val now = meter?.key ?: 0f
        val waited = SystemClock.uptimeMillis() - started
        if (before <= 0f || now >= before * 1.15f) {
            if (waited < 20) shoot()
            else {
                trail("闪光灯晚亮 $waited ms，等它亮了再拍")
                main.postDelayed(shoot, 120)
            }
            return
        }
        if (waited >= 1200) {
            trail("闪光灯 1.2 秒内没让画面变亮（太远或没亮）：照常拍")
            status.text = "闪光没有照亮画面（太远或没亮），这张可能偏暗"
            shoot()
            return
        }
        main.postDelayed({ awaitTorch(before, started, shoot) }, 40)
    }

    private fun awaitExposure(controller: FilmExposure, target: Exposure, deadline: Long, then: () -> Unit) {
        val live = controller.live
        val landed = live != null && abs(live.timeNs - target.timeNs) <= target.timeNs / 20 &&
            abs(live.iso - target.iso) <= target.iso / 20 + 1
        if (landed) main.postDelayed(then, 2 * target.timeNs / 1_000_000 + 30) // one more frame for the still
        else if (SystemClock.uptimeMillis() >= deadline) then()
        else main.postDelayed({ awaitExposure(controller, target, deadline, then) }, 20)
    }

    /**
     * How far under the meter an HDR burst is held: just enough that the viewfinder's
     * brightest 0.5% lands at 80% of white (the merge and the tone mapping bring the
     * rest back), up to [most]. Clipped samples hide how far over they are: then all of
     * it. A low-contrast scene is held barely under and keeps its signal.
     */
    private fun hdrUnder(most: Double): Double {
        val m = meter ?: return most
        if (m.clipped > 0.005f || m.highlight <= 0f) return most
        val need = ln(m.highlight / 0.8) / ln(2.0) + 0.3
        return need.coerceIn(0.3, most)
    }

    private var flashDock: org.photoall.film.ui.FlashDock? = null
    private var flashAnchor = android.graphics.PointF() // the flash button's centre, on the picture
    private val closeFlashSoon = Runnable { closeFlashModes() }
    private val flashBack = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = closeFlashModes()
    }

    /**
     * The flash modes on a strip of frosted glass that grows out of the flash button onto
     * the viewfinder's nearest edge (the top in portrait, the left side in landscape). Where
     * the readout, the histogram or a control already sits on that edge, the strip moves
     * further in to clear it. A choice slides the accent plate there and the strip folds
     * back into the button; a tap on the picture, back, or a few idle seconds fold it too.
     */
    /**
     * The studio: the tools that are more than the camera (the light table, the film shelf), the
     * Photo All series and who made it. New features come in here too.
     */
    private fun showStudio() {
        coach?.event("tools")
        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: ""
        val panel = org.photoall.film.ui.StudioPanel.build(this, version,
            onPresets = { studioSheet?.dismiss(); showPresets() },
            onEngine = { studioSheet?.dismiss(); tuneBench.launch(Intent(this, org.photoall.film.gallery.TuneActivity::class.java)) },
            onShutterSound = { studioSheet?.dismiss(); showShutterSounds() },
            onFocal = { studioSheet?.dismiss(); showFocalLengths() },
            onLightbox = { startActivity(Intent(this, org.photoall.film.gallery.LightboxActivity::class.java)) },
            onShelf = { startActivity(Intent(this, org.photoall.film.ui.ShelfActivity::class.java)) },
            open = { url -> runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) } })
        studioSheet = org.photoall.film.ui.Sheet(this, "工具", android.widget.ScrollView(this).apply { addView(panel) }, fixedHeight = 0.82f)
        studioSheet?.show()
    }
    private var studioSheet: org.photoall.film.ui.Sheet? = null

    /**
     * 调参台: opened from the tools; asked from there for a RAW of the main camera, the next
     * RAW shot is copied for it and the bench opens again on it (the shot is kept as usual).
     */
    @Volatile private var tuneShot = false
    private val tuneBench = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode != org.photoall.film.gallery.TuneActivity.RESULT_SHOOT) return@registerForActivityResult
        if (!rawCapture) {
            android.widget.Toast.makeText(this, "调参台要用 RAW：先在设置里打开「RAW（DNG）拍摄」，或从相册选一张", android.widget.Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }
        tuneShot = true
        android.widget.Toast.makeText(this, "拍一张 RAW，拍完自动回到调参台", android.widget.Toast.LENGTH_LONG).show()
    }

    /** Worker thread: a copy of [dng] for the bench, which then opens on it. */
    private fun handTuneShot(save: (File) -> Unit) {
        if (!tuneShot) return
        tuneShot = false
        runCatching {
            val file = File(cacheDir, "tune_source.dng")
            save(file)
            main.post {
                tuneBench.launch(Intent(this, org.photoall.film.gallery.TuneActivity::class.java)
                    .putExtra(org.photoall.film.gallery.TuneActivity.EXTRA_DNG, file.path))
            }
        }.onFailure { org.photoall.film.CrashReport.note(this, "调参台取 RAW 失败", it) }
    }

    /** A preset in a line: of the parts it holds, film, paper, LUT and the exposure. */
    private fun presetSummary(v: Map<String, Float>): String {
        fun value(key: String) = v[key] ?: store[key]
        fun on(key: String) = value(key) >= 0.5f
        fun idx(key: String, size: Int) = value(key).toInt().coerceIn(0, maxOf(0, size - 1))
        val parts = mutableListOf<String>()
        if ("film" in v || Settings.FILM_ON in v)
            parts += if (on(Settings.FILM_ON)) CanisterView.displayName(FilmEngine.filmStocks[idx("film", FilmEngine.filmStocks.size)]) else "直出"
        if ("paper" in v || Settings.PRINT_ON in v)
            parts += if (on(Settings.PRINT_ON)) paperName(FilmEngine.papers[idx("paper", FilmEngine.papers.size)]) else "直接扫描"
        if (Settings.LUT in v || Settings.LUT_ON in v) {
            val lut = idx(Settings.LUT, LutLibrary.count)
            parts += if (on(Settings.LUT_ON) && lut != 0) LutLibrary.name(lut) + " " + (value(Settings.LUT_STRENGTH) * 100).roundToInt() + "%" else "无 LUT"
        }
        if (Settings.MANUAL in v)
            parts += if (on(Settings.MANUAL)) "手动 ISO ${Settings.iso(value(Settings.ISO))} · ${Settings.shutterLabel(value(Settings.SHUTTER))}" else "自动曝光"
        return parts.joinToString(" · ").ifEmpty { Presets.Part.values().filter { p -> v.keys.any { Presets.partOf(it) == p } }.joinToString("、") { it.label } }
    }

    /**
     * Long press on the tools capsule: the presets float up beside it; without lifting the
     * finger, slide onto one and let go to put it on (or onto 「管理预设」 to open the page).
     * Let go anywhere else and nothing changes. A plain tap still opens the tools.
     */
    private val presetPeekTouch = object : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var peek: FrameLayout? = null
        private var rows: List<Pair<View, () -> Unit>> = emptyList()
        private var hovered: View? = null
        private var longPressed = false
        private val slop by lazy { android.view.ViewConfiguration.get(this@CameraActivity).scaledTouchSlop }
        private var anchor: View? = null
        private val longPress = Runnable { anchor?.let { open(it) } }

        @android.annotation.SuppressLint("ClickableViewAccessibility")
        override fun onTouch(v: View, e: android.view.MotionEvent): Boolean {
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; longPressed = false; anchor = v
                    v.isPressed = true
                    main.postDelayed(longPress, android.view.ViewConfiguration.getLongPressTimeout().toLong())
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (longPressed) hover(e.rawX, e.rawY)
                    else if (Math.hypot((e.rawX - downX).toDouble(), (e.rawY - downY).toDouble()) > slop * 2) {
                        // a drag that is not a long press: no tap either, as before
                        main.removeCallbacks(longPress); v.isPressed = false
                    }
                }
                android.view.MotionEvent.ACTION_UP -> {
                    main.removeCallbacks(longPress)
                    val wasPressed = v.isPressed
                    v.isPressed = false
                    if (longPressed) {
                        val pick = rows.firstOrNull { it.first === hovered }?.second
                        close()
                        pick?.invoke()
                    } else if (wasPressed) v.performClick()
                }
                android.view.MotionEvent.ACTION_CANCEL -> { main.removeCallbacks(longPress); v.isPressed = false; close() }
            }
            return true
        }

        private fun open(v: View) {
            if (isFinishing || !v.isAttachedToWindow) return
            longPressed = true
            v.isPressed = false
            v.parent?.requestDisallowInterceptTouchEvent(true)
            haptics.play(Haptics.Event.LOCKED)
            coach?.event("tools")
            val root = window.decorView as? FrameLayout ?: return
            val presets = Presets.list(this@CameraActivity).take(6)
            val card = LinearLayout(this@CameraActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(6), dp(6), dp(6), dp(6))
                background = Style.surface(this@CameraActivity, fill = Style.SURFACE, radiusDp = 18f, stroke = Style.HAIRLINE)
                elevation = dp(10).toFloat()
            }
            card.addView(TextView(this@CameraActivity).apply {
                text = if (presets.isEmpty()) "还没有预设" else "滑到预设上松开即换上"
                textSize = 11f; setTextColor(Style.TEXT_3)
                setPadding(dp(12), dp(4), dp(12), dp(6))
            })
            val made = mutableListOf<Pair<View, () -> Unit>>()
            fun row(title: String, detail: String?, accent: Boolean, swatch: Map<String, Float>? = null, action: () -> Unit) {
                val r = LinearLayout(this@CameraActivity).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(48)
                    setPadding(dp(10), dp(7), dp(12), dp(7))
                    if (swatch != null) addView(PresetSwatch(presetStock(swatch)), LinearLayout.LayoutParams(dp(22), dp(30)).apply { marginEnd = dp(10) })
                }
                val texts = LinearLayout(this@CameraActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(TextView(this@CameraActivity).apply {
                        text = title; textSize = 15f; typeface = Style.medium
                        setTextColor(if (accent) Style.ACCENT else Style.TEXT)
                        maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                    })
                    detail?.let { d -> addView(TextView(this@CameraActivity).apply {
                        text = d; textSize = 11f; setTextColor(Style.TEXT_2)
                        maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                    }) }
                }
                r.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
                card.addView(r, LinearLayout.LayoutParams(-1, -2))
                made += r to action
            }
            for (preset in presets) row(preset.name, presetSummary(preset.values), false, preset.values) {
                val changed = Presets.apply(preset, store)
                haptics.play(Haptics.Event.SEGMENT)
                status.text = if (changed == 0) "已经是预设「${preset.name}」" else "已换上预设「${preset.name}」"
            }
            row(if (presets.isEmpty()) "存当前设置为预设…" else "管理预设…", null, true) { showPresets() }
            rows = made
            hovered = null
            val layer = FrameLayout(this@CameraActivity)
            val w = minOf(dp(260), root.width - dp(24))
            layer.addView(card, FrameLayout.LayoutParams(w, -2))
            root.addView(layer, FrameLayout.LayoutParams(-1, -1))
            peek = layer
            // beside the capsule: below it when there is room, else above; kept on screen
            val at = IntArray(2); v.getLocationInWindow(at)
            card.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(root.height, View.MeasureSpec.AT_MOST))
            val h = card.measuredHeight
            val below = at[1] + v.height + dp(8)
            val y = if (below + h <= root.height - dp(12)) below else (at[1] - h - dp(8)).coerceAtLeast(dp(12))
            val x = at[0].coerceIn(dp(12), maxOf(dp(12), root.width - w - dp(12)))
            card.x = x.toFloat(); card.y = y.toFloat()
            card.pivotX = (at[0] + v.width / 2f - x).coerceIn(0f, w.toFloat())
            card.pivotY = if (y >= below) 0f else h.toFloat()
            card.alpha = 0f; card.scaleX = 0.92f; card.scaleY = 0.92f
            card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(150)
                .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        }

        private fun hover(x: Float, y: Float) {
            val at = IntArray(2)
            val over = rows.firstOrNull { (r, _) ->
                r.getLocationOnScreen(at)
                x >= at[0] && x < at[0] + r.width && y >= at[1] && y < at[1] + r.height
            }?.first
            if (over === hovered) return
            hovered?.background = null
            hovered = over
            over?.background = Style.surface(this@CameraActivity, fill = Style.SURFACE_2, radiusDp = 12f)
            if (over != null) haptics.play(Haptics.Event.TICK)
        }

        private fun close() {
            val layer = peek ?: return
            peek = null; rows = emptyList(); hovered = null; longPressed = false
            layer.animate().alpha(0f).setDuration(120).withEndAction { (layer.parent as? android.view.ViewGroup)?.removeView(layer) }.start()
        }
    }

    /** A film's label as a small swatch (its box colours and ISO); a plain one without film. */
    private inner class PresetSwatch(stock: String?) : View(this@CameraActivity) {
        private val look = stock?.let { org.photoall.film.ui.FilmLabel.of(it) }
        private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val r = android.graphics.RectF()
        override fun onDraw(c: android.graphics.Canvas) {
            val d = resources.displayMetrics.density
            r.set(0f, 0f, width.toFloat(), height.toFloat())
            val rad = 7 * d
            if (look == null) {
                p.color = Style.SURFACE_2; c.drawRoundRect(r, rad, rad, p)
                p.color = Style.TEXT_3; p.strokeWidth = 1.5f * d
                c.drawLine(width * 0.32f, height / 2f, width * 0.68f, height / 2f, p)
                return
            }
            p.color = look.base; c.drawRoundRect(r, rad, rad, p)
            c.save(); val clip = android.graphics.Path().apply { addRoundRect(r, rad, rad, android.graphics.Path.Direction.CW) }; c.clipPath(clip)
            p.color = look.band; c.drawRect(0f, height * 0.56f, width.toFloat(), height * 0.80f, p)
            c.restore()
            p.color = look.ink; p.textAlign = android.graphics.Paint.Align.CENTER
            p.typeface = android.graphics.Typeface.create("sans-serif-condensed", android.graphics.Typeface.BOLD)
            p.textSize = 11 * d
            c.drawText(look.iso.ifEmpty { "·" }, width / 2f, height * 0.44f, p)
        }
    }

    /** The film a preset (or the settings now) shows on its swatch: null for none or 直出. */
    private fun presetStock(v: Map<String, Float>?): String? {
        fun value(key: String) = v?.get(key) ?: store[key]
        if (v != null && "film" !in v && Settings.FILM_ON !in v) return null
        if (value(Settings.FILM_ON) < 0.5f) return null
        return FilmEngine.filmStocks[value("film").toInt().coerceIn(0, FilmEngine.filmStocks.lastIndex)]
    }

    /**
     * Presets, on one page: the settings now with a name field and 保存 (keeping film, paper
     * and LUT unless 「保存内容」 says more, on a second level); below, the presets — tap to put one
     * on, 「⋯」 for rename, overwrite and delete in place. The picture behind is not dimmed, and
     * the page is as tall as what it holds.
     */
    // ===== X17U: editing a preset with the camera's own controls =================================

    private var editingPreset = -1
    private var editingBefore: Map<String, Float>? = null
    private var editBar: LinearLayout? = null

    /**
     * Puts preset [index] on, and the camera screen becomes its editor: the film card, the paper,
     * the LUT, the 调参台 change it as usual; 保存 writes the preset's parts back from the settings,
     * 取消 puts back what was on before.
     */
    private fun editPreset(index: Int) {
        val preset = Presets.list(this).getOrNull(index) ?: return
        editingBefore = Presets.capture(store)
        editingPreset = index
        Presets.apply(preset, store)
        updateLabels()
        haptics.play(Haptics.Event.SEGMENT)
        val bar = editBar ?: LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(6), dp(6), dp(6))
            background = Style.surface(this@CameraActivity, fill = Style.SURFACE, radiusDp = 18f, stroke = Style.ACCENT)
            elevation = dp(6).toFloat()
            viewfinderFrame.addView(this, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(64) })
            editBar = this
        }
        bar.removeAllViews()
        bar.addView(TextView(this).apply {
            text = "编辑预设「${preset.name}」"; textSize = 13f; setTextColor(Style.TEXT); typeface = Style.medium
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(10) })
        fun button(t: String, filled: Boolean, go: () -> Unit) = TextView(this).apply {
            text = t; textSize = 13f; typeface = Style.medium; gravity = Gravity.CENTER
            setTextColor(if (filled) Style.BG else Style.TEXT)
            setPadding(dp(14), 0, dp(14), 0)
            background = Style.surface(this@CameraActivity, fill = if (filled) Style.ACCENT else Style.SURFACE_2, radiusDp = 14f)
            Style.pressable(this)
            setOnClickListener { go() }
        }
        bar.addView(button("取消", false) { endEditPreset(save = false) }, LinearLayout.LayoutParams(-2, dp(34)).apply { marginEnd = dp(6) })
        bar.addView(button("保存", true) { endEditPreset(save = true) }, LinearLayout.LayoutParams(-2, dp(34)))
        bar.visibility = View.VISIBLE
        android.widget.Toast.makeText(this, "用胶卷卡片、相纸、LUT 与调参台调整，好了点「保存」", android.widget.Toast.LENGTH_LONG).show()
    }

    private fun endEditPreset(save: Boolean) {
        val index = editingPreset
        val name = Presets.list(this).getOrNull(index)?.name
        if (save && index >= 0) {
            Presets.update(this, index, store)
            haptics.play(Haptics.Event.LOCKED)
            status.text = "预设「$name」已保存"
        } else {
            editingBefore?.let { before -> for ((k, v) in before) if (store[k] != v) store[k] = v }
            status.text = "已取消编辑"
            updateLabels()
        }
        editingPreset = -1; editingBefore = null
        editBar?.visibility = View.GONE
    }

    private fun showPresets() {
        Presets.normalize(this) // X17U: the shown first, the hidden after
        val defaultParts = setOf(Presets.Part.FILM, Presets.Part.PAPER, Presets.Part.LUT)
        val chosen = defaultParts.toMutableSet()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, dp(8)) }
        var sheet: org.photoall.film.ui.Sheet? = null
        var opened = -1 // the preset whose actions are showing
        var renaming = -1
        var confirmDelete = -1
        var page = 0 // 0 the presets, 1 what a new preset keeps
        var draftName: String? = null

        fun label(text: String, size: Float, color: Int, medium: Boolean = false) = TextView(this).apply {
            this.text = text; textSize = size; setTextColor(color); if (medium) typeface = Style.medium
        }
        fun pill(text: String, filled: Boolean, onClick: () -> Unit) = TextView(this).apply {
            this.text = text; textSize = 13f; typeface = Style.medium; gravity = Gravity.CENTER
            setTextColor(if (filled) Style.BG else Style.TEXT)
            setPadding(dp(14), 0, dp(14), 0)
            background = Style.surface(this@CameraActivity, fill = if (filled) Style.ACCENT else Style.SURFACE_2, radiusDp = 12f)
            Style.pressable(this)
            setOnClickListener { onClick() }
        }
        fun field(start: String) = android.widget.EditText(this).apply {
            setText(start); setSelection(start.length)
            isSingleLine = true; textSize = 15f
            setTextColor(Style.TEXT); setHintTextColor(Style.TEXT_3)
            hint = "预设名称"
            setPadding(dp(12), 0, dp(12), 0)
            background = Style.surface(this@CameraActivity, fill = Style.BG, radiusDp = 12f)
            filters = arrayOf(android.text.InputFilter.LengthFilter(24))
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
        }
        fun partsText(parts: Set<Presets.Part>) = Presets.Part.values().filter { it in parts }.joinToString(" · ") { it.label }

        lateinit var render: () -> Unit
        fun freeName(base: String): String {
            val names = Presets.list(this).map { it.name }.toSet()
            if (base !in names) return base
            var n = 2
            while ("$base $n" in names) n++
            return "$base $n"
        }

        fun mainPage() {
            // the settings now, and saving them
            val now = Presets.capture(store, chosen)
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(14), dp(14), dp(12))
                background = Style.surface(this@CameraActivity, fill = Style.SURFACE, radiusDp = 16f, stroke = Style.HAIRLINE)
            }
            card.addView(LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(PresetSwatch(presetStock(null)), LinearLayout.LayoutParams(dp(30), dp(40)))
                addView(LinearLayout(this@CameraActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), 0, 0, 0)
                    addView(label("当前设置", 11f, Style.TEXT_3))
                    addView(label(presetSummary(now), 14f, Style.TEXT, medium = true).apply {
                        maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, dp(2), 0, 0)
                    })
                }, LinearLayout.LayoutParams(0, -2, 1f))
            })
            val name = field(draftName ?: freeName(presetSummary(now).substringBefore(" · ").ifEmpty { "预设" }))
            name.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(e: android.text.Editable?) { draftName = e?.toString() }
            })
            fun save() {
                val n = name.text.toString().trim().ifEmpty { freeName("预设") }
                Presets.add(this, n, store, chosen)
                haptics.play(Haptics.Event.LOCKED)
                status.text = "已存为预设「$n」"
                draftName = null
                (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(name.windowToken, 0)
                render()
            }
            name.setOnEditorActionListener { _, _, _ -> save(); true }
            card.addView(LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(name, LinearLayout.LayoutParams(0, dp(44), 1f))
                addView(pill("保存", true) { save() }, LinearLayout.LayoutParams(-2, dp(44)).apply { marginStart = dp(8) })
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
            card.addView(LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(10), 0, 0)
                addView(label("保存内容", 12f, Style.TEXT_3))
                addView(label(partsText(chosen), 12f, Style.TEXT_2).apply {
                    maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(dp(8), 0, dp(8), 0)
                }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(label("更改 ›", 12f, Style.ACCENT, medium = true))
                Style.pressable(this)
                setOnClickListener { page = 1; render() }
            })
            root.addView(card, LinearLayout.LayoutParams(-1, -2))

            // the presets
            val presets = Presets.list(this)
            if (presets.isEmpty()) return
            root.addView(label("已存的预设 · ${presets.size}（按住 ≡ 拖动排序；◉ 显示在左右滑动里，○ 不显示）", 12f, Style.TEXT_3).apply { setPadding(dp(4), dp(18), 0, dp(8)) })
            // X17U: a row dragged by its handle to a new place
            val rows = ArrayList<View>()
            var dragFrom = -1
            var dragDownY = 0f
            var dragLastY = 0f
            var dragScroll0 = 0
            var edge = 0 // -1 scrolling up, 1 down, 0 still
            fun scroller(): android.widget.ScrollView? = generateSequence(root.parent) { it.parent }.firstOrNull { it is android.widget.ScrollView } as? android.widget.ScrollView
            fun follow() { // the dragged row under the finger, the sheet's scroll counted in
                val r = rows.getOrNull(dragFrom) ?: return
                r.translationY = dragLastY - dragDownY + ((scroller()?.scrollY ?: 0) - dragScroll0)
            }
            lateinit var autoScroll: Runnable
            autoScroll = Runnable {
                val sv = scroller()
                if (dragFrom < 0 || edge == 0 || sv == null) return@Runnable
                sv.scrollBy(0, edge * dp(14))
                follow()
                root.postDelayed(autoScroll, 16)
            }
            for ((i, preset) in presets.withIndex()) {
                val current = Presets.matches(preset, store)
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = Style.surface(this@CameraActivity, fill = Style.SURFACE, radiusDp = 14f, stroke = if (current) Style.ACCENT else Style.HAIRLINE)
                    alpha = if (preset.hidden) 0.5f else 1f
                }
                rows += row
                val head = LinearLayout(this).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(2), dp(10), dp(4), dp(10))
                    addView(label("≡", 20f, Style.TEXT_3).apply {
                        gravity = Gravity.CENTER
                        contentDescription = "按住拖动排序"
                        setOnTouchListener { v, e ->
                            when (e.actionMasked) {
                                android.view.MotionEvent.ACTION_DOWN -> {
                                    dragFrom = i; dragDownY = e.rawY; dragLastY = e.rawY; dragScroll0 = scroller()?.scrollY ?: 0; edge = 0
                                    v.parent?.requestDisallowInterceptTouchEvent(true)
                                    row.elevation = dp(8).toFloat(); row.alpha = 0.9f
                                    haptics.play(Haptics.Event.SEGMENT)
                                }
                                android.view.MotionEvent.ACTION_MOVE -> if (dragFrom == i) {
                                    dragLastY = e.rawY
                                    follow()
                                    // near the sheet's top or bottom edge: the list scrolls along
                                    val sv = scroller()
                                    if (sv != null) {
                                        val at = IntArray(2).also { sv.getLocationOnScreen(it) }[1]
                                        val band = dp(72)
                                        val want = when { e.rawY < at + band -> -1; e.rawY > at + sv.height - band -> 1; else -> 0 }
                                        if (want != edge) { edge = want; root.removeCallbacks(autoScroll); if (edge != 0) root.post(autoScroll) }
                                    }
                                }
                                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> if (dragFrom == i) {
                                    edge = 0; root.removeCallbacks(autoScroll)
                                    val centre = row.top + row.height / 2f + row.translationY
                                    var to = 0
                                    for ((k, r) in rows.withIndex()) if (k != i && r.top + r.height / 2f < centre) to++
                                    dragFrom = -1
                                    if (to != i) { Presets.move(this@CameraActivity, i, to); haptics.play(Haptics.Event.LOCKED) }
                                    opened = -1
                                    render()
                                }
                            }
                            true
                        }
                    }, LinearLayout.LayoutParams(dp(34), dp(44)))
                    addView(PresetSwatch(presetStock(preset.values)), LinearLayout.LayoutParams(dp(26), dp(36)))
                    val texts = LinearLayout(this@CameraActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(12), 0, dp(4), 0)
                    }
                    if (renaming == i) {
                        val edit = field(preset.name)
                        fun done() {
                            Presets.rename(this@CameraActivity, i, edit.text.toString().trim().ifEmpty { preset.name })
                            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(edit.windowToken, 0)
                            renaming = -1; opened = -1; render()
                        }
                        edit.setOnEditorActionListener { _, _, _ -> done(); true }
                        texts.addView(LinearLayout(this@CameraActivity).apply {
                            gravity = Gravity.CENTER_VERTICAL
                            addView(edit, LinearLayout.LayoutParams(0, dp(40), 1f))
                            addView(pill("完成", true) { done() }, LinearLayout.LayoutParams(-2, dp(40)).apply { marginStart = dp(6) })
                        })
                        edit.post { edit.requestFocus() }
                    } else {
                        texts.addView(LinearLayout(this@CameraActivity).apply {
                            gravity = Gravity.CENTER_VERTICAL
                            addView(label(preset.name, 15f, Style.TEXT, medium = true).apply {
                                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                            }, LinearLayout.LayoutParams(0, -2, 1f))
                            if (current) addView(label("当前", 11f, Style.ACCENT, medium = true).apply { setPadding(dp(6), 0, 0, 0) })
                        })
                        texts.addView(label(presetSummary(preset.values), 12f, Style.TEXT_2).apply {
                            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, dp(2), 0, 0)
                        })
                        if (preset.parts != defaultParts) texts.addView(label("含 " + partsText(preset.parts), 11f, Style.TEXT_3).apply {
                            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, dp(1), 0, 0)
                        })
                    }
                    addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
                    // X17U: in the swipe or left out
                    if (renaming != i && preset.isLook) addView(label(if (preset.hidden) "○" else "◉", 18f, if (preset.hidden) Style.TEXT_3 else Style.ACCENT).apply {
                        gravity = Gravity.CENTER
                        contentDescription = if (preset.hidden) "不在左右滑动里：点按显示" else "在左右滑动里：点按隐藏"
                        Style.pressable(this)
                        setOnClickListener { Presets.setHidden(this@CameraActivity, i, !preset.hidden); haptics.play(Haptics.Event.TICK); render() }
                    }, LinearLayout.LayoutParams(dp(40), dp(44)))
                    if (renaming != i) addView(label("⋯", 20f, if (opened == i) Style.ACCENT else Style.TEXT_2).apply {
                        gravity = Gravity.CENTER
                        contentDescription = "更多操作"
                        Style.pressable(this)
                        setOnClickListener { opened = if (opened == i) -1 else i; confirmDelete = -1; render() }
                    }, LinearLayout.LayoutParams(dp(44), dp(44)))
                    if (renaming != i) {
                        Style.pressable(this)
                        setOnClickListener {
                            val changed = Presets.apply(preset, store)
                            haptics.play(Haptics.Event.SEGMENT)
                            status.text = if (changed == 0) "已经是预设「${preset.name}」" else "已换上预设「${preset.name}」"
                            sheet?.dismiss()
                            studioSheet?.dismiss()
                        }
                    }
                }
                row.addView(head)
                if (opened == i && renaming != i) row.addView(LinearLayout(this).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), 0, dp(12), dp(12))
                    addView(pill("编辑", true) { sheet?.dismiss(); studioSheet?.dismiss(); editPreset(i) }, LinearLayout.LayoutParams(0, dp(38), 0.9f).apply { marginEnd = dp(6) })
                    addView(pill("重命名", false) { renaming = i; render() }, LinearLayout.LayoutParams(0, dp(38), 1f))
                    addView(pill("用当前覆盖", false) {
                        Presets.update(this@CameraActivity, i, store)
                        haptics.play(Haptics.Event.LOCKED)
                        status.text = "预设「${preset.name}」已更新"
                        opened = -1; render()
                    }, LinearLayout.LayoutParams(0, dp(38), 1.3f).apply { marginStart = dp(6) })
                    addView(pill(if (confirmDelete == i) "确定删除" else "删除", confirmDelete == i) {
                        if (confirmDelete == i) {
                            Presets.delete(this@CameraActivity, i)
                            haptics.play(Haptics.Event.LOCKED)
                            opened = -1; confirmDelete = -1
                        } else confirmDelete = i
                        render()
                    }, LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginStart = dp(6) })
                })
                root.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            }
        }

        fun partsPage() {
            root.addView(LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(label("‹ 返回", 14f, Style.ACCENT, medium = true).apply {
                    setPadding(dp(4), dp(8), dp(12), dp(8))
                    Style.pressable(this)
                    setOnClickListener { page = 0; render() }
                })
                addView(View(this@CameraActivity), LinearLayout.LayoutParams(0, 1, 1f))
                addView(label("恢复默认", 13f, Style.TEXT_2).apply {
                    setPadding(dp(12), dp(8), dp(4), dp(8))
                    Style.pressable(this)
                    setOnClickListener { chosen.clear(); chosen += defaultParts; render() }
                })
            })
            root.addView(label("新预设保存哪些", 16f, Style.TEXT, medium = true).apply { setPadding(dp(4), dp(6), 0, dp(2)) })
            root.addView(label("默认只存胶片、相纸与 LUT；套用预设时只改它存了的部分。", 12f, Style.TEXT_3).apply { setPadding(dp(4), 0, 0, dp(10)) })
            val what = mapOf(
                Presets.Part.FILM to "胶卷与胶片模拟开关",
                Presets.Part.PAPER to "相纸与印放开关",
                Presets.Part.LUT to "LUT、开关与强度",
                Presets.Part.DEVELOP to "胶片与相纸曝光、反差、颗粒、光晕、滤色等全部冲洗参数",
                Presets.Part.EXPOSURE to "自动 / 手动、ISO、快门、白平衡、测光、胶片测光、闪光强度",
                Presets.Part.DENOISE to "RAW 降噪与彩色降噪",
                Presets.Part.FRAME to "边框样式、片边文字与日期印",
            )
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(2), dp(10), dp(2))
                background = Style.surface(this@CameraActivity, fill = Style.SURFACE, radiusDp = 16f, stroke = Style.HAIRLINE)
            }
            for ((k, part) in Presets.Part.values().withIndex()) {
                if (k > 0) box.addView(Style.hairline(this), LinearLayout.LayoutParams(-1, 1))
                box.addView(LinearLayout(this).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(56)
                    addView(LinearLayout(this@CameraActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(0, dp(8), dp(8), dp(8))
                        addView(label(part.label, 15f, Style.TEXT))
                        addView(label(what[part] ?: "", 11f, Style.TEXT_3).apply { setPadding(0, dp(1), 0, 0) })
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(android.widget.Switch(this@CameraActivity).apply {
                        Style.switch(this)
                        isChecked = part in chosen
                        setOnCheckedChangeListener { _, on ->
                            if (on) chosen += part
                            else if (chosen.size > 1) chosen -= part
                            else { isChecked = true; status.text = "至少保存一项" }
                        }
                    })
                })
            }
            root.addView(box, LinearLayout.LayoutParams(-1, -2))
        }

        render = {
            root.removeAllViews()
            if (page == 0) mainPage() else partsPage()
        }
        render()
        sheet = org.photoall.film.ui.Sheet(this, "预设", root, dimmed = false)
        sheet?.show()
    }

    private fun showFlashModes(anchor: View) {
        if (flashDock != null) { closeFlashModes(); return }
        if (exposure?.hasFlash != true) {
            status.text = "这个镜头没有闪光灯"
            haptics.play(Haptics.Event.ERROR)
            return
        }
        val frame = viewfinderFrame
        if (frame.width == 0) return
        // the button's centre in the picture's coordinates, and which edge it is beyond
        val a = IntArray(2).also { anchor.getLocationInWindow(it) }
        val f = IntArray(2).also { frame.getLocationInWindow(it) }
        val ax = a[0] + anchor.width / 2f - f[0]
        val ay = a[1] + anchor.height / 2f - f[1]
        flashAnchor.set(ax, ay)
        val w = frame.width.toFloat()
        val h = frame.height.toFloat()
        val beyond = mapOf('T' to -ay, 'B' to ay - h, 'L' to -ax, 'R' to ax - w)
        val edge = beyond.maxByOrNull { it.value }!!.let { if (it.value > 0f) it.key else
            listOf('T' to ay, 'B' to h - ay, 'L' to ax, 'R' to w - ax).minByOrNull { p -> p.second }!!.first }
        val vertical = edge == 'L' || edge == 'R'
        val dock = org.photoall.film.ui.FlashDock(this, vertical).apply {
            setModes(Settings.flashModes, flashMode()) { i -> i != Settings.FLASH_OVERPOWER || rawCapture }
            onBlocked = { status.text = "压光需要先在参数里开启 RAW"; haptics.play(Haptics.Event.ERROR) }
            onPick = { i ->
                store[Settings.FLASH] = i.toFloat()
                haptics.play(Haptics.Event.SEGMENT)
                main.removeCallbacks(closeFlashSoon)
                main.postDelayed(closeFlashSoon, 380) // let the plate land first
            }
        }
        dock.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val dw = dock.measuredWidth.toFloat()
        val dh = dock.measuredHeight.toFloat()
        val margin = dp(10).toFloat()
        // along the edge: level with the button, kept inside the picture
        var x = when (edge) { 'L' -> margin; 'R' -> w - dw - margin; else -> (ax - dw / 2).coerceIn(margin, w - dw - margin) }
        var y = when (edge) { 'T' -> margin; 'B' -> h - dh - margin; else -> (ay - dh / 2).coerceIn(margin, h - dh - margin) }
        // The strip always lies against the edge. Along it, it takes the nearest place to the
        // button that touches nothing on the picture (the readout, the histogram, the
        // controls; not the passing rotate offer). With no such place it stays level with the
        // button, and the readout or histogram under it fades out while it is open.
        val readout = overlay.readoutRect()
        val hist = overlay.histogramRect()
        val taken = mutableListOf<android.graphics.RectF>().apply {
            if (!readout.isEmpty) add(readout)
            if (!hist.isEmpty) add(hist)
        }
        for (i in 0 until frame.childCount) {
            val c = frame.getChildAt(i)
            if (c === viewfinder || c === curtain || c === overlay || c === rotateButton || c.visibility != View.VISIBLE || c.width == 0) continue
            taken += android.graphics.RectF(c.left + c.translationX, c.top + c.translationY,
                c.right + c.translationX, c.bottom + c.translationY)
        }
        fun clear(px: Float, py: Float) = taken.none { android.graphics.RectF.intersects(it, android.graphics.RectF(px, py, px + dw, py + dh)) }
        val along = if (vertical) y else x
        val lo = margin
        val hi = (if (vertical) h - dh else w - dw) - margin
        val step = dp(4).toFloat()
        var found: Float? = null
        var d = 0f
        while (found == null && (along - d >= lo || along + d <= hi)) {
            for (p in floatArrayOf(along - d, along + d)) {
                if (p < lo || p > hi) continue
                if (if (vertical) clear(x, p) else clear(p, y)) { found = p; break }
            }
            d += step
        }
        if (found != null) { if (vertical) y = found!! else x = found!! }
        val box = android.graphics.RectF(x, y, x + dw, y + dh)
        val coverReadout = !readout.isEmpty && android.graphics.RectF.intersects(readout, box)
        val coverHist = !hist.isEmpty && android.graphics.RectF.intersects(hist, box)
        android.animation.ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 200
            addUpdateListener {
                val a = it.animatedValue as Float
                if (coverReadout) overlay.readoutAlpha = a
                if (coverHist) overlay.histogramAlpha = a
            }
            if (coverReadout || coverHist) start()
        }
        x = x.coerceIn(0f, maxOf(0f, w - dw))
        y = y.coerceIn(0f, maxOf(0f, h - dh))
        frame.addView(dock, FrameLayout.LayoutParams(-2, -2))
        dock.x = x
        dock.y = y
        flashDock = dock
        flashBack.isEnabled = true
        // frosted glass: a blurred still of the picture under it
        dock.frostSize.set(w, h)
        dock.frostOrigin.set(x, y)
        val vw = viewfinder.width
        val vh = viewfinder.height
        if (vw > 0 && vh > 0) runCatching {
            val still = android.graphics.Bitmap.createBitmap(maxOf(1, vw / 4), maxOf(1, vh / 4), android.graphics.Bitmap.Config.ARGB_8888)
            android.view.PixelCopy.request(viewfinder, still, { result ->
                if (result == android.view.PixelCopy.SUCCESS && flashDock === dock) dock.frost = frosted(still)
            }, main)
        }
        // it grows out of the button: from a small blot at the button's centre to its place
        dock.pivotX = (ax - x).coerceIn(0f, dw)
        dock.pivotY = (ay - y).coerceIn(0f, dh)
        dock.alpha = 0f
        dock.scaleX = if (vertical) 0.5f else 0.2f
        dock.scaleY = if (vertical) 0.2f else 0.5f
        dock.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(340)
            .setInterpolator(android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1.12f)).start()
        dock.stagger(fromStart = if (vertical) ay < y + dh / 2 else ax < x + dw / 2)
        haptics.play(Haptics.Event.SEGMENT)
        main.removeCallbacks(closeFlashSoon)
        main.postDelayed(closeFlashSoon, 5000)
        coach?.event("flash_open")
    }

    /** The strip folds back into the flash button and goes. */
    private fun closeFlashModes() {
        val dock = flashDock ?: return
        coach?.event("flash_close")
        val fromReadout = overlay.readoutAlpha
        val fromHist = overlay.histogramAlpha
        if (fromReadout < 1f || fromHist < 1f) android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 260
            startDelay = 80
            addUpdateListener {
                val k = it.animatedValue as Float
                overlay.readoutAlpha = fromReadout + (1f - fromReadout) * k
                overlay.histogramAlpha = fromHist + (1f - fromHist) * k
            }
            start()
        }
        flashDock = null
        flashBack.isEnabled = false
        main.removeCallbacks(closeFlashSoon)
        dock.isEnabled = false
        dock.animate().cancel()
        dock.animate().alpha(0f).scaleX(if (dock.width > dock.height) 0.2f else 0.5f)
            .scaleY(if (dock.width > dock.height) 0.5f else 0.2f).setDuration(200)
            .setInterpolator(android.view.animation.AccelerateInterpolator(1.4f))
            .withEndAction { (dock.parent as? android.view.ViewGroup)?.removeView(dock) }.start()
    }

    /** The flash mode in use: 0 off; a lens with a flash; the mixed mode (overpower) needs RAW. */
    private fun flashMode(): Int {
        if (exposure?.hasFlash != true) return 0
        val mode = store[Settings.FLASH].toInt().coerceIn(0, Settings.flashModes.lastIndex)
        return if (mode == Settings.FLASH_OVERPOWER && !rawCapture) 0 else mode
    }

    private fun engine() = checkNotNull(engine) { "引擎未就绪" }

    /** The phone, the lens in use and its sensor, into a photo's record. */
    private fun recordCamera(log: ShotLog, focal35: Int?) {
        val sec = "相机与镜头"
        log.put(sec, "手机", "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}（${android.os.Build.DEVICE}）")
        log.put(sec, "Android", "${android.os.Build.VERSION.RELEASE}（API ${android.os.Build.VERSION.SDK_INT}）")
        log.put(sec, "应用版本", runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull())
        // which lens the photo really came from, as far as the camera says: a focal length of
        // another lens may be the main one cropped (a Galaxy at 3x and 10x for apps)
        val active = zsl?.activePhysical ?: exposure?.activePhysical
        log.put(sec, "格式", if (rawCapture) "RAW（主摄）" else if (lensJpeg) "JPEG（主摄 1 倍以外的焦段只拍 JPEG）" else "JPEG")
        active?.let { log.put(sec, "相机报告在用的镜头", it + (lensExpected?.let { e -> if (e == it) "（就是所选镜头）" else "（所选镜头是 $e）" } ?: "")) }
        val expected = lensExpected
        if (lensJpeg && expected != null && active != null && active != expected && toldLens.add("other:$expected"))
            main.post { android.widget.Toast.makeText(this, "这台手机在这个焦段没有切到那颗镜头，拍到的是镜头 $active 的画面（裁切）", android.widget.Toast.LENGTH_LONG).show() }
        val info = camera?.cameraInfo ?: return
        val c = Camera2CameraInfo.from(info)
        fun <T> ch(key: CameraCharacteristics.Key<T>): T? = runCatching { c.getCameraCharacteristic(key) }.getOrNull()
        log.put(sec, "摄像头 ID", c.cameraId)
        log.put(sec, "朝向", when (ch(CameraCharacteristics.LENS_FACING)) { 0 -> "前置"; 1 -> "后置"; 2 -> "外接"; else -> "?" })
        log.put(sec, "镜头按钮", zoomLabel.text)
        log.put(sec, "变焦倍数", info.zoomState.value?.zoomRatio)
        log.put(sec, "焦距（可用）", ch(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.joinToString(" ") { "%.2f mm".format(Locale.US, it) })
        log.put(sec, "等效焦距（当前变焦）", focal35?.let { "$it mm" })
        log.put(sec, "光圈（可用）", ch(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.joinToString(" ") { "f/%.2f".format(Locale.US, it) })
        log.put(sec, "传感器物理尺寸", ch(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.let { "%.2f × %.2f mm".format(Locale.US, it.width, it.height) })
        log.put(sec, "像素阵列 / 有效区域", "${ch(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)} / ${ch(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.flattenToString()}")
        log.put(sec, "传感器白电平", ch(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL))
        log.put(sec, "CFA 排列", when (ch(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)) {
            0 -> "RGGB"; 1 -> "GRBG"; 2 -> "GBRG"; 3 -> "BGGR"; 4 -> "RGB"; 5 -> "单色"; 6 -> "NIR"; else -> "?" })
        log.put(sec, "硬件级别", when (ch(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
            0 -> "LIMITED"; 1 -> "FULL"; 2 -> "LEGACY"; 3 -> "LEVEL_3"; 4 -> "EXTERNAL"; else -> "?" })
        log.put(sec, "最短对焦距离", ch(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)?.let { if (it > 0) "%.2f m".format(Locale.US, 1 / it) else "定焦" })
    }

    /** The film recipe and every setting at the shot. */
    private fun recordRecipe(log: ShotLog, recipe: Map<String, Float>) {
        val sec = "胶片配方"
        val filmOn = recipe["stage film"] != 0f
        log.put(sec, "胶片", if (filmOn) FilmEngine.filmStocks.getOrNull(recipe["film"]?.toInt() ?: -1) else "关（直出）")
        log.put(sec, "相纸", if (recipe["stage print"] != 0f) FilmEngine.papers.getOrNull(recipe["paper"]?.toInt() ?: -1) else "关（直接扫描）")
        log.put(sec, "LUT", "编号 ${(recipe[LUT_KEY] ?: 0f).toInt()}（0 = 无），强度 %.2f".format(Locale.US, recipe[LUT_STRENGTH_KEY] ?: 0f))
        for ((k, v) in recipe) if (k != LUT_KEY && k != LUT_STRENGTH_KEY) log.put("胶片参数（引擎）", k, "%.4g".format(Locale.US, v))
        for (setting in Settings.all) {
            val v = store[setting.key]
            val text = when (setting) {
                is Setting.Toggle -> if (v >= 0.5f) "开" else "关"
                is Setting.Slider -> setting.format.format(Locale.US, v)
                is Setting.Choice -> setting.options.getOrElse(v.toInt()) { "%.0f".format(Locale.US, v) }
            }
            log.put("全部设置", "[${setting.group}] ${setting.label}", text)
        }
    }

    /** EXIF of a JPEG still, before it is decoded. */
    private fun jpegShot(image: ImageProxy): ShotInfo? {
        if (image.format != ImageFormat.JPEG) return null
        val buffer = image.planes[0].buffer.duplicate()
        val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
        return ShotInfo.fromStream(ByteArrayInputStream(bytes))
    }

    /**
     * The still, upright, decoded no larger than the develop needs (a power-of-two step
     * down to at least the working long edge): a 50 MP JPEG decoded whole and turned is
     * ~400 MB, enough for the system to end the app on some phones.
     */
    private fun upright(image: ImageProxy): Bitmap {
        val rotation = image.imageInfo.rotationDegrees
        val frame = image.use { proxy ->
            if (proxy.format != ImageFormat.JPEG) return@use proxy.toBitmap()
            val buffer = proxy.planes[0].buffer.duplicate()
            val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
            val want = store.longEdge
            var sample = 1
            while (maxOf(proxy.width, proxy.height) / (sample * 2) >= want) sample *= 2
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
                android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
                ?: proxy.toBitmap()
        }
        if (rotation == 0) return frame
        return Bitmap.createBitmap(frame, 0, 0, frame.width, frame.height, Matrix().apply { postRotate(rotation.toFloat()) }, true)
            .also { if (it !== frame) frame.recycle() }
    }

    // Engine thread: develop, save, report.
    private fun finish(stamp: String, recipe: Map<String, Float>, quality: Int, source: String, shot: ShotInfo?,
                       log: ShotLog?, develop: () -> Developed) {
        val private = store.flag(Settings.PRIVATE_PHOTOS)
        val start = System.nanoTime()
        val message = try {
            // The creative LUT chosen at the shot (the engine may have moved on since).
            val lut = (recipe[LUT_KEY] ?: 0f).toInt() to (recipe[LUT_STRENGTH_KEY] ?: 0f)
            // A CCD camera: developed without the LUT, then the whole camera on the CPU (its
            // noise at this shot's ISO, blooming, fringing, noise reduction, sharpening).
            val digicam = LutLibrary.digicam(lut.first)?.takeIf { lut.second > 0f }
            applyLut(if (digicam != null) 0 to 0f else lut)
            val developed = develop()
            val ccdStart = System.nanoTime()
            val image = if (digicam == null) developed.bitmap else
                org.photoall.film.engine.Digicam.apply(this, developed.bitmap, digicam, iso = shot?.iso ?: 100,
                    strength = lut.second, seed = Random.nextInt()).also { if (it !== developed.bitmap) developed.bitmap.recycle() }
            val developedAt = System.nanoTime()
            val filmOn = recipe["stage film"] != 0f
            val stock = FilmEngine.filmStocks[recipe.getValue("film").toInt()]
            val name = "FILM_${stamp}_${(if (filmOn) stock else "digital").replace(Regex("[^a-z0-9]+"), "-")}.jpg"
            val paper = FilmEngine.papers[recipe.getValue("paper").toInt().coerceIn(0, FilmEngine.papers.lastIndex)]
            // What the gallery shows as the photo's recipe.
            val text = recipeText(filmOn, recipe["stage print"] != 0f, stock, paper, lut.first)
            Photos.saveJpeg(this, image, name, quality, "$text · $source", shot, private = private)
            saveFramed(image, name, quality, "$text · $source", shot, if (filmOn) stock else "直出", private)
            val savedAt = System.nanoTime()
            runOnUiThread { advanceRoll(); updateLabels() }
            if (log != null) {
                log.put("拍摄", "类型", source)
                log.put("胶片配方", "配方", text)
                log.putEngine(developed.info)
                val res = "冲洗结果"
                log.put(res, "文件", name)
                log.put(res, "成片尺寸", "${image.width}x${image.height}")
                if (digicam != null) log.put(res, "CCD 相机模拟", "%s · ISO %d · %.0f ms".format(Locale.US, digicam,
                    (shot?.iso ?: 100).coerceIn(100, 1600), (developedAt - ccdStart) / 1e6))
                log.put(res, "JPEG 质量", quality)
                log.put(res, "冲洗用时", "%.2f 秒".format(Locale.US, (System.nanoTime() - start) / 1e9))
                log.put(res, "各段用时", "读取 RAW 并冲洗 %.0f ms，保存 JPEG %.0f ms".format(Locale.US,
                    (developedAt - start) / 1e6, (savedAt - developedAt) / 1e6))
                log.put(res, "GPU 时间", "%.1f ms".format(Locale.US, developed.gpuMs))
                log.put(res, "GPU", runCatching { engine().deviceName }.getOrNull())
                shot?.let {
                    val exif = "写入照片的 EXIF"
                    log.put(exif, "快门", it.shutterText ?: "未写入")
                    log.put(exif, "ISO", it.iso ?: "未写入")
                    log.put(exif, "光圈", it.fNumber?.let { f -> "f/%.2f".format(Locale.US, f) })
                    log.put(exif, "焦距 / 等效", "${it.focalMm?.let { f -> "%.2f mm".format(Locale.US, f) }} / ${it.focal35?.let { f -> "$f mm" }}")
                    log.put(exif, "机型", listOfNotNull(it.make, it.model).joinToString(" "))
                }
                log.save(this, name)
            }
            val bitmap = image
            val thumb = Bitmap.createScaledBitmap(bitmap, 300, 300 * bitmap.height / bitmap.width, true)
            runOnUiThread {
                // the new photo lands in the corner
                thumbnail.setImageBitmap(thumb)
                thumbnail.scaleX = 0.5f; thumbnail.scaleY = 0.5f; thumbnail.alpha = 0f
                thumbnail.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(300)
                    .setInterpolator(android.view.animation.OvershootInterpolator(1.6f)).start()
            }
            "%s · %s · %dx%d · GPU %.0f ms · %s %.1f 秒".format(if (filmOn) CanisterView.displayName(stock) else "直出", source,
                bitmap.width, bitmap.height, developed.gpuMs, if (filmOn) "冲洗" else "处理", (System.nanoTime() - start) / 1e9)
        } catch (e: Throwable) {
            Log.e(TAG, "develop failed", e)
            org.photoall.film.CrashReport.note(this, "冲洗失败（$source）", e)
            // a RAW this app cannot read: say so plainly, and shoot JPEG on this lens from now on
            if (e.message?.let { (it.contains("DNG") && !it.contains("white level")) || it.contains("lossless JPEG") } == true) runOnUiThread {
                val id = boundInfo?.let { Camera2CameraInfo.from(it).cameraId }
                if (id != null) getSharedPreferences("camera_quirks", MODE_PRIVATE).edit().putBoolean("raw_unusable_$id", true).apply()
                degraded("这台手机的 RAW 格式暂时无法冲洗，已自动改用 JPEG 拍摄")
                zsl?.close(wait = true); zsl = null
                bindCamera()
            } else runOnUiThread {
                android.widget.Toast.makeText(this, "冲洗失败：${e.message}", android.widget.Toast.LENGTH_LONG).show()
            }
            "${if (recipe["stage film"] != 0f) "冲洗" else "处理"}失败：${e.message}"
        }
        Log.i(TAG, message)
        val ok = !message.contains("失败")
        runOnUiThread {
            developing--
            status.text = message
            // Only while the camera is in front: a buzz from the pocket means nothing.
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED))
                haptics.play(if (ok) Haptics.Event.DEVELOPED else Haptics.Event.ERROR)
        }
    }

    // ----- the roll: frames counted like a 36-exposure film ------------------------------

    private val rollPrefs by lazy { getSharedPreferences("roll", MODE_PRIVATE) }

    /** Frames already taken on this roll (0..35). */
    private fun rollFrame() = rollPrefs.getInt("frame", 0)

    /** A photo was saved: one frame on; after the 36th a new roll starts. */
    private fun advanceRoll() {
        val next = rollFrame() + 1
        rollPrefs.edit().apply {
            if (next >= ROLL_LENGTH) putInt("frame", 0).putInt("roll", rollPrefs.getInt("roll", 1) + 1)
            else putInt("frame", next)
        }.apply()
    }

    // ----- the shooting-settings sheet -------------------------------------------------

    /**
     * Flash modes, the main switches as tiles, the viewfinder aids and saving RAW, one tap
     * away (the design's 拍摄设置 sheet). Rebuilt whenever a setting changes while open.
     */
    private fun showQuickSheet() {
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val sheet = Sheet(this, "拍摄设置", body)
        fun build() {
            body.removeAllViews()
            // 引擎参数: the engine presets saved from the 调参台, one tap each (the flash is on the lightning key)
            body.addView(sheetTitle("引擎参数"))
            val engine = Presets.engine(this)
            // single choice: only the chip last tapped is lit, even when two hold the same values
            val selected = Presets.engineSelected(this, store)
            body.addView(org.photoall.film.ui.FlowRow(this, dp(8), dp(8)).apply {
                addView(chip("默认", selected == 0L) {
                    Presets.setEngineActive(this@CameraActivity, 0L)
                    if (Presets.resetEngine(store) > 0) {
                        haptics.play(Haptics.Event.SEGMENT)
                        android.widget.Toast.makeText(this@CameraActivity, "引擎参数回到默认", android.widget.Toast.LENGTH_SHORT).show()
                    }
                    body.post { build() }
                }, android.view.ViewGroup.LayoutParams(-2, dp(36)))
                for ((_, p) in engine) addView(chip(p.name, selected == p.created) {
                    Presets.setEngineActive(this@CameraActivity, p.created)
                    if (Presets.apply(p, store) > 0) {
                        haptics.play(Haptics.Event.SEGMENT)
                        android.widget.Toast.makeText(this@CameraActivity, "换上「${p.name}」：接下来的照片按它冲洗", android.widget.Toast.LENGTH_SHORT).show()
                    }
                    body.post { build() }
                }, android.view.ViewGroup.LayoutParams(-2, dp(36)))
                addView(chip("调参台 ›", false) {
                    sheet.dismiss()
                    tuneBench.launch(Intent(this@CameraActivity, org.photoall.film.gallery.TuneActivity::class.java))
                }, android.view.ViewGroup.LayoutParams(-2, dp(36)))
            }, LinearLayout.LayoutParams(-1, -2))
            if (engine.isEmpty()) body.addView(sheetNote("在调参台调好参数，点右上角「存为预设」，就能在这里一键切换"))
            val guides = store[Settings.GUIDES].toInt().coerceIn(0, Settings.guideNames.lastIndex)
            val focus = focusMode()
            body.addView(tileRow(
                tile("对焦", Settings.focusModes[focus], when (focus) { 0 -> "连续自动 · 双击锁定"; 1 -> "点按锁定"; else -> "手动 · 拖动滑杆" }, focus != 0) {
                    cycleFocusMode()
                },
                tile("参考线", if (guides == 0) "关" else "开", Settings.guideNames[guides], guides != 0) {
                    stepSetting(Settings.GUIDES, 1)
                },
            ))
            body.addView(tileRow(
                tile("手动曝光", if (store.flag(Settings.MANUAL)) "ON" else "OFF",
                    if (store.flag(Settings.MANUAL)) "ISO ${Settings.iso(store[Settings.ISO])} · ${Settings.shutterLabel(store[Settings.SHUTTER])}" else "自动测光",
                    store.flag(Settings.MANUAL)) {
                    store[Settings.MANUAL] = if (store.flag(Settings.MANUAL)) 0f else 1f
                },
            ))
            body.addView(sheetTitle("取景辅助"))
            // the aids wrap onto a second line on a narrow phone rather than run off the edge
            body.addView(org.photoall.film.ui.FlowRow(this, dp(8), dp(8)).apply {
                for ((name, key) in listOf("直方图" to Settings.HISTOGRAM, "峰值对焦" to Settings.PEAKING,
                    "高光保护" to Settings.HIGHLIGHT, "胶片测光" to Settings.SOFT_3A, "按胶片 ISO" to Settings.FILM_ISO))
                    addView(chip(name, store.flag(key)) { store[key] = if (store.flag(key)) 0f else 1f },
                        android.view.ViewGroup.LayoutParams(-2, dp(36)))
            }, LinearLayout.LayoutParams(-1, -2))
            body.addView(switchRow("拍摄时加边框", "另存一张带边框的；样式在相册里点照片的“边框”设计",
                store.flag(Settings.FRAME_AUTO)) {
                store[Settings.FRAME_AUTO] = if (store.flag(Settings.FRAME_AUTO)) 0f else 1f
            })
            body.addView(switchRow("同时保存 RAW", "DNG 原片，可重新冲洗", store.flag(Settings.KEEP_RAW)) {
                store[Settings.KEEP_RAW] = if (store.flag(Settings.KEEP_RAW)) 0f else 1f
            })
            if (store.flag(Settings.REEL_ON)) body.addView(switchRow("拍摄录屏（2K）",
                "按快门前 ${store[Settings.REEL_BEFORE].toInt()} 秒到后 ${store[Settings.REEL_AFTER].toInt()} 秒，存成视频，用来展示拍摄过程",
                org.photoall.film.reel.Reel.state.running) { toggleReel() })
            body.addView(label(12f).apply { text = "主题"; setTextColor(Style.TEXT_3); setPadding(0, dp(14), 0, dp(6)) })
            body.addView(org.photoall.film.ui.ThemePicker(this, store[Settings.THEME].toInt()) { index ->
                if (index.toFloat() != store[Settings.THEME]) {
                    store[Settings.THEME] = index.toFloat()
                    sheet.dismissNow()
                    captureForTheme { recreate() }
                }
            }, LinearLayout.LayoutParams(-1, dp(156)))
            body.addView(Button(this).apply {
                text = "全部参数"
                Style.textButton(this, 14f)
                setTextColor(Style.TEXT_2)
                setOnClickListener { sheet.dismiss(); openSettings() }
            }, LinearLayout.LayoutParams(-1, dp(48)))
            body.addView(Button(this).apply {
                text = "重看新手教程"
                Style.textButton(this, 13f)
                setTextColor(Style.TEXT_3)
                setOnClickListener {
                    sheet.dismiss()
                    getSharedPreferences("coach", MODE_PRIVATE).edit().putBoolean("gallery", false).apply()
                    main.postDelayed({ startCoach() }, 350)
                }
            }, LinearLayout.LayoutParams(-1, dp(40)))
        }
        build()
        sheetRefresh = { key -> if (key != Settings.FLASH) build() } // the flash control animates itself
        sheet.setOnDismissListener { sheetRefresh = null; coach?.resume() }
        haptics.play(Haptics.Event.SEGMENT)
        coach?.event("quick_open")
        coach?.pause()
        sheet.show()
    }

    // ----- the film sheet ------------------------------------------------------------------

    /**
     * Choosing the look (the design's 胶片与相纸 sheet): stocks as cartridges by family,
     * the paper (or a straight scan), the creative LUT and its strength, and the film's
     * grain, halation and couplers. The straight-out switch turns the film off.
     */
    private fun showFilmSheet() {
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val sheet = Sheet(this, "胶片与相纸", body)
        val stocks = FilmEngine.filmStocks
        val families = org.photoall.film.settings.LookFamilies.FILM.map { f -> f to { n: String -> org.photoall.film.settings.LookFamilies.film(n) == f } }
            .filter { (_, test) -> stocks.any(test) }
        var family = families.indexOfFirst { (_, test) -> test(filmName()) }.coerceAtLeast(0)
        var cardsX = -1 // the card strip's scroll, kept across rebuilds (-1: centre the chosen one)
        fun build() {
            body.removeAllViews()
            val filmOn = store.flag(Settings.FILM_ON)
            val printOn = store.flag(Settings.PRINT_ON)
            body.addView(switchRow("直出", "不套胶片，只保留 LUT", !filmOn) {
                store[Settings.FILM_ON] = if (store.flag(Settings.FILM_ON)) 0f else 1f
            })
            // family tabs
            body.addView(LinearLayout(this).apply {
                setPadding(0, dp(8), 0, dp(10))
                families.forEachIndexed { i, (name, _) ->
                    addView(chip(name, i == family) { family = i; cardsX = 0; build() },
                        LinearLayout.LayoutParams(-2, dp(32)).apply { marginEnd = dp(6) })
                }
            })
            val current = store["film"].toInt()
            val scroller = android.widget.HorizontalScrollView(this).apply { isHorizontalFadingEdgeEnabled = true; setFadingEdgeLength((28 * resources.displayMetrics.density).toInt()); isHorizontalScrollBarEnabled = false }
            val strip = LinearLayout(this)
            var chosenView: View? = null
            stocks.forEachIndexed { i, name ->
                if (!families[family].second(name)) return@forEachIndexed
                val chosen = filmOn && i == current
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(dp(8), dp(10), dp(8), dp(8))
                    background = Style.surface(this@CameraActivity, fill = Style.SURFACE_2, radiusDp = 14f,
                        stroke = if (chosen) Style.ACCENT else Style.HAIRLINE)
                    contentDescription = CanisterView.displayName(name) + "：点按换上（带推荐相纸），双击恢复默认"
                    addView(CanisterView(this@CameraActivity).apply { stock = name }, LinearLayout.LayoutParams(dp(64), dp(82)))
                    addView(View(this@CameraActivity), LinearLayout.LayoutParams(1, dp(8)))
                    addView(label(12f).apply {
                        text = CanisterView.displayName(name)
                        typeface = Style.medium
                        gravity = Gravity.CENTER
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    }, LinearLayout.LayoutParams(-1, -2))
                    addView(label(10f).apply {
                        val iso = Regex("(\\d+)[a-z]?$").find(name)?.groupValues?.get(1) ?: ""
                        text = if (name.contains("vision3")) "手卷 $iso" else "ISO $iso"
                        maxLines = 1
                        typeface = android.graphics.Typeface.MONOSPACE
                        setTextColor(Style.TEXT_2)
                        gravity = Gravity.CENTER
                    }, LinearLayout.LayoutParams(-1, -2))
                    Style.pressable(this)
                    setOnClickListener {
                        cardsX = scroller.scrollX
                        val now = android.os.SystemClock.uptimeMillis()
                        // X17U: a second tap on the same film: that film's defaults
                        if (lastFilmTap == -100 - i && now - lastFilmTapAt < 400) {
                            lastFilmTap = -1
                            resetFilm(i)
                            return@setOnClickListener
                        }
                        lastFilmTap = -100 - i; lastFilmTapAt = now
                        if (!store.flag(Settings.FILM_ON)) store[Settings.FILM_ON] = 1f
                        // X17U: a new film comes with its own paper (the one its notes recommend)
                        if (store["film"] != i.toFloat()) {
                            store["film"] = i.toFloat()
                            Presets.applyDefaultPaper(store, name, FilmEngine.papers)
                        }
                        haptics.play(Haptics.Event.SEGMENT)
                    }
                }
                strip.addView(card, LinearLayout.LayoutParams(dp(112), -2).apply { marginEnd = dp(10) })
                if (chosen) chosenView = card
            }
            scroller.addView(strip)
            body.addView(scroller, LinearLayout.LayoutParams(-1, -2))
            val keep = cardsX
            scroller.post {
                if (keep >= 0) scroller.scrollTo(keep, 0)
                else chosenView?.let { v -> scroller.scrollTo((v.left - (scroller.width - v.width) / 2).coerceAtLeast(0), 0) }
            }
            // paper: a straight scan, or one of the papers
            body.addView(sheetTitle("相纸"))
            val paper = store["paper"].toInt()
            body.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalFadingEdgeEnabled = true; setFadingEdgeLength((28 * resources.displayMetrics.density).toInt());
                isHorizontalScrollBarEnabled = false
                addView(LinearLayout(this@CameraActivity).apply {
                    addView(chip("直接扫描", filmOn && !printOn) { store[Settings.PRINT_ON] = 0f },
                        LinearLayout.LayoutParams(-2, dp(36)).apply { marginEnd = dp(8) })
                    FilmEngine.papers.forEachIndexed { i, name ->
                        addView(chip(paperName(name), filmOn && printOn && i == paper) {
                            store[Settings.PRINT_ON] = 1f
                            store["paper"] = i.toFloat()
                        }, LinearLayout.LayoutParams(-2, dp(36)).apply { marginEnd = dp(8) })
                    }
                })
            })
            // creative LUT after the film
            body.addView(sheetTitle("LUT（在胶片之后）"))
            val lut = chosenLut()
            body.addView(LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(chip("关", !store.flag(Settings.LUT_ON) || lut == 0) { store[Settings.LUT_ON] = 0f },
                    LinearLayout.LayoutParams(-2, dp(36)).apply { marginEnd = dp(8) })
                addView(chip(if (lut == 0) "选择 LUT…" else LutLibrary.name(lut), store.flag(Settings.LUT_ON) && lut != 0) {
                    showLutSheet()
                }, LinearLayout.LayoutParams(0, dp(36), 1f))
            })
            if (store.flag(Settings.LUT_ON) && lut != 0) body.addView(sliderRow("LUT 强度", Settings.LUT_STRENGTH, 0f, 1f))
            // the film's own character
            body.addView(sheetTitle("颗粒与光学"))
            body.addView(LinearLayout(this).apply {
                for ((name, key) in listOf("颗粒" to "grain", "光晕" to "halation", "耦合剂" to "couplers"))
                    addView(chip(name, store.flag(key)) { store[key] = if (store.flag(key)) 0f else 1f },
                        LinearLayout.LayoutParams(-2, dp(36)).apply { marginEnd = dp(8) })
            })
            if (store.flag("grain")) body.addView(sliderRow("颗粒大小", "size", 0.01f, 2.5f))
            body.addView(Button(this).apply {
                text = "全部胶片参数"
                Style.textButton(this, 14f)
                setTextColor(Style.TEXT_2)
                setOnClickListener { sheet.dismiss(); openSettings() }
            }, LinearLayout.LayoutParams(-1, dp(48)))
        }
        build()
        // A slider being dragged must not be rebuilt under the finger.
        sheetRefresh = { key -> if (key != Settings.LUT_STRENGTH && key != "size") build() }
        sheet.setOnDismissListener { sheetRefresh = null }
        haptics.play(Haptics.Event.SEGMENT)
        sheet.show()
    }

    /**
     * Choosing a creative LUT: search, a family filter, and the list with the current one
     * marked. Picking one applies it (switching LUTs on) and the sheet sinks away.
     */
    private fun showLutSheet() {
        val head = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, dp(6)) }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // a fixed height: switching families must not make the sheet jump
        val sheet = Sheet(this, "LUT（在胶片之后）", list, header = head, fixedHeight = 0.78f)
        lutSheet = sheet
        // the user's own first among the families, then the camera looks, then the films
        val groups = (1 until LutLibrary.count).map { LutLibrary.group(it) }.filter { it.isNotEmpty() }.distinct()
            .sortedBy { if (it == LutLibrary.USER_GROUP) 0 else 1 }
        var group: String? = null
        var query = ""
        val chips = LinearLayout(this)
        var chosenRow: View? = null
        fun fill() {
            list.removeAllViews()
            chosenRow = null
            val on = store.flag(Settings.LUT_ON)
            val current = if (on) chosenLut() else 0
            for (i in 0 until LutLibrary.count) {
                val name = LutLibrary.name(i)
                val g = LutLibrary.group(i)
                if (i > 0 && group != null && g != group) continue
                if (query.isNotEmpty() && !name.contains(query, true) && !g.contains(query, true)) continue
                val chosen = i == current
                val row = LinearLayout(this).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = Style.surface(this@CameraActivity, fill = if (chosen) Style.SURFACE_2 else Color.TRANSPARENT, radiusDp = 10f)
                    addView(LinearLayout(this@CameraActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(label(15f).apply { text = name; setTextColor(if (chosen) Style.ACCENT else Style.TEXT) })
                        if (g.isNotEmpty()) addView(label(11f).apply { text = g; setTextColor(Style.TEXT_3) })
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                    if (chosen) addView(ImageView(this@CameraActivity).apply {
                        setImageDrawable(Icon(Icon.Kind.CHECK, Style.ACCENT, 2f, filled = true))
                    }, LinearLayout.LayoutParams(dp(20), dp(20)))
                    setOnClickListener {
                        if (i == 0) store[Settings.LUT_ON] = 0f else pickLut(i)
                        haptics.play(Haptics.Event.SEGMENT)
                        main.postDelayed({ sheet.dismiss() }, 120)
                    }
                    // the user's own can be removed: long press
                    if (LutLibrary.isUser(i)) setOnLongClickListener {
                        haptics.play(Haptics.Event.LOCKED)
                        android.app.AlertDialog.Builder(this@CameraActivity)
                            .setTitle("删除“$name”？")
                            .setMessage("只删除导入到 App 里的这份 LUT，原文件不受影响。")
                            .setNegativeButton("取消", null)
                            .setPositiveButton("删除") { _, _ ->
                                val chosenNow = chosenLut()
                                LutLibrary.delete(this@CameraActivity, i)
                                when {
                                    chosenNow == i -> { store[Settings.LUT_ON] = 0f; store[Settings.LUT] = 0f }
                                    chosenNow > i -> store[Settings.LUT] = (chosenNow - 1).toFloat()
                                }
                                sheet.dismiss()
                                status.text = "已删除 $name"
                            }
                            .show()
                        true
                    }
                }
                list.addView(row, LinearLayout.LayoutParams(-1, -2))
                if (chosen) chosenRow = row
            }
            if (list.childCount == 0) list.addView(sheetNote("没有找到“$query”"))
        }
        fun fillChips() {
            chips.removeAllViews()
            for (g in listOf<String?>(null) + groups)
                chips.addView(chip(g ?: "全部", g == group) { group = g; fillChips(); fill() },
                    LinearLayout.LayoutParams(-2, dp(34)).apply { marginEnd = dp(6) })
        }
        head.addView(android.widget.EditText(this).apply {
            hint = "搜索 ${LutLibrary.count - 1} 款 LUT"
            textSize = 15f
            isSingleLine = true
            setTextColor(Style.TEXT)
            setHintTextColor(Style.TEXT_3)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = Style.surface(this@CameraActivity, fill = Style.BG, radiusDp = 12f)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(e: android.text.Editable?) { query = e?.toString()?.trim() ?: ""; fill() }
            })
        }, LinearLayout.LayoutParams(-1, -2))
        if (groups.size > 1) head.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalFadingEdgeEnabled = true; setFadingEdgeLength((28 * resources.displayMetrics.density).toInt());
            isHorizontalScrollBarEnabled = false
            setPadding(0, dp(10), 0, dp(6))
            addView(chips)
        })
        // a 3D LUT of the user's own: Adobe / Resolve .cube, any size
        head.addView(chip("＋ 导入 3D LUT（.cube）", false) {
            sheet.dismiss()
            runCatching { importLut.launch(arrayOf("*/*")) }
                .onFailure { status.text = "打不开文件选择器" }
        }, LinearLayout.LayoutParams(-2, dp(34)).apply { topMargin = dp(4); bottomMargin = dp(4) })
        fillChips()
        fill()
        sheet.show()
        // open at the LUT in use
        list.post { chosenRow?.let { row -> (list.parent as? android.widget.ScrollView)?.scrollTo(0, (row.top - dp(60)).coerceAtLeast(0)) } }
    }

    /** A titled slider for one setting, the value shown on the right. */
    private fun sliderRow(title: String, key: String, min: Float, max: Float) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(12), 0, 0)
        val value = label(12f).apply { typeface = android.graphics.Typeface.MONOSPACE }
        fun show(v: Float) { value.text = if (max <= 1f) "%.0f%%".format(v * 100) else "%.2f".format(v) }
        show(store[key])
        addView(LinearLayout(this@CameraActivity).apply {
            addView(label(12f).apply { text = title; setTextColor(Style.TEXT_2) }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(value)
        })
        addView(org.photoall.film.ui.Slider(this@CameraActivity).apply {
            this.max = 1000
            progress = ((store[key] - min) / (max - min) * 1000).roundToInt()
            onChange = { p ->
                val v = min + (max - min) * p / 1000f
                store[key] = v
                show(v)
            }
        }, LinearLayout.LayoutParams(-1, dp(32)))
    }

    /** "kodak portra endura" -> "Portra Endura", "kodak 2383" -> "2383". */
    private fun paperName(name: String) = org.photoall.film.settings.LookFamilies.paperName(name)

    private fun sheetTitle(text: String) = label(12f).apply {
        this.text = text
        setTextColor(Style.TEXT_2)
        setPadding(0, dp(14), 0, dp(8))
    }

    private fun sheetNote(text: String) = label(12f).apply {
        this.text = text
        setTextColor(Style.TEXT_3)
        setPadding(0, dp(6), 0, 0)
    }

    /** A switch tile: title and value on top, a line of detail below; outlined when on. */
    private fun tile(title: String, value: String, detail: String, on: Boolean, onClick: () -> Unit) =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = Style.surface(this@CameraActivity, fill = if (on) (Style.ACCENT and 0x00ffffff or 0x14000000) else Style.SURFACE_2,
                radiusDp = 14f, stroke = if (on) Style.ACCENT else Style.HAIRLINE)
            addView(LinearLayout(this@CameraActivity).apply {
                addView(label(14f).apply { text = title; typeface = Style.medium }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(label(12f).apply {
                    text = value
                    typeface = android.graphics.Typeface.MONOSPACE
                    setTextColor(if (on) Style.ACCENT else Style.TEXT_2)
                })
            })
            addView(View(this@CameraActivity), LinearLayout.LayoutParams(1, dp(6), 1f))
            addView(label(12f).apply {
                text = detail
                setTextColor(Style.TEXT_2)
                maxLines = 2 // the narrower side panel in landscape wraps rather than cuts
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            Style.pressable(this)
            setOnClickListener { haptics.play(Haptics.Event.SEGMENT); onClick() }
        }

    private fun tileRow(vararg tiles: View) = LinearLayout(this).apply {
        // wrap the content (large system fonts), at least the design's 76 dp
        tiles.forEachIndexed { i, t ->
            addView(t, LinearLayout.LayoutParams(0, -1, 1f).apply {
                if (i > 0) marginStart = dp(4)
                if (i < tiles.lastIndex) marginEnd = dp(4)
            })
        }
        minimumHeight = dp(76)
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
    }

    /** An on/off chip: filled in the text colour when on, outlined when off. */
    private fun chip(text: String, on: Boolean, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        textSize = 13f
        stateListAnimator = null
        Style.compact(this, 14f)
        background = Style.surface(this@CameraActivity, fill = if (on) Style.TEXT else Color.TRANSPARENT, radiusDp = 18f,
            stroke = if (on) 0 else Style.HAIRLINE)
        setTextColor(if (on) Style.BG else Style.TEXT_2)
        Style.pressable(this)
        setOnClickListener { haptics.play(Haptics.Event.SEGMENT); onClick() }
    }

    // ----- 拍摄录屏 and the viewfinder's tone ----------------------------------------------------

    private val reelConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            val b = windowManager.currentWindowMetrics.bounds
            org.photoall.film.reel.Reel.start(this, result.resultCode, data, b.width(), b.height(), resources.displayMetrics.densityDpi)
        } else status.text = "没有开始录屏"
    }
    private val notePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    /** The film loaded in the 3D camera back (or that scene skipped): the roll is in either way. */
    private val loadScene = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val index = result.data?.getIntExtra(org.photoall.film.ui.CameraBackActivity.EXTRA_INDEX, -1) ?: -1
        if (index >= 0) filmWall?.onLoaded?.invoke(index)
    }

    private fun toggleReel() {
        val reel = org.photoall.film.reel.Reel
        if (reel.state.running) {
            reel.stop(this)
            return
        }
        applyFinderTone()
        // the notification says when a clip is saved (nothing is drawn on the screen being recorded)
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            notePermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        reelConsent.launch(reel.consentIntent(this))
    }

    /** The viewfinder's softness and saturation, and the recording's seconds, from the settings. */
    private fun applyFinderTone() {
        viewfinder.soften = store[Settings.FINDER_SOFT]
        viewfinder.saturation = store[Settings.FINDER_SAT]
        viewfinder.grain = store[Settings.FINDER_GRAIN]
        syncFinderEv()
        viewfinder.setLut(if (store.flag(Settings.FINDER_LUT)) lastLut else null, 33)
        syncRecButton()
        org.photoall.film.reel.Reel.before = store[Settings.REEL_BEFORE]
        org.photoall.film.reel.Reel.after = store[Settings.REEL_AFTER]
    }

    /** 录屏: a pill with a dot, red while recording. */
    private val recButton by lazy {
        TextView(this).apply {
            text = "● 录屏"
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(dp(10), 0, dp(10), 0)
            contentDescription = "拍摄录屏：开启后每次按快门保存前后的视频"
            setOnClickListener { toggleReel() }
            syncRecButton(this)
        }
    }

    private fun syncRecButton(b: TextView = recButton) {
        val allowed = store.flag(Settings.REEL_ON)
        b.visibility = if (allowed) View.VISIBLE else View.GONE
        // turned off while recording: stop it
        if (!allowed && org.photoall.film.reel.Reel.state.running) org.photoall.film.reel.Reel.stop(this)
        val on = org.photoall.film.reel.Reel.state.running
        b.text = if (on) "● 录屏中" else "● 录屏"
        b.setTextColor(if (on) 0xffffffff.toInt() else Style.TEXT)
        b.background = Style.surface(this, fill = if (on) 0xffd23a2a.toInt() else Color.TRANSPARENT, radiusDp = 14f,
            stroke = if (on) 0 else Style.HAIRLINE)
    }

    private fun filmBodyActive() = org.photoall.film.ui.Skin.kind == org.photoall.film.ui.Skin.CAMERA &&
        resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE

    // ----- the landscape film body (相机拟物) -----------------------------------------------------

    private val bodyPrefs by lazy { getSharedPreferences("filmbody", MODE_PRIVATE) }
    private val asaSteps = listOf(0, 3, 6, 9, 12, 15, 18) // ISO 100 .. 6400 in the store's thirds
    private val lensBarrel by lazy {
        org.photoall.film.ui.LensBarrel(this).apply {
            aperture = bodyPrefs.getInt("aperture", 4)
            onTick = { strong -> haptics.play(if (strong) Haptics.Event.STOP else Haptics.Event.TICK) }
            onAperture = { i -> bodyPrefs.edit().putInt("aperture", i).apply(); applyBodyExposure() }
            onFocus = { pos -> applyBodyFocus(pos) }
        }
    }
    private val rewindCrank by lazy {
        org.photoall.film.ui.RewindCrank(this).apply {
            onTurn = {
                haptics.play(Haptics.Event.TICK)
                turns += 1
                if (turns >= 3) {
                    // the roll is back in its cartridge: a fresh one is loaded, wound to frame 1
                    turns = 0
                    // the roll is back in its cartridge: to the wall for the next one
                    bodyPrefs.edit().putBoolean("loaded", false).apply()
                    haptics.play(Haptics.Event.STOP)
                    showFilmWall()
                }
            }
        }
    }
    private val cartridge by lazy { org.photoall.film.ui.Cartridge(this).apply { onTap = { showFilmWall() } } }
    private val lightMeter by lazy { org.photoall.film.ui.LightMeter(this) }
    private val speedDial by lazy {
        org.photoall.film.ui.SpeedDial(this).apply {
            onTick = { strong -> haptics.play(if (strong) Haptics.Event.LIMIT else Haptics.Event.TICK) }
            onSpeed = { i ->
                if (!store.flag(Settings.MANUAL)) applyBodyExposure() // the first turn takes exposure off automatic
                store[Settings.SHUTTER] = (9 + 3 * i).toFloat()
            }
            onAsa = {
                val next = (bodyPrefs.getInt("asa", 2) + 1) % asaSteps.size
                bodyPrefs.edit().putInt("asa", next).apply()
                haptics.play(Haptics.Event.TICK)
                applyBodyExposure()
            }
        }
    }
    private val frameCounter by lazy { org.photoall.film.ui.FrameCounter(this) }
    private val windLever by lazy {
        org.photoall.film.ui.WindLever(this).apply {
            onTick = { strong -> haptics.play(if (strong) Haptics.Event.STOP else Haptics.Event.TICK) }
            onWound = {
                val frame = bodyPrefs.getInt("frame", 1)
                if (frame >= 36) status.text = "这卷 36 张拍完了：摇三圈倒片摇把"
                else {
                    bodyPrefs.edit().putInt("frame", frame + 1).putBoolean("cocked", true).apply()
                    cartridge.wind()
                    syncFilmBody()
                }
            }
        }
    }
    private var meterShownAt = 0L

    /**
     * Before the screen is rebuilt in a new theme: the viewfinder frosts over, and the screen as
     * it is (frost and all) is kept for the new theme's entrance to take away.
     */
    private fun captureForTheme(then: () -> Unit) {
        val vw = viewfinder.width
        val vh = viewfinder.height
        var went = false
        fun go(still: android.graphics.Bitmap?) {
            if (went) return
            went = true
            val frost = runCatching { still?.let { frosted(it) } }.getOrNull()
            // frosting the glass on the old screen first, so the entrance starts from it
            overlay.frost = frost
            overlay.frostAlpha = 1f
            overlay.invalidate()
            main.post {
                // the snapshot is only for the transition: whatever a phone's drawing does
                // with it (Xiaomi 15 Ultra, 0.2.2 build 77: an immutable bitmap), the theme
                // still changes, without its reveal at worst
                runCatching {
                    org.photoall.film.ui.Skin.capture(window.decorView)
                    // the surface draws nothing in a capture: paint the frost where the glass is
                    val shot = org.photoall.film.ui.Skin.lastFrame
                    if (shot != null && frost != null && shot.isMutable) {
                        val at = IntArray(2)
                        viewfinderFrame.getLocationInWindow(at)
                        android.graphics.Canvas(shot).drawBitmap(frost, null,
                            android.graphics.RectF(at[0] / 2f, at[1] / 2f, (at[0] + viewfinderFrame.width) / 2f, (at[1] + viewfinderFrame.height) / 2f),
                            android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
                    }
                    org.photoall.film.ui.Skin.lastFinder = frost
                }.onFailure {
                    org.photoall.film.CrashReport.note(this, "换主题截图失败，跳过过渡动画", it)
                    org.photoall.film.ui.Skin.lastFrame = null
                    org.photoall.film.ui.Skin.lastFinder = null
                }
                then()
            }
        }
        if (vw > 0 && vh > 0 && !org.photoall.film.ui.Skin.calm) {
            val still = android.graphics.Bitmap.createBitmap(maxOf(1, vw / 4), maxOf(1, vh / 4), android.graphics.Bitmap.Config.ARGB_8888)
            main.postDelayed({ go(null) }, 200)
            runCatching { android.view.PixelCopy.request(viewfinder, still, { r -> go(if (r == android.view.PixelCopy.SUCCESS) still else null) }, main) }
                .onFailure { go(null) }
        } else go(null)
    }

    /** The near-full-screen look at the newest photo: grows out of the thumbnail, a tap puts it back. */
    private fun showLatestLarge() {
        val root = window.decorView as? android.view.ViewGroup ?: return
        val start = IntArray(2)
        thumbnail.getLocationInWindow(start)
        val from = android.graphics.RectF(start[0].toFloat(), start[1].toFloat(), start[0] + thumbnail.width.toFloat(), start[1] + thumbnail.height.toFloat())
        val shade = View(this).apply { setBackgroundColor(Color.BLACK); alpha = 0f }
        val pic = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            (thumbnail.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap?.let { setImageBitmap(it) }
            contentDescription = "最新一张照片"
        }
        val holder = FrameLayout(this).apply {
            isClickable = true
            addView(shade, FrameLayout.LayoutParams(-1, -1))
            addView(pic, FrameLayout.LayoutParams(-1, -1).apply { setMargins(dp(14), dp(24), dp(14), dp(24)) })
        }
        root.addView(holder, android.view.ViewGroup.LayoutParams(-1, -1))
        var closing = false
        fun shownRect(): android.graphics.RectF {
            val dr = pic.drawable ?: return android.graphics.RectF(0f, 0f, pic.width.toFloat(), pic.height.toFloat())
            val r = android.graphics.RectF(0f, 0f, dr.intrinsicWidth.toFloat(), dr.intrinsicHeight.toFloat())
            pic.imageMatrix.mapRect(r)
            r.offset(pic.left.toFloat(), pic.top.toFloat())
            return r
        }
        fun placeAt(t: Float) {
            // t 0: over the thumbnail; 1: in place. The picture's own rect scales into the thumbnail's.
            val to = shownRect()
            if (to.width() <= 0f) return
            val s = (from.width() / to.width()).coerceAtLeast(from.height() / to.height())
            val sc = s + (1 - s) * t
            pic.pivotX = to.centerX() - pic.left
            pic.pivotY = to.centerY() - pic.top
            pic.scaleX = sc
            pic.scaleY = sc
            pic.translationX = (from.centerX() - to.centerX()) * (1 - t)
            pic.translationY = (from.centerY() - to.centerY()) * (1 - t)
            shade.alpha = 0.88f * t
        }
        val open = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 380
            interpolator = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)
            addUpdateListener { placeAt(it.animatedValue as Float) }
        }
        holder.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                holder.viewTreeObserver.removeOnPreDrawListener(this)
                placeAt(0f)
                open.start()
                return true
            }
        })
        holder.setOnClickListener {
            if (closing) return@setOnClickListener
            closing = true
            open.cancel()
            android.animation.ValueAnimator.ofFloat(1f, 0f).apply {
                duration = 280
                interpolator = android.view.animation.PathInterpolator(0.4f, 0f, 0.2f, 1f)
                addUpdateListener { placeAt(it.animatedValue as Float) }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) { root.removeView(holder) }
                })
            }.start()
        }
        // the photo itself, sharp, in place of the thumbnail once it is read
        java.util.concurrent.Executors.newSingleThreadExecutor().execute {
            val photo = runCatching { org.photoall.film.gallery.Photos.list(this).firstOrNull() }.getOrNull() ?: return@execute
            val longSide = maxOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
            val big = runCatching {
                android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(contentResolver, photo.uri)) { dec, info, _ ->
                    val s = longSide.toFloat() / maxOf(info.size.width, info.size.height)
                    if (s < 1f) dec.setTargetSize((info.size.width * s).toInt().coerceAtLeast(1), (info.size.height * s).toInt().coerceAtLeast(1))
                }
            }.getOrNull() ?: return@execute
            runOnUiThread { if (!closing && holder.parent != null) pic.setImageBitmap(big) }
        }
    }
    private var filmWall: org.photoall.film.ui.FilmWall? = null

    /** The wall of film: a roll is chosen, loaded (the animation), and the camera is ready at frame 1. */
    private fun showFilmWall() {
        if (filmWall != null) return
        val wall = org.photoall.film.ui.FilmWall(this, FilmEngine.filmStocks, if (store.flag(Settings.FILM_ON)) store["film"].toInt() else -1).apply {
            onTick = { strong -> haptics.play(if (strong) Haptics.Event.STOP else Haptics.Event.TICK) }
            onInspect = { film ->
                startActivity(android.content.Intent(this@CameraActivity, org.photoall.film.ui.Cartridge3DActivity::class.java)
                    .putExtra(org.photoall.film.ui.Cartridge3DActivity.EXTRA_FILM, film))
            }
            onLoadScene = { index ->
                loadScene.launch(android.content.Intent(this@CameraActivity, org.photoall.film.ui.CameraBackActivity::class.java)
                    .putExtra(org.photoall.film.ui.CameraBackActivity.EXTRA_FILM, FilmEngine.filmStocks[index])
                    .putExtra(org.photoall.film.ui.CameraBackActivity.EXTRA_INDEX, index))
            }
            onLoaded = { index ->
                applyPick(0, index + 1)
                bodyPrefs.edit().putInt("frame", 1).putBoolean("cocked", true).putBoolean("loaded", true).apply()
                syncFilmBody()
                hideFilmWall()
                status.text = "已装片 · 第 1 张"
            }
            onSkip = {
                bodyPrefs.edit().putBoolean("loaded", true).apply()
                hideFilmWall()
            }
        }
        filmWall = wall
        wall.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        addContentView(wall, android.view.ViewGroup.LayoutParams(-1, -1))
        wall.requestApplyInsets()
    }

    private fun hideFilmWall() {
        filmWall?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        filmWall = null
    }

    /** The real lens's f-number, for turning the aperture ring into exposure. */
    private fun realAperture(): Float = boundInfo?.let {
        Camera2CameraInfo.from(it).getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull()
    } ?: 1.8f

    /**
     * The phone's aperture is fixed: the ring works through the sensor's gain instead, as
     * much brighter or darker as that f-stop would let in. The ASA window sets the film speed.
     */
    private fun applyBodyExposure() {
        if (!store.flag(Settings.MANUAL)) enterManual()
        val n = lensBarrel.stops[lensBarrel.aperture].toFloat()
        val offset = (6.0 * Math.log(realAperture().toDouble() / n) / Math.log(2.0)).roundToInt()
        val asa = asaSteps[bodyPrefs.getInt("asa", 2).coerceIn(0, asaSteps.lastIndex)]
        store[Settings.ISO] = (asa + offset).coerceIn(0, 18).toFloat()
        speedDial.asa = Settings.iso(asa.toFloat()).toString()
    }

    /** The focus ring: AF at its far end, then metres from infinity to 0.5 m. */
    private fun applyBodyFocus(pos: Float) {
        if (pos < 0.5f) {
            if (focusMode() != 0) store[Settings.FOCUS] = 0f
            return
        }
        val metres = floatArrayOf(Float.POSITIVE_INFINITY, 10f, 5f, 3f, 2f, 1.5f, 1f, 0.7f, 0.5f)
        val at = (pos - 1f).coerceIn(0f, 8f)
        val i = at.toInt().coerceAtMost(7)
        val f = at - i
        fun diopters(m: Float) = if (m.isInfinite()) 0f else 1f / m
        val dpt = diopters(metres[i]) + (diopters(metres[i + 1]) - diopters(metres[i])) * f
        val min = minFocusDiopters()
        if (focusMode() != 2) store[Settings.FOCUS] = 2f
        store[Settings.FOCUS_DISTANCE] = if (min > 0f) (dpt / min).coerceIn(0f, 1f) else at / 8f
    }

    /** Counter, lever and dial from what is set. */
    private fun syncFilmBody() {
        val frame = bodyPrefs.getInt("frame", 1)
        val cocked = bodyPrefs.getBoolean("cocked", true)
        frameCounter.frame = frame
        frameCounter.locked = !cocked
        windLever.cocked = cocked
        cartridge.frame = frame
        cartridge.film = filmName()
        speedDial.index = ((store[Settings.SHUTTER].toInt() - 9) / 3).coerceIn(0, 10)
        speedDial.asa = Settings.iso(asaSteps[bodyPrefs.getInt("asa", 2).coerceIn(0, asaSteps.lastIndex)].toFloat()).toString()
    }

    /**
     * A manual exposure, kept in the develop. A RAW is developed at the reference spektrafilm's
     * exposure, its meter bringing every frame to mid-grey: right for auto, but on a manual
     * shot it undid the setting (a night scene exposed dark came out lifted, its shadows noisy;
     * vivo X200 Pro). The viewfinder's meter needle says how far the manual setting is from
     * mid-grey: that much is put back. Auto exposure, a flash, an HDR burst: 0, as before.
     */
    private fun manualKept(controller: FilmExposure?, flash: Boolean, hdr: Boolean): Float {
        if (controller?.manual == null || flash || hdr) return 0f
        val key = meter?.key ?: return 0f
        if (key <= 0f) return 0f
        return (ln(key / 0.18f) / ln(2f)).coerceIn(-6f, 3f)
    }

    /** The meter needle: how far what the viewfinder shows is from a mid-grey exposure. */
    private fun updateLightMeter() {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - meterShownAt < 220) return
        meterShownAt = now
        val key = meter?.key ?: return
        if (key <= 0f) return
        lightMeter.stops = (Math.log(key / 0.18) / Math.log(2.0)).toFloat()
        // 旁轴, manual: the display's triangles
        overlay.rfMeter = if (store.flag(Settings.MANUAL)) lightMeter.stops else null
    }

    /**
     * The film body's side panels: what the 4:3 viewfinder leaves of the width, after the
     * system bars and the camera cutout, shared by the two, within 150..210 dp. On a narrow
     * phone the viewfinder gives up a little height rather than the panels their parts.
     */
    private fun bodyColumnWidth(): Int {
        val insets = window.decorView.rootWindowInsets?.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        val dm = resources.displayMetrics
        val long = maxOf(dm.widthPixels, dm.heightPixels) - (insets?.let { it.left + it.right } ?: 0)
        val short = minOf(dm.widthPixels, dm.heightPixels) - (insets?.let { it.top + it.bottom } ?: 0) - dp(16)
        val spare = (long - short * 4 / 3) / 2
        return spare.coerceIn(dp(150), dp(210))
    }

    /** The two sides of the film body, left (lens, crank, cartridge, keys) and right (meter, dial, shutter, counter, lever). */
    private fun filmSide(left: Boolean): View {
        fun detach(vararg v: View) = v.forEach { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(12), dp(12), dp(12), dp(14))
            clipChildren = false
            background = org.photoall.film.ui.BodyPlate(resources.displayMetrics.density)
        }
        if (left) {
            detach(lensBarrel, rewindCrank, cartridge, thumbnail, quickButton, settingsIcon, recButton)
            col.addView(lensBarrel, LinearLayout.LayoutParams(-1, dp(176)))
            col.addView(LinearLayout(this).apply {
                addView(rewindCrank, LinearLayout.LayoutParams(dp(62), -1))
                addView(cartridge, LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = dp(6) })
            }, LinearLayout.LayoutParams(-1, dp(92)).apply { topMargin = dp(10) })
            col.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
            col.addView(recButton, LinearLayout.LayoutParams(-1, dp(32)).apply { topMargin = dp(8); bottomMargin = dp(8) })
            col.addView(LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                // three keys spread over the panel's width, whatever it is
                addView(thumbnail, LinearLayout.LayoutParams(dp(40), dp(40)))
                addView(View(this@CameraActivity), LinearLayout.LayoutParams(0, 1, 1f))
                addView(quickButton, LinearLayout.LayoutParams(dp(40), dp(40)))
                addView(View(this@CameraActivity), LinearLayout.LayoutParams(0, 1, 1f))
                addView(settingsIcon, LinearLayout.LayoutParams(dp(40), dp(40)))
            }, LinearLayout.LayoutParams(-1, dp(44)))
        } else {
            detach(lightMeter, speedDial, shutter, frameCounter, facingButton, windLever, flashIcon)
            col.addView(lightMeter, LinearLayout.LayoutParams(-1, dp(26)))
            col.addView(speedDial, LinearLayout.LayoutParams(dp(124), dp(124)).apply { topMargin = dp(6); gravity = Gravity.CENTER_HORIZONTAL })
            col.addView(LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(shutter, LinearLayout.LayoutParams(dp(68), dp(68)))
                addView(View(this@CameraActivity), LinearLayout.LayoutParams(0, 1, 1f))
                addView(frameCounter, LinearLayout.LayoutParams(dp(56), dp(70)))
            }, LinearLayout.LayoutParams(-1, dp(70)).apply { topMargin = dp(4) })
            col.addView(windLever, LinearLayout.LayoutParams(-1, dp(118)).apply { topMargin = dp(2) })
            col.addView(LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(flashIcon, LinearLayout.LayoutParams(dp(40), dp(40)))
                (studioEntry.parent as? android.view.ViewGroup)?.removeView(studioEntry)
                addView(studioEntry, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginStart = dp(6); marginEnd = dp(6) })
                addView(facingButton, LinearLayout.LayoutParams(dp(40), dp(40)))
            }, LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(2) })
        }
        return col
    }

    private fun switchRow(title: String, detail: String, on: Boolean, onToggle: () -> Unit) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(14), 0, dp(6))
        addView(LinearLayout(this@CameraActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(14f).apply { text = title })
            addView(label(12f).apply { text = detail; setTextColor(Style.TEXT_3) })
        }, LinearLayout.LayoutParams(0, -2, 1f))
        addView(android.widget.Switch(this@CameraActivity).apply {
            isChecked = on
            Style.switch(this)
            setOnCheckedChangeListener { _, _ -> onToggle() }
        })
    }

    /**
     * Engine thread: with 拍摄时直接套用 on, a second copy of the shot in the chosen border,
     * numbered with this frame of the roll. The original is saved as usual either way.
     */
    private fun saveFramed(bitmap: Bitmap, name: String, quality: Int, description: String, shot: ShotInfo?, film: String,
                           private: Boolean = store.flag(Settings.PRIVATE_PHOTOS)) {
        if (!store.flag(Settings.FRAME_AUTO)) return
        // the design made in the album's border editor
        val design = org.photoall.film.gallery.FrameDesign.load(this)
        if (design.empty) return
        runCatching {
            val data = org.photoall.film.gallery.FrameDesigner.data(this, shot, description, film, rollFrame() + 1, System.currentTimeMillis())
            val framed = org.photoall.film.gallery.FrameDesigner.render(bitmap, design, data, maxLong = 8192)
            Photos.saveJpeg(this, framed, name.removeSuffix(".jpg") + "_frame.jpg", quality,
                "$description · 边框 ${design.border.label}", shot, private = private)
            framed.recycle()
        }.onFailure { Log.w(TAG, "framed copy", it) }
    }

    /** What happens to a shot: a film is developed; without one the RAW is only processed. */
    private fun work() = if (store.flag(Settings.FILM_ON)) "冲洗" else "处理"

    private fun failed(exception: ImageCaptureException) {
        Log.e(TAG, "capture failed", exception)
        // the screen was closed under the shot (left with back, or killed): not a fault to report
        val leaving = (isFinishing || isDestroyed) && exception.imageCaptureError == ImageCapture.ERROR_CAMERA_CLOSED
        if (!leaving) org.photoall.film.CrashReport.note(this, "拍摄失败（相机返回错误 ${exception.imageCaptureError}）",
            IllegalStateException(trailText(), exception))
        runOnUiThread {
            developing--
            status.text = "拍摄失败：${exception.message}"
            haptics.quiet = false
            haptics.play(Haptics.Event.ERROR)
        }
    }

    /**
     * The shutter as a camera runs it. When the sensor starts a frame (after any metering
     * pre-flash) the curtain shuts: the viewfinder blacks out, and a flash fires inside
     * that blackout. When the last frame's exposure time is over the curtain opens and the
     * clack is felt, the moment a real shutter's second curtain lands. Nothing vibrates
     * while the sensor is still exposing, so the clack cannot shake the photo.
     */
    private var shotClacked = true
    private val openCurtain = Runnable { clack() }

    private fun exposureStarted(exposureMs: Long, last: Boolean) {
        val run = {
            org.photoall.film.reel.Reel.mark() // 拍摄录屏: this shot's seconds before and after
            curtain.close()
            shotFx.fire()
            main.removeCallbacks(openCurtain)
            // a burst keeps it black from the first frame to the end of the last; even at a
            // fast speed the view stays black a beat (an SLR's mirror is up longer than its
            // shutter is open): exposure + 120 ms
            if (last) main.postDelayed(openCurtain, exposureMs.coerceIn(0L, 4000L) + CURTAIN_SHUT + BLACKOUT)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run() else main.post(run)
    }

    /** A frame's exposure time in ms: the held one, else what the meter is giving. */
    private fun frameMs(held: Exposure?): Long =
        ((held ?: exposure?.held ?: exposure?.live)?.timeNs ?: 16_666_667L) / 1_000_000L

    private fun clack() {
        main.removeCallbacks(openCurtain)
        shotClacked = true
        curtain.open()
        shutterTaken()
    }

    /** Every frame of the shot is taken: the motor may move again, and says so. */
    private var lastShutterHaptic = 0L

    private fun shutterTaken() {
        haptics.quiet = false
        val now = SystemClock.uptimeMillis()
        if (now - lastShutterHaptic < 300) return // taken and done both report one shot
        lastShutterHaptic = now
        haptics.play(Haptics.Event.SHUTTER)
    }

    private fun loadLatestThumbnail() {
        engineThread.later {
            // Always replace: the shown photo may have been deleted, or the album emptied.
            val thumb = Photos.list(this).firstOrNull()?.let { latest ->
                Photos.thumbnail(this, latest)
            }
            runOnUiThread { thumbnail.setImageBitmap(thumb) }
        }
    }

    // ----- views ------------------------------------------------------------

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    private fun label(size: Float) = TextView(this).apply {
        textSize = size
        setTextColor(Style.TEXT)
        gravity = Gravity.CENTER_VERTICAL
        Style.numeric(this)
    }

    /** A step arrow: a bare glyph, no fill. */
    private fun arrow(text: String, onClick: () -> Unit) = button(text, onClick).apply {
        Style.textButton(this, 18f)
        setTextColor(Style.TEXT_2)
    }

    // Compact buttons: the platform default (48dp tall, 88dp wide) overflows the controls.
    private fun button(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        textSize = 13f
        isAllCaps = false
        isSingleLine = true // wide system fonts (Samsung) must not wrap "AF-C" into two lines
        minHeight = 0
        minimumHeight = 0
        minWidth = 0
        minimumWidth = 0
        setPadding(0, 0, 0, 0)
        Style.button(this)
        setOnClickListener { onClick() }
    }

    /** A view in a grid row: [weight] share of the width; fixed [w] x [h] centred, or fill when 0. */
    private class Cell(val view: View, val weight: Float, val w: Int, val h: Int)

    private fun cell(view: View, weight: Float, size: Int = 0, height: Int = size) = Cell(view, weight, size, height)

    /** A row of equal-height cells; each view fills its cell (or is centred at a fixed size). */
    private fun gridRow(vararg cells: Cell, height: Int = dp(42)) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        for (c in cells) addView(FrameLayout(this@CameraActivity).apply {
            setPadding(dp(3), dp(2), dp(3), dp(2))
            (c.view as? TextView)?.takeIf { it !is Button }?.apply { maxLines = 1; isSingleLine = true }
            addView(c.view, if (c.w > 0) FrameLayout.LayoutParams(c.w, c.h, Gravity.CENTER)
            else FrameLayout.LayoutParams(-1, -1))
        }, LinearLayout.LayoutParams(0, height, c.weight))
        layoutParams = LinearLayout.LayoutParams(-1, -2)
    }

    /**
     * Portrait: the viewfinder at the top (as large as fits, 3:4) with the control rows
     * right under it; whatever height is left stays empty below them. The controls are
     * measured first, so on a short screen the viewfinder gives way, not the controls.
     */
    private class FinderColumn(context: android.content.Context, private val finder: View, private val rows: View) :
        android.view.ViewGroup(context) {
        /** Told the height left empty under the rows, and the viewfinder's, after each layout. */
        var onSpare: (Int, Int) -> Unit = { _, _ -> }
        init {
            addView(finder)
            addView(rows)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = View.MeasureSpec.getSize(widthMeasureSpec)
            val h = View.MeasureSpec.getSize(heightMeasureSpec)
            rows.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            finder.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(maxOf(0, h - rows.measuredHeight), View.MeasureSpec.AT_MOST))
            setMeasuredDimension(w, h)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val left = (width - finder.measuredWidth) / 2
            finder.layout(left, 0, left + finder.measuredWidth, finder.measuredHeight)
            rows.layout(0, finder.measuredHeight, width, finder.measuredHeight + rows.measuredHeight)
            onSpare(height - finder.measuredHeight - rows.measuredHeight, finder.measuredHeight)
        }
    }

    /**
     * A landscape control column that always fits the screen's height. The keys are sized
     * in dp, and a phone set to a large display size (or a short screen) has fewer dp
     * across: there the whole column is scaled down evenly instead of losing its last rows.
     */
    private class FitColumn(context: android.content.Context, private val column: View) : android.view.ViewGroup(context) {
        init {
            clipChildren = false
            clipToPadding = false
            addView(column)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = View.MeasureSpec.getSize(widthMeasureSpec)
            val h = View.MeasureSpec.getSize(heightMeasureSpec)
            val exact = View.MeasureSpec.EXACTLY
            column.measure(View.MeasureSpec.makeMeasureSpec(w, exact), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            val natural = column.measuredHeight
            val scale = if (h > 0 && natural > h) (h.toFloat() / natural).coerceAtLeast(0.6f) else 1f
            column.measure(View.MeasureSpec.makeMeasureSpec((w / scale).toInt(), exact),
                View.MeasureSpec.makeMeasureSpec((h / scale).toInt(), exact))
            column.pivotX = 0f
            column.pivotY = 0f
            column.scaleX = scale
            column.scaleY = scale
            setMeasuredDimension(w, h)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            column.layout(0, 0, column.measuredWidth, column.measuredHeight)
        }
    }

    companion object {
        /** Zoomed this far on the main camera, a telephoto's reach: the shot goes to JPEG (see settleZoomLens). */
        private const val TELE_FROM = 1.8f
        /** The grip's lever held: the zoom a frame (33 ms), about a doubling a second. */
        private const val GRIP_RUN = 1.022f
        private const val TURN_OUT = 150L // the controls draw back
        private const val TURN_IN = 320L  // the new controls come in
        private const val CURTAIN_SHUT = 0L  // the blackout is instant
        private const val BLACKOUT = 120L    // the least time the view stays black

        private const val TAG = "FilmCamera"
        /** Stills (JPEG or RAW) are taken at most this large (see bindCamera). */
        private const val MAX_STILL_PIXELS = 26_000_000L
        private const val LANDSCAPE_RAIL_DP = 88
        private const val ROLL_LENGTH = 36
        // Recipe-only entries next to the engine parameters (never sent to the engine).
        private const val LUT_KEY = "app.lut"
        private const val LUT_STRENGTH_KEY = "app.lutstrength"
    }
}
