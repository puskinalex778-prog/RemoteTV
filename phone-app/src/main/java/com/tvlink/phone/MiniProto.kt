package com.tvlink.phone

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

object MiniProto {

    const val WIRE_VARINT = 0
    const val WIRE_FIXED64 = 1
    const val WIRE_LENGTH = 2
    const val WIRE_FIXED32 = 5

    fun writeVarint(out: OutputStream, value: Long) {
        var v = value
        while ((v and 0x7FL.inv()) != 0L) {
            out.write((v.toInt() and 0x7F) or 0x80)
            v = v ushr 7
        }
        out.write(v.toInt() and 0x7F)
    }

    fun readVarint(input: InputStream): Long {
        var result = 0L
        var shift = 0
        while (shift < 64) {
            val b = input.read()
            if (b == -1) throw EOFException("EOF reading varint")
            result = result or ((b.toLong() and 0x7FL) shl shift)
            if ((b and 0x80) == 0) return result
            shift += 7
        }
        throw IOException("Malformed varint")
    }

    fun writeFrame(out: OutputStream, payload: ByteArray) {
        writeVarint(out, payload.size.toLong())
        out.write(payload)
        out.flush()
    }

    fun readFrame(input: InputStream): ByteArray {
        val first = input.read()
        if (first == -1) throw EOFException("EOF reading frame length")
        // Some Android TV Remote Service builds (Polo v1 / hybrid) send 4-byte big-endian length (starting with 0x00)
        val len = if (first == 0) {
            val b1 = input.read()
            val b2 = input.read()
            val b3 = input.read()
            if (b1 == -1 || b2 == -1 || b3 == -1) throw EOFException("EOF reading 4-byte length")
            ((b1 and 0xFF) shl 16) or ((b2 and 0xFF) shl 8) or (b3 and 0xFF)
        } else {
            var result = (first.toLong() and 0x7FL)
            if ((first and 0x80) != 0) {
                var shift = 7
                while (shift < 64) {
                    val b = input.read()
                    if (b == -1) throw EOFException("EOF reading varint")
                    result = result or ((b.toLong() and 0x7FL) shl shift)
                    if ((b and 0x80) == 0) break
                    shift += 7
                }
            }
            result.toInt()
        }
        if (len < 0 || len > 4 * 1024 * 1024) {
            throw IOException("Invalid protobuf frame length: $len")
        }
        val buf = ByteArray(len)
        var offset = 0
        while (offset < len) {
            val n = input.read(buf, offset, len - offset)
            if (n <= 0) throw EOFException("EOF reading frame payload")
            offset += n
        }
        return buf
    }

    fun writeFrameFixed4(out: OutputStream, payload: ByteArray) {
        val len = payload.size
        out.write((len ushr 24) and 0xFF)
        out.write((len ushr 16) and 0xFF)
        out.write((len ushr 8) and 0xFF)
        out.write(len and 0xFF)
        out.write(payload)
        out.flush()
    }

    class Writer {
        private val baos = ByteArrayOutputStream()

        fun writeVarintField(fieldNumber: Int, value: Long): Writer {
            writeVarint(baos, ((fieldNumber shl 3) or WIRE_VARINT).toLong())
            writeVarint(baos, value)
            return this
        }

        fun writeVarintField(fieldNumber: Int, value: Int): Writer =
            writeVarintField(fieldNumber, value.toLong() and 0xFFFFFFFFL)

        fun writeBytesField(fieldNumber: Int, bytes: ByteArray): Writer {
            writeVarint(baos, ((fieldNumber shl 3) or WIRE_LENGTH).toLong())
            writeVarint(baos, bytes.size.toLong())
            baos.write(bytes)
            return this
        }

        fun writeStringField(fieldNumber: Int, text: String): Writer =
            writeBytesField(fieldNumber, text.toByteArray(Charsets.UTF_8))

        fun writeMessageField(fieldNumber: Int, block: Writer.() -> Unit): Writer {
            val child = Writer().apply(block).toByteArray()
            return writeBytesField(fieldNumber, child)
        }

        fun toByteArray(): ByteArray = baos.toByteArray()
    }

    class ParsedMessage(
        val varints: Map<Int, Long>,
        val bytesFields: Map<Int, List<ByteArray>>
    ) {
        fun hasField(fieldNumber: Int): Boolean =
            varints.containsKey(fieldNumber) || bytesFields.containsKey(fieldNumber)

        fun getInt(fieldNumber: Int, default: Int = 0): Int =
            varints[fieldNumber]?.toInt() ?: default

        fun getLong(fieldNumber: Int, default: Long = 0L): Long =
            varints[fieldNumber] ?: default

        fun getBytes(fieldNumber: Int): ByteArray? =
            bytesFields[fieldNumber]?.lastOrNull()

        fun getString(fieldNumber: Int, default: String = ""): String =
            getBytes(fieldNumber)?.toString(Charsets.UTF_8) ?: default

        fun getMessage(fieldNumber: Int): ParsedMessage? =
            getBytes(fieldNumber)?.let { parse(it) }
    }

    fun parse(data: ByteArray): ParsedMessage {
        val varints = HashMap<Int, Long>()
        val bytesFields = HashMap<Int, MutableList<ByteArray>>()
        var pos = 0
        val len = data.size

        fun readVarintLocal(): Long {
            var res = 0L
            var shift = 0
            while (pos < len && shift < 64) {
                val b = data[pos++].toInt() and 0xFF
                res = res or ((b.toLong() and 0x7FL) shl shift)
                if ((b and 0x80) == 0) return res
                shift += 7
            }
            throw IOException("Truncated varint")
        }

        while (pos < len) {
            val tag = readVarintLocal()
            val fieldNumber = (tag ushr 3).toInt()
            val wireType = (tag and 0x07L).toInt()
            when (wireType) {
                WIRE_VARINT -> {
                    varints[fieldNumber] = readVarintLocal()
                }
                WIRE_FIXED64 -> {
                    pos = (pos + 8).coerceAtMost(len)
                }
                WIRE_LENGTH -> {
                    val fieldLen = readVarintLocal().toInt().coerceAtLeast(0)
                    val end = (pos + fieldLen).coerceAtMost(len)
                    val slice = data.copyOfRange(pos, end)
                    pos = end
                    bytesFields.getOrPut(fieldNumber) { mutableListOf() }.add(slice)
                }
                WIRE_FIXED32 -> {
                    pos = (pos + 4).coerceAtMost(len)
                }
                else -> break
            }
        }
        return ParsedMessage(varints, bytesFields)
    }

    fun build(block: Writer.() -> Unit): ByteArray = Writer().apply(block).toByteArray()
}
