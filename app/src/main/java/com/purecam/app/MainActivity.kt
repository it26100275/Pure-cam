package com.purecam.app

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.YuvImage
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.media.ExifInterface
import android.media.ImageReader
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun IntArray?.has(v: Int): Boolean = this?.contains(v) == true

class MainActivity : Activity(), TextureView.SurfaceTextureListener {

    data class Look(
        val name: String, val ev: Int,
        val p: Float, val a: Float, val sat: Float, val sharp: Int,
        val edge: Int?, val nr: Int?, val tone: Int?
    )

    private val looks = listOf(
        Look("Default", 0, 1.0f, 0.0f, 1.0f, 2, null, null, null),
        Look("Natural", -4, 1.3f, 0.30f, 1.05f, 3,
            CaptureRequest.EDGE_MODE_FAST, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY, CaptureRequest.TONEMAP_MODE_HIGH_QUALITY),
        Look("Vivid", -3, 1.2f, 0.45f, 1.2f, 4,
            CaptureRequest.EDGE_MODE_FAST, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY, CaptureRequest.TONEMAP_MODE_HIGH_QUALITY),
        Look("Soft", -3, 1.25f, 0.15f, 1.0f, 1,
            CaptureRequest.EDGE_MODE_OFF, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY, CaptureRequest.TONEMAP_MODE_HIGH_QUALITY)
    )

    private lateinit var texture: TextureView
    private lateinit var statusText: TextView
    private lateinit var evText: TextView
    private lateinit var lensBtn: Button
    private lateinit var modeBtn: Button
    private lateinit var lookBtn: Button
    private lateinit var shutter: View
    private lateinit var cm: CameraManager

    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var jpegReader: ImageReader? = null
    private var yuvReader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var chars: CameraCharacteristics? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    // Back cameras on this phone: ID 0 = main, ID 2 = ultrawide
    private val lensIds = listOf("0", "2")
    private val lensNames = listOf("1x", "0.5x")
    private var lensIndex = 0

    private var modeMerge = true   // true = "Best" (multi-frame merge), false = "Std" (single JPEG)
    private var lookIndex = 1
    private var evStep = 0
    private var zoom = 1f
    private var maxZoom = 1f
    private var didScale = false
    private var focusRegion: MeteringRectangle? = null

    @Volatile private var lastIso = 100
    @Volatile private var lastExpNs = 10_000_000L
    private var lastUi = 0L

    @Volatile private var busy = false
    @Volatile private var merger: Merger? = null
    @Volatile private var expected = 0
    private var mw = 0
    private var mh = 0
    private var burstTag = ""
    private var pendingTag = ""

    private val watchdog = Runnable {
        val m = merger
        if (m != null && m.count > 0) finishMerge()
        else { merger = null; setBusy(false); toast("Capture timed out") }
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cm = getSystemService(CAMERA_SERVICE) as CameraManager
        buildUi()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        }
    }

    // ---------------- UI ----------------

    private fun smallButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        textSize = 11f
        isAllCaps = false
        setPadding(4, 0, 4, 0)
        setOnClickListener { onClick() }
    }

    private fun buildUi() {
        val w = resources.displayMetrics.widthPixels
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        texture = TextureView(this)
        texture.surfaceTextureListener = this
        texture.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) didScale = false
            scaleDetector.onTouchEvent(e)
            if (e.actionMasked == MotionEvent.ACTION_UP && !didScale && e.pointerCount == 1) {
                focusAt(e.x, e.y)
            }
            true
        }
        root.addView(texture, FrameLayout.LayoutParams(w, w * 4 / 3, Gravity.TOP))

        statusText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
            setPadding(20, 40, 20, 10)
            setShadowLayer(4f, 0f, 0f, Color.BLACK)
        }
        root.addView(statusText, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 12, 16, 36)
            setBackgroundColor(Color.parseColor("#CC000000"))
        }
        evText = TextView(this).apply {
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            text = "EV 0.0"
        }
        val seek = SeekBar(this).apply {
            max = 40
            progress = 20
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    evStep = p - 20
                    evText.text = "EV %.1f".format(evStep / 10f)
                    refreshPreview()
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        lensBtn = smallButton("") {
            lensIndex = 1 - lensIndex
            focusRegion = null
            zoom = 1f
            closeCamera()
            openCamera()
        }
        modeBtn = smallButton("") {
            if (!busy) {
                modeMerge = !modeMerge
                handler?.post { startSession() }
                updateLabels()
            }
        }
        lookBtn = smallButton("") {
            lookIndex = (lookIndex + 1) % looks.size
            refreshPreview()
        }
        val infoBtn = smallButton("Info") {
            startActivity(Intent(this@MainActivity, InspectorActivity::class.java))
        }
        shutter = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
                setStroke(10, Color.parseColor("#888888"))
            }
            setOnClickListener { takePhoto() }
        }

        val lp = { LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) }
        row.addView(lensBtn, lp())
        row.addView(modeBtn, lp())
        row.addView(shutter, LinearLayout.LayoutParams(170, 170).apply { setMargins(12, 0, 12, 0) })
        row.addView(lookBtn, lp())
        row.addView(infoBtn, lp())

        panel.addView(evText)
        panel.addView(seek)
        panel.addView(row)
        root.addView(panel, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        setContentView(root)
        updateLabels()
    }

    private fun sceneName(): String {
        val expS = lastExpNs / 1e9
        return when {
            lastIso <= 150 && expS <= 1.0 / 100 -> "Bright"
            lastIso <= 400 && expS <= 1.0 / 40 -> "Normal"
            else -> "Low light"
        }
    }

    private fun framesForScene(): Int = when (sceneName()) {
        "Bright" -> 4
        "Normal" -> 6
        else -> 8
    }

    private fun updateLabels() {
        runOnUiThread {
            lensBtn.text = "Lens ${lensNames[lensIndex]}"
            modeBtn.text = if (modeMerge) "Best" else "Std"
            lookBtn.text = looks[lookIndex].name
            val expDen = if (lastExpNs > 0) (1e9 / lastExpNs).toInt() else 0
            val line1 = "${if (modeMerge) "Best (merge)" else "Standard"} | ${looks[lookIndex].name} | " +
                "${lensNames[lensIndex]} | zoom %.1fx".format(zoom)
            val line2 = if (modeMerge) "Auto: ${sceneName()} -> ${framesForScene()} frames  (ISO $lastIso, 1/$expDen s)"
                        else "Auto: ISO $lastIso, 1/$expDen s"
            statusText.text = line1 + "\n" + line2
        }
    }

    private fun setBusy(b: Boolean) {
        busy = b
        runOnUiThread { shutter.alpha = if (b) 0.35f else 1f }
    }

    private fun setStatus(s: String) {
        runOnUiThread { statusText.text = s }
    }

    // ---------------- lifecycle ----------------

    override fun onResume() {
        super.onResume()
        thread = HandlerThread("camera").also { it.start() }
        handler = Handler(thread!!.looper)
        if (texture.isAvailable) openCamera()
    }

    override fun onPause() {
        handler?.removeCallbacks(watchdog)
        merger = null
        busy = false
        closeCamera()
        thread?.quitSafely()
        try { thread?.join() } catch (_: InterruptedException) {}
        thread = null
        handler = null
        super.onPause()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (results.isNotEmpty() && results[0] == PackageManager.PERMISSION_GRANTED && texture.isAvailable) {
            openCamera()
        }
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { openCamera() }
    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}

    // ---------------- camera ----------------

    private fun openCamera() {
        if (camera != null || handler == null) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        try {
            val id = lensIds[lensIndex]
            val c = cm.getCameraCharacteristics(id)
            chars = c
            maxZoom = if (Build.VERSION.SDK_INT >= 30)
                (c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper ?: 1f).coerceAtMost(4f)
            else 1f
            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(cd: CameraDevice) {
                    camera = cd
                    startSession()
                }
                override fun onDisconnected(cd: CameraDevice) { cd.close(); camera = null }
                override fun onError(cd: CameraDevice, error: Int) {
                    cd.close(); camera = null
                    toast("Camera error $error")
                }
            }, handler)
            updateLabels()
        } catch (e: Throwable) {
            toast("Open failed: $e")
        }
    }

    private fun closeCamera() {
        try { session?.close() } catch (_: Throwable) {}
        try { camera?.close() } catch (_: Throwable) {}
        try { jpegReader?.close() } catch (_: Throwable) {}
        try { yuvReader?.close() } catch (_: Throwable) {}
        try { previewSurface?.release() } catch (_: Throwable) {}
        session = null; camera = null; jpegReader = null; yuvReader = null
        previewSurface = null; previewBuilder = null
    }

    private fun previewSizeFor(c: CameraCharacteristics): Size {
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        return map.getOutputSizes(SurfaceTexture::class.java)
            .filter { it.width * 3 == it.height * 4 && it.width <= 1600 }
            .maxByOrNull { it.width * it.height } ?: Size(1280, 960)
    }

    /** (Re)creates the capture session for the current mode. */
    private fun startSession() {
        val cd = camera ?: return
        val c = chars ?: return
        try {
            try { session?.close() } catch (_: Throwable) {}
            session = null
            try { jpegReader?.close() } catch (_: Throwable) {}
            try { yuvReader?.close() } catch (_: Throwable) {}
            jpegReader = null; yuvReader = null
            try { previewSurface?.release() } catch (_: Throwable) {}

            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
            val st = texture.surfaceTexture ?: return
            val ps = previewSizeFor(c)
            st.setDefaultBufferSize(ps.width, ps.height)
            val pv = Surface(st)
            previewSurface = pv
            val surfaces = ArrayList<Surface>()
            surfaces.add(pv)

            if (modeMerge) {
                val size = map.getOutputSizes(ImageFormat.YUV_420_888)
                    .filter { it.width % 4 == 0 && it.height % 4 == 0 }
                    .maxByOrNull { it.width.toLong() * it.height }!!
                val r = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 8)
                r.setOnImageAvailableListener({ rd -> onYuv(rd) }, handler)
                yuvReader = r
                surfaces.add(r.surface)
            } else {
                val size = map.getOutputSizes(ImageFormat.JPEG).maxByOrNull { it.width.toLong() * it.height }!!
                val r = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2)
                r.setOnImageAvailableListener({ rd -> onJpeg(rd) }, handler)
                jpegReader = r
                surfaces.add(r.surface)
            }

            val b = cd.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(pv)
            previewBuilder = b
            cd.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    refreshPreview()
                }
                override fun onConfigureFailed(s: CameraCaptureSession) { toast("Session failed") }
            }, handler)
        } catch (e: Throwable) {
            toast("Session error: $e")
        }
    }

    private val previewCb = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
            res.get(android.hardware.camera2.CaptureResult.SENSOR_SENSITIVITY)?.let { lastIso = it }
            res.get(android.hardware.camera2.CaptureResult.SENSOR_EXPOSURE_TIME)?.let { lastExpNs = it }
            val now = System.currentTimeMillis()
            if (now - lastUi > 700 && !busy) { lastUi = now; updateLabels() }
        }
    }

    private fun applySettings(b: CaptureRequest.Builder, burst: Boolean = false) {
        val c = chars ?: return
        val look = looks[lookIndex]
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)

        val edges = c.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
        val nrs = c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
        val tones = c.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)

        if (modeMerge) {
            // Raw-ish frames for merging: our own merge + sharpening do the work.
            if (edges.has(CaptureRequest.EDGE_MODE_OFF)) b.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
            if (nrs.has(CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL))
                b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)
            else if (nrs.has(CaptureRequest.NOISE_REDUCTION_MODE_FAST))
                b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
            if (tones.has(CaptureRequest.TONEMAP_MODE_HIGH_QUALITY))
                b.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_HIGH_QUALITY)
        } else {
            look.edge?.let { if (edges.has(it)) b.set(CaptureRequest.EDGE_MODE, it) }
            look.nr?.let { if (nrs.has(it)) b.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
            look.tone?.let { if (tones.has(it)) b.set(CaptureRequest.TONEMAP_MODE, it) }
        }

        val range = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val total = evStep + look.ev
        b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
            if (range != null) total.coerceIn(range.lower, range.upper) else total)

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
        if (so == 90) { sx = ox + ny * ew; sy = oy + (1f - nx) * eh }
        else { sx = ox + nx * ew; sy = oy + ny * eh }
        val half = a.width() / 16
        val l = (sx - half).toInt().coerceIn(0, a.width() - 2 * half)
        val t = (sy - half).toInt().coerceIn(0, a.height() - 2 * half)
        focusRegion = MeteringRectangle(Rect(l, t, l + 2 * half, t + 2 * half), MeteringRectangle.METERING_WEIGHT_MAX - 1)
        try {
            applySettings(b)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            s.capture(b.build(), null, handler)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            s.setRepeatingRequest(b.build(), previewCb, handler)
            toast("Focus set")
        } catch (e: Throwable) {
            toast("Focus failed: $e")
        }
    }

    // ---------------- capture ----------------

    private fun takePhoto() {
        if (busy) return
        if (modeMerge) takeMerged() else takeStandard()
    }

    private fun takeStandard() {
        val cd = camera ?: return
        val s = session ?: return
        val rd = jpegReader ?: return
        val c = chars ?: return
        try {
            pendingTag = "Std_${lensNames[lensIndex]}_${looks[lookIndex].name}"
            val b = cd.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            b.addTarget(rd.surface)
            applySettings(b)
            b.set(CaptureRequest.JPEG_QUALITY, 97.toByte())
            b.set(CaptureRequest.JPEG_ORIENTATION, c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90)
            s.capture(b.build(), null, handler)
        } catch (e: Throwable) {
            toast("Capture failed: $e")
        }
    }

    private fun takeMerged() {
        val cd = camera ?: return
        val s = session ?: return
        val rd = yuvReader ?: return
        try {
            val n = framesForScene()
            val iso = lastIso
            val noise = (1f + iso / 400f).coerceIn(1f, 3f)
            mw = rd.width
            mh = rd.height
            expected = n
            burstTag = "Best_${lensNames[lensIndex]}_${looks[lookIndex].name}_${n}f"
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
            handler?.postDelayed(watchdog, 9000)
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
        else handler?.postDelayed(watchdog, 4000)
    }

    private fun finishMerge() {
        handler?.removeCallbacks(watchdog)
        val m = merger ?: return
        merger = null
        try {
            setStatus("Processing...")
            val look = looks[lookIndex]
            val nv21 = m.finish(look.p, look.a, look.sat, look.sharp)
            val bos = ByteArrayOutputStream()
            YuvImage(nv21, ImageFormat.NV21, mw, mh, null)
                .compressToJpeg(Rect(0, 0, mw, mh), 96, bos)
            val bytes = withOrientation(bos.toByteArray())
            saveBytes(bytes, "PureCam_$burstTag")
        } catch (e: Throwable) {
            toast("Process failed: $e")
        } finally {
            setBusy(false)
            updateLabels()
        }
    }

    private fun withOrientation(jpeg: ByteArray): ByteArray {
        val so = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val value = when (so) {
            90 -> ExifInterface.ORIENTATION_ROTATE_90
            180 -> ExifInterface.ORIENTATION_ROTATE_180
            270 -> ExifInterface.ORIENTATION_ROTATE_270
            else -> ExifInterface.ORIENTATION_NORMAL
        }
        val f = File(cacheDir, "tmp_merge.jpg")
        f.writeBytes(jpeg)
        val ex = ExifInterface(f.absolutePath)
        ex.setAttribute(ExifInterface.TAG_ORIENTATION, value.toString())
        ex.saveAttributes()
        val out = f.readBytes()
        f.delete()
        return out
    }

    private fun onJpeg(r: ImageReader) {
        val img = try { r.acquireNextImage() } catch (_: Throwable) { null } ?: return
        try {
            val buf = img.planes[0].buffer
            val bytes = ByteArray(buf.remaining())
            buf.get(bytes)
            saveBytes(bytes, "PureCam_$pendingTag")
        } catch (e: Throwable) {
            toast("Save failed: $e")
        } finally {
            img.close()
        }
    }

    private fun saveBytes(bytes: ByteArray, base: String) {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "${base}_$stamp.jpg"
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
        }
    }

    private fun toast(msg: String) {
        runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
    }
}
