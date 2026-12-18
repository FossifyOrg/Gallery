package org.fossify.gallery.helpers

import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class ProXdrMode { LHDR, UHDR }

data class ExtractedProXdr(
    val mode: ProXdrMode,
    val maskJpegBytes: ByteArray,
    val metaFloats: DoubleArray,
    val edrScale: Double,
    val metadata: GainMapMetadataParams
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ExtractedProXdr) return false
        return mode == other.mode &&
            maskJpegBytes.contentEquals(other.maskJpegBytes) &&
            metaFloats.contentEquals(other.metaFloats) &&
            edrScale == other.edrScale &&
            metadata == other.metadata
    }

    override fun hashCode(): Int {
        var result = mode.hashCode()
        result = HASH_PRIME * result + maskJpegBytes.contentHashCode()
        result = HASH_PRIME * result + metaFloats.contentHashCode()
        result = HASH_PRIME * result + edrScale.hashCode()
        result = HASH_PRIME * result + metadata.hashCode()
        return result
    }

    private companion object {
        private const val HASH_PRIME = 31
    }
}

private val JSON_START = "[{".toByteArray(Charsets.US_ASCII)
private val JXRS_MARKER = byteArrayOf(0, 'j'.code.toByte(), 'x'.code.toByte(), 'r'.code.toByte(), 's'.code.toByte())
private val QTI_MARKERS = listOf(
    "QTI Debug".toByteArray(Charsets.US_ASCII),
    "QTI ".toByteArray(Charsets.US_ASCII)
)

private val OBJ_REGEX = Regex("""\{([^}]*)\}""")
private val NAME_REGEX = Regex(""""name"\s*:\s*"([^"]+)"""")
private val OFFSET_REGEX = Regex(""""offset"\s*:\s*(-?\d+)""")
private val LENGTH_REGEX = Regex(""""length"\s*:\s*(-?\d+)""")

private const val DEFAULT_HDR_MAX = 4.0
private val DEFAULT_UHDR_FLOATS = doubleArrayOf(
    1.0, 1.0, 1.0, 1.0,
    DEFAULT_HDR_MAX, DEFAULT_HDR_MAX, DEFAULT_HDR_MAX,
    1.0, 1.0, 1.0,
    0.0, 0.0, 0.0,
    0.0, 0.0, 0.0,
    1.0, DEFAULT_HDR_MAX, DEFAULT_HDR_MAX, 0.0
)

private data class TrailerEntry(val name: String, val offset: Int, val length: Int)

/**
 * Extracts OnePlus / OPPO ProXDR gain maps (`LHDR` and `UHDR`) from HEIC/JPEG
 * `\x00jxrs` or `QTI` trailer metadata blocks.
 */
object ProXdrExtractor {

    fun extract(data: ByteArray): ExtractedProXdr? {
        val jsonStart = findBytes(data, JSON_START, reverse = true)
        val jsonEnd = if (jsonStart >= 0) findJsonEnd(data, jsonStart) else -1
        val hasValidFooter = jsonStart >= 0 &&
            jsonEnd > jsonStart &&
            (checkJxrsFooter(data, jsonStart) || findQtiExtensionStart(data) != null)
        if (!hasValidFooter) return null

        val entries = parseTrailerEntries(String(data, jsonStart, jsonEnd - jsonStart, Charsets.UTF_8))
        if (entries.isEmpty()) return null

        return extractUhdr(data, jsonStart, entries) ?: extractLhdr(data, jsonStart, entries)
    }
}

private fun findJsonEnd(data: ByteArray, jsonStart: Int): Int {
    for (i in jsonStart until data.size) {
        if (data[i] == ']'.code.toByte()) return i + 1
    }
    return -1
}

private fun parseTrailerEntries(jsonText: String): List<TrailerEntry> =
    OBJ_REGEX.findAll(jsonText).mapNotNull { match ->
        val body = match.groupValues[1]
        val name = NAME_REGEX.find(body)?.groupValues?.get(1)
        val offset = OFFSET_REGEX.find(body)?.groupValues?.get(1)?.toIntOrNull()
        val length = LENGTH_REGEX.find(body)?.groupValues?.get(1)?.toIntOrNull()
        if (name != null && offset != null && length != null) {
            TrailerEntry(name, offset, length)
        } else {
            null
        }
    }.toList()

private fun sliceEntry(data: ByteArray, jsonStart: Int, e: TrailerEntry): ByteArray? {
    val start = jsonStart - e.offset
    if (start < 0 || e.length < 0 || start + e.length > data.size) return null
    return data.copyOfRange(start, start + e.length)
}

@Suppress("MagicNumber")
private fun extractUhdr(
    data: ByteArray,
    jsonStart: Int,
    entries: List<TrailerEntry>
): ExtractedProXdr? {
    val uhdrInfo = entries.firstOrNull { it.name == "local.uhdr.gainmap.info" } ?: return null
    val uhdrData = entries.firstOrNull { it.name == "local.uhdr.gainmap.data" } ?: return null
    val maskBytes = sliceEntry(data, jsonStart, uhdrData) ?: return null
    val infoBytes = sliceEntry(data, jsonStart, uhdrInfo) ?: ByteArray(80)
    var floats = unpackFloat32Le(infoBytes, 20)
    val invalid = floats == null ||
        floats.all { it == 0.0 } ||
        floats.any { !it.isFinite() } ||
        floats[0] <= 0.0 || floats[4] <= 0.0 || floats[7] <= 0.0 ||
        floats[16] <= 0.0 || floats[17] <= 0.0
    if (invalid) {
        floats = DEFAULT_UHDR_FLOATS
    }
    val f = floats!!
    val params = GainMapMetadataParams(
        gainMapMin = doubleArrayOf(log2Safe(f[0]), log2Safe(f[1]), log2Safe(f[2])),
        gainMapMax = doubleArrayOf(log2Safe(f[4]), log2Safe(f[5]), log2Safe(f[6])),
        gamma = doubleArrayOf(f[7], f[8], f[9]),
        offsetSdr = doubleArrayOf(f[10], f[11], f[12]),
        offsetHdr = doubleArrayOf(f[13], f[14], f[15]),
        hdrCapacityMin = log2Safe(f[16]),
        hdrCapacityMax = log2Safe(f[17]),
        channelCount = 3,
        useBaseColorSpace = true
    )
    return ExtractedProXdr(ProXdrMode.UHDR, maskBytes, f, f[18], params)
}

@Suppress("MagicNumber")
private fun extractLhdr(
    data: ByteArray,
    jsonStart: Int,
    entries: List<TrailerEntry>
): ExtractedProXdr? {
    val lhdrMeta = entries.firstOrNull { it.name == "local.hdr.meta.data" && it.length >= 144 } ?: return null
    val lhdrMask = entries.firstOrNull { it.name == "local.hdr.linear.mask" } ?: return null
    val metaBytes = sliceEntry(data, jsonStart, lhdrMeta) ?: return null
    val maskBytes = sliceEntry(data, jsonStart, lhdrMask) ?: return null
    if (maskBytes.size < 4 || maskBytes[0] != 0xFF.toByte() || maskBytes[1] != 0xD8.toByte()) return null

    val floats = unpackFloat32Le(metaBytes, 36) ?: return null
    val edrScale = calculateLhdrEdrScale(floats)
    val maxStops = log2Safe(edrScale)
    val params = GainMapMetadataParams(
        gainMapMin = doubleArrayOf(0.0, 0.0, 0.0),
        gainMapMax = doubleArrayOf(maxStops, maxStops, maxStops),
        gamma = doubleArrayOf(1.0, 1.0, 1.0),
        offsetSdr = doubleArrayOf(0.0, 0.0, 0.0),
        offsetHdr = doubleArrayOf(0.0, 0.0, 0.0),
        hdrCapacityMin = 0.0,
        hdrCapacityMax = maxStops,
        channelCount = 1,
        useBaseColorSpace = true
    )
    return ExtractedProXdr(ProXdrMode.LHDR, maskBytes, floats, edrScale, params)
}

@Suppress("MagicNumber")
private fun unpackFloat32Le(bytes: ByteArray, count: Int): DoubleArray? {
    if (bytes.size < count * 4) return null
    val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    return DoubleArray(count) { bb.float.toDouble() }
}

@Suppress("MagicNumber")
private fun checkJxrsFooter(data: ByteArray, jsonStart: Int): Boolean {
    val marker = findBytes(data, JXRS_MARKER, reverse = true)
    if (marker < 0 || marker + 9 != data.size) return false
    val len = ByteBuffer.wrap(data, marker + 5, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
    return len == (data.size - jsonStart).toLong()
}

@Suppress("MagicNumber")
private fun findQtiExtensionStart(data: ByteArray): Int? {
    for (q in QTI_MARKERS) {
        val pos = findBytes(data, q, reverse = false)
        if (pos >= 4) {
            val boxStart = pos - 4
            val sz = ByteBuffer.wrap(data, boxStart, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
            if (sz >= 8L && boxStart + sz <= data.size) {
                return (boxStart + sz).toInt()
            }
        }
    }
    return null
}

private fun findBytes(haystack: ByteArray, needle: ByteArray, reverse: Boolean): Int {
    val range = if (reverse) (haystack.size - needle.size) downTo 0 else 0..(haystack.size - needle.size)
    outer@ for (i in range) {
        for (j in needle.indices) {
            if (haystack[i + j] != needle[j]) continue@outer
        }
        return i
    }
    return -1
}
