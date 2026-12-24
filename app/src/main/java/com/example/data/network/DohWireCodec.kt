package com.example.data.network

import java.io.ByteArrayOutputStream
import java.net.InetAddress

/**
 * Pure Kotlin RFC 1035 / RFC 8484 binary DNS wireformat encoder and bounds-checked decoder
 * (`application/dns-message`). Supports A (1), AAAA (28), and CNAME (5) records with safe
 * name-compression pointer handling, transaction ID validation, and flag/RCODE verification.
 */
object DohWireCodec {

    const val TYPE_A: Int = 1
    const val TYPE_CNAME: Int = 5
    const val TYPE_AAAA: Int = 28

    private const val CLASS_IN: Int = 1
    private const val HEADER_LEN: Int = 12
    private const val MAX_COMPRESSION_JUMPS: Int = 16
    private const val MAX_NAME_LEN: Int = 253
    private const val DEFAULT_TTL_SECONDS: Long = 120L

    data class DecodedResponse(
        val transactionId: Int,
        val rcode: Int,
        val addresses: List<InetAddress>,
        val cnames: List<String>,
        val minTtlSeconds: Long
    )

    fun encodeQuery(hostname: String, recordType: Int, transactionId: Int = 0): ByteArray {
        val cleanHost = hostname.trim().lowercase().trimEnd('.')
        require(cleanHost.isNotEmpty() && cleanHost.length <= MAX_NAME_LEN) {
            "Invalid DNS hostname length"
        }
        val labels = cleanHost.split('.')
        require(labels.all { it.isNotEmpty() && it.length <= 63 }) {
            "Invalid DNS label"
        }

        val out = ByteArrayOutputStream(HEADER_LEN + cleanHost.length + 6)
        // Transaction ID (2 bytes) — RFC 8484 recommends 0 for cacheability
        val tx = transactionId and 0xFFFF
        out.write((tx ushr 8) and 0xFF)
        out.write(tx and 0xFF)
        // Flags: RD = 1 (recursion desired) -> 0x0100
        out.write(0x01)
        out.write(0x00)
        // QDCOUNT = 1
        out.write(0x00)
        out.write(0x01)
        // ANCOUNT, NSCOUNT, ARCOUNT = 0
        out.write(ByteArray(6))

        // QNAME
        for (label in labels) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0x00)

        // QTYPE
        out.write((recordType ushr 8) and 0xFF)
        out.write(recordType and 0xFF)
        // QCLASS = IN
        out.write((CLASS_IN ushr 8) and 0xFF)
        out.write(CLASS_IN and 0xFF)

        return out.toByteArray()
    }

    fun decodeResponse(packet: ByteArray, expectedTransactionId: Int = 0): DecodedResponse? {
        if (packet.size < HEADER_LEN) return null
        val txId = readU16(packet, 0)
        if (txId != (expectedTransactionId and 0xFFFF)) return null

        val flags = readU16(packet, 2)
        val isResponse = (flags and 0x8000) != 0
        if (!isResponse) return null
        val isTruncated = (flags and 0x0200) != 0
        if (isTruncated) return null

        val rcode = flags and 0x000F
        val qdCount = readU16(packet, 4)
        val anCount = readU16(packet, 6)

        var offset = HEADER_LEN
        // Skip question section
        repeat(qdCount) {
            val next = skipName(packet, offset) ?: return null
            offset = next + 4 // QTYPE + QCLASS
            if (offset > packet.size) return null
        }

        val addresses = ArrayList<InetAddress>()
        val cnames = ArrayList<String>()
        var minTtl = Long.MAX_VALUE

        if (rcode == 0) {
            repeat(anCount) {
                val afterName = skipName(packet, offset) ?: return null
                offset = afterName
                if (offset + 10 > packet.size) return null

                val type = readU16(packet, offset)
                val rrClass = readU16(packet, offset + 2)
                val ttl = readU32(packet, offset + 4)
                val rdLength = readU16(packet, offset + 8)
                offset += 10
                if (offset + rdLength > packet.size) return null

                if (rrClass == CLASS_IN) {
                    when (type) {
                        TYPE_A -> {
                            if (rdLength == 4) {
                                val raw = packet.copyOfRange(offset, offset + 4)
                                runCatching { InetAddress.getByAddress(raw) }.getOrNull()?.let {
                                    addresses.add(it)
                                    if (ttl > 0L) minTtl = minOf(minTtl, ttl)
                                }
                            }
                        }
                        TYPE_AAAA -> {
                            if (rdLength == 16) {
                                val raw = packet.copyOfRange(offset, offset + 16)
                                runCatching { InetAddress.getByAddress(raw) }.getOrNull()?.let {
                                    addresses.add(it)
                                    if (ttl > 0L) minTtl = minOf(minTtl, ttl)
                                }
                            }
                        }
                        TYPE_CNAME -> {
                            readName(packet, offset)?.first?.let { cname ->
                                if (cname.isNotBlank()) {
                                    cnames.add(cname.lowercase().trimEnd('.'))
                                    if (ttl > 0L) minTtl = minOf(minTtl, ttl)
                                }
                            }
                        }
                    }
                }
                offset += rdLength
            }
        }

        return DecodedResponse(
            transactionId = txId,
            rcode = rcode,
            addresses = addresses,
            cnames = cnames,
            minTtlSeconds = if (minTtl == Long.MAX_VALUE) DEFAULT_TTL_SECONDS else minTtl
        )
    }

    private fun readU16(buf: ByteArray, pos: Int): Int {
        return ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
    }

    private fun readU32(buf: ByteArray, pos: Int): Long {
        return ((buf[pos].toLong() and 0xFFL) shl 24) or
            ((buf[pos + 1].toLong() and 0xFFL) shl 16) or
            ((buf[pos + 2].toLong() and 0xFFL) shl 8) or
            (buf[pos + 3].toLong() and 0xFFL)
    }

    private fun skipName(buf: ByteArray, startPos: Int): Int? {
        var pos = startPos
        var jumps = 0
        while (pos < buf.size) {
            val len = buf[pos].toInt() and 0xFF
            if (len == 0) return pos + 1
            if ((len and 0xC0) == 0xC0) {
                return if (pos + 2 <= buf.size) pos + 2 else null
            }
            if ((len and 0xC0) != 0) return null
            pos += 1 + len
            if (++jumps > 128) return null
        }
        return null
    }

    private fun readName(buf: ByteArray, startPos: Int): Pair<String, Int>? {
        var pos = startPos
        var nextOffset = -1
        var jumps = 0
        val parts = ArrayList<String>()
        var totalLen = 0

        while (pos < buf.size) {
            val len = buf[pos].toInt() and 0xFF
            if (len == 0) {
                if (nextOffset == -1) nextOffset = pos + 1
                break
            }
            if ((len and 0xC0) == 0xC0) {
                if (pos + 1 >= buf.size) return null
                val pointer = ((len and 0x3F) shl 8) or (buf[pos + 1].toInt() and 0xFF)
                if (pointer >= buf.size) return null
                if (nextOffset == -1) nextOffset = pos + 2
                pos = pointer
                if (++jumps > MAX_COMPRESSION_JUMPS) return null
                continue
            }
            if ((len and 0xC0) != 0) return null
            pos++
            if (pos + len > buf.size) return null
            totalLen += len + 1
            if (totalLen > MAX_NAME_LEN + 2) return null
            parts.add(String(buf, pos, len, Charsets.US_ASCII))
            pos += len
        }
        if (nextOffset == -1) return null
        return parts.joinToString(".") to nextOffset
    }
}
