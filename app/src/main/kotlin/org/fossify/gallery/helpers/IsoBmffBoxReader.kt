package org.fossify.gallery.helpers

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal const val BOX_HEADER_SIZE = 8
internal const val EXTENDED_BOX_HEADER_SIZE = 16
internal const val FULL_BOX_HEADER_SIZE = 4
internal const val FOURCC_SIZE = 4
internal const val RATIONAL_SIZE = 8
internal const val BYTE_MASK = 0xFF

internal data class IsoBoxHeader(
    val kind: String,
    val boxStart: Int,
    val hdrLen: Int,
    val dataStart: Int,
    val dataEnd: Int
)

internal data class IlocExtent(val offset: Long, val length: Long)

internal data class IlocEntry(
    val itemId: Long,
    val constructionMethod: Int,
    val dataRefIndex: Int,
    val baseOffset: Long,
    val extents: List<IlocExtent>
)

internal data class ItemInfo(
    val itemId: Long,
    val itemType: String,
    val boxHeader: IsoBoxHeader
)

internal data class IpmaEntry(val itemId: Long, val propIndices: List<Int>)
internal data class IrefEntry(val kind: String, val fromId: Long, val toIds: List<Long>)

internal fun parseBoxes(data: ByteArray, start: Int, end: Int): List<IsoBoxHeader> {
    val out = mutableListOf<IsoBoxHeader>()
    var pos = start
    while (pos + BOX_HEADER_SIZE <= end) {
        val box = parseSingleBoxHeader(data, pos, end) ?: break
        out.add(box)
        pos = box.dataEnd
    }
    return out
}

@Suppress("MagicNumber")
private fun parseSingleBoxHeader(data: ByteArray, pos: Int, end: Int): IsoBoxHeader? {
    val sz32 = u32be(data, pos)
    val kb = data.copyOfRange(pos + FOURCC_SIZE, pos + BOX_HEADER_SIZE)
    if (kb.any { it < 32 || it > 126 }) return null
    val kind = String(kb, Charsets.US_ASCII)
    val (hdrLen, totalSize) = when (sz32) {
        1L -> {
            if (pos + EXTENDED_BOX_HEADER_SIZE > end) return null
            val extLen = ByteBuffer.wrap(data, pos + BOX_HEADER_SIZE, RATIONAL_SIZE)
                .order(ByteOrder.BIG_ENDIAN).long
            EXTENDED_BOX_HEADER_SIZE to extLen
        }
        0L -> BOX_HEADER_SIZE to (end - pos).toLong()
        else -> BOX_HEADER_SIZE to sz32
    }
    if (totalSize < hdrLen || pos + totalSize > end) return null
    val boxEnd = (pos + totalSize).toInt()
    return IsoBoxHeader(kind, pos, hdrLen, pos + hdrLen, boxEnd)
}

internal fun parsePitm(data: ByteArray, box: IsoBoxHeader): Long {
    if (box.dataStart + FULL_BOX_HEADER_SIZE + 2 > box.dataEnd) return 1L
    val ver = data[box.dataStart].toInt() and BYTE_MASK
    val valuePos = box.dataStart + FULL_BOX_HEADER_SIZE
    return if (ver == 0) {
        u16be(data, valuePos).toLong()
    } else if (valuePos + FOURCC_SIZE <= box.dataEnd) {
        u32be(data, valuePos)
    } else {
        1L
    }
}

@Suppress("MagicNumber")
internal fun parseIinf(data: ByteArray, box: IsoBoxHeader): List<ItemInfo> {
    if (box.dataStart + FULL_BOX_HEADER_SIZE + 2 > box.dataEnd) return emptyList()
    val ver = data[box.dataStart].toInt() and BYTE_MASK
    var pos = box.dataStart + FULL_BOX_HEADER_SIZE
    val count = if (ver == 0) {
        val c = u16be(data, pos)
        pos += 2
        c
    } else {
        if (pos + FOURCC_SIZE > box.dataEnd) return emptyList()
        val c = u32be(data, pos).toInt()
        pos += FOURCC_SIZE
        c
    }
    return parseBoxes(data, pos, box.dataEnd).take(count).mapNotNull { infe ->
        if (infe.kind != "infe" || infe.dataEnd - infe.dataStart < BOX_HEADER_SIZE) {
            null
        } else {
            val iver = data[infe.dataStart].toInt() and BYTE_MASK
            var p = infe.dataStart + FULL_BOX_HEADER_SIZE
            val itemId = when {
                iver == 2 -> {
                    val id = u16be(data, p).toLong()
                    p += 2
                    id
                }
                iver >= 3 && p + FOURCC_SIZE <= infe.dataEnd -> {
                    val id = u32be(data, p)
                    p += FOURCC_SIZE
                    id
                }
                else -> -1L
            }
            p += 2
            if (itemId >= 0L && p + FOURCC_SIZE <= infe.dataEnd) {
                ItemInfo(itemId, String(data, p, FOURCC_SIZE, Charsets.US_ASCII), infe)
            } else {
                null
            }
        }
    }
}

@Suppress("MagicNumber")
internal fun parseIloc(data: ByteArray, box: IsoBoxHeader): List<IlocEntry> {
    if (box.dataStart + BOX_HEADER_SIZE > box.dataEnd) return emptyList()
    val ver = data[box.dataStart].toInt() and BYTE_MASK
    val sizes0 = data[box.dataStart + FULL_BOX_HEADER_SIZE].toInt() and BYTE_MASK
    val sizes1 = data[box.dataStart + 5].toInt() and BYTE_MASK
    val offsetSize = (sizes0 ushr FOURCC_SIZE) and 0x0F
    val lengthSize = sizes0 and 0x0F
    val baseOffsetSize = (sizes1 ushr FOURCC_SIZE) and 0x0F
    val indexSize = if (ver == 1 || ver == 2) (sizes1 and 0x0F) else 0
    var p = box.dataStart + 6
    val itemCount = if (ver < 2) {
        val c = u16be(data, p)
        p += 2
        c
    } else {
        val c = u32be(data, p).toInt()
        p += FOURCC_SIZE
        c
    }
    val out = mutableListOf<IlocEntry>()
    repeat(itemCount) {
        if (p + 6 > box.dataEnd) return out
        val itemId = if (ver < 2) {
            val id = u16be(data, p).toLong()
            p += 2
            id
        } else {
            val id = u32be(data, p)
            p += FOURCC_SIZE
            id
        }
        val method = if (ver == 1 || ver == 2) {
            val m = u16be(data, p) and 0x0F
            p += 2
            m
        } else {
            0
        }
        val dataRefIdx = u16be(data, p)
        p += 2
        val baseOffset = readVarUint(data, p, baseOffsetSize)
        p += baseOffsetSize
        val extCount = u16be(data, p)
        p += 2
        val extents = mutableListOf<IlocExtent>()
        repeat(extCount) {
            if (p + indexSize + offsetSize + lengthSize > box.dataEnd) return@repeat
            p += indexSize
            val off = readVarUint(data, p, offsetSize)
            p += offsetSize
            val len = readVarUint(data, p, lengthSize)
            p += lengthSize
            extents.add(IlocExtent(off, len))
        }
        out.add(IlocEntry(itemId, method, dataRefIdx, baseOffset, extents))
    }
    return out
}

@Suppress("MagicNumber")
internal fun parseIpma(data: ByteArray, box: IsoBoxHeader): List<IpmaEntry> {
    if (box.dataStart + BOX_HEADER_SIZE > box.dataEnd) return emptyList()
    val ver = data[box.dataStart].toInt() and BYTE_MASK
    val flags = u32be(data, box.dataStart) and 0x00FFFFFFL
    val wide = (flags and 1L) != 0L
    var p = box.dataStart + FULL_BOX_HEADER_SIZE
    val count = u32be(data, p).toInt()
    p += FOURCC_SIZE
    val out = mutableListOf<IpmaEntry>()
    repeat(count) {
        if (p + 3 > box.dataEnd) return out
        val itemId = if (ver >= 1) {
            val id = u32be(data, p)
            p += FOURCC_SIZE
            id
        } else {
            val id = u16be(data, p).toLong()
            p += 2
            id
        }
        val assocCount = data[p].toInt() and BYTE_MASK
        p += 1
        val props = mutableListOf<Int>()
        repeat(assocCount) {
            if (wide && p + 2 <= box.dataEnd) {
                val v = u16be(data, p)
                p += 2
                props.add(v and 0x7FFF)
            } else if (!wide && p + 1 <= box.dataEnd) {
                val v = data[p].toInt() and BYTE_MASK
                p += 1
                props.add(v and 0x7F)
            }
        }
        out.add(IpmaEntry(itemId, props))
    }
    return out
}

internal fun parseIref(data: ByteArray, box: IsoBoxHeader): List<IrefEntry> {
    if (box.dataStart + FULL_BOX_HEADER_SIZE > box.dataEnd) return emptyList()
    val ver = data[box.dataStart].toInt() and BYTE_MASK
    val out = mutableListOf<IrefEntry>()
    for (rb in parseBoxes(data, box.dataStart + FULL_BOX_HEADER_SIZE, box.dataEnd)) {
        var p = rb.dataStart
        val idWidth = if (ver == 0) 2 else FOURCC_SIZE
        if (p + idWidth + 2 > rb.dataEnd) continue
        val fromId = if (ver == 0) {
            val id = u16be(data, p).toLong()
            p += 2
            id
        } else {
            val id = u32be(data, p)
            p += FOURCC_SIZE
            id
        }
        val cnt = u16be(data, p)
        p += 2
        val tos = mutableListOf<Long>()
        repeat(cnt) {
            if (p + idWidth > rb.dataEnd) return@repeat
            val tid = if (ver == 0) {
                val id = u16be(data, p).toLong()
                p += 2
                id
            } else {
                val id = u32be(data, p)
                p += FOURCC_SIZE
                id
            }
            tos.add(tid)
        }
        out.add(IrefEntry(rb.kind, fromId, tos))
    }
    return out
}

private fun readVarUint(data: ByteArray, pos: Int, size: Int): Long = when (size) {
    0 -> 0L
    FOURCC_SIZE -> u32be(data, pos)
    RATIONAL_SIZE -> ByteBuffer.wrap(data, pos, RATIONAL_SIZE).order(ByteOrder.BIG_ENDIAN).long
    else -> {
        var v = 0L
        for (i in 0 until size) {
            v = (v shl RATIONAL_SIZE) or (data[pos + i].toLong() and BYTE_MASK.toLong())
        }
        v
    }
}

internal fun u16be(d: ByteArray, p: Int): Int =
    ((d[p].toInt() and BYTE_MASK) shl RATIONAL_SIZE) or (d[p + 1].toInt() and BYTE_MASK)

@Suppress("MagicNumber")
internal fun u32be(d: ByteArray, p: Int): Long =
    ((d[p].toLong() and BYTE_MASK.toLong()) shl 24) or
        ((d[p + 1].toLong() and BYTE_MASK.toLong()) shl 16) or
        ((d[p + 2].toLong() and BYTE_MASK.toLong()) shl RATIONAL_SIZE) or
        (d[p + 3].toLong() and BYTE_MASK.toLong())
