package com.purecam.app

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.ImageFormat
import android.graphics.Typeface
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class InspectorActivity : Activity() {

    private var report = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        report = try {
            buildReport()
        } catch (e: Throwable) {
            "Error while reading cameras:\n$e"
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val copyBtn = Button(this).apply {
            text = "Copy report"
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("PureCam report", report))
                Toast.makeText(this@InspectorActivity, "Copied", Toast.LENGTH_SHORT).show()
            }
        }
        val shareBtn = Button(this).apply {
            text = "Share report"
            setOnClickListener {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, report)
                }
                startActivity(Intent.createChooser(send, "Share report"))
            }
        }
        row.addView(copyBtn)
        row.addView(shareBtn)

        val text = TextView(this).apply {
            this.text = report
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(this).apply { addView(text) }

        root.addView(row)
        root.addView(
            scroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        setContentView(root)
    }

    private fun buildReport(): String {
        val sb = StringBuilder()
        sb.appendLine("=== PureCam Inspector ===")
        sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
        sb.appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        sb.appendLine()

        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager

        if (Build.VERSION.SDK_INT >= 30) {
            sb.appendLine("Concurrent camera sets: ${cm.concurrentCameraIds}")
            sb.appendLine()
        }

        for (id in cm.cameraIdList) {
            val c = cm.getCameraCharacteristics(id)
            sb.appendLine("---------- Camera ID $id ----------")
            sb.appendLine("Facing: " + when (c.get(CameraCharacteristics.LENS_FACING)) {
                CameraCharacteristics.LENS_FACING_BACK -> "BACK"
                CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
                CameraCharacteristics.LENS_FACING_EXTERNAL -> "EXTERNAL"
                else -> "?"
            })
            sb.appendLine("Hardware level: " + hwLevel(c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)))

            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList() ?: emptyList()
            sb.appendLine("Capabilities: " + caps.joinToString(", ") { capName(it) })

            val phys = c.physicalCameraIds
            if (phys.isNotEmpty()) sb.appendLine("Physical camera IDs (logical camera): $phys")

            sb.appendLine("Focal lengths (mm): " +
                (c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.joinToString() ?: "?"))
            sb.appendLine("Sensor size (mm): " + c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE))
            sb.appendLine("Pixel array: " + c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE))
            sb.appendLine("ISO range: " + c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE))
            val exp = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            sb.appendLine("Exposure time range (ns): $exp")
            sb.appendLine("Exposure compensation: " +
                c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) +
                " step " + c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP))
            sb.appendLine("Min focus distance (diopters): " +
                c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE))
            sb.appendLine("Max digital zoom: " + c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM))
            if (Build.VERSION.SDK_INT >= 30) {
                sb.appendLine("Zoom ratio range: " + c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE))
            }
            sb.appendLine("Edge modes: " +
                (c.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)?.joinToString() ?: "?") +
                "  (0=OFF 1=FAST 2=HIGH_QUALITY 3=ZSL)")
            sb.appendLine("Noise reduction modes: " +
                (c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.joinToString() ?: "?") +
                "  (0=OFF 1=FAST 2=HIGH_QUALITY 3=MINIMAL 4=ZSL)")
            sb.appendLine("Tonemap modes: " +
                (c.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)?.joinToString() ?: "?") +
                "  (0=CONTRAST_CURVE 1=FAST 2=HIGH_QUALITY 3=GAMMA 4=PRESET)")

            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            if (map != null) {
                sb.appendLine("Max JPEG: " + maxSize(map.getOutputSizes(ImageFormat.JPEG)))
                sb.appendLine("Max YUV_420_888: " + maxSize(map.getOutputSizes(ImageFormat.YUV_420_888)))
                sb.appendLine("Max RAW_SENSOR: " + maxSize(map.getOutputSizes(ImageFormat.RAW_SENSOR)))
            }
            sb.appendLine()
        }
        return sb.toString()
    }

    private fun maxSize(sizes: Array<android.util.Size>?): String {
        val best = sizes?.maxByOrNull { it.width.toLong() * it.height } ?: return "not available"
        val mp = best.width.toLong() * best.height / 1_000_000.0
        return "${best.width}x${best.height} (%.1f MP)".format(mp)
    }

    private fun hwLevel(v: Int?): String = when (v) {
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
        else -> "?"
    }

    private fun capName(v: Int): String = when (v) {
        0 -> "BACKWARD_COMPATIBLE"
        1 -> "MANUAL_SENSOR"
        2 -> "MANUAL_POST_PROCESSING"
        3 -> "RAW"
        4 -> "PRIVATE_REPROCESSING"
        5 -> "READ_SENSOR_SETTINGS"
        6 -> "BURST_CAPTURE"
        7 -> "YUV_REPROCESSING"
        8 -> "DEPTH_OUTPUT"
        9 -> "CONSTRAINED_HIGH_SPEED_VIDEO"
        10 -> "MOTION_TRACKING"
        11 -> "LOGICAL_MULTI_CAMERA"
        12 -> "MONOCHROME"
        13 -> "SECURE_IMAGE_DATA"
        14 -> "SYSTEM_CAMERA"
        15 -> "OFFLINE_PROCESSING"
        16 -> "ULTRA_HIGH_RESOLUTION_SENSOR"
        17 -> "REMOSAIC_REPROCESSING"
        18 -> "DYNAMIC_RANGE_TEN_BIT"
        19 -> "STREAM_USE_CASE"
        20 -> "COLOR_SPACE_PROFILES"
        else -> "UNKNOWN($v)"
    }
}
