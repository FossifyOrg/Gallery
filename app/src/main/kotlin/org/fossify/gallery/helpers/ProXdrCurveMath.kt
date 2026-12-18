package org.fossify.gallery.helpers

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal fun log2Safe(v: Double): Double =
    if (v.isFinite() && v > 0.0) ln(v) / ln(2.0) else 0.0

@Suppress("MagicNumber")
internal fun buildLhdrCurveLut(edrScale: Double, metaFloats: DoubleArray): ByteArray {
    val gammaFactor = (1.0 / edrScale).pow(1.0 / 2.2)
    val headroomScale = (1.0 - gammaFactor) / gammaFactor
    val maxBoost = if (edrScale > 1.0) edrScale else 2.0
    val log2Scale = if (edrScale > 1.0) 255.0 / log2Safe(edrScale) else 0.0
    val edrVersion = metaFloats.firstOrNull() ?: 3.0
    val knee = if (edrVersion >= 3.0) 0.0 else getKneePoint(edrScale)
    val kneeRange = 1.0 - knee

    val out = ByteArray(256)
    for (code in 0..255) {
        val maskValue = code.toDouble() / 255.0
        val idx1 = min((maskValue * 1000.0).toInt(), 1000)
        val linGray = (idx1.toDouble() / 1000.0).pow(0.625)
        val boosted = if (linGray < knee) {
            1.0
        } else {
            val t = (linGray - knee) / kneeRange
            val linear = (min((t * 1000.0).toInt(), 1000).toDouble() / 1000.0).pow(2.2)
            val level = min((linear * 1000.0).toInt(), 1000).toDouble() / 1000.0
            (level * headroomScale + 1.0).pow(2.2)
        }
        val idx2 = if (boosted < 1.0) 1000 else min((min(boosted, 8.0) * 1000.0).toInt(), 8000)
        val clamped = min(max(idx2.toDouble() / 1000.0, 1.0), maxBoost)
        val mapped = (log2Scale * log2Safe(clamped)).toInt().coerceIn(0, 255)
        out[code] = mapped.toByte()
    }
    return out
}

@Suppress("MagicNumber")
internal fun calculateLhdrEdrScale(f: DoubleArray): Double {
    if (f[0] < 3.0) return max(1.0, min(float32EarlyLhdrScale(f).toDouble(), 7.9))
    if (f[33] >= 1.0) return max(1.0, min(f[33], 7.9))
    if (f[32] <= 0.0) return 1.0

    val f23 = f[23]
    val f24 = f[24]
    val f29 = max(f[29], 1.0)
    val rawGain = f[32]
    val cfg = f[34] >= 1.0 && f[34] < 2.0

    val edr = if (f23 <= 0.99) {
        calculateLowFaceEdr(rawGain, f24, f29, cfg)
    } else {
        val normGain = (rawGain * 1023.0) / 65535.0
        val scaled = log2Safe(normGain * 63.0 + 1.0) / f29 * 100.0
        if (f29 <= 210.0) {
            scaled * 0.3456 + 1.824
        } else if (f29 > 340.0) {
            scaled * 0.1046 + 1.878
        } else {
            scaled * 0.5883 + 1.401
        }
    }
    return max(1.0, min(edr, 7.9))
}

@Suppress("MagicNumber")
private fun calculateLowFaceEdr(rawGain: Double, f24: Double, f29: Double, cfg: Boolean): Double {
    val expArg = rawGain * -0.1175 + -6.829
    var edr = 780.3 / (2.0.pow(expArg) + 1.0) + -772.3
    if (f24 > 0.0) {
        val factor = if (f24 < 1.0) f24 else 1.0 / f24
        edr = (edr - 1.0) * factor + 1.0
    }
    val s4 = sqrt(abs(edr)) - 1.0
    edr = if (f29 >= 200.0) {
        if (f29 >= 320.0) s4 * 1.34 + 1.0 else s4 * (f29 * -0.0205 + 7.9) + 1.0
    } else {
        s4 * 3.8 + 1.0
    }
    return when {
        cfg -> (sqrt(abs(edr)) - 1.0) * 1.3 + 1.0
        f24 > 0.0 -> {
            val adjusted = (sqrt(abs(edr)) - 1.0) * 1.85 + 1.0
            if (f29 <= 320.0) adjusted else (adjusted - 1.0) * 0.8 + 1.0
        }
        f29 > 320.0 -> (edr - 1.0) * 0.8 + 1.0
        else -> edr
    }
}

@Suppress("MagicNumber")
private fun float32EarlyLhdrScale(f: DoubleArray): Float {
    val version = f[0].toFloat()
    if (version < 2.0f) return 1.0f
    val precomputed = f[33].toFloat()
    if (precomputed >= 1.0f) return precomputed
    val rawGain = f[32].toFloat()
    if (rawGain <= 0.0f) return 1.0f

    val faceStrength = f[24].toFloat()
    val highlight = f[29].toFloat()

    var edr = 2.0f.pow(rawGain * -0.1175f + -6.829f)
    edr = 780.3f / (edr + 1.0f) + -772.3f

    var faceAdjusted = edr
    if (faceStrength > 0.0f) {
        val factor = if (faceStrength < 1.0f) faceStrength else 1.0f / faceStrength
        faceAdjusted = (edr - 1.0f) * factor + 1.0f
    }
    val sqrtTerm = abs(sqrt(faceAdjusted)) - 1.0f
    val highlightAdjusted = if (highlight >= 200.0f) {
        if (highlight >= 320.0f) sqrtTerm * 1.34f + 1.0f else sqrtTerm * (highlight * -0.0205f + 7.9f) + 1.0f
    } else {
        sqrtTerm * 3.8f + 1.0f
    }
    return when {
        f[34].toFloat().toBits() == 1 -> (abs(sqrt(highlightAdjusted)) - 1.0f) * 1.3f + 1.0f
        faceStrength > 0.0f -> {
            val adjusted = (abs(sqrt(highlightAdjusted)) - 1.0f) * 1.85f + 1.0f
            if (highlight <= 320.0f) adjusted else (adjusted - 1.0f) * 0.8f + 1.0f
        }
        highlight <= 320.0f -> highlightAdjusted
        else -> (highlightAdjusted - 1.0f) * 0.8f + 1.0f
    }
}

@Suppress("MagicNumber")
private fun getKneePoint(edr: Double): Double {
    val scale = edr.toFloat()
    val invGamma = 0.45454544f
    val t = 1.0f / (scale * 100.0f)
    val k = 1.0f - t
    val div1 = 1.0f / scale.pow(invGamma)
    val xNorm = (0.98f - t) / k
    val y = (xNorm.pow(invGamma) * 1.003937f - div1) / (1.0f - div1)
    if (!y.isFinite() || y <= 0.0f) return 0.0
    val p3 = y.pow(invGamma)
    if (!p3.isFinite() || p3 == 1.0f) return 0.0
    val kneeRaw = p3 * 255.0f - 254.0f
    var res = (kneeRaw / (p3 - 1.0f)).roundToInt().toFloat()
    if (res <= 0.0f) res = kneeRaw
    return (res / 255.0f).toDouble()
}
