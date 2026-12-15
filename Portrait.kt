package com.purecam.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.io.ByteArrayOutputStream
import java.util.stream.IntStream
import kotlin.math.min

/** Portrait mode: finds the person with ML Kit and blurs everything else. */
object Portrait {

    /** jpeg = un-rotated merged photo, rotation = degrees clockwise to make it upright.
     *  Returns an upright JPEG, or null if no person was found. */
    fun apply(jpeg: ByteArray, rotation: Int): ByteArray? {
        var src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return null
        if (rotation != 0) {
            val m = Matrix()
            m.postRotate(rotation.toFloat())
            val r = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
            if (r !== src) src.recycle()
            src = r
        }
        val fw = src.width
        val fh = src.height
        val sw = fw / 4
        val sh = fh / 4
        val small = Bitmap.createScaledBitmap(src, sw, sh, true)

        val opts = SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
            .build()
        val segmenter = Segmentation.getClient(opts)
        val mask = Tasks.await(segmenter.process(InputImage.fromBitmap(small, 0)))
        segmenter.close()
        val mw = mask.width
        val mh = mask.height
        val conf = FloatArray(mw * mh)
        val buf = mask.buffer
        buf.rewind()
        buf.asFloatBuffer().get(conf)

        var fg = 0
        for (v in conf) if (v > 0.5f) fg++
        if (fg < conf.size * 0.02f) {
            small.recycle(); src.recycle()
            return null
        }

        // blurred background, made small then enlarged (cheap and smooth)
        val px = IntArray(sw * sh)
        small.getPixels(px, 0, sw, 0, 0, sw, sh)
        small.recycle()
        val blurred = boxBlur(boxBlur(boxBlur(px, sw, sh, 12), sw, sh, 12), sw, sh, 12)
        val blurSmall = Bitmap.createBitmap(blurred, sw, sh, Bitmap.Config.ARGB_8888)
        val blurFull = Bitmap.createScaledBitmap(blurSmall, fw, fh, true)
        blurSmall.recycle()

        // per-column mask sampling tables
        val x1 = IntArray(fw)
        val x2 = IntArray(fw)
        val wx = FloatArray(fw)
        for (x in 0 until fw) {
            val g = ((x + 0.5f) * mw / fw - 0.5f).coerceIn(0f, mw - 1f)
            x1[x] = g.toInt()
            x2[x] = min(x1[x] + 1, mw - 1)
            wx[x] = g - x1[x]
        }

        val out = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888)
        val band = 128
        val fgPx = IntArray(fw * band)
        val bgPx = IntArray(fw * band)
        var y0 = 0
        while (y0 < fh) {
            val bh = min(band, fh - y0)
            src.getPixels(fgPx, 0, fw, 0, y0, fw, bh)
            blurFull.getPixels(bgPx, 0, fw, 0, y0, fw, bh)
            val yy0 = y0
            IntStream.range(0, bh).parallel().forEach { ry ->
                val gy = ((yy0 + ry + 0.5f) * mh / fh - 0.5f).coerceIn(0f, mh - 1f)
                val y1 = gy.toInt()
                val y2 = min(y1 + 1, mh - 1)
                val wy = gy - y1
                val rowI = ry * fw
                for (x in 0 until fw) {
                    val c = (conf[y1 * mw + x1[x]] * (1f - wx[x]) + conf[y1 * mw + x2[x]] * wx[x]) * (1f - wy) +
                            (conf[y2 * mw + x1[x]] * (1f - wx[x]) + conf[y2 * mw + x2[x]] * wx[x]) * wy
                    val t = ((c - 0.35f) / 0.4f).coerceIn(0f, 1f)
                    val m = t * t * (3f - 2f * t)
                    val f = fgPx[rowI + x]
                    val g2 = bgPx[rowI + x]
                    val r = (((f shr 16) and 255) * m + ((g2 shr 16) and 255) * (1f - m)).toInt()
                    val g = (((f shr 8) and 255) * m + ((g2 shr 8) and 255) * (1f - m)).toInt()
                    val b = ((f and 255) * m + (g2 and 255) * (1f - m)).toInt()
                    fgPx[rowI + x] = (255 shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
            out.setPixels(fgPx, 0, fw, 0, y0, fw, bh)
            y0 += bh
        }
        src.recycle()
        blurFull.recycle()

        val bos = ByteArrayOutputStream()
        out.compress(Bitmap.CompressFormat.JPEG, 95, bos)
        out.recycle()
        return bos.toByteArray()
    }

    private fun boxBlur(src: IntArray, w: Int, h: Int, r: Int): IntArray {
        val d = 2 * r + 1
        val tmp = IntArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            var sr = 0; var sg = 0; var sb = 0
            for (i in -r..r) {
                val p = src[row + i.coerceIn(0, w - 1)]
                sr += (p shr 16) and 255; sg += (p shr 8) and 255; sb += p and 255
            }
            for (x in 0 until w) {
                tmp[row + x] = (255 shl 24) or ((sr / d) shl 16) or ((sg / d) shl 8) or (sb / d)
                val a = src[row + (x + r + 1).coerceAtMost(w - 1)]
                val s = src[row + (x - r).coerceAtLeast(0)]
                sr += ((a shr 16) and 255) - ((s shr 16) and 255)
                sg += ((a shr 8) and 255) - ((s shr 8) and 255)
                sb += (a and 255) - (s and 255)
            }
        }
        val out = IntArray(w * h)
        for (x in 0 until w) {
            var sr = 0; var sg = 0; var sb = 0
            for (i in -r..r) {
                val p = tmp[i.coerceIn(0, h - 1) * w + x]
                sr += (p shr 16) and 255; sg += (p shr 8) and 255; sb += p and 255
            }
            for (y in 0 until h) {
                out[y * w + x] = (255 shl 24) or ((sr / d) shl 16) or ((sg / d) shl 8) or (sb / d)
                val a = tmp[(y + r + 1).coerceAtMost(h - 1) * w + x]
                val s = tmp[(y - r).coerceAtLeast(0) * w + x]
                sr += ((a shr 16) and 255) - ((s shr 16) and 255)
                sg += ((a shr 8) and 255) - ((s shr 8) and 255)
                sb += (a and 255) - (s and 255)
            }
        }
        return out
    }
}
