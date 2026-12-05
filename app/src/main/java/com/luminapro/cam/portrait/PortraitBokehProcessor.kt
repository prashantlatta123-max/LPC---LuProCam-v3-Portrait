package com.luminapro.cam.portrait

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.Segmenter
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import com.luminapro.cam.model.BokehStyle
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Offline On-Device Portrait Engine for Moto G31 (Android 12)
 * Stage 1: Google ML Kit Selfie Segmentation -> crisp subject alpha mask (0..1)
 * Stage 2: 5 Optical Bokeh Kernels (Creamy, Swirly Biotar, Cinematic Flare, Soap Bubble, Hexagonal)
 *          scaled dynamically by aperture f/1.4 to f/8.0.
 */
class PortraitBokehProcessor {

    private val segmenter: Segmenter = Segmentation.getClient(
        SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
            .enableRawSizeMask()
            .build()
    )

    fun processPortrait(
        source: Bitmap,
        bokehStyle: BokehStyle,
        apertureF: Float,
        onComplete: (Bitmap) -> Unit
    ) {
        val inputImage = InputImage.fromBitmap(source, 0)
        segmenter.process(inputImage)
            .addOnSuccessListener { mask ->
                try {
                    val mw = mask.width
                    val mh = mask.height
                    val buf = mask.buffer
                    buf.rewind()
                    val rawMask = FloatArray(mw * mh)
                    for (i in rawMask.indices) {
                        rawMask[i] = buf.float
                    }
                    val result = renderOpticalPortrait(source, rawMask, mw, mh, bokehStyle, apertureF)
                    onComplete(result)
                } catch (_: Exception) {
                    onComplete(source.copy(Bitmap.Config.ARGB_8888, false))
                }
            }
            .addOnFailureListener {
                onComplete(source.copy(Bitmap.Config.ARGB_8888, false))
            }
    }

    private fun renderOpticalPortrait(
        src: Bitmap,
        rawMask: FloatArray,
        maskW: Int,
        maskH: Int,
        style: BokehStyle,
        apertureF: Float
    ): Bitmap {
        val w = src.width
        val h = src.height

        // Aperture strength: f/1.4 -> 1.0 (strongest), f/8.0 -> 0.12 (subtle)
        val normAperture = ((8.0f - apertureF.coerceIn(1.4f, 8.0f)) / (8.0f - 1.4f)).coerceIn(0.10f, 1.0f)

        // Work on half-res background buffer for super-fast (~0.8s) processing on Helio G85
        val bw = (w / 2).coerceAtLeast(160)
        val bh = (h / 2).coerceAtLeast(160)
        val smallSrc = Bitmap.createScaledBitmap(src, bw, bh, true)
        val bgIn = IntArray(bw * bh)
        smallSrc.getPixels(bgIn, 0, bw, 0, 0, bw, bh)
        smallSrc.recycle()

        // Downsampled mask aligned with bgIn to prevent foreground bleeding into background blur
        val bgMask = FloatArray(bw * bh)
        for (y in 0 until bh) {
            val my = (y * maskH / bh).coerceIn(0, maskH - 1)
            val rowOff = y * bw
            val mRowOff = my * maskW
            for (x in 0 until bw) {
                val mx = (x * maskW / bw).coerceIn(0, maskW - 1)
                bgMask[rowOff + x] = rawMask[mRowOff + mx]
            }
        }

        val radius = (3f + normAperture * 11f).coerceIn(3f, 14f)
        val bgOut = applyOpticalBokeh(bgIn, bgMask, bw, bh, style, radius, normAperture)

        // Upscale blurred background smoothly back to full resolution
        val bgBitmapSmall = Bitmap.createBitmap(bgOut, bw, bh, Bitmap.Config.ARGB_8888)
        val bgFullBmp = Bitmap.createScaledBitmap(bgBitmapSmall, w, h, true)
        bgBitmapSmall.recycle()

        val fgPixels = IntArray(w * h)
        val bgPixels = IntArray(w * h)
        val outPixels = IntArray(w * h)
        src.getPixels(fgPixels, 0, w, 0, 0, w, h)
        bgFullBmp.getPixels(bgPixels, 0, w, 0, 0, w, h)
        bgFullBmp.recycle()

        // Smooth bilinear mask composite with clean hair/shoulder edge feathering
        val scaleX = (maskW - 1).toFloat() / max(1, w - 1)
        val scaleY = (maskH - 1).toFloat() / max(1, h - 1)

        for (y in 0 until h) {
            val fy = y * scaleY
            val y0 = fy.toInt().coerceIn(0, maskH - 1)
            val y1 = min(y0 + 1, maskH - 1)
            val wy = fy - y0
            val rowOff = y * w
            val mRow0 = y0 * maskW
            val mRow1 = y1 * maskW

            for (x in 0 until w) {
                val fx = x * scaleX
                val x0 = fx.toInt().coerceIn(0, maskW - 1)
                val x1 = min(x0 + 1, maskW - 1)
                val wx = fx - x0

                val c00 = rawMask[mRow0 + x0]
                val c10 = rawMask[mRow0 + x1]
                val c01 = rawMask[mRow1 + x0]
                val c11 = rawMask[mRow1 + x1]

                val top = c00 + (c10 - c00) * wx
                val bot = c01 + (c11 - c01) * wx
                val rawConf = top + (bot - top) * wy

                // Smoothstep edge refinement: crisp subject, soft feathered hair edges
                val alpha = smoothstep(0.28f, 0.78f, rawConf)

                val idx = rowOff + x
                val fg = fgPixels[idx]
                val bg = bgPixels[idx]

                if (alpha >= 0.995f) {
                    outPixels[idx] = fg
                } else if (alpha <= 0.005f) {
                    outPixels[idx] = bg
                } else {
                    val inv = 1f - alpha
                    val r = (((fg shr 16) and 0xFF) * alpha + ((bg shr 16) and 0xFF) * inv).toInt().coerceIn(0, 255)
                    val g = (((fg shr 8) and 0xFF) * alpha + ((bg shr 8) and 0xFF) * inv).toInt().coerceIn(0, 255)
                    val b = ((fg and 0xFF) * alpha + (bg and 0xFF) * inv).toInt().coerceIn(0, 255)
                    outPixels[idx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }

        return Bitmap.createBitmap(outPixels, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun applyOpticalBokeh(
        src: IntArray,
        mask: FloatArray,
        w: Int,
        h: Int,
        style: BokehStyle,
        radius: Float,
        strength: Float
    ): IntArray {
        val out = IntArray(w * h)
        val cx = w * 0.5f
        val cy = h * 0.5f
        val maxDist = hypot(cx.toDouble(), cy.toDouble()).toFloat().coerceAtLeast(1f)

        // Precompute golden-angle spiral / shape offsets for fast optical sampling
        val sampleCount = 24
        val baseDx = FloatArray(sampleCount)
        val baseDy = FloatArray(sampleCount)
        val baseW = FloatArray(sampleCount)

        when (style) {
            BokehStyle.NATURAL -> {
                // Uniform Vogel disc for creamy DSLR blur
                val golden = 2.3999632f
                for (i in 0 until sampleCount) {
                    val r = kotlin.math.sqrt((i + 0.5f) / sampleCount) * radius
                    val a = i * golden
                    baseDx[i] = cos(a) * r
                    baseDy[i] = sin(a) * r
                    baseW[i] = 1.0f
                }
            }
            BokehStyle.SOAP_BUBBLE -> {
                // Ring-weighted kernel: outer rim bright, center soft -> glowing bubble rings
                for (i in 0 until sampleCount) {
                    val isRing = i >= 6
                    val r = if (isRing) radius * 0.95f else radius * 0.40f
                    val a = if (isRing) ((i - 6) * 2.0 * PI / (sampleCount - 6)).toFloat() else (i * 2.0 * PI / 6.0).toFloat()
                    baseDx[i] = cos(a) * r
                    baseDy[i] = sin(a) * r
                    baseW[i] = if (isRing) 1.85f else 0.45f
                }
            }
            BokehStyle.HEXAGONAL -> {
                // 6-blade hexagonal aperture vertices + edges
                val ringPts = 18
                for (i in 0 until sampleCount) {
                    if (i < ringPts) {
                        val sector = i / 3
                        val frac = (i % 3) / 3f
                        val a0 = (sector * PI / 3.0).toFloat()
                        val a1 = ((sector + 1) * PI / 3.0).toFloat()
                        val px = cos(a0) + (cos(a1) - cos(a0)) * frac
                        val py = sin(a0) + (sin(a1) - sin(a0)) * frac
                        baseDx[i] = px * radius
                        baseDy[i] = py * radius
                        baseW[i] = 1.25f
                    } else {
                        val a = ((i - ringPts) * PI / 3.0).toFloat()
                        baseDx[i] = cos(a) * radius * 0.5f
                        baseDy[i] = sin(a) * radius * 0.5f
                        baseW[i] = 0.9f
                    }
                }
            }
            BokehStyle.CINEMATIC_FLARE -> {
                // Anamorphic vertical oval (0.58x wide, 1.35x tall)
                val golden = 2.3999632f
                for (i in 0 until sampleCount) {
                    val r = kotlin.math.sqrt((i + 0.5f) / sampleCount) * radius
                    val a = i * golden
                    baseDx[i] = cos(a) * r * 0.58f
                    baseDy[i] = sin(a) * r * 1.35f
                    baseW[i] = 1.0f
                }
            }
            BokehStyle.SWIRLY -> {
                // Unit horizontal ellipse template; rotated tangentially per pixel below
                val golden = 2.3999632f
                for (i in 0 until sampleCount) {
                    val r = kotlin.math.sqrt((i + 0.5f) / sampleCount) * radius
                    val a = i * golden
                    baseDx[i] = cos(a) * r * 1.45f
                    baseDy[i] = sin(a) * r * 0.45f
                    baseW[i] = 1.0f
                }
            }
        }

        for (y in 0 until h) {
            val rowOff = y * w
            val dyC = y - cy
            for (x in 0 until w) {
                val idx = rowOff + x
                // Skip pixels deep inside foreground subject for speed
                if (mask[idx] > 0.92f) {
                    out[idx] = src[idx]
                    continue
                }

                var cosT = 1f
                var sinT = 0f
                var swirlScale = 1f
                if (style == BokehStyle.SWIRLY) {
                    val dxC = x - cx
                    val distFrac = (hypot(dxC.toDouble(), dyC.toDouble()).toFloat() / maxDist).coerceIn(0f, 1f)
                    val tangentAngle = atan2(dyC.toDouble(), dxC.toDouble()).toFloat() + (PI.toFloat() * 0.5f)
                    cosT = cos(tangentAngle)
                    sinT = sin(tangentAngle)
                    swirlScale = 0.55f + distFrac * 0.95f
                }

                var sumR = 0f
                var sumG = 0f
                var sumB = 0f
                var sumW = 0f

                for (i in 0 until sampleCount) {
                    val ox: Float
                    val oy: Float
                    if (style == BokehStyle.SWIRLY) {
                        val tx = baseDx[i] * swirlScale
                        val ty = baseDy[i] * swirlScale
                        ox = tx * cosT - ty * sinT
                        oy = tx * sinT + ty * cosT
                    } else {
                        ox = baseDx[i]
                        oy = baseDy[i]
                    }

                    val sx = (x + ox.toInt()).coerceIn(0, w - 1)
                    val sy = (y + oy.toInt()).coerceIn(0, h - 1)
                    val sIdx = sy * w + sx

                    // Suppress foreground color spill into background bokeh
                    val bgWeight = (1.05f - mask[sIdx]).coerceIn(0.08f, 1.0f)
                    val p = src[sIdx]
                    val pr = ((p shr 16) and 0xFF).toFloat()
                    val pg = ((p shr 8) and 0xFF).toFloat()
                    val pb = (p and 0xFF).toFloat()

                    // Specular highlight boost creates authentic luminous bokeh balls
                    val luma = (pr * 0.299f + pg * 0.587f + pb * 0.114f) / 255f
                    val hiBoost = if (luma > 0.72f) {
                        val extra = (luma - 0.72f) * when (style) {
                            BokehStyle.SOAP_BUBBLE -> 8.5f
                            BokehStyle.HEXAGONAL -> 7.0f
                            BokehStyle.CINEMATIC_FLARE -> 6.5f
                            else -> 4.5f
                        }
                        1f + extra
                    } else {
                        1f
                    }

                    val wt = baseW[i] * bgWeight * hiBoost
                    sumR += pr * wt
                    sumG += pg * wt
                    sumB += pb * wt
                    sumW += wt
                }

                var rVal = (sumR / sumW)
                var gVal = (sumG / sumW)
                var bVal = (sumB / sumW)

                // Add subtle horizontal Anamorphic Flare streak on bright background lights
                if (style == BokehStyle.CINEMATIC_FLARE) {
                    var flareAccum = 0f
                    val flareSpan = (radius * 2.2f).toInt().coerceAtLeast(8)
                    val step = max(2, flareSpan / 5)
                    var fx = -flareSpan
                    while (fx <= flareSpan) {
                        val sx = (x + fx).coerceIn(0, w - 1)
                        val sIdx = rowOff + sx
                        if (mask[sIdx] < 0.4f) {
                            val p = src[sIdx]
                            val lum = (((p shr 16) and 0xFF) * 0.3f + ((p shr 8) and 0xFF) * 0.59f + (p and 0xFF) * 0.11f)
                            if (lum > 215f) {
                                val falloff = 1f - abs(fx).toFloat() / (flareSpan + 1f)
                                flareAccum += (lum - 215f) * falloff * 0.22f
                            }
                        }
                        fx += step
                    }
                    if (flareAccum > 0.5f) {
                        val fAmt = (flareAccum * strength).coerceAtMost(75f)
                        rVal += fAmt * 0.55f
                        gVal += fAmt * 0.85f
                        bVal += fAmt * 1.15f // Subtle cinematic cool-gold streak
                    }
                }

                val ri = rVal.toInt().coerceIn(0, 255)
                val gi = gVal.toInt().coerceIn(0, 255)
                val bi = bVal.toInt().coerceIn(0, 255)
                out[idx] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
            }
        }
        return out
    }

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    fun close() {
        try {
            segmenter.close()
        } catch (_: Exception) {}
    }
}
