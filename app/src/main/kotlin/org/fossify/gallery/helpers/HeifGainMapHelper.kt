package org.fossify.gallery.helpers

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Gainmap
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import androidx.annotation.RequiresApi
import org.fossify.gallery.extensions.config
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

private const val MAX_HEIF_FILE_BYTES = 64L * 1024L * 1024L
private const val MAX_PRIMARY_DIMENSION = 4096
private const val FULL_CIRCLE_DEGREES = 360
private const val QUARTER_TURN_DEGREES = 90f
private const val MIN_FULL_HDR_RATIO = 1.01f
private val HEIC_MIME_TYPES = setOf("image/heic", "image/heif", "image/heic-sequence", "image/heif-sequence")

/**
 * Decodes HEIC/HEIF images with attached Android 14+ [Gainmap] metadata when present,
 * supporting OnePlus/OPPO ProXDR (`LHDR`/`UHDR`) trailers and ISO/TS 21496-1 `tmap` HEICs.
 */
object HeifGainMapHelper {

    fun isHeicPathOrContent(context: Context, path: String): Boolean {
        val lower = path.lowercase()
        if (lower.endsWith(".heic") || lower.endsWith(".heif")) {
            return true
        }
        if (path.startsWith("content://")) {
            val mime = try {
                context.contentResolver.getType(Uri.parse(path))?.lowercase()
            } catch (_: Exception) {
                null
            }
            if (mime != null && mime in HEIC_MIME_TYPES) {
                return true
            }
        }
        return false
    }

    fun shouldCheckHeifHdr(context: Context, path: String, isKnownHeic: Boolean): Boolean {
        return ColorModeHelper.isGainmapSupported() &&
            context.config.ultraHdrRendering &&
            (isKnownHeic || isHeicPathOrContent(context, path))
    }

    /**
     * Returns a software [Bitmap] with its [Gainmap] attached if the HEIC contains
     * ProXDR or ISO 21496-1 gain map data, or `null` for plain SDR HEICs / failures
     * so callers can fall back cleanly to the normal Glide pipeline.
     */
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    fun decodeHeifWithGainmap(
        context: Context,
        path: String,
        extraRotationDegrees: Int = 0
    ): Bitmap? {
        val bytes = readBytesSafely(context, path) ?: return null
        if (!IsoHeifGainMapParser.isHeifBytes(bytes)) return null

        val isoMeta = IsoHeifGainMapParser.parse(bytes)
        val proxdr = ProXdrExtractor.extract(bytes)
        val hasIsoGainMap = isoMeta?.tmapParams != null && isoMeta.gainMapItemId != null
        if (proxdr == null && !hasIsoGainMap) return null

        val primaryBitmap = decodePrimaryBitmap(bytes) ?: return null
        val quarterTurns = isoMeta?.quarterTurnsCcw ?: 0

        val gainmap = primaryBitmap.gainmap ?: when {
            proxdr != null -> buildGainmapFromProXdr(proxdr, quarterTurns)
            hasIsoGainMap -> buildGainmapFromIsoTmap(bytes, isoMeta)
            else -> null
        }

        if (gainmap == null) {
            primaryBitmap.recycle()
            return null
        }

        primaryBitmap.gainmap = gainmap
        return applyManualRotation(primaryBitmap, extraRotationDegrees)
    }
}

private fun readBytesSafely(context: Context, path: String): ByteArray? = runCatching {
    if (!path.startsWith("content://") && !path.startsWith("file://")) {
        val file = File(path)
        return@runCatching if (file.isFile && file.length() in 1L..MAX_HEIF_FILE_BYTES) file.readBytes() else null
    }
    val uri = Uri.parse(path)
    context.contentResolver.openInputStream(uri)?.use { stream ->
        val data = stream.readBytes()
        if (data.size <= MAX_HEIF_FILE_BYTES) data else null
    }
}.getOrNull()

@RequiresApi(Build.VERSION_CODES.P)
private fun decodePrimaryBitmap(bytes: ByteArray): Bitmap? = try {
    val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
    ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        decoder.isMutableRequired = true
        val width = info.size.width
        val height = info.size.height
        val longest = max(width, height)
        if (longest > MAX_PRIMARY_DIMENSION) {
            val scale = MAX_PRIMARY_DIMENSION.toFloat() / longest.toFloat()
            val targetW = max(1, (width * scale).roundToInt())
            val targetH = max(1, (height * scale).roundToInt())
            decoder.setTargetSize(targetW, targetH)
        }
    }
} catch (_: Throwable) {
    null
}

@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
private fun buildGainmapFromProXdr(proxdr: ExtractedProXdr, quarterTurnsCcw: Int): Gainmap? {
    val gmBitmap = when (proxdr.mode) {
        ProXdrMode.LHDR -> decodeLhdrGainMap(proxdr, quarterTurnsCcw)
        ProXdrMode.UHDR -> decodeSimpleGainMap(proxdr.maskJpegBytes, quarterTurnsCcw)
    } ?: return null
    return buildAndroidGainmap(gmBitmap, proxdr.metadata)
}

@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
private fun buildGainmapFromIsoTmap(bytes: ByteArray, isoMeta: IsoHeifMetadata): Gainmap? {
    val tmapParams = isoMeta.tmapParams ?: return null
    val swappedHeif = IsoHeifGainMapParser.buildStandaloneGainMapHeif(bytes, isoMeta) ?: return null
    val gmBmp = try {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(swappedHeif))) { decoder, _, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isMutableRequired = false
        }
    } catch (_: Throwable) {
        null
    } ?: return null
    return buildAndroidGainmap(gmBmp, tmapParams)
}

@Suppress("MagicNumber")
private fun decodeLhdrGainMap(proxdr: ExtractedProXdr, quarterTurnsCcw: Int): Bitmap? {
    val rawMask = BitmapFactory.decodeByteArray(proxdr.maskJpegBytes, 0, proxdr.maskJpegBytes.size)
        ?: return null
    val oriented = rotateCcwIfNeeded(rawMask, quarterTurnsCcw)
    if (oriented !== rawMask) rawMask.recycle()

    val lut = buildLhdrCurveLut(proxdr.edrScale, proxdr.metaFloats)
    val w = oriented.width
    val h = oriented.height
    val pixels = IntArray(w * h)
    oriented.getPixels(pixels, 0, w, 0, 0, w, h)
    oriented.recycle()

    for (i in pixels.indices) {
        val px = pixels[i]
        val r = (px ushr 16) and 0xFF
        val g = (px ushr 8) and 0xFF
        val b = px and 0xFF
        val luma = ((r * 77 + g * 150 + b * 29) ushr 8).coerceIn(0, 255)
        val m = lut[luma].toInt() and 0xFF
        pixels[i] = (0xFF shl 24) or (m shl 16) or (m shl 8) or m
    }
    return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
}

private fun decodeSimpleGainMap(jpegBytes: ByteArray, quarterTurnsCcw: Int): Bitmap? {
    val raw = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) ?: return null
    val oriented = rotateCcwIfNeeded(raw, quarterTurnsCcw)
    if (oriented !== raw) raw.recycle()
    return if (oriented.config == Bitmap.Config.ARGB_8888) {
        oriented
    } else {
        oriented.copy(Bitmap.Config.ARGB_8888, false).also { oriented.recycle() }
    }
}

@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
private fun buildAndroidGainmap(gmBitmap: Bitmap, p: GainMapMetadataParams): Gainmap {
    val gm = Gainmap(gmBitmap)
    val pow2: (Double) -> Float = { stops -> 2.0.pow(stops).toFloat() }
    gm.setRatioMin(pow2(p.gainMapMin[0]), pow2(p.gainMapMin[1]), pow2(p.gainMapMin[2]))
    gm.setRatioMax(pow2(p.gainMapMax[0]), pow2(p.gainMapMax[1]), pow2(p.gainMapMax[2]))
    gm.setGamma(p.gamma[0].toFloat(), p.gamma[1].toFloat(), p.gamma[2].toFloat())
    gm.setEpsilonSdr(p.offsetSdr[0].toFloat(), p.offsetSdr[1].toFloat(), p.offsetSdr[2].toFloat())
    gm.setEpsilonHdr(p.offsetHdr[0].toFloat(), p.offsetHdr[1].toFloat(), p.offsetHdr[2].toFloat())
    val minHdr = min(p.hdrCapacityMin, p.hdrCapacityMax)
    val maxHdr = max(p.hdrCapacityMin, p.hdrCapacityMax)
    gm.minDisplayRatioForHdrTransition = max(1.0f, pow2(minHdr))
    gm.displayRatioForFullHdr = max(MIN_FULL_HDR_RATIO, pow2(maxHdr))
    return gm
}

@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
private fun applyManualRotation(bitmap: Bitmap, rotationDegrees: Int): Bitmap {
    val normalized = ((rotationDegrees % FULL_CIRCLE_DEGREES) + FULL_CIRCLE_DEGREES) % FULL_CIRCLE_DEGREES
    if (normalized == 0) return bitmap

    val matrix = Matrix().apply { postRotate(normalized.toFloat()) }
    val rotatedPrimary = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    val oldGm = bitmap.gainmap
    if (oldGm != null) {
        val oldContents = oldGm.gainmapContents
        val rotatedContents = Bitmap.createBitmap(
            oldContents,
            0,
            0,
            oldContents.width,
            oldContents.height,
            matrix,
            true
        )
        val newGm = Gainmap(rotatedContents)
        val minR = oldGm.ratioMin
        val maxR = oldGm.ratioMax
        val gamma = oldGm.gamma
        val epsSdr = oldGm.epsilonSdr
        val epsHdr = oldGm.epsilonHdr
        newGm.setRatioMin(minR[0], minR[1], minR[2])
        newGm.setRatioMax(maxR[0], maxR[1], maxR[2])
        newGm.setGamma(gamma[0], gamma[1], gamma[2])
        newGm.setEpsilonSdr(epsSdr[0], epsSdr[1], epsSdr[2])
        newGm.setEpsilonHdr(epsHdr[0], epsHdr[1], epsHdr[2])
        newGm.minDisplayRatioForHdrTransition = oldGm.minDisplayRatioForHdrTransition
        newGm.displayRatioForFullHdr = oldGm.displayRatioForFullHdr
        rotatedPrimary.gainmap = newGm
        if (rotatedContents !== oldContents) {
            oldContents.recycle()
        }
    }
    if (rotatedPrimary !== bitmap) {
        bitmap.recycle()
    }
    return rotatedPrimary
}

@Suppress("MagicNumber")
private fun rotateCcwIfNeeded(bmp: Bitmap, quarterTurnsCcw: Int): Bitmap {
    val turns = quarterTurnsCcw and 0x03
    if (turns == 0) return bmp
    val m = Matrix().apply { postRotate(-QUARTER_TURN_DEGREES * turns) }
    return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, false)
}
