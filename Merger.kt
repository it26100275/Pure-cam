package com.purecam.app

import android.media.Image
import java.nio.ByteBuffer
import java.util.stream.IntStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow

/**
 * Multi-frame merger: first frame is the reference, later frames are aligned to it
 * (global shift) and averaged with ghost rejection (moving parts are ignored).
 * Result: much less noise, more detail, and room to lift shadows.
 */
class Merger(private val w: Int, private val h: Int, private val noiseScale: Float) {

    private val cw = w / 2
    private val ch = h / 2
    private val sw = w / 4
    private val sh = h / 4

    private val refY = ByteArray(w * h)
    private val refU = ByteArray(cw * ch)
    private val refV = ByteArray(cw * ch)
    private val sumY = IntArray(w * h)
    private val wY = ShortArray(w * h)
    private val sumU = IntArray(cw * ch)
    private val sumV = IntArray(cw * ch)
    private val wC = ShortArray(cw * ch)
    private var refSmall = IntArray(0)

    var count = 0
        private set
    val shifts = ArrayList<String>()

    fun add(img: Image) {
        val pl = img.planes
        val yb = pl[0].buffer
        val ys = pl[0].rowStride
        val ub = pl[1].buffer
        val ucs = pl[1].rowStride
        val ucp = pl[1].pixelStride
        val vb = pl[2].buffer
        val vcs = pl[2].rowStride
        val vcp = pl[2].pixelStride

        if (count == 0) {
            IntStream.range(0, h).parallel().forEach { y ->
                val base = y * w
                val src = y * ys
                for (x in 0 until w) {
                    val v = yb.get(src + x).toInt() and 255
                    refY[base + x] = v.toByte()
                    sumY[base + x] = v * 16
                    wY[base + x] = 16
                }
            }
            IntStream.range(0, ch).parallel().forEach { y ->
                val base = y * cw
                for (x in 0 until cw) {
                    val u = ub.get(y * ucs + x * ucp).toInt() and 255
                    val v = vb.get(y * vcs + x * vcp).toInt() and 255
                    refU[base + x] = u.toByte()
                    refV[base + x] = v.toByte()
                    sumU[base + x] = u * 16
                    sumV[base + x] = v * 16
                    wC[base + x] = 16
                }
            }
            refSmall = small(yb, ys)
            shifts.add("ref")
        } else {
            val sft = align(yb, ys)
            val dx = sft[0]
            val dy = sft[1]
            shifts.add("$dx,$dy")
            val t1 = (10f * noiseScale).toInt()
            val t2 = (40f * noiseScale).toInt()
            val span = max(1, t2 - t1)

            IntStream.range(0, h).parallel().forEach { y ->
                val sy = y + dy
                if (sy in 0 until h) {
                    val base = y * w
                    val srow = sy * ys
                    for (x in 0 until w) {
                        val sx = x + dx
                        if (sx < 0 || sx >= w) continue
                        val c = yb.get(srow + sx).toInt() and 255
                        val r = refY[base + x].toInt() and 255
                        val d = abs(c - r)
                        val wt = if (d <= t1) 16 else if (d >= t2) 0 else 16 * (t2 - d) / span
                        if (wt > 0) {
                            sumY[base + x] += c * wt
                            wY[base + x] = (wY[base + x] + wt).toShort()
                        }
                    }
                }
            }

            IntStream.range(0, ch).parallel().forEach { y ->
                val sy = y + (dy shr 1)
                if (sy in 0 until ch) {
                    val base = y * cw
                    for (x in 0 until cw) {
                        val sx = x + (dx shr 1)
                        if (sx < 0 || sx >= cw) continue
                        val u = ub.get(sy * ucs + sx * ucp).toInt() and 255
                        val v = vb.get(sy * vcs + sx * vcp).toInt() and 255
                        val ru = refU[base + x].toInt() and 255
                        val rv = refV[base + x].toInt() and 255
                        val d = abs(u - ru) + abs(v - rv)
                        val wt = if (d <= t1) 16 else if (d >= t2) 0 else 16 * (t2 - d) / span
                        if (wt > 0) {
                            sumU[base + x] += u * wt
                            sumV[base + x] += v * wt
                            wC[base + x] = (wC[base + x] + wt).toShort()
                        }
                    }
                }
            }
        }
        count++
    }

    private fun small(yb: ByteBuffer, ys: Int): IntArray {
        val out = IntArray(sw * sh)
        IntStream.range(0, sh).parallel().forEach { y ->
            val r1 = (y * 4 + 1) * ys
            val r2 = (y * 4 + 2) * ys
            for (x in 0 until sw) {
                val x1 = x * 4 + 1
                val s = (yb.get(r1 + x1).toInt() and 255) + (yb.get(r1 + x1 + 1).toInt() and 255) +
                        (yb.get(r2 + x1).toInt() and 255) + (yb.get(r2 + x1 + 1).toInt() and 255)
                out[y * sw + x] = s shr 2
            }
        }
        return out
    }

    /** Finds the shift (dx, dy) so that current(x+dx, y+dy) matches reference(x, y). */
    private fun align(yb: ByteBuffer, ys: Int): IntArray {
        val cur = small(yb, ys)
        val m = 8
        val range = 6
        var best = Long.MAX_VALUE
        var bx = 0
        var by = 0
        for (dy in -range..range) {
            for (dx in -range..range) {
                var sad = 0L
                var y = m
                while (y < sh - m) {
                    var x = m
                    while (x < sw - m) {
                        sad += abs(cur[(y + dy) * sw + (x + dx)] - refSmall[y * sw + x])
                        x += 4
                    }
                    y += 4
                }
                if (sad < best) { best = sad; bx = dx; by = dy }
            }
        }
        val gx = bx * 4
        val gy = by * 4
        var best2 = Long.MAX_VALUE
        var fx = gx
        var fy = gy
        for (ddy in -3..3) {
            for (ddx in -3..3) {
                var sad = 0L
                var y = 200
                while (y < h - 200) {
                    var x = 200
                    while (x < w - 200) {
                        val c = yb.get((y + gy + ddy) * ys + (x + gx + ddx)).toInt() and 255
                        val r = refY[y * w + x].toInt() and 255
                        sad += abs(c - r)
                        x += 16
                    }
                    y += 16
                }
                if (sad < best2) { best2 = sad; fx = gx + ddx; fy = gy + ddy }
            }
        }
        return intArrayOf(fx, fy)
    }

    /**
     * Builds the final NV21 image.
     * p / a  = tone curve (shadow lift + contrast), sat = colour strength, sharp = sharpening (0..8)
     */
    fun finish(p: Float, a: Float, sat: Float, sharp: Int, warm: Float = 0f): ByteArray {
        val lut = IntArray(256) { i ->
            val x = i / 255f
            var y = 1f - (1f - x).pow(p)
            val s = y * y * (3f - 2f * y)
            y = y * (1f - a) + s * a
            (y * 255f + 0.5f).toInt().coerceIn(0, 255)
        }

        val tone = ByteArray(w * h)
        IntStream.range(0, h).parallel().forEach { y ->
            for (x in 0 until w) {
                val i = y * w + x
                val wt = wY[i].toInt()
                val avg = (sumY[i] + wt / 2) / wt
                tone[i] = lut[avg.coerceIn(0, 255)].toByte()
            }
        }

        val out = ByteArray(w * h * 3 / 2)
        IntStream.range(0, h).parallel().forEach { y ->
            for (x in 0 until w) {
                val i = y * w + x
                val c = tone[i].toInt() and 255
                var v = c
                if (sharp > 0 && x > 0 && x < w - 1 && y > 0 && y < h - 1) {
                    val lap = 4 * c - (tone[i - 1].toInt() and 255) - (tone[i + 1].toInt() and 255) -
                            (tone[i - w].toInt() and 255) - (tone[i + w].toInt() and 255)
                    v = (c + lap * sharp / 16).coerceIn(0, 255)
                }
                out[i] = v.toByte()
            }
        }

        val satN = (sat * 16f).toInt()
        val wShift = (warm * 10f).toInt()
        val off = w * h
        IntStream.range(0, ch).parallel().forEach { y ->
            for (x in 0 until cw) {
                val i = y * cw + x
                val wt = wC[i].toInt()
                val u = (sumU[i] + wt / 2) / wt
                val v = (sumV[i] + wt / 2) / wt
                val u2 = ((((u - 128) * satN) shr 4) + 128 - wShift).coerceIn(0, 255)
                val v2 = ((((v - 128) * satN) shr 4) + 128 + wShift).coerceIn(0, 255)
                out[off + i * 2] = v2.toByte()
                out[off + i * 2 + 1] = u2.toByte()
            }
        }
        return out
    }
}
