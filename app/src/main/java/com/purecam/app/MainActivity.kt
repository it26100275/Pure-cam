package com.purecam.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.YuvImage
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.media.CamcorderProfile
import android.media.ExifInterface
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.pow

private fun IntArray?.has(v: Int): Boolean = this?.contains(v) == true

/** Rule-of-thirds grid. */
private class GridOverlay(ctx: Context) : View(ctx) {
    private val p = Paint().apply { color = Color.argb(110, 255, 255, 255); strokeWidth = 2f }
    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        c.drawLine(w / 3, 0f, w / 3, h, p)
        c.drawLine(2 * w / 3, 0f, 2 * w / 3, h, p)
        c.drawLine(0f, h / 3, w, h / 3, p)
        c.drawLine(0f, 2 * h / 3, w, 2 * h / 3, p)
    }
}

class MainActivity : Activity(), TextureView.SurfaceTextureListener {

    companion object {
        const val M_PHOTO = 0
        const val M_PORTRAIT = 1
        const val M_NIGHT = 2
        const val M_PRO = 3
        const val M_VIDEO = 4
        const val K_YUV = 0
        const val K_JPEG = 1
        const val K_PREVIEW = 2
        const val K_RECORD = 3
    }

    data class Look(
        val name: String, val ev: Int,
        val p: Float, val a: Float, val sat: Float, val sharp: Int
    )

    private val modeNames = listOf("PHOTO", "PORTRAIT", "NIGHT", "PRO", "VIDEO")
    private val looks = listOf(
        Look("Default", 0, 1.0f, 0.0f, 1.0f, 2),
        Look("Natural", -4, 1.3f, 0.30f, 1.05f, 3),
        Look("Vivid", -3, 1.2f, 0.45f, 1.2f, 4),
        Look("Soft", -3, 1.25f, 0.15f, 1.0f, 1)
    )
    private val nightLook = Look("Night", 4, 1.5f, 0.20f, 1.05f, 2)

    // ---------- views ----------
    private lateinit var texture: TextureView
    private lateinit var statusText: TextView
    private lateinit var countdownText: TextView
    private lateinit var grid: GridOverlay
    private lateinit var focusRing: View
    private lateinit var shutter: View
    private lateinit var thumb: ImageView
    private lateinit var flashPill: TextView
    private lateinit var timerPill: TextView
    private lateinit var flipPill: TextView
    private lateinit var zoomPills: List<TextView>
    private lateinit var modeViews: List<TextView>
    private lateinit var proPanel: LinearLayout
    private lateinit var evRow: LinearLayout
    private lateinit var evText: TextView
    private lateinit var isoText: TextView
    private lateinit var shutText: TextView
    private lateinit var isoSeek: SeekBar
    private lateinit var shutSeek: SeekBar
    private lateinit var autoChip: TextView
    private lateinit var rawChip: TextView
    private lateinit var wbChip: TextView

    // ---------- camera ----------
    private lateinit var cm: CameraManager
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var yuvReader: ImageReader? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var chars: CameraCharacteristics? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private val uiHandler = Handler(Looper.getMainLooper())
    private var opening = false
    private var sessionKind = -1

    // lens 0 = main, 1 = ultrawide, 2 = front
    private val lensIds = listOf("0", "2", "1")
    private val lensNames = listOf("1x", "0.5x", "Selfie")
    private var lensIndex = 0
    private var rearLens = 0

    // ---------- state ----------
    private var mode = M_PHOTO
    private var lookIndex = 1
    private var sharpIdx = 1
    private var showGrid = true
    private var video4k = false
    private var torchOn = false
    private var timerSec = 0
    private var counting = false
    private var evStep = 0
    private var zoom = 1f
    private var maxZoom = 1f
    private var didScale = false
    private var downX = 0f
    private var downY = 0f
    private var focusRegion: MeteringRectangle? = null

    // pro
    private var proAuto = true
    private var proRaw = false
    private var proIsoP = 8
    private var proShutP = 55
    private var proWbIndex = 0
    private val wbNames = listOf("Auto", "Bulb", "Fluo", "Sun", "Cloud")
    private val wbModes = listOf(
        CaptureRequest.CONTROL_AWB_MODE_AUTO, CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT,
        CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT, CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT,
        CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
    )

    // auto-scene info from preview
    @Volatile private var lastIso = 100
    @Volatile private var lastExpNs = 10_000_000L
    private var lastUi = 0L

    // capture
    @Volatile private var busy = false
    @Volatile private var merger: Merger? = null
    @Volatile private var expected = 0
    private var mw = 0
    private var mh = 0
    private var burstTag = ""
    private var burstMode = M_PHOTO
    private var pendingTag = ""
    private var pendingStamp = ""
    private var rawImg: Image? = null
    private var rawRes: TotalCaptureResult? = null

    // video
    private var recorder: MediaRecorder? = null
    private var recordingUri: Uri? = null
    private var recordingPfd: ParcelFileDescriptor? = null
    @Volatile private var recording = false
    private var recStart = 0L

    // gallery
    private var lastUri: Uri? = null
    private var lastIsVideo = false

    private val prefs by lazy { getSharedPreferences("purecam", MODE_PRIVATE) }

    private val watchdog = Runnable {
        val m = merger
        if (m != null && m.count > 0) finishMerge()
        else { merger = null; setBusy(false); toast("Capture timed out") }
    }

    private val recTick = object : Runnable {
        override fun run() {
            if (!recording) return
            val s = (System.currentTimeMillis() - recStart) / 1000
            statusText.text = "REC  %02d:%02d".format(s / 60, s % 60)
            uiHandler.postDelayed(this, 1000)
        }
    }

    private val scaleDetector by lazy {
        ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                didScale = true
                zoom = (zoom * d.scaleFactor).coerceIn(1f, maxZoom)
                focusRegion = null
                refreshPreview()
                return true
            }
        })
    }

    // ================= lifecycle =================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cm = getSystemService(CAMERA_SERVICE) as CameraManager
        showGrid = prefs.getBoolean("grid", true)
        lookIndex = prefs.getInt("look", 1)
        sharpIdx = prefs.getInt("sharp", 1)
        video4k = prefs.getBoolean("4k", false)
        buildUi()
        val need = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.CAMERA)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.RECORD_AUDIO)
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1)
    }

    override fun onResume() {
        super.onResume()
        thread = HandlerThread("camera").also { it.start() }
        handler = Handler(thread!!.looper)
        if (texture.isAvailable) openCamera()
        uiHandler.post(histTick)
    }

    override fun onPause() {
        uiHandler.removeCallbacks(histTick)
        if (recording) stopRecording()
        handler?.removeCallbacks(watchdog)
        merger = null
        busy = false
        counting = false
        closeCamera()
        thread?.quitSafely()
        try { thread?.join() } catch (_: InterruptedException) {}
        thread = null
        handler = null
        super.onPause()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED && texture.isAvailable) {
            openCamera()
        }
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { openCamera() }
    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}

    // ================= UI (Aperture layout) =================

    private val AMBER = Color.parseColor("#FFC83D")
    private val barLabels = arrayListOf("PRO", "PORTRAIT", "PHOTO", "VIDEO", "NIGHT")
    private var curLabel = "PHOTO"
    private var flashMode = 0
    private var ratioIdx = 0
    private val ratioNames = listOf("4:3 | 12MP", "1:1 | 9MP")
    private var drawerOpen = false
    private var shV = 0f
    private var warmV = 0f
    private var proMfP = 70
    private var proMfManual = false
    private var proTab = 0
    private var quickVideo = false
    private var lockedRec = false
    private var pendingStop = false
    private var holdFired = false
    private var tapConsumed = false
    private var shDownX = 0f
    private var previewH = 0
    private var dialOn = false
    private var dialBase = 1f
    private var dialDownX = 0f
    private var suppressSeek = false

    private lateinit var topFlash: TextView
    private lateinit var topRatio: TextView
    private lateinit var topChevron: TextView
    private lateinit var drawerBox: LinearLayout
    private lateinit var drawerHist: HistView
    private lateinit var miniHist: HistView
    private lateinit var nightBadge: TextView
    private lateinit var sliderBox: LinearLayout
    private lateinit var sBright: VSliderView
    private lateinit var sShadow: VSliderView
    private lateinit var sWarm: VSliderView
    private lateinit var zoomRow: LinearLayout
    private lateinit var zoomDial: ZoomDialView
    private lateinit var barStrip: LinearLayout
    private lateinit var proBox: LinearLayout
    private lateinit var proTabs: List<TextView>
    private lateinit var proSeek: SeekBar
    private lateinit var proAutoChip: TextView
    private lateinit var subL: TextView
    private lateinit var subR: TextView
    private lateinit var maskTop: View
    private lateinit var maskBottom: View
    private lateinit var flipBtn: TextView
    private lateinit var tTimer: TextView
    private lateinit var tLook: TextView
    private lateinit var tGrid: TextView
    private lateinit var tSharp: TextView

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun rounded(color: Int, radius: Int): GradientDrawable =
        GradientDrawable().apply { setColor(color); cornerRadius = radius.toFloat() }

    private fun pill(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextColor(Color.WHITE)
        textSize = 12f
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = rounded(Color.parseColor("#99202024"), dp(20))
        setOnClickListener { onClick() }
    }

    private fun isVid(): Boolean = mode == M_VIDEO || recording || quickVideo

    private val hideSliders = Runnable { sliderBox.visibility = View.GONE }

    private val holdRun = Runnable {
        if (!busy && !counting) {
            holdFired = true
            if (mode != M_VIDEO) quickVideo = true
            startRecording()
        }
    }

    private val dialRun = Runnable {
        if (lensIndex == 0) {
            dialOn = true
            zoomDial.zoom = zoom
            zoomDial.visibility = View.VISIBLE
            zoomDial.invalidate()
            zoomRow.alpha = 0f
        }
    }

    private val histTick = object : Runnable {
        override fun run() {
            if ((drawerOpen || mode == M_PRO) && texture.isAvailable) {
                try {
                    val bmp = texture.getBitmap(64, 48)
                    if (bmp != null) {
                        val px = IntArray(64 * 48)
                        bmp.getPixels(px, 0, 64, 0, 0, 64, 48)
                        bmp.recycle()
                        val h = IntArray(32)
                        for (p in px) {
                            val l = (((p shr 16) and 255) * 299 + ((p shr 8) and 255) * 587 + (p and 255) * 114) / 1000
                            h[l shr 3]++
                        }
                        drawerHist.bins = h; miniHist.bins = h
                        drawerHist.invalidate(); miniHist.invalidate()
                    }
                } catch (_: Throwable) {}
            }
            uiHandler.postDelayed(this, 600)
        }
    }

    private fun buildUi() {
        val sw = resources.displayMetrics.widthPixels
        val ph = sw * 4 / 3
        previewH = ph
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
        val match = ViewGroup.LayoutParams.MATCH_PARENT

        texture = TextureView(this)
        texture.surfaceTextureListener = this
        texture.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) { downX = e.x; downY = e.y; didScale = false }
            scaleDetector.onTouchEvent(e)
            if (e.actionMasked == MotionEvent.ACTION_UP && !didScale && e.pointerCount == 1) {
                val dx = e.x - downX
                val dy = e.y - downY
                if (dy > dp(80) && abs(dx) < dp(60)) setDrawer(true)
                else if (abs(dx) > dp(90) && abs(dy) < dp(70)) stepMode(if (dx < 0) 1 else -1)
                else if (abs(dx) < dp(20) && abs(dy) < dp(20)) {
                    if (drawerOpen) setDrawer(false) else { focusAt(e.x, e.y); showSliders(e.y) }
                }
            }
            true
        }
        root.addView(texture, FrameLayout.LayoutParams(sw, ph, Gravity.TOP))

        grid = GridOverlay(this)
        grid.visibility = if (showGrid) View.VISIBLE else View.GONE
        root.addView(grid, FrameLayout.LayoutParams(sw, ph, Gravity.TOP))

        maskTop = View(this).apply { setBackgroundColor(Color.parseColor("#CC000000")); visibility = View.GONE }
        maskBottom = View(this).apply { setBackgroundColor(Color.parseColor("#CC000000")); visibility = View.GONE }
        root.addView(maskTop, FrameLayout.LayoutParams(sw, (ph - sw) / 2, Gravity.TOP))
        root.addView(maskBottom, FrameLayout.LayoutParams(sw, (ph - sw) / 2, Gravity.TOP).apply { topMargin = ph - (ph - sw) / 2 })

        focusRing = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
                setStroke(dp(2), AMBER)
            }
            alpha = 0f
        }
        root.addView(focusRing, FrameLayout.LayoutParams(dp(70), dp(70)))

        // live sliders (Pixel style)
        sBright = VSliderView(this, "\u2600") { v ->
            evStep = (v * 20f).toInt()
            refreshPreview(); keepSliders()
        }
        sShadow = VSliderView(this, "\u25D0") { v -> shV = v; applyPreviewFilter(); keepSliders() }
        sWarm = VSliderView(this, "\uD83C\uDF21") { v -> warmV = v; applyPreviewFilter(); keepSliders() }
        sliderBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.parseColor("#99202024"), dp(22))
            setPadding(dp(4), dp(6), dp(4), dp(6))
            visibility = View.GONE
        }
        for (s in listOf(sBright, sShadow, sWarm)) sliderBox.addView(s, LinearLayout.LayoutParams(dp(44), dp(118)))
        root.addView(sliderBox, FrameLayout.LayoutParams(wrap, wrap, Gravity.TOP or Gravity.END).apply {
            topMargin = dp(80); rightMargin = dp(8) })

        // top bar: 4 icons
        val gear = pill("\u2699") { showSettings() }.apply { textSize = 18f }
        topFlash = pill("Flash Auto") {
            flashMode = (flashMode + 1) % 3
            torchOn = flashMode == 1
            refreshPreview()
        }
        topRatio = pill(ratioNames[0]) { cycleRatio() }
        topChevron = pill("\u25BE") { setDrawer(!drawerOpen) }.apply { textSize = 18f }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        top.addView(gear, LinearLayout.LayoutParams(dp(42), dp(38)).apply { setMargins(dp(4), 0, dp(4), 0) })
        top.addView(topFlash, LinearLayout.LayoutParams(0, dp(38), 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
        top.addView(topRatio, LinearLayout.LayoutParams(0, dp(38), 1.3f).apply { setMargins(dp(4), 0, dp(4), 0) })
        top.addView(topChevron, LinearLayout.LayoutParams(dp(42), dp(38)).apply { setMargins(dp(4), 0, dp(4), 0) })
        root.addView(top, FrameLayout.LayoutParams(match, wrap, Gravity.TOP))

        statusText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 11f
            setShadowLayer(5f, 0f, 0f, Color.BLACK)
        }
        root.addView(statusText, FrameLayout.LayoutParams(wrap, wrap, Gravity.TOP)
            .apply { topMargin = dp(58); leftMargin = dp(14) })

        miniHist = HistView(this).apply { visibility = View.GONE }
        root.addView(miniHist, FrameLayout.LayoutParams(dp(72), dp(28), Gravity.TOP or Gravity.END)
            .apply { topMargin = dp(58); rightMargin = dp(14) })

        nightBadge = pill("\u263E") { selectLabel("NIGHT") }.apply { textSize = 20f; visibility = View.GONE }
        root.addView(nightBadge, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP)
            .apply { topMargin = dp(104); leftMargin = dp(14) })

        // drawer
        tTimer = pill("") { timerSec = when (timerSec) { 0 -> 3; 3 -> 10; else -> 0 }; refreshDrawer() }
        tLook = pill("") { lookIndex = (lookIndex + 1) % looks.size; savePrefs(); refreshDrawer() }
        tGrid = pill("") { showGrid = !showGrid; grid.visibility = if (showGrid) View.VISIBLE else View.GONE; savePrefs(); refreshDrawer() }
        tSharp = pill("") { sharpIdx = (sharpIdx + 1) % 3; savePrefs(); refreshDrawer() }
        drawerHist = HistView(this)
        val tiles = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (t in listOf(tTimer, tLook, tGrid, tSharp)) {
            t.setPadding(dp(4), dp(14), dp(4), dp(14))
            tiles.addView(t, LinearLayout.LayoutParams(0, wrap, 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
        }
        val histLabel = TextView(this).apply { text = "Live histogram"; setTextColor(Color.parseColor("#AAFFFFFF")); textSize = 11f }
        val done = pill("Done") { setDrawer(false) }
        drawerBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.parseColor("#E6202024"), dp(26))
            setPadding(dp(12), dp(14), dp(12), dp(12))
            visibility = View.GONE
            addView(tiles)
            addView(histLabel, LinearLayout.LayoutParams(wrap, wrap).apply { topMargin = dp(12) })
            addView(drawerHist, LinearLayout.LayoutParams(match, dp(52)))
            addView(done, LinearLayout.LayoutParams(wrap, wrap).apply { topMargin = dp(8); gravity = Gravity.END })
        }
        root.addView(drawerBox, FrameLayout.LayoutParams(match, wrap, Gravity.TOP)
            .apply { topMargin = dp(60); leftMargin = dp(10); rightMargin = dp(10) })

        // zoom pill + dial
        zoomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(Color.parseColor("#99202024"), dp(26))
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        for (z in listOf("0.5", "1x", "2x", "5x")) {
            zoomRow.addView(TextView(this).apply {
                text = z; textSize = 12f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
                setTypeface(null, android.graphics.Typeface.BOLD)
            }, LinearLayout.LayoutParams(dp(42), dp(42)))
        }
        zoomRow.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { dialDownX = e.rawX; dialBase = zoom; dialOn = false; uiHandler.postDelayed(dialRun, 280) }
                MotionEvent.ACTION_MOVE -> if (dialOn) {
                    zoom = (dialBase * 2f.pow((e.rawX - dialDownX) / dp(110))).coerceIn(1f, maxZoom)
                    focusRegion = null
                    zoomDial.zoom = zoom; zoomDial.invalidate()
                    refreshPreview()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    uiHandler.removeCallbacks(dialRun)
                    if (dialOn) {
                        dialOn = false
                        zoomDial.visibility = View.GONE
                        zoomRow.alpha = 1f
                    } else if (e.actionMasked == MotionEvent.ACTION_UP) {
                        for (i in 0 until zoomRow.childCount) {
                            val ch = zoomRow.getChildAt(i)
                            if (e.x >= ch.left && e.x <= ch.right) onZoomPill(i)
                        }
                    }
                }
            }
            true
        }
        root.addView(zoomRow, FrameLayout.LayoutParams(wrap, wrap, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            .apply { topMargin = ph - dp(62) })
        zoomDial = ZoomDialView(this).apply { visibility = View.GONE }
        root.addView(zoomDial, FrameLayout.LayoutParams(dp(300), dp(60), Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            .apply { topMargin = ph - dp(66) })

        countdownText = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 96f; gravity = Gravity.CENTER
            setShadowLayer(10f, 0f, 0f, Color.BLACK); visibility = View.GONE
        }
        root.addView(countdownText, FrameLayout.LayoutParams(sw, ph, Gravity.TOP))

        // bottom deck
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(dp(12), dp(4), dp(12), dp(14))
        }

        // pro dials
        proBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        val names = listOf("ISO", "S", "MF", "EV", "WB")
        proAutoChip = pill("AUTO") { proAuto = !proAuto; updateProUi(); refreshPreview() }
        val trow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        trow.addView(proAutoChip, LinearLayout.LayoutParams(wrap, wrap).apply { setMargins(0, 0, dp(6), 0) })
        proTabs = names.mapIndexed { i, _ ->
            TextView(this).apply {
                textSize = 12f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
                setOnClickListener { proTab = i; updateProUi() }
            }
        }
        for (t in proTabs) trow.addView(t, LinearLayout.LayoutParams(0, wrap, 1f))
        proSeek = SeekBar(this).apply {
            max = 100
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    if (suppressSeek) return
                    when (proTab) {
                        0 -> { proIsoP = p; proAuto = false }
                        1 -> { proShutP = p; proAuto = false }
                        2 -> { proMfP = p; proMfManual = true }
                        3 -> evStep = ((p - 50) * 0.6f).toInt()
                        else -> proWbIndex = (p * 4 / 100).coerceIn(0, 4)
                    }
                    updateProUi(); refreshPreview()
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        proBox.addView(trow)
        proBox.addView(proSeek)
        panel.addView(proBox)

        // mode bar
        barStrip = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_HORIZONTAL }
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            addView(barStrip, FrameLayout.LayoutParams(match, wrap))
        }
        panel.addView(scroll)
        rebuildBar()

        // shutter deck
        thumb = ImageView(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#444444")) }
            clipToOutline = true
            outlineProvider = ViewOutlineProvider.BACKGROUND
            scaleType = ImageView.ScaleType.CENTER_CROP
            setOnClickListener { openLast() }
        }
        val left = FrameLayout(this)
        left.addView(thumb, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER))
        shutter = View(this)
        shutter.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (recording && lockedRec) { stopRecording(); tapConsumed = true }
                    else {
                        tapConsumed = false; holdFired = false; shDownX = e.rawX
                        uiHandler.postDelayed(holdRun, 350)
                    }
                }
                MotionEvent.ACTION_MOVE -> if (holdFired && !lockedRec && e.rawX - shDownX > dp(60)) {
                    lockedRec = true
                    toast("Locked - tap the shutter to stop")
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    uiHandler.removeCallbacks(holdRun)
                    if (!tapConsumed) {
                        if (holdFired) {
                            if (!lockedRec) { if (recording) stopRecording() else pendingStop = true }
                        } else if (e.actionMasked == MotionEvent.ACTION_UP) onShutter()
                    }
                }
            }
            true
        }
        flipBtn = TextView(this).apply {
            text = "\u21BB"; textSize = 24f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#26FFFFFF")) }
            setOnClickListener {
                if (!busy && !recording) {
                    animate().rotationBy(180f).setDuration(300).start()
                    if (lensIndex == 2) setLens(rearLens, 1f) else { rearLens = lensIndex; setLens(2, 1f) }
                }
            }
        }
        val right = FrameLayout(this)
        right.addView(flipBtn, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER))
        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        controls.addView(left, LinearLayout.LayoutParams(0, wrap, 1f))
        controls.addView(shutter, LinearLayout.LayoutParams(dp(76), dp(76)))
        controls.addView(right, LinearLayout.LayoutParams(0, wrap, 1f))
        panel.addView(controls, LinearLayout.LayoutParams(match, wrap).apply { topMargin = dp(2) })

        // sub toggle
        subL = TextView(this).apply { textSize = 11f; gravity = Gravity.CENTER; setPadding(dp(14), dp(5), dp(14), dp(5)) }
        subR = TextView(this).apply { textSize = 11f; gravity = Gravity.CENTER; setPadding(dp(14), dp(5), dp(14), dp(5)) }
        subL.setOnClickListener { if (mode == M_PRO) { if (proRaw) { proRaw = false; handler?.post { startSession() }; updateProUi() } } else selectLabel("PHOTO") }
        subR.setOnClickListener { if (mode == M_PRO) { if (!proRaw) { proRaw = true; handler?.post { startSession() }; updateProUi() } } else selectLabel("VIDEO") }
        val sub = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(Color.parseColor("#33FFFFFF"), dp(18))
            setPadding(dp(3), dp(3), dp(3), dp(3))
            addView(subL); addView(subR)
        }
        panel.addView(sub, LinearLayout.LayoutParams(wrap, wrap).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(8) })

        root.addView(panel, FrameLayout.LayoutParams(match, wrap, Gravity.BOTTOM))
        setContentView(root)

        refreshDrawer()
        styleShutter()
        updateProUi()
        updateLabels()
        updateRatioUi()
    }

    private fun rebuildBar() {
        barStrip.removeAllViews()
        for (label in barLabels) {
            barStrip.addView(TextView(this).apply {
                text = label; textSize = 13f
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setOnClickListener { selectLabel(label) }
            })
        }
        barStrip.addView(TextView(this).apply {
            text = "MORE \u229E"; textSize = 13f; setTextColor(Color.WHITE)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener { showMore() }
        })
        refreshBarColors()
    }

    private fun refreshBarColors() {
        for (i in 0 until barStrip.childCount) {
            val v = barStrip.getChildAt(i) as TextView
            val sel = i < barLabels.size && barLabels[i] == curLabel
            v.setTextColor(if (sel) AMBER else Color.WHITE)
            v.alpha = if (sel) 1f else 0.78f
            v.setTypeface(null, if (sel) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        }
    }

    private fun selectLabel(label: String) {
        if (busy || recording || counting) return
        val m = when (label) {
            "PRO" -> M_PRO; "PORTRAIT" -> M_PORTRAIT; "NIGHT" -> M_NIGHT
            "VIDEO", "PRO VIDEO" -> M_VIDEO
            else -> M_PHOTO
        }
        video4k = if (label == "PRO VIDEO") true else prefs.getBoolean("4k", false)
        curLabel = label
        selectMode(m)
        refreshBarColors()
        updateLabels()
    }

    private fun stepMode(dir: Int) {
        val i = barLabels.indexOf(curLabel)
        val n = (i + dir).coerceIn(0, barLabels.size - 1)
        if (n != i) selectLabel(barLabels[n])
    }

    private fun selectMode(i: Int) {
        if (busy || recording || counting || i == mode) { updateProUi(); return }
        mode = i
        proBox.visibility = if (mode == M_PRO) View.VISIBLE else View.GONE
        miniHist.visibility = if (mode == M_PRO) View.VISIBLE else View.GONE
        styleShutter()
        applyPreviewFilter()
        if (kindFor(mode) != sessionKind) handler?.post { startSession() } else refreshPreview()
        updateProUi()
        updateLabels()
    }

    private fun showMore() {
        val pinned = barLabels.contains("PRO VIDEO")
        val items = arrayOf(
            if (pinned) "Pro Video (4K) - unpin from bar" else "Pro Video (4K) - pin to bar",
            "Slow-Mo  (coming soon)", "Time-Lapse  (coming soon)", "Panorama  (coming soon)", "Dual-Rec  (coming soon)"
        )
        AlertDialog.Builder(this).setTitle("More modes").setItems(items) { _, which ->
            if (which == 0) {
                if (pinned) { barLabels.remove("PRO VIDEO"); if (curLabel == "PRO VIDEO") selectLabel("VIDEO") }
                else { barLabels.add("PRO VIDEO"); rebuildBar(); selectLabel("PRO VIDEO") }
                rebuildBar()
            } else toast("Not built yet - coming in a later version")
        }.setNegativeButton("Close", null).show()
    }

    private fun onZoomPill(i: Int) {
        when (i) {
            0 -> setLens(1, 1f)
            1 -> setLens(0, 1f)
            2 -> setLens(0, 2f)
            else -> setLens(0, 5f)
        }
    }

    private fun cycleRatio() {
        ratioIdx = (ratioIdx + 1) % ratioNames.size
        updateRatioUi()
    }

    private fun updateRatioUi() {
        topRatio.text = ratioNames[ratioIdx]
        val v = if (ratioIdx == 1) View.VISIBLE else View.GONE
        maskTop.visibility = v; maskBottom.visibility = v
    }

    private fun setDrawer(open: Boolean) {
        drawerOpen = open
        drawerBox.visibility = if (open) View.VISIBLE else View.GONE
        topChevron.text = if (open) "\u25B4" else "\u25BE"
        if (open) refreshDrawer()
    }

    private fun refreshDrawer() {
        tTimer.text = "Timer\n" + (if (timerSec == 0) "Off" else "${timerSec}s")
        tLook.text = "Look\n" + looks[lookIndex].name
        tGrid.text = "Grid\n" + (if (showGrid) "On" else "Off")
        tSharp.text = "Sharp\n" + listOf("Low", "Normal", "High")[sharpIdx]
    }

    private fun showSliders(y: Float) {
        val mergeMode = kindFor(mode) == K_YUV
        sShadow.visibility = if (mergeMode) View.VISIBLE else View.GONE
        sWarm.visibility = if (mergeMode) View.VISIBLE else View.GONE
        sliderBox.visibility = View.VISIBLE
        sliderBox.y = (y - dp(120)).coerceIn(dp(100).toFloat(), (previewH - dp(430)).coerceAtLeast(dp(100)).toFloat())
        keepSliders()
    }

    private fun keepSliders() {
        uiHandler.removeCallbacks(hideSliders)
        uiHandler.postDelayed(hideSliders, 4000)
    }

    /** Live preview feedback for the Shadows and Warmth sliders. */
    private fun applyPreviewFilter() {
        val merge = kindFor(mode) == K_YUV
        val w = if (merge) warmV else 0f
        val s = if (merge) shV else 0f
        val m = ColorMatrix(floatArrayOf(
            1f + 0.14f * w, 0f, 0f, 0f, 14f * s,
            0f, 1f, 0f, 0f, 14f * s,
            0f, 0f, 1f - 0.14f * w, 0f, 14f * s,
            0f, 0f, 0f, 1f, 0f))
        val p = Paint()
        p.colorFilter = ColorMatrixColorFilter(m)
        texture.setLayerType(View.LAYER_TYPE_HARDWARE, p)
    }

    private fun styleShutter() {
        val g = GradientDrawable()
        if (mode == M_VIDEO || recording) {
            g.setColor(Color.parseColor("#E53935"))
            if (recording) { g.shape = GradientDrawable.RECTANGLE; g.cornerRadius = dp(14).toFloat() }
            else g.shape = GradientDrawable.OVAL
            g.setStroke(dp(4), Color.WHITE)
        } else {
            g.shape = GradientDrawable.OVAL
            g.setColor(Color.WHITE)
            g.setStroke(dp(4), Color.parseColor("#999999"))
        }
        shutter.background = g
        shutter.alpha = if (busy) 0.35f else 1f
    }

    private fun updateProUi() {
        runOnUiThread {
            if (!::proTabs.isInitialized) return@runOnUiThread
            val c = chars
            val names = listOf("ISO", "S", "MF", "EV", "WB")
            for ((i, t) in proTabs.withIndex()) {
                val v = when (i) {
                    0 -> if (c != null) "${proIso(c)}" else "-"
                    1 -> if (c != null) fmtExp(proExp(c)) else "-"
                    2 -> if (proMfManual) (if (proMfP >= 98) "inf" else "$proMfP") else "AF"
                    3 -> "%+.1f".format(evStep / 10f)
                    else -> wbNames[proWbIndex]
                }
                t.text = names[i] + "\n" + v
                t.setTextColor(if (i == proTab) AMBER else Color.WHITE)
            }
            proAutoChip.text = if (proAuto) "AUTO" else "MANUAL"
            suppressSeek = true
            proSeek.progress = when (proTab) {
                0 -> proIsoP
                1 -> proShutP
                2 -> proMfP
                3 -> (evStep / 0.6f + 50f).toInt().coerceIn(0, 100)
                else -> proWbIndex * 25
            }
            suppressSeek = false
            if (mode == M_PRO) {
                subL.text = "Standard"; subR.text = "RAW"
                subL.setTextColor(if (!proRaw) Color.BLACK else Color.WHITE)
                subR.setTextColor(if (proRaw) Color.BLACK else Color.WHITE)
                subL.background = if (!proRaw) rounded(Color.WHITE, dp(15)) else null
                subR.background = if (proRaw) rounded(Color.WHITE, dp(15)) else null
            } else {
                val vid = mode == M_VIDEO
                subL.text = "Photo"; subR.text = "Video"
                subL.setTextColor(if (!vid) Color.BLACK else Color.WHITE)
                subR.setTextColor(if (vid) Color.BLACK else Color.WHITE)
                subL.background = if (!vid) rounded(Color.WHITE, dp(15)) else null
                subR.background = if (vid) rounded(Color.WHITE, dp(15)) else null
            }
        }
    }

    private fun proIso(c: CameraCharacteristics): Int {
        val r = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: return 100
        return r.lower + ((r.upper - r.lower) * proIsoP / 100f).toInt()
    }

    private fun proExp(c: CameraCharacteristics): Long {
        val r = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: return 10_000_000L
        val lo = r.lower.toDouble()
        val hi = minOf(r.upper.toDouble(), 500_000_000.0)
        return (lo * (hi / lo).pow(proShutP / 100.0)).toLong()
    }

    private fun fmtExp(ns: Long): String =
        if (ns >= 1_000_000_000L / 2) "%.1fs".format(ns / 1e9) else "1/${(1e9 / ns).toInt()}"

    private fun sceneName(): String {
        val expS = lastExpNs / 1e9
        return when {
            lastIso <= 150 && expS <= 1.0 / 100 -> "Bright"
            lastIso <= 400 && expS <= 1.0 / 40 -> "Normal"
            else -> "Low light"
        }
    }

    private fun framesFor(m: Int): Int = when (m) {
        M_NIGHT -> 8
        M_PORTRAIT -> 5
        else -> when (sceneName()) { "Bright" -> 4; "Normal" -> 6; else -> 8 }
    }

    private fun updateLabels() {
        runOnUiThread {
            if (!::topFlash.isInitialized) return@runOnUiThread
            topFlash.text = "Flash " + listOf("Auto", "On", "Off")[flashMode]
            if (!recording) {
                val expDen = if (lastExpNs > 0) (1e9 / lastExpNs).toInt() else 0
                statusText.text = when (mode) {
                    M_PHOTO, M_PORTRAIT, M_NIGHT -> "${sceneName()} - ${framesFor(mode)}-frame merge\nISO $lastIso  1/$expDen"
                    M_PRO -> "ISO $lastIso  1/$expDen"
                    else -> "Video ${if (video4k) "4K" else "1080p"}"
                }
            }
            val sel = when {
                lensIndex == 1 -> 0
                lensIndex == 0 && zoom >= 3.5f -> 3
                lensIndex == 0 && zoom >= 1.5f -> 2
                else -> 1
            }
            zoomRow.visibility = if (lensIndex == 2) View.GONE else View.VISIBLE
            for (i in 0 until zoomRow.childCount) {
                val t = zoomRow.getChildAt(i) as TextView
                t.setTextColor(if (i == sel) AMBER else Color.WHITE)
                if (i == sel && lensIndex == 0 && zoom > 1.05f && zoom != 2f && zoom != 5f) t.text = "%.1f".format(zoom)
                else t.text = listOf("0.5", "1x", "2x", "5x")[i]
            }
            val dark = (lastIso >= 800 || lastExpNs >= 50_000_000L) && mode != M_NIGHT && kindFor(mode) == K_YUV
            nightBadge.visibility = if (dark && !busy) View.VISIBLE else View.GONE
        }
    }

    private fun setBusy(b: Boolean) {
        busy = b
        runOnUiThread { styleShutter() }
    }

    private fun setStatus(s: String) { runOnUiThread { statusText.text = s } }

    private fun toast(msg: String) {
        runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
    }

    private fun setLens(index: Int, z: Float) {
        if (busy || recording) return
        if (index != lensIndex) {
            lensIndex = index
            if (index != 2) rearLens = index
            zoom = z
            focusRegion = null
            closeCamera()
            openCamera()
        } else {
            zoom = z.coerceAtMost(maxZoom)
            focusRegion = null
            refreshPreview()
        }
    }

    private fun showSettings() {
        val sharpNames = listOf("Low", "Normal", "High")
        val items = arrayOf(
            "Grid lines: ${if (showGrid) "On" else "Off"}",
            "Photo look: ${looks[lookIndex].name}",
            "Sharpness: ${sharpNames[sharpIdx]}",
            "Video quality: ${if (video4k) "4K" else "1080p"}",
            "Aspect ratio: ${ratioNames[ratioIdx]}",
            "Open Samsung Camera",
            "Camera info (Inspector)"
        )
        AlertDialog.Builder(this).setTitle("Settings").setItems(items) { _, which ->
            when (which) {
                0 -> { showGrid = !showGrid; grid.visibility = if (showGrid) View.VISIBLE else View.GONE; savePrefs(); showSettings() }
                1 -> { lookIndex = (lookIndex + 1) % looks.size; savePrefs(); showSettings() }
                2 -> { sharpIdx = (sharpIdx + 1) % 3; savePrefs(); showSettings() }
                3 -> { video4k = !video4k; savePrefs(); showSettings() }
                4 -> { cycleRatio(); showSettings() }
                5 -> try { startActivity(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)) }
                     catch (e: Throwable) { toast("Could not open Samsung Camera") }
                6 -> startActivity(Intent(this, InspectorActivity::class.java))
            }
        }.setNegativeButton("Close", null).show()
    }

    private fun savePrefs() {
        prefs.edit().putBoolean("grid", showGrid).putInt("look", lookIndex)
            .putInt("sharp", sharpIdx).putBoolean("4k", video4k).apply()
    }

    private fun openLast() {
        try {
            val u = lastUri
            if (u != null) {
                val i = Intent(Intent.ACTION_VIEW)
                i.setDataAndType(u, if (lastIsVideo) "video/*" else "image/*")
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                startActivity(i)
            } else {
                startActivity(Intent(Intent.ACTION_VIEW, MediaStore.Images.Media.EXTERNAL_CONTENT_URI))
            }
        } catch (e: Throwable) { toast("No gallery app found") }
    }

    private fun setLastMedia(uri: Uri, video: Boolean) {
        lastUri = uri
        lastIsVideo = video
        Thread {
            try {
                val bmp = contentResolver.loadThumbnail(uri, Size(256, 256), null)
                runOnUiThread { thumb.setImageBitmap(bmp) }
            } catch (_: Throwable) {}
        }.start()
    }

    // ================= camera =================

    private fun kindFor(m: Int): Int = when (m) {
        M_PRO -> K_JPEG
        M_VIDEO -> K_PREVIEW
        else -> K_YUV
    }

    private fun openCamera() {
        if (camera != null || opening || handler == null) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        try {
            val id = lensIds[lensIndex]
            val c = cm.getCameraCharacteristics(id)
            chars = c
            maxZoom = if (Build.VERSION.SDK_INT >= 30)
                (c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper ?: 1f).coerceAtMost(8f)
            else 1f
            if (zoom > maxZoom) zoom = maxZoom
            opening = true
            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(cd: CameraDevice) {
                    opening = false
                    camera = cd
                    startSession()
                }
                override fun onDisconnected(cd: CameraDevice) { opening = false; cd.close(); camera = null }
                override fun onError(cd: CameraDevice, error: Int) {
                    opening = false; cd.close(); camera = null
                    toast("Camera error $error")
                }
            }, handler)
            runOnUiThread { updateProUi() }
            updateLabels()
        } catch (e: Throwable) {
            opening = false
            toast("Open failed: $e")
        }
    }

    private fun closeReaders() {
        try { yuvReader?.close() } catch (_: Throwable) {}
        try { jpegReader?.close() } catch (_: Throwable) {}
        try { rawReader?.close() } catch (_: Throwable) {}
        yuvReader = null; jpegReader = null; rawReader = null
    }

    private fun closeCamera() {
        try { session?.close() } catch (_: Throwable) {}
        try { camera?.close() } catch (_: Throwable) {}
        closeReaders()
        try { previewSurface?.release() } catch (_: Throwable) {}
        session = null; camera = null; previewSurface = null; previewBuilder = null
        sessionKind = -1
    }

    private fun previewSizeFor(c: CameraCharacteristics): Size {
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        return map.getOutputSizes(SurfaceTexture::class.java)
            .filter { it.width * 3 == it.height * 4 && it.width <= 1600 }
            .maxByOrNull { it.width * it.height } ?: Size(1280, 960)
    }

    private fun startSession(recSurface: Surface? = null) {
        val cd = camera ?: return
        val c = chars ?: return
        try {
            try { session?.close() } catch (_: Throwable) {}
            session = null
            closeReaders()
            try { previewSurface?.release() } catch (_: Throwable) {}

            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
            val st = texture.surfaceTexture ?: return
            val ps = previewSizeFor(c)
            st.setDefaultBufferSize(ps.width, ps.height)
            val pv = Surface(st)
            previewSurface = pv
            val surfaces = ArrayList<Surface>()
            surfaces.add(pv)

            val kind = if (recSurface != null) K_RECORD else kindFor(mode)
            sessionKind = kind
            when (kind) {
                K_YUV -> {
                    val size = map.getOutputSizes(ImageFormat.YUV_420_888)
                        .filter { it.width % 4 == 0 && it.height % 4 == 0 }
                        .maxByOrNull { it.width.toLong() * it.height }!!
                    val r = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 8)
                    r.setOnImageAvailableListener({ rd -> onYuv(rd) }, handler)
                    yuvReader = r
                    surfaces.add(r.surface)
                }
                K_JPEG -> {
                    val size = map.getOutputSizes(ImageFormat.JPEG).maxByOrNull { it.width.toLong() * it.height }!!
                    val r = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2)
                    r.setOnImageAvailableListener({ rd -> onJpeg(rd) }, handler)
                    jpegReader = r
                    surfaces.add(r.surface)
                    val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                    if (proRaw && caps.has(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)) {
                        val rs = map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width.toLong() * it.height }
                        if (rs != null) {
                            val rr = ImageReader.newInstance(rs.width, rs.height, ImageFormat.RAW_SENSOR, 2)
                            rr.setOnImageAvailableListener({ rd -> onRaw(rd) }, handler)
                            rawReader = rr
                            surfaces.add(rr.surface)
                        }
                    }
                }
                K_RECORD -> surfaces.add(recSurface!!)
            }

            val template = if (kind == K_RECORD) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
            val b = cd.createCaptureRequest(template)
            b.addTarget(pv)
            if (kind == K_RECORD) b.addTarget(recSurface!!)
            previewBuilder = b
            cd.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    refreshPreview()
                    if (kind == K_RECORD) beginRecorder()
                }
                override fun onConfigureFailed(s: CameraCaptureSession) { toast("Session failed") }
            }, handler)
        } catch (e: Throwable) {
            toast("Session error: $e")
        }
    }

    private val previewCb = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
            res.get(CaptureResult.SENSOR_SENSITIVITY)?.let { lastIso = it }
            res.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { lastExpNs = it }
            val now = System.currentTimeMillis()
            if (now - lastUi > 800 && !busy && !recording) { lastUi = now; updateLabels() }
        }
    }

    private fun curLook(): Look {
        val l = if (mode == M_NIGHT) nightLook else looks[lookIndex]
        return l.copy(p = (l.p + shV * 0.4f).coerceIn(0.8f, 2.2f), sharp = (l.sharp + (sharpIdx - 1) * 2).coerceIn(0, 8))
    }

    private fun applySettings(b: CaptureRequest.Builder, burst: Boolean = false) {
        val c = chars ?: return
        val look = curLook()
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AF_MODE,
            if (isVid()) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)

        if (mode == M_PRO && proMfManual) {
            val minF = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            if (minF > 0f) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, minF * (100 - proMfP) / 100f)
            }
        }

        // white balance
        val awbOk = c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)
        val wb = if (mode == M_PRO) wbModes[proWbIndex] else CaptureRequest.CONTROL_AWB_MODE_AUTO
        b.set(CaptureRequest.CONTROL_AWB_MODE, if (awbOk.has(wb)) wb else CaptureRequest.CONTROL_AWB_MODE_AUTO)

        // exposure
        if (mode == M_PRO && !proAuto) {
            val exp = proExp(c)
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, proIso(c))
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(exp + 1_000_000L, 33_333_333L))
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            val range = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            val offset = if (mode == M_PHOTO || mode == M_PORTRAIT || mode == M_NIGHT) look.ev else 0
            val total = evStep + offset
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                if (range != null) total.coerceIn(range.lower, range.upper) else total)
        }

        // processing: merge frames stay "raw-ish", our own pipeline finishes them
        if (kindFor(mode) == K_YUV && !isVid()) {
            val edges = c.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
            val nrs = c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
            val tones = c.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
            if (edges.has(CaptureRequest.EDGE_MODE_OFF)) b.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
            if (nrs.has(CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL))
                b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)
            else if (nrs.has(CaptureRequest.NOISE_REDUCTION_MODE_FAST))
                b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
            if (tones.has(CaptureRequest.TONEMAP_MODE_HIGH_QUALITY))
                b.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_HIGH_QUALITY)
        }

        // night: allow longer exposures
        if (mode == M_NIGHT) {
            val ranges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            val r = ranges?.filter { it.upper == 30 }?.minByOrNull { it.lower }
            if (r != null) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, r)
        }

        // video stabilisation
        if (isVid()) {
            val st = c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
            if (st.has(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON))
                b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
        }

        // light (torch)
        if (c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) {
            b.set(CaptureRequest.FLASH_MODE,
                if (torchOn) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
        }

        if (Build.VERSION.SDK_INT >= 30) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)

        focusRegion?.let {
            b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(it))
            b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(it))
        }
        if (burst && c.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true) {
            b.set(CaptureRequest.CONTROL_AE_LOCK, true)
        }
    }

    private fun refreshPreview() {
        val b = previewBuilder ?: return
        val s = session ?: return
        try {
            applySettings(b)
            s.setRepeatingRequest(b.build(), previewCb, handler)
        } catch (_: Throwable) {}
        updateLabels()
    }

    private fun focusAt(x: Float, y: Float) {
        val c = chars ?: return
        val b = previewBuilder ?: return
        val s = session ?: return
        val a = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val nx = (x / texture.width).coerceIn(0f, 1f)
        val ny = (y / texture.height).coerceIn(0f, 1f)
        val so = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val ew = a.width() / zoom
        val eh = a.height() / zoom
        val ox = (a.width() - ew) / 2f
        val oy = (a.height() - eh) / 2f
        val sx: Float
        val sy: Float
        when (so) {
            90 -> { sx = ox + ny * ew; sy = oy + (1f - nx) * eh }
            270 -> { sx = ox + (1f - ny) * ew; sy = oy + nx * eh }
            else -> { sx = ox + nx * ew; sy = oy + ny * eh }
        }
        val half = a.width() / 16
        val l = (sx - half).toInt().coerceIn(0, a.width() - 2 * half)
        val t = (sy - half).toInt().coerceIn(0, a.height() - 2 * half)
        focusRegion = MeteringRectangle(Rect(l, t, l + 2 * half, t + 2 * half), MeteringRectangle.METERING_WEIGHT_MAX - 1)
        runOnUiThread {
            focusRing.x = x - dp(35)
            focusRing.y = y - dp(35)
            focusRing.animate().cancel()
            focusRing.alpha = 1f
            focusRing.animate().alpha(0f).setStartDelay(700).setDuration(500).start()
        }
        try {
            applySettings(b)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            s.capture(b.build(), null, handler)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            s.setRepeatingRequest(b.build(), previewCb, handler)
        } catch (e: Throwable) {
            toast("Focus failed: $e")
        }
    }

    // ================= shutter =================

    private fun onShutter() {
        if (mode == M_VIDEO) {
            if (recording) stopRecording() else startRecording()
            return
        }
        if (busy || counting) return
        if (timerSec > 0) {
            counting = true
            countdown(timerSec)
        } else takePhoto()
    }

    private fun countdown(n: Int) {
        if (n <= 0) {
            countdownText.visibility = View.GONE
            counting = false
            takePhoto()
            return
        }
        countdownText.text = n.toString()
        countdownText.visibility = View.VISIBLE
        uiHandler.postDelayed({ countdown(n - 1) }, 1000)
    }

    private fun takePhoto() {
        if (busy) return
        when (mode) {
            M_PRO -> takePro()
            M_PHOTO, M_PORTRAIT, M_NIGHT -> takeMerged()
        }
    }

    private fun stampNow(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    // ---- Pro: single JPEG (+ RAW DNG) ----
    private fun takePro() {
        val cd = camera ?: return
        val s = session ?: return
        val rd = jpegReader ?: return
        val c = chars ?: return
        try {
            pendingTag = "Pro_${lensNames[lensIndex]}"
            pendingStamp = stampNow()
            try { rawImg?.close() } catch (_: Throwable) {}
            rawImg = null; rawRes = null
            val b = cd.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            b.addTarget(rd.surface)
            val rr = rawReader
            if (proRaw && rr != null) b.addTarget(rr.surface)
            applySettings(b)
            b.set(CaptureRequest.JPEG_QUALITY, 97.toByte())
            b.set(CaptureRequest.JPEG_ORIENTATION, c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90)
            s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(ss: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                    if (proRaw && rawReader != null) { rawRes = res; tryWriteDng() }
                }
            }, handler)
        } catch (e: Throwable) {
            toast("Capture failed: $e")
        }
    }

    private fun onJpeg(r: ImageReader) {
        val img = try { r.acquireNextImage() } catch (_: Throwable) { null } ?: return
        try {
            val buf = img.planes[0].buffer
            val bytes = ByteArray(buf.remaining())
            buf.get(bytes)
            saveJpeg(bytes, "PureCam_${pendingTag}_${pendingStamp}.jpg")
        } catch (e: Throwable) {
            toast("Save failed: $e")
        } finally {
            img.close()
        }
    }

    private fun onRaw(r: ImageReader) {
        val img = try { r.acquireNextImage() } catch (_: Throwable) { null } ?: return
        rawImg = img
        tryWriteDng()
    }

    @Synchronized
    private fun tryWriteDng() {
        val img = rawImg ?: return
        val res = rawRes ?: return
        rawImg = null; rawRes = null
        try {
            val c = chars ?: return
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "PureCam_${pendingTag}_${pendingStamp}.dng")
                put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/PureCam")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                contentResolver.openOutputStream(uri)?.use { os ->
                    val dng = DngCreator(c, res)
                    dng.setOrientation(exifFor(c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90))
                    dng.writeImage(os, img)
                    dng.close()
                }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
                toast("RAW (DNG) saved")
            }
        } catch (e: Throwable) {
            toast("RAW failed: $e")
        } finally {
            img.close()
        }
    }

    // ---- Photo / Portrait / Night: burst + merge ----
    private fun takeMerged() {
        val cd = camera ?: return
        val s = session ?: return
        val rd = yuvReader ?: return
        try {
            val n = framesFor(mode)
            val noise = (1f + lastIso / 400f).coerceIn(1f, 3f)
            mw = rd.width
            mh = rd.height
            expected = n
            burstMode = mode
            burstTag = "${modeNames[mode].lowercase().replaceFirstChar { it.uppercase() }}_${lensNames[lensIndex]}_${n}f"
            merger = Merger(mw, mh, noise)
            setBusy(true)
            setStatus("Shooting $n frames - hold steady...")
            val reqs = ArrayList<CaptureRequest>()
            repeat(n) {
                val b = cd.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                b.addTarget(rd.surface)
                applySettings(b, true)
                reqs.add(b.build())
            }
            handler?.removeCallbacks(watchdog)
            handler?.postDelayed(watchdog, 12000)
            s.captureBurst(reqs, null, handler)
        } catch (e: Throwable) {
            merger = null
            setBusy(false)
            toast("Capture failed: $e")
        }
    }

    private fun onYuv(r: ImageReader) {
        val img = try { r.acquireNextImage() } catch (_: Throwable) { null } ?: return
        val m = merger
        if (m == null) { img.close(); return }
        try {
            m.add(img)
        } catch (e: Throwable) {
            toast("Merge error: $e")
        } finally {
            img.close()
        }
        setStatus("Merging ${m.count}/$expected ...")
        handler?.removeCallbacks(watchdog)
        if (m.count >= expected) finishMerge()
        else handler?.postDelayed(watchdog, 5000)
    }

    /** Merges and encodes; kept separate so the big merge buffers can be freed afterwards. */
    private fun mergeAndEncode(): ByteArray? {
        val m = merger ?: return null
        merger = null
        val look = curLook()
        val nv21 = m.finish(look.p, look.a, look.sat, look.sharp, warmV)
        val bos = ByteArrayOutputStream()
        val crop = if (ratioIdx == 1) { val l = ((mw - mh) / 2) and 1.inv(); Rect(l, 0, l + mh, mh) } else Rect(0, 0, mw, mh)
        YuvImage(nv21, ImageFormat.NV21, mw, mh, null).compressToJpeg(crop, 96, bos)
        return bos.toByteArray()
    }

    private fun finishMerge() {
        handler?.removeCallbacks(watchdog)
        try {
            setStatus("Processing...")
            val jpeg = mergeAndEncode() ?: return
            val c = chars
            val so = c?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val stamp = stampNow()
            var done = false
            if (burstMode == M_PORTRAIT) {
                setStatus("Blurring background...")
                try {
                    val out = Portrait.apply(jpeg, so)
                    if (out != null) {
                        saveJpeg(out, "PureCam_${burstTag}_$stamp.jpg")
                        done = true
                    } else {
                        toast("No person found - saved as normal photo")
                    }
                } catch (e: Throwable) {
                    toast("Portrait failed: $e")
                }
            }
            if (!done) saveJpeg(withOrientation(jpeg, so), "PureCam_${burstTag}_$stamp.jpg")
        } catch (e: Throwable) {
            toast("Process failed: $e")
        } finally {
            setBusy(false)
            updateLabels()
        }
    }

    private fun exifFor(so: Int): Int = when (so) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    private fun withOrientation(jpeg: ByteArray, so: Int): ByteArray {
        val f = File(cacheDir, "tmp_merge.jpg")
        f.writeBytes(jpeg)
        val ex = ExifInterface(f.absolutePath)
        ex.setAttribute(ExifInterface.TAG_ORIENTATION, exifFor(so).toString())
        ex.saveAttributes()
        val out = f.readBytes()
        f.delete()
        return out
    }

    private fun saveJpeg(bytes: ByteArray, name: String) {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/PureCam")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        if (uri != null) {
            contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
            toast("Saved: $name")
            setLastMedia(uri, false)
        }
    }

    // ================= video =================

    private fun startRecording() {
        if (recording || camera == null || busy) return
        val c = chars ?: return
        try {
            val id = lensIds[lensIndex].toInt()
            val quality = when {
                video4k && CamcorderProfile.hasProfile(id, CamcorderProfile.QUALITY_2160P) -> CamcorderProfile.QUALITY_2160P
                CamcorderProfile.hasProfile(id, CamcorderProfile.QUALITY_1080P) -> CamcorderProfile.QUALITY_1080P
                else -> CamcorderProfile.QUALITY_720P
            }
            val prof = CamcorderProfile.get(id, quality) ?: run { toast("No video profile"); return }
            val hasAudio = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, "PureCam_${stampNow()}.mp4")
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/PureCam")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return
            val pfd = contentResolver.openFileDescriptor(uri, "w") ?: return
            val mr = MediaRecorder()
            if (hasAudio) mr.setAudioSource(MediaRecorder.AudioSource.MIC)
            mr.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mr.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            mr.setVideoSize(prof.videoFrameWidth, prof.videoFrameHeight)
            mr.setVideoFrameRate(prof.videoFrameRate)
            mr.setVideoEncodingBitRate(prof.videoBitRate)
            if (hasAudio) {
                mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                mr.setAudioEncodingBitRate(prof.audioBitRate)
                mr.setAudioSamplingRate(prof.audioSampleRate)
                mr.setAudioChannels(prof.audioChannels)
            }
            mr.setOrientationHint(c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90)
            mr.setOutputFile(pfd.fileDescriptor)
            mr.prepare()
            recorder = mr
            recordingUri = uri
            recordingPfd = pfd
            handler?.post { startSession(mr.surface) }
        } catch (e: Throwable) {
            toast("Video start failed: $e")
        }
    }

    private fun beginRecorder() {
        try {
            recorder?.start()
            recording = true
            recStart = System.currentTimeMillis()
            runOnUiThread { styleShutter(); uiHandler.post(recTick); if (pendingStop && !lockedRec) { pendingStop = false; stopRecording() } }
        } catch (e: Throwable) {
            toast("Record failed: $e")
            try { recorder?.release() } catch (_: Throwable) {}
            try { recordingPfd?.close() } catch (_: Throwable) {}
            recordingUri?.let { try { contentResolver.delete(it, null, null) } catch (_: Throwable) {} }
            recorder = null; recordingUri = null; recordingPfd = null
            recording = false
            quickVideo = false; pendingStop = false; lockedRec = false
            handler?.post { startSession() }
        }
    }

    private fun stopRecording() {
        if (!recording) return
        recording = false
        lockedRec = false; quickVideo = false; pendingStop = false
        uiHandler.removeCallbacks(recTick)
        val mr = recorder
        val uri = recordingUri
        val pfd = recordingPfd
        recorder = null; recordingUri = null; recordingPfd = null
        try { session?.stopRepeating() } catch (_: Throwable) {}
        try { session?.abortCaptures() } catch (_: Throwable) {}
        try { mr?.stop() } catch (_: Throwable) {}
        try { mr?.reset(); mr?.release() } catch (_: Throwable) {}
        try { pfd?.close() } catch (_: Throwable) {}
        if (uri != null) {
            try {
                val v = ContentValues()
                v.put(MediaStore.Video.Media.IS_PENDING, 0)
                contentResolver.update(uri, v, null, null)
                setLastMedia(uri, true)
                toast("Video saved")
            } catch (_: Throwable) {}
        }
        styleShutter()
        updateLabels()
        handler?.post { startSession() }
    }
}


/** One vertical Pixel-style slider (-1..1). */
private class VSliderView(ctx: Context, private val symbol: String, private val onChange: (Float) -> Unit) : View(ctx) {
    var value = 0f
    private val d = ctx.resources.displayMetrics.density
    private val track = Paint().apply { color = Color.argb(130, 255, 255, 255); strokeWidth = 3f * d; strokeCap = Paint.Cap.ROUND }
    private val knob = Paint().apply { color = Color.parseColor("#FFC83D"); isAntiAlias = true }
    private val txt = Paint().apply { color = Color.parseColor("#FFC83D"); textSize = 16f * d; textAlign = Paint.Align.CENTER; isAntiAlias = true }
    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val top = 30f * d
        val bot = height - 8f * d
        c.drawText(symbol, cx, 20f * d, txt)
        c.drawLine(cx, top, cx, bot, track)
        val y = top + (1f - (value + 1f) / 2f) * (bot - top)
        c.drawCircle(cx, y, 8f * d, knob)
    }
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val top = 30f * d
        val bot = height - 8f * d
        value = (1f - 2f * ((e.y - top) / (bot - top))).coerceIn(-1f, 1f)
        parent.requestDisallowInterceptTouchEvent(true)
        onChange(value)
        invalidate()
        return true
    }
}

/** Small live luminance histogram. */
private class HistView(ctx: Context) : View(ctx) {
    var bins = IntArray(32)
    private val p = Paint().apply { color = Color.argb(210, 245, 245, 247) }
    override fun onDraw(c: Canvas) {
        val mx = (bins.maxOrNull() ?: 1).coerceAtLeast(1)
        val bw = width / 32f
        for (i in 0 until 32) {
            val h = height * bins[i] / mx.toFloat()
            c.drawRect(i * bw, height - h, i * bw + bw * 0.8f, height.toFloat(), p)
        }
    }
}

/** Precision zoom dial shown while pressing and dragging the zoom pill. */
private class ZoomDialView(ctx: Context) : View(ctx) {
    var zoom = 1f
    private val d = ctx.resources.displayMetrics.density
    private val tick = Paint().apply { color = Color.WHITE; strokeWidth = 2f * d; isAntiAlias = true }
    private val minor = Paint().apply { color = Color.argb(110, 255, 255, 255); strokeWidth = 1.5f * d }
    private val txt = Paint().apply {
        color = Color.parseColor("#FFC83D"); textSize = 15f * d; textAlign = Paint.Align.CENTER
        isAntiAlias = true; isFakeBoldText = true
    }
    init {
        background = GradientDrawable().apply { setColor(Color.parseColor("#E6202024")); cornerRadius = 30f * d }
    }
    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        c.drawText("%.1fx".format(zoom), cx, 22f * d, txt)
        for (i in 0..40) {
            val z = 0.5f * 2f.pow(i / 5f)
            val x = cx + log2(z / zoom) * 110f * d
            if (x < 0f || x > width) continue
            val major = i % 5 == 0
            c.drawLine(x, if (major) 30f * d else 38f * d, x, 54f * d, if (major) tick else minor)
        }
    }
}
