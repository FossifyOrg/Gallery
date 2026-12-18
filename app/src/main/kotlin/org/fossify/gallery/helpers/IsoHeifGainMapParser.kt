package org.fossify.gallery.helpers

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class GainMapMetadataParams(
    val gainMapMin: DoubleArray,
    val gainMapMax: DoubleArray,
    val gamma: DoubleArray,
    val offsetSdr: DoubleArray,
    val offsetHdr: DoubleArray,
    val hdrCapacityMin: Double,
    val hdrCapacityMax: Double,
    val channelCount: Int,
    val useBaseColorSpace: Boolean
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is GainMapMetadataParams) return false
        return gainMapMin.contentEquals(other.gainMapMin) &&
            gainMapMax.contentEquals(other.gainMapMax) &&
            gamma.contentEquals(other.gamma) &&
            offsetSdr.contentEquals(other.offsetSdr) &&
            offsetHdr.contentEquals(other.offsetHdr) &&
            hdrCapacityMin == other.hdrCapacityMin &&
            hdrCapacityMax == other.hdrCapacityMax &&
            channelCount == other.channelCount &&
            useBaseColorSpace == other.useBaseColorSpace
    }

    override fun hashCode(): Int {
        var result = gainMapMin.contentHashCode()
        result = HASH_PRIME * result + gainMapMax.contentHashCode()
        result = HASH_PRIME * result + gamma.contentHashCode()
        result = HASH_PRIME * result + offsetSdr.contentHashCode()
        result = HASH_PRIME * result + offsetHdr.contentHashCode()
        result = HASH_PRIME * result + hdrCapacityMin.hashCode()
        result = HASH_PRIME * result + hdrCapacityMax.hashCode()
        result = HASH_PRIME * result + channelCount
        result = HASH_PRIME * result + useBaseColorSpace.hashCode()
        return result
    }

    private companion object {
        private const val HASH_PRIME = 31
    }
}

data class IsoHeifMetadata(
    val primaryItemId: Long,
    val quarterTurnsCcw: Int,
    val tmapItemId: Long?,
    val gainMapItemId: Long?,
    val tmapParams: GainMapMetadataParams?
)

private const val RGB_CHANNELS = 3
private const val FTYP_SCAN_LIMIT = 128

private val HEIF_BRANDS = setOf("heic", "heix", "hevc", "hevx", "mif1", "msf1")
private const val ISO_GAIN_MAP_URN = "urn:iso:std:iso:ts:21496:-1"
private const val APPLE_GAIN_MAP_URN = "urn:com:apple:photo:2020:aux:hdrgainmap"

/**
 * Parses ISOBMFF/HEIF `meta` boxes and ISO/TS 21496-1 `tmap` tone-map metadata.
 * Also supports rewriting `pitm` in an in-memory copy so Android's `ImageDecoder`
 * can decode `auxl` gain-map items (`hvc1` or `grid`) directly.
 */
@Suppress("MagicNumber")
object IsoHeifGainMapParser {

    fun isHeifBytes(data: ByteArray): Boolean {
        if (data.size < BOX_HEADER_SIZE + FOURCC_SIZE) return false
        val firstBox = parseBoxes(data, 0, minOf(data.size, FTYP_SCAN_LIMIT)).firstOrNull()
        if (firstBox == null || firstBox.kind != "ftyp") return false
        var pos = firstBox.dataStart
        while (pos + FOURCC_SIZE <= firstBox.dataEnd) {
            val brand = String(data, pos, FOURCC_SIZE, Charsets.US_ASCII)
            if (brand in HEIF_BRANDS) return true
            pos += FOURCC_SIZE
        }
        return false
    }

    fun parse(data: ByteArray): IsoHeifMetadata? {
        val metaChildren = extractMetaChildren(data) ?: return null
        val byKind = metaChildren.associateBy { it.kind }

        val primaryId = byKind["pitm"]?.let { parsePitm(data, it) } ?: 1L
        val iinfEntries = byKind["iinf"]?.let { parseIinf(data, it) }.orEmpty()
        val ilocEntries = byKind["iloc"]?.let { parseIloc(data, it) }.orEmpty()
        val irefEntries = byKind["iref"]?.let { parseIref(data, it) }.orEmpty()
        val (ipcoProps, ipmaEntries) = parseProperties(data, byKind["iprp"])

        val quarterTurns = extractQuarterTurns(data, primaryId, ipmaEntries, ipcoProps)
        val tmapItem = iinfEntries.firstOrNull { it.itemType == "tmap" }
        val tmapPayload = tmapItem?.let { readItemBytes(data, ilocEntries, byKind["idat"], it.itemId) }
        val tmapParams = tmapPayload?.let { parseTmapPayload(it) }
        val gainMapId = findGainMapItemId(data, primaryId, tmapItem?.itemId, irefEntries, ipmaEntries, ipcoProps)

        return IsoHeifMetadata(
            primaryItemId = primaryId,
            quarterTurnsCcw = quarterTurns,
            tmapItemId = tmapItem?.itemId,
            gainMapItemId = gainMapId,
            tmapParams = tmapParams
        )
    }

    /**
     * Rewrites an in-memory copy of an ISO 21496-1 HEIC so `pitm` points directly to
     * [IsoHeifMetadata.gainMapItemId] and hides the original primary and `tmap` items.
     */
    fun buildStandaloneGainMapHeif(source: ByteArray, metaInfo: IsoHeifMetadata): ByteArray? {
        val gainMapId = metaInfo.gainMapItemId ?: return null
        val copy = source.copyOf()
        val metaChildren = extractMetaChildren(copy) ?: return null
        val pitmBox = metaChildren.firstOrNull { it.kind == "pitm" }
        val iinfBox = metaChildren.firstOrNull { it.kind == "iinf" }
        val ok = pitmBox != null && iinfBox != null && rewritePitm(copy, pitmBox, gainMapId)
        if (!ok) return null

        neutralizeGainMapRelations(copy, metaChildren)
        updateHiddenFlags(copy, iinfBox!!, metaInfo, gainMapId)
        return copy
    }

    fun parseTmapPayload(payload: ByteArray): GainMapMetadataParams? {
        if (payload.size < 62) return null
        val bb = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val flags = payload[5].toInt() and BYTE_MASK
        val chCount = if ((flags and 0x80) != 0) RGB_CHANNELS else 1
        val useBaseCs = (flags and 0x40) != 0
        if (payload.size < 22 + chCount * 40) return null

        val baseHdr = readRational(bb, 6, signed = false)
        val altHdr = readRational(bb, 14, signed = false)
        val gmin = DoubleArray(RGB_CHANNELS)
        val gmax = DoubleArray(RGB_CHANNELS)
        val gamma = DoubleArray(RGB_CHANNELS)
        val osdr = DoubleArray(RGB_CHANNELS)
        val ohdr = DoubleArray(RGB_CHANNELS)

        var off = 22
        for (c in 0 until chCount) {
            gmin[c] = readRational(bb, off, signed = true)
            gmax[c] = readRational(bb, off + RATIONAL_SIZE, signed = true)
            gamma[c] = readRational(bb, off + 2 * RATIONAL_SIZE, signed = false).coerceAtLeast(1e-6)
            osdr[c] = readRational(bb, off + 3 * RATIONAL_SIZE, signed = true)
            ohdr[c] = readRational(bb, off + 4 * RATIONAL_SIZE, signed = true)
            off += 40
        }
        if (chCount == 1) {
            for (c in 1 until RGB_CHANNELS) {
                gmin[c] = gmin[0]
                gmax[c] = gmax[0]
                gamma[c] = gamma[0]
                osdr[c] = osdr[0]
                ohdr[c] = ohdr[0]
            }
        }
        return GainMapMetadataParams(
            gainMapMin = gmin,
            gainMapMax = gmax,
            gamma = gamma,
            offsetSdr = osdr,
            offsetHdr = ohdr,
            hdrCapacityMin = baseHdr,
            hdrCapacityMax = altHdr,
            channelCount = chCount,
            useBaseColorSpace = useBaseCs
        )
    }
}

private fun extractMetaChildren(data: ByteArray): List<IsoBoxHeader>? {
    val metaBox = parseBoxes(data, 0, data.size).firstOrNull { it.kind == "meta" } ?: return null
    if (metaBox.dataStart + FULL_BOX_HEADER_SIZE > metaBox.dataEnd) return null
    return parseBoxes(data, metaBox.dataStart + FULL_BOX_HEADER_SIZE, metaBox.dataEnd)
}

private fun parseProperties(
    data: ByteArray,
    iprpBox: IsoBoxHeader?
): Pair<List<IsoBoxHeader>, List<IpmaEntry>> {
    if (iprpBox == null) return emptyList<IsoBoxHeader>() to emptyList()
    val iprpChildren = parseBoxes(data, iprpBox.dataStart, iprpBox.dataEnd)
    val ipcoBox = iprpChildren.firstOrNull { it.kind == "ipco" }
    val ipcoProps = ipcoBox?.let { parseBoxes(data, it.dataStart, it.dataEnd) }.orEmpty()
    val ipmaBox = iprpChildren.firstOrNull { it.kind == "ipma" }
    val ipmaEntries = ipmaBox?.let { parseIpma(data, it) }.orEmpty()
    return ipcoProps to ipmaEntries
}

private fun readItemBytes(
    data: ByteArray,
    ilocEntries: List<IlocEntry>,
    idatBox: IsoBoxHeader?,
    itemId: Long
): ByteArray? {
    val entry = ilocEntries.firstOrNull { it.itemId == itemId && it.dataRefIndex == 0 } ?: return null
    val out = ByteArrayOutputStream()
    for (ext in entry.extents) {
        val range = resolveExtentRange(entry, idatBox, data.size, ext) ?: return null
        out.write(data, range.first, range.last - range.first + 1)
    }
    return out.toByteArray()
}

private fun resolveExtentRange(
    entry: IlocEntry,
    idatBox: IsoBoxHeader?,
    dataSize: Int,
    ext: IlocExtent
): IntRange? {
    val len = ext.length.toInt()
    if (len < 0) return null
    if (len == 0) return IntRange.EMPTY

    val resolved = entry.baseOffset + ext.offset
    val bounds = when (entry.constructionMethod) {
        0 -> Triple(resolved.toInt(), 0, dataSize)
        1 -> idatBox?.let { Triple(it.dataStart + resolved.toInt(), it.dataStart, it.dataEnd) }
        else -> null
    }
    return bounds?.let { (start, minStart, limit) ->
        if (start >= minStart && start + len <= limit) start until (start + len) else null
    }
}

@Suppress("MagicNumber")
private fun extractQuarterTurns(
    data: ByteArray,
    primaryId: Long,
    ipmaEntries: List<IpmaEntry>,
    ipcoProps: List<IsoBoxHeader>
): Int {
    var quarterTurns = 0
    val primProps = ipmaEntries.firstOrNull { it.itemId == primaryId }?.propIndices.orEmpty()
    for (idx1 in primProps) {
        val prop = ipcoProps.getOrNull(idx1 - 1) ?: continue
        if (prop.kind == "irot" && prop.dataEnd - prop.dataStart >= 1) {
            quarterTurns = data[prop.dataStart].toInt() and 0x03
        }
    }
    return quarterTurns
}

private fun findGainMapItemId(
    data: ByteArray,
    primaryId: Long,
    tmapItemId: Long?,
    irefEntries: List<IrefEntry>,
    ipmaEntries: List<IpmaEntry>,
    ipcoProps: List<IsoBoxHeader>
): Long? {
    for (ref in irefEntries) {
        val targetsPrimaryOrTmap = ref.toIds.contains(primaryId) ||
            (tmapItemId != null && ref.toIds.contains(tmapItemId))
        if (ref.kind != "auxl" || !targetsPrimaryOrTmap) continue
        val auxProps = ipmaEntries.firstOrNull { it.itemId == ref.fromId }?.propIndices.orEmpty()
        val hasGainMapUrn = auxProps.any { idx1 ->
            val prop = ipcoProps.getOrNull(idx1 - 1)
            if (prop == null || prop.kind != "auxC" || prop.dataEnd - prop.dataStart <= FULL_BOX_HEADER_SIZE) {
                false
            } else {
                val uri = String(
                    data,
                    prop.dataStart + FULL_BOX_HEADER_SIZE,
                    prop.dataEnd - (prop.dataStart + FULL_BOX_HEADER_SIZE),
                    Charsets.US_ASCII
                )
                uri.startsWith(ISO_GAIN_MAP_URN) || uri.startsWith(APPLE_GAIN_MAP_URN)
            }
        }
        if (hasGainMapUrn) return ref.fromId
    }
    return null
}

private fun rewritePitm(copy: ByteArray, pitmBox: IsoBoxHeader, gainMapId: Long): Boolean {
    val pitmVer = copy[pitmBox.dataStart].toInt() and BYTE_MASK
    val valuePos = pitmBox.dataStart + FULL_BOX_HEADER_SIZE
    return if (pitmVer == 0 && valuePos + 2 <= copy.size) {
        ByteBuffer.wrap(copy, valuePos, 2).order(ByteOrder.BIG_ENDIAN).putShort(gainMapId.toShort())
        true
    } else if (pitmVer != 0 && valuePos + FOURCC_SIZE <= copy.size) {
        ByteBuffer.wrap(copy, valuePos, FOURCC_SIZE).order(ByteOrder.BIG_ENDIAN).putInt(gainMapId.toInt())
        true
    } else {
        false
    }
}

private fun neutralizeGainMapRelations(copy: ByteArray, metaChildren: List<IsoBoxHeader>) {
    val freeTag = "free".toByteArray(Charsets.US_ASCII)
    metaChildren.filter { it.kind == "grpl" }.forEach { child ->
        freeTag.copyInto(copy, child.boxStart + FOURCC_SIZE)
    }
    metaChildren
        .filter { it.kind == "iref" && it.dataStart + FULL_BOX_HEADER_SIZE <= it.dataEnd }
        .flatMap { parseBoxes(copy, it.dataStart + FULL_BOX_HEADER_SIZE, it.dataEnd) }
        .filter { it.kind == "auxl" || it.kind == "cdsc" }
        .forEach { freeTag.copyInto(copy, it.boxStart + FOURCC_SIZE) }
}

@Suppress("MagicNumber")
private fun updateHiddenFlags(
    copy: ByteArray,
    iinfBox: IsoBoxHeader,
    metaInfo: IsoHeifMetadata,
    gainMapId: Long
) {
    for (entry in parseIinf(copy, iinfBox)) {
        val flagBytePos = entry.boxHeader.dataStart + 3
        if (flagBytePos >= copy.size) continue
        if (entry.itemId == gainMapId) {
            copy[flagBytePos] = (copy[flagBytePos].toInt() and 0xFE).toByte()
        } else if (entry.itemId == metaInfo.primaryItemId || entry.itemId == metaInfo.tmapItemId) {
            copy[flagBytePos] = (copy[flagBytePos].toInt() or 1).toByte()
        }
    }
}

@Suppress("MagicNumber")
private fun readRational(bb: ByteBuffer, off: Int, signed: Boolean): Double {
    val n = if (signed) bb.getInt(off).toLong() else bb.getInt(off).toLong() and 0xFFFFFFFFL
    val den = bb.getInt(off + FOURCC_SIZE).toLong() and 0xFFFFFFFFL
    return if (den == 0L) 0.0 else n.toDouble() / den.toDouble()
}
